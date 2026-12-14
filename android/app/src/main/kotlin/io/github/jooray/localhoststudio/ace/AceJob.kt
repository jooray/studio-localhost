package io.github.jooray.localhoststudio.ace

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.security.SecureRandom
import kotlin.math.floor

/** Progress in the app's stage keys (plan, semantic, nar, vae, post; load while models load). */
fun interface AceProgress {
    fun onProgress(stage: String, label: String, done: Int, total: Int, unit: String)
}

/** Where the two programs are and how they run (AceAndroid builds this on the phone). */
class AceEnvironment(
    val lmExecutable: String,
    val audioExecutable: String,
    /** CPU threads for both programs; 0 keeps the programs' own defaults. */
    val threads: Int = 0,
    /** The language model's context; null sizes it to the song (the desktop uses 24576). */
    val lmContext: Int? = null,
    val env: Map<String, String> = emptyMap(),
)

/**
 * One ACE Music V1 Flash song folder, driven through acemusic-lm and acemusic-audio the way
 * acemusic's Python coordinator drives them in its staged mode (pipeline.py, lm/stages.py,
 * backend/cpp), with the song-folder semantics of the desktop's sidecar (studio_engine/ace):
 *
 *  - generate: plan, the optional ABC score, music tokens; then every DiT window; then, with
 *    the DiT released, the decoder; the listening master is audio.wav (24-bit, -16 LUFS).
 *  - rerender: the source song's music tokens and condition through the DiT again.
 *  - extend with redo (ACE's retake): the song up to the cut stays, new music tokens are
 *    sampled from the cut to the end of the same plan, then rendered.
 *  - extend: the same retake at the end of the picked section, under a plan made longer by
 *    add_seconds and the song's words with their new verses; a score is written on first.
 *
 * Checkpoints live in work/ace and survive the process being killed: the LM token cursor
 * (lm.json, saved at least every 5 s while sampling), each finished DiT window (dit_K.npy) and
 * each decoded piece (dec_K.part, then the committed PCM pcm.f32 with decode.json). A resumed
 * job continues from them and never repeats a finished stage.
 *
 * Plain JVM + org.json, so it runs in unit tests on the desktop against the macOS builds.
 */
class AceJob(val dir: File, private val song: JSONObject, private val environment: AceEnvironment) {
    val work = File(dir, "work")
    val ace = File(work, "ace")
    private val params = song.optJSONObject("params") ?: JSONObject()
    private val extend = song.optJSONObject("extend") ?: JSONObject()
    val kind: String = song.optString("kind", "generate")
    /** An extension (not a redo): the song goes on past its end under a longer plan. */
    private val extending = kind == "extend" && !extend.optBoolean("redo", false)
    private val files = song.optJSONObject("model")?.optJSONObject("files") ?: JSONObject()
    val lmModel = File(files.optString("lm"))
    val ditModel = File(files.optString("dit"))
    val decoderModel = File(files.optString("decoder"))
    val sourceDir: File? = song.optString("source_dir").takeIf { it.isNotEmpty() && !song.isNull("source_dir") }?.let(::File)

    enum class Outcome { DONE, CANCELLED }

    @Volatile private var cancelled = false
    @Volatile private var audio: AudioProgram? = null
    @Volatile private var lm: LmProgram? = null
    private val cancelFile = File(ace, "cancel")
    private var progress: AceProgress = AceProgress { _, _, _, _, _ -> }
    private var runStarted = 0L

    /** Stop at the next safe point: the LM at its next token, the audio program at once. */
    fun cancel() {
        cancelled = true
        runCatching { ace.mkdirs(); cancelFile.createNewFile() }
        audio?.let { runCatching { it.kill() } }
    }

    // ------------------------------------------------------------------ options and state

    /** acemusic's validated options for this song (options.validate_options, studio's _options). */
    class Options(
        val caption: String,
        val lyrics: String,
        val duration: Double?,
        val maxDuration: Double?,
        val abc: Boolean,
        val score: String?,
        val bpm: Any?,
        val keyscale: String?,
        val timesignature: String?,
        val seed: Long,
        val steps: Int,
        val redo: Int,
        val sampler: String = "ab3",
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("caption", caption).put("lyrics", lyrics)
            .put("duration", duration ?: JSONObject.NULL).put("max_duration", maxDuration ?: JSONObject.NULL)
            .put("abc", abc).put("music", true).put("score", score ?: JSONObject.NULL)
            .put("bpm", Json.value(bpm)).put("keyscale", keyscale ?: JSONObject.NULL)
            .put("timesignature", timesignature ?: JSONObject.NULL)
            .put("seed", seed).put("steps", steps).put("redo", redo).put("sampler", sampler)
            .put("fixed_window", true).put("cfg_scale", 1.0)

        fun withSeedSteps(seed: Long, steps: Int) = Options(caption, lyrics, duration, maxDuration, abc, score, bpm, keyscale, timesignature, seed, steps, redo, sampler)

        companion object {
            fun fromJson(o: JSONObject, seed: Long? = null, steps: Int? = null): Options = build(
                caption = o.optString("caption"),
                lyrics = o.optString("lyrics"),
                duration = o.optNullDouble("duration"),
                maxDuration = o.optNullDouble("max_duration"),
                abc = o.optBoolean("abc", false),
                score = o.optNullString("score"),
                bpm = Json.read(o.opt("bpm")),
                keyscale = o.optNullString("keyscale"),
                timesignature = o.optNullString("timesignature"),
                seed = seed ?: o.optLong("seed", -1),
                steps = steps ?: o.optInt("steps", DEFAULT_STEPS),
                redo = o.optInt("redo", 16),
                scoreIsValidated = true,
            )

            /** validate_options for the values the app can give. */
            fun build(
                caption: String, lyrics: String, duration: Double?, maxDuration: Double?, abc: Boolean, score: String?,
                bpm: Any?, keyscale: String?, timesignature: String?, seed: Long, steps: Int, redo: Int = 16,
                scoreIsValidated: Boolean = false,
            ): Options {
                val c = caption.pyStrip()
                val l = lyrics.pyStrip()
                require(c.isNotEmpty() && c.length + l.length <= 4096) { "caption is required and combined text must fit 4096 characters" }
                fun seconds(v: Double?): Double? {
                    if (v == null) return null
                    require(v.isFinite() && v >= 0.08) { "duration must be finite and at least 0.08" }
                    return minOf(v, Contract.MAX_DURATION_SECONDS)
                }
                val maxD = seconds(maxDuration)
                var d = seconds(duration)
                if (d != null && maxD != null) d = minOf(d, maxD)
                var b: Any? = bpm?.let { Py.toFloat(it) }
                if (b != null) require((b as Double) in 0.08..300.0) { "bpm must be finite and between 0.08 and 300" }
                var key = keyscale?.pyStrip()?.ifEmpty { null }
                var metre = timesignature?.pyStrip()?.ifEmpty { null }
                val s = if (seed < 0) (SecureRandom().nextInt().toLong() and 0xffffffffL) else seed
                require(steps in 1..100) { "DiT steps must be an integer from 1 to 100" }
                require(redo in listOf(12, 16, 32)) { "redo must be 12, 16 or 32" }
                var useAbc = abc
                var validScore: String? = null
                val raw = score?.pyStrip().orEmpty()
                if (raw.isNotEmpty()) {
                    val complete = if (scoreIsValidated) raw.let { Contract.completedAbcPrefix("$it\n").ifEmpty { it } } else Contract.completedAbcPrefix("$raw\n")
                    require(complete.isNotEmpty()) { "The musical score needs a K: header and at least one complete bar" }
                    validScore = if (scoreIsValidated) score else complete
                    useAbc = true
                    val metas = Contract.scoreMetas(validScore!!)
                    if (key == null) key = metas["keyscale"] as String?
                    if (metre == null) metre = metas["timesignature"] as String?
                    if (b == null) b = metas["bpm"]
                }
                return Options(c, l, d, maxD, useAbc, validScore, b, key, metre, s, steps, redo)
            }
        }
    }

    /** The language model's resumable token cursor (the stage protocol's state). */
    class LmState {
        var stage = "plan"
        var prefix = ArrayList<Int>()
        var ids = ArrayList<Int>()
        var musicTokens = ArrayList<Int>()
        var attempt = 0
        var plan: String? = null
        var metadata: LinkedHashMap<String, Any?>? = null
        var condition: JSONObject? = null
        var abc: String? = null
        var abcPromptIds: List<Int>? = null
        var abcTokens: List<Int>? = null
        var lmComplete = false
        var musicLimit = 0
        var musicReason: String? = null
        var musicSeconds = 0.0
        var musicSampled = 0
        /** An extension's retained music ids, set aside while its score is written on. */
        var musicIds: ArrayList<Int>? = null

        fun toJson(): JSONObject = JSONObject()
            .put("stage", stage).put("prefix", JSONArray(prefix)).put("ids", JSONArray(ids))
            .put("music_tokens", JSONArray(musicTokens)).put("attempt", attempt)
            .put("plan", plan ?: JSONObject.NULL)
            .put("metadata", metadata?.let { Json.map(it) } ?: JSONObject.NULL)
            .put("condition", condition ?: JSONObject.NULL)
            .put("abc", abc ?: JSONObject.NULL)
            .put("abc_prompt_ids", abcPromptIds?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("abc_tokens", abcTokens?.let { JSONArray(it) } ?: JSONObject.NULL)
            .put("lm_complete", lmComplete).put("music_limit", musicLimit)
            .put("music_stage", JSONObject().put("reason", musicReason ?: JSONObject.NULL)
                .put("seconds", musicSeconds).put("tokens", musicSampled))
            .put("music_ids", musicIds?.let { JSONArray(it) } ?: JSONObject.NULL)

        companion object {
            fun fromJson(o: JSONObject): LmState = LmState().apply {
                stage = o.optString("stage", "plan")
                prefix = Json.ints(o.optJSONArray("prefix"))
                ids = Json.ints(o.optJSONArray("ids"))
                musicTokens = Json.ints(o.optJSONArray("music_tokens"))
                attempt = o.optInt("attempt", 0)
                plan = o.optNullString("plan")
                metadata = o.optJSONObject("metadata")?.let { Json.toMap(it) }
                condition = o.optJSONObject("condition")
                abc = o.optNullString("abc")
                abcPromptIds = o.optJSONArray("abc_prompt_ids")?.let { Json.ints(it) }
                abcTokens = o.optJSONArray("abc_tokens")?.let { Json.ints(it) }
                lmComplete = o.optBoolean("lm_complete", false)
                musicLimit = o.optInt("music_limit", 0)
                o.optJSONObject("music_stage")?.let {
                    musicReason = it.optNullString("reason")
                    musicSeconds = it.optDouble("seconds", 0.0)
                    musicSampled = it.optInt("tokens", 0)
                }
                musicIds = o.optJSONArray("music_ids")?.let { Json.ints(it) }
            }
        }
    }

    private val optionsFile = File(ace, "options.json")
    private val lmFile = File(ace, "lm.json")
    private val baseFile = File(ace, "base.json")
    private val decodeFile = File(ace, "decode.json")
    private val pcmFile = File(ace, "pcm.f32")
    private fun pendingFile(accepted: Int) = File(ace, "pending_$accepted.f32")
    private val timingFile = File(ace, "timing.json")
    private val resultFile = File(ace, "result.json")

    private lateinit var options: Options
    private lateinit var state: LmState
    private var timing = JSONObject()

    // ------------------------------------------------------------------ the job

    /** Run the song to the end, or until cancelled. Errors are thrown with a readable message. */
    fun run(progress: AceProgress): Outcome {
        this.progress = progress
        runStarted = System.nanoTime()
        try {
            require(lmModel.isFile && ditModel.isFile && decoderModel.isFile) { "Model files are missing. Open Settings > Model setup." }
            setUp()
            cancelFile.delete()
            if (cancelled) return Outcome.CANCELLED
            if (!state.lmComplete && !runLanguageModel()) return Outcome.CANCELLED
            if (extending && state.musicTokens.size - (base()?.optInt("frame") ?: 0) < FRAME_RATE) {
                throw IOException("ACE Music ended the song where the extension should start. Pick an earlier point to continue from.")
            }
            ensureConditionIds()
            if (cancelled) return Outcome.CANCELLED
            val windows = latentTimeline().plan(state.musicTokens.size)
            if (!renderWindows(windows)) return Outcome.CANCELLED
            if (!decodeWindows(windows)) return Outcome.CANCELLED
            progress.onProgress("post", "Saving", 0, 0, "")
            saveSong()
            return Outcome.DONE
        } catch (e: Paused) {
            return Outcome.CANCELLED
        } catch (e: Exception) {
            if (cancelled) return Outcome.CANCELLED
            throw e
        } finally {
            lm?.let { runCatching { it.close() } }
            lm = null
            audio?.let { runCatching { it.close() } }
            audio = null
            addTiming("seconds", (System.nanoTime() - runStarted) / 1e9)
            cancelFile.delete()
        }
    }

    /** Start fresh or continue from work/ace (song.json "resume"). */
    private fun setUp() {
        work.mkdirs()
        val resume = song.optBoolean("resume", false) && optionsFile.isFile && lmFile.isFile
        if (resume) {
            options = Options.fromJson(JSONObject(optionsFile.readText()))
            state = LmState.fromJson(JSONObject(lmFile.readText()))
            timing = runCatching { JSONObject(timingFile.readText()) }.getOrDefault(JSONObject())
            return
        }
        ace.deleteRecursively()
        ace.mkdirs()
        timing = JSONObject()
        when (kind) {
            "rerender" -> setUpRerender()
            "extend" -> setUpRetake()
            else -> {
                options = generateOptions()
                state = LmState()
            }
        }
        writeAtomic(optionsFile, options.toJson().toString(1))
        saveState()
    }

    /** studio_engine/ace AceBackend._options for a new song. */
    private fun generateOptions(): Options {
        val abc = params.optNullString("abc")?.takeIf { it.isNotBlank() }
        val maxSeconds = params.optNullDouble("max_seconds")
        val duration = if (maxSeconds == null || maxSeconds >= Contract.MAX_DURATION_SECONDS) null else maxOf(5.0, maxSeconds)
        val bpm = params.opt("bpm").takeIf { it is Number && it.toDouble() > 0 }
        return Options.build(
            caption = params.optString("style").pyStrip().ifEmpty { "Song" },
            lyrics = if (params.optBoolean("instrumental", false)) "" else params.optString("lyrics"),
            duration = duration, maxDuration = null,
            abc = abc != null || params.optString("mode") == "score",
            score = abc,
            bpm = bpm, keyscale = params.optNullString("keyscale"), timesignature = null,
            seed = params.optLong("seed", -1), steps = params.optInt("steps", DEFAULT_STEPS),
        )
    }

    private fun jobSeed(): Long = params.optLong("seed", -1)
    private fun jobSteps(): Int = params.optInt("steps", DEFAULT_STEPS)

    /** The same music tokens through the DiT again (AceBackend.rerender). */
    private fun setUpRerender() {
        val src = sourceDir ?: error("re-render without a source song")
        val session = SourceSession.load(src)
        val base = session?.options ?: run {
            val request = readRequest(src)
            JSONObject().put("caption", request.optString("style").ifEmpty { "Song" })
                .put("lyrics", request.optString("lyrics"))
                .put("duration", request.optJSONObject("condition")?.opt("duration_seconds") ?: JSONObject.NULL)
        }
        options = Options.fromJson(base, seed = jobSeed(), steps = jobSteps())
        state = if (session != null) session.state else {
            val request = readRequest(src)
            val condition = request.optJSONObject("condition") ?: throw IOException("This song has no ACE Music condition to render from")
            LmState().apply {
                stage = "music"
                musicTokens = ArrayList(readTokens(File(src, "tokens.csv")))
                this.condition = condition
                metadata = request.optJSONObject("metadata")?.let { Json.toMap(it) } ?: LinkedHashMap()
                plan = request.optString("plan", "")
                abc = File(src, "score.abc").takeIf { it.isFile }?.readText()
            }
        }
        state.lmComplete = true
        state.musicReason = null
        state.musicSeconds = 0.0
        state.musicSampled = 0
    }

    /**
     * ACE's retake (Session.fork): keep the song up to the cut, write the rest again. An
     * extension (AceBackend.continue_song) cuts at the end of the picked section and lengthens
     * the plan; its prompts are tokenized when the language model starts (stage "lengthen").
     */
    private fun setUpRetake() {
        val src = sourceDir ?: error("extend without a source song")
        val session = SourceSession.load(src) ?: throw IOException("This needs the song's ACE Music session (work/ace)")
        val n = session.state.musicTokens.size
        val end = sectionEndFrame(extend.optNullDouble("section_end"), n)
        var total = 0.0
        val a = if (extending) {
            val cut = extensionCut(minOf(n, end), n, session.state.musicReason == "stop")
            val add = extend.optNullDouble("add_seconds")?.takeIf { it != 0.0 } ?: 30.0
            total = minOf(Contract.MAX_DURATION_SECONDS, pyRound2(cut / FRAME_RATE.toDouble() + add))
            if (total <= cut / FRAME_RATE.toDouble() + 1) throw IOException("This song is already as long as ACE Music songs can be (10 minutes)")
            cut
        } else {
            Math.rint(extend.optDouble("section_start", 0.0) * FRAME_RATE).toLong().coerceIn(0L, n.toLong()).toInt()
        }
        val seedArg = params.optLong("seed", 0)
        val seed = if (seedArg != 0L) seedArg else session.options.optLong("seed", 0)
        val steps = if (params.has("steps") && params.optInt("steps", 0) > 0) params.optInt("steps") else session.options.optInt("steps", DEFAULT_STEPS)
        options = Options.fromJson(session.options, seed = seed, steps = steps)
        val src0 = session.state
        require(src0.stage == "music") { "audio Retake requires a music-token generation cursor" }
        val committed = session.pcmSamples()
        val seconds = a / FRAME_RATE.toDouble()
        require(seconds >= 0 && seconds <= committed / SAMPLE_RATE.toDouble()) { "cut is outside the committed audio" }
        val frame = (seconds * FRAME_RATE).toInt() / 2 * 2
        val latent = session.latent()
        // Songs of more than one DiT window saved by 0.6.0 kept only their last window there.
        if (latent.size / 128 < n) throw IOException("This song's ACE Music session is incomplete. Re-render it, then try again from the re-render.")
        require(frame % 2 == 0 && frame <= latent.size / 128) { "retake must use an available even frame" }
        val sample = frame.toLong() * SAMPLES_PER_FRAME
        require(sample <= committed) { "retake must start within committed audio" }
        // The retained audio and up to one acoustic overlap after the cut, for the fade.
        session.copyPcm(pcmFile, 0, sample)
        session.copyPcm(pendingFile(0), sample, minOf(committed, sample + TimelineConst.CONTEXT.toLong() * SAMPLES_PER_FRAME))
        Npy.writeFloats(File(ace, "base_latent.npy"), latent.copyOf(frame * 128), intArrayOf(frame, 128))
        writeAtomic(decodeFile, JSONObject().put("accepted", 0).put("committed", sample).toString())
        state = LmState().apply {
            stage = src0.stage
            prefix = src0.prefix
            plan = src0.plan
            metadata = src0.metadata
            condition = src0.condition
            abc = src0.abc
            abcPromptIds = src0.abcPromptIds
            abcTokens = src0.abcTokens
            attempt = src0.attempt
            val first = session.musicFirst
            var position = 0
            if (frame > 0) {
                var count = 0
                for ((i, token) in src0.ids.withIndex()) {
                    if (first != null && token in first..(first + Contract.MUSIC_TOKEN_VOCAB - 1)) count++
                    if (first == null) count++
                    if (count == frame) { position = i + 1; break }
                }
                require(count == frame) { "cut is outside the retained music-token ID prefix" }
            }
            ids = ArrayList(src0.ids.subList(0, position))
            musicTokens = ArrayList(src0.musicTokens.subList(0, frame))
            lmComplete = false
        }
        var section = ""
        if (extending) section = lengthen(session.options, total)
        writeAtomic(baseFile, JSONObject().put("retake", true).put("frame", frame).put("cut_frame", a)
            .put("end_frame", end).put("source_frames", n).put("committed", sample)
            .put("extend", extending).put("total_seconds", total).put("section", section).toString())
    }

    /**
     * AceBackend._lengthen without its tokenizer: the options, plan and condition of the longer
     * song. Returns the section the score goes on with ("" for none).
     */
    private fun lengthen(base: JSONObject, total: Double): String {
        val old = base.optString("lyrics")
        val given = params.optNullString("lyrics")?.takeIf { !params.optBoolean("instrumental", false) && !it.isPyBlank() }
        val o = JSONObject(base.toString())
            .put("lyrics", extensionLyrics(old, given ?: old))
            .put("duration", total)
        if (o.optNullDouble("max_duration")?.let { it < total } == true) o.put("max_duration", JSONObject.NULL)
        options = Options.fromJson(o, seed = options.seed, steps = options.steps)
        val before = state.condition ?: JSONObject()
        val plan = Contract.replaceCotDuration(state.plan ?: throw IOException("This song has no ACE Music plan to extend"), total)
        state.plan = plan
        state.metadata = LinkedHashMap<String, Any?>(Contract.parseCotMetadata(plan))
        state.condition = JSONObject(before.toString()).put("duration_seconds", total).put("lyrics", options.lyrics)
        state.musicIds = state.ids
        state.ids = ArrayList()
        state.prefix = ArrayList()
        state.stage = "lengthen"
        return nextSection(options.lyrics, before.optString("lyrics"))
    }

    /**
     * The extension's prompts, with the language model's tokenizer: its score is opened at the
     * next section and written on (stage abc), or the music goes on at once.
     */
    private fun beginExtension(program: LmProgram, chat: String) {
        val plan = state.plan!!
        val score = state.abc
        if (!score.isNullOrEmpty()) {
            val tokens = state.abcTokens?.takeIf { it.isNotEmpty() } ?: program.encode(score + "</abc>")
            state.stage = "abc"
            state.prefix = ArrayList(program.encode(scorePrefixText(chat, plan)))
            state.ids = ArrayList(program.encode(continuedScore(program.decode(tokens), base()?.optString("section").orEmpty())))
        } else {
            state.stage = "music"
            state.prefix = ArrayList(program.encode(musicPrefixText(chat, plan, null)))
            state.ids = state.musicIds ?: ArrayList()
            state.musicIds = null
        }
        saveState()
    }

    // ------------------------------------------------------------------ language model

    private fun lmContext(): Int {
        environment.lmContext?.let { return it }
        val limit = Contract.codeGenerationBudget(options.duration ?: options.maxDuration ?: Contract.MAX_DURATION_SECONDS)
        val need = if (state.stage == "music" && state.prefix.isNotEmpty()) state.prefix.size + limit + 256
        else 4096 + 256 + 1024 + (if (options.score != null) options.score!!.length + 64 else if (options.abc) 8192 else 0) + limit + 256
        return minOf(LmProgram.DEFAULT_CONTEXT, (need + 1023) / 1024 * 1024)
    }

    private fun startLm(vocabOnly: Boolean = false): LmProgram {
        progress.onProgress("load", "Loading ACE Music", 0, 0, "")
        return LmProgram(
            environment.lmExecutable, lmModel.path, File(ace, "lm.log"), environment.threads,
            if (vocabOnly) 512 else lmContext(), vocabOnly, environment.env,
        ).also { lm = it }
    }

    private fun saveState() = writeAtomic(lmFile, state.toJson().toString())

    /** LMStages.run_stages; false when cancelled (the cursor is saved). */
    private fun runLanguageModel(): Boolean {
        val program = startLm()
        if (cancelled) return false
        val o = options
        // An extension's prompt says whether the song has a score (AceBackend._chat).
        val chat = Contract.chatPrompt(o.caption, o.lyrics, if (extending) !state.abc.isNullOrEmpty() else o.abc)
        if (state.stage == "plan" && state.prefix.isEmpty()) state.prefix = ArrayList(program.encode(chat))
        if (state.stage == "lengthen") beginExtension(program, chat)
        val maximum = o.maxDuration ?: Contract.MAX_DURATION_SECONDS
        state.musicLimit = Contract.codeGenerationBudget(o.duration ?: maximum)
        saveState()
        val given = LinkedHashMap<String, String>()
        o.bpm?.let { v -> given["bpm"] = if (v is Double && v == floor(v)) v.toLong().toString() else Py.str(v) }
        o.keyscale?.let { given["keyscale"] = it }
        o.timesignature?.let { given["timesignature"] = it }
        if (o.duration != null && o.duration > 0) given["duration"] = Py.format15g(minOf(o.duration, maximum))
        var frames = ((state.condition?.optDouble("duration_seconds") ?: o.duration ?: 180.0) * FRAME_RATE).toInt()
        try {
            while (true) {
                if (cancelled || cancelFile.exists()) throw Paused()
                val stage = state.stage
                if (stage == "plan" && state.ids.isEmpty() && "bpm" in given) {
                    state.ids = ArrayList(program.encode("<think>\nbpm: ${given["bpm"]}\n"))
                    saveState()
                }
                val limit = when (stage) { "plan" -> 1024; "abc" -> 8192; else -> state.musicLimit }
                val seed = when (stage) { "plan" -> Contract.cotRetrySeed(o.seed, state.attempt); "music" -> o.seed + 1; else -> o.seed }
                when (stage) {
                    "plan" -> progress.onProgress("plan", "Planning", 0, 0, "")
                    "abc" -> progress.onProgress("plan", if (extending) "Writing the score on" else "Writing the score", 0, 0, "tokens")
                    else -> progress.onProgress("semantic", "Recording", state.musicTokens.size, frames, "tokens")
                }
                val started = System.nanoTime()
                var lastSave = started
                var lastReport = 0L
                var sampled = 0
                val end = try {
                    program.sample(stage, state.prefix, state.ids, state.musicTokens, seed, limit, Contract.SAMPLING.getValue(stage), cancelFile) {
                        sampled++
                        val now = System.nanoTime()
                        if (now - lastReport > 250_000_000L) {
                            lastReport = now
                            when (stage) {
                                "music" -> progress.onProgress("semantic", "Recording", state.musicTokens.size, frames, "tokens")
                                "abc" -> progress.onProgress("plan", "Writing the score", sampled, 0, "tokens")
                                else -> progress.onProgress("plan", "Planning", sampled, 0, "tokens")
                            }
                        }
                        if (now - lastSave > 5_000_000_000L) {
                            lastSave = now
                            saveState()
                        }
                    }
                } finally {
                    if (stage == "music") {
                        state.musicSeconds += (System.nanoTime() - started) / 1e9
                        state.musicSampled += sampled
                    }
                }
                if (stage == "plan") {
                    if (end.stopId == program.thinkId && (state.ids.isEmpty() || state.ids.last() != program.thinkId)) state.ids.add(program.thinkId)
                    var plan: String
                    var meta: LinkedHashMap<String, Any>
                    var duration: Double
                    try {
                        val (text, complete) = Contract.extractCot(program.decode(state.ids))
                        if (!complete) throw Contract.PlanError("The language model did not close the plan")
                        plan = text
                        val forced = Contract.givenPlanPrefix(plan, given)
                        if (forced != null) {
                            state.ids = ArrayList(program.encode(forced))
                            saveState()
                            continue
                        }
                        meta = Contract.parseCotMetadata(plan)
                        duration = if ("duration" in given) Contract.inferredDurationSeconds(meta) else Contract.automaticDuration(meta)
                    } catch (e: Contract.PlanError) {
                        val attempt = state.attempt + 1
                        if (attempt >= 5) throw IOException(e.message)
                        state.ids = ArrayList()
                        state.attempt = attempt
                        saveState()
                        continue
                    }
                    duration = minOf(duration, maximum)
                    if (duration != Contract.inferredDurationSeconds(meta)) {
                        plan = Contract.replaceCotDuration(plan, duration)
                        meta = Contract.parseCotMetadata(plan)
                    }
                    val caption = meta["caption"] as String?
                    state.plan = plan
                    state.metadata = LinkedHashMap<String, Any?>(meta)
                    state.condition = JSONObject()
                        .put("caption", caption ?: o.caption)
                        .put("lyrics", o.lyrics)
                        .put("duration_seconds", duration)
                        .put("bpm", Json.value(meta["bpm"]))
                        .put("timesignature", Json.value(meta["timesignature"]))
                        .put("keyscale", Json.value(meta["keyscale"]))
                        .put("vocal_language", Json.value(meta["language"]))
                        .put("caption_source", if (caption != null) "cot" else "user_input")
                    frames = (duration * FRAME_RATE).toInt()
                    if (o.score != null) {
                        // A given score stands where the model would write its own.
                        val score = o.score + "\n</abc>"
                        state.abcPromptIds = program.encode(chat + plan + "\n<abc>\n")
                        state.abcTokens = program.encode(score)
                        state.abc = o.score + "\n"
                        state.stage = "music"
                        state.prefix = ArrayList(program.encode(chat + plan + "\n<abc>\n" + score + "\n\n"))
                        state.ids = ArrayList()
                        saveState()
                        continue
                    }
                    state.stage = if (o.abc) "abc" else "music"
                    state.prefix = ArrayList(program.encode(chat + plan + if (o.abc) "\n<abc>\n" else "\n\n"))
                    state.ids = ArrayList()
                } else if (stage == "abc") {
                    var score = program.decode(state.ids)
                    if (end.marker == "</abc>" && "</abc>" in score && !score.endsWith("</abc>")) {
                        score = score.substring(0, score.indexOf("</abc>") + "</abc>".length)
                        state.ids = ArrayList(program.encode(score))
                    }
                    if (end.marker != "</abc>" || !score.endsWith("</abc>")) {
                        val complete = Contract.completedAbcPrefix(score)
                        if (complete.isEmpty()) {
                            // The desktop writes an extension's score as a score-only session.
                            if (extending) throw IOException("The score has no playable bar")
                            val withoutAbc = Contract.chatPrompt(o.caption, o.lyrics, false)
                            state.stage = "music"
                            state.prefix = ArrayList(program.encode(withoutAbc + state.plan + "\n\n"))
                            state.ids = ArrayList()
                            saveState()
                            continue
                        }
                        score = "$complete\n</abc>"
                        state.ids = ArrayList(program.encode(score))
                    }
                    state.abc = score.removeSuffix("</abc>")
                    state.abcPromptIds = ArrayList(state.prefix)
                    state.abcTokens = ArrayList(state.ids)
                    state.stage = "music"
                    state.prefix = ArrayList(program.encode(chat + state.plan + "\n<abc>\n" + score + "\n\n"))
                    // An extension's music goes on from the song's retained music ids.
                    state.ids = state.musicIds ?: ArrayList()
                    state.musicIds = null
                } else {
                    state.musicReason = end.reason
                    if (state.musicTokens.isEmpty()) throw IOException("The language model emitted no music tokens")
                    break
                }
                saveState()
            }
        } catch (p: Paused) {
            saveState()
            return false
        }
        state.lmComplete = true
        saveState()
        progress.onProgress("semantic", "Recording", state.musicTokens.size, state.musicTokens.size, "tokens")
        tokenizeCondition(program)
        program.close()
        lm = null
        return true
    }

    private fun condition(): Conditions.Condition {
        val c = state.condition ?: throw IOException("This song has no ACE Music condition to render from")
        return Conditions.Condition(
            caption = c.optString("caption"),
            lyrics = c.optString("lyrics"),
            durationSeconds = c.optDouble("duration_seconds"),
            bpm = Json.read(c.opt("bpm")),
            timesignature = Json.read(c.opt("timesignature")),
            keyscale = Json.read(c.opt("keyscale")),
            vocalLanguage = Json.read(c.opt("vocal_language")),
            captionSource = c.optString("caption_source", "cot"),
        )
    }

    /** worker.Audio._texts: the DiT's two texts as token ids, saved for every window. */
    private fun tokenizeCondition(program: LmProgram) {
        val (prompt, lyric) = Conditions.format(condition())
        Npy.writeInts(File(ace, "prompt.npy"), program.encode(prompt).take(512).toIntArray())
        Npy.writeInts(File(ace, "lyric.npy"), program.encode(lyric).take(2048).toIntArray())
    }

    private fun ensureConditionIds() {
        if (File(ace, "prompt.npy").isFile && File(ace, "lyric.npy").isFile) return
        val program = startLm(vocabOnly = true)
        try {
            tokenizeCondition(program)
        } finally {
            program.close()
            lm = null
        }
    }

    // ------------------------------------------------------------------ DiT and decoder

    private fun base(): JSONObject? = if (baseFile.isFile) JSONObject(baseFile.readText()) else null

    private fun latentTimeline(): LatentTimeline {
        val t = LatentTimeline(options.redo, fixedWindow = true)
        val b = base()
        if (b != null) {
            t.latent = Npy.read(File(ace, "base_latent.npy")).floats()
            t.retake = b.optBoolean("retake", false)
        }
        return t
    }

    private fun ditFile(k: Int) = File(ace, "dit_$k.npy")

    private fun startAudio(): AudioProgram {
        audio?.let { return it }
        progress.onProgress("load", "Loading ACE Music", 0, 0, "")
        return AudioProgram(environment.audioExecutable, ditModel.path, decoderModel.path, ace, File(ace, "audio.log"),
            environment.threads, lazyDecoder = true, env = environment.env).also { audio = it }
    }

    /** Every DiT window, in order; each one saved as it finishes. */
    private fun renderWindows(windows: List<Window>): Boolean {
        val total = state.musicTokens.size
        val timeline = latentTimeline()
        val tokens = state.musicTokens.toIntArray()
        for ((k, w) in windows.withIndex()) {
            val file = ditFile(k)
            if (file.isFile) {
                timeline.accept(w, Npy.read(file).floats())
                continue
            }
            if (cancelled) return false
            progress.onProgress("nar", "Mixing", w.start, total, "frames")
            val program = startAudio()
            val result = program.dit(tokens.copyOfRange(w.start, w.end), timeline.reference(w), options.seed, w.redo, options.steps, options.sampler)
            if (cancelled) return false
            timeline.accept(w, result.latent)
            Npy.writeFloats(file, result.latent, intArrayOf(w.end - w.start, 128))
            addTiming("nar_seconds", result.seconds)
            progress.onProgress("nar", "Mixing", w.end, total, "frames")
        }
        Npy.writeFloats(File(ace, "latent.npy"), timeline.latent, intArrayOf(timeline.frames, 128))
        return true
    }

    /** Decode every window with the DiT released, blending into the committed PCM. */
    private fun decodeWindows(windows: List<Window>): Boolean {
        val total = state.musicTokens.size
        val saved = if (decodeFile.isFile) JSONObject(decodeFile.readText()) else JSONObject().put("accepted", 0).put("committed", 0L)
        var accepted = saved.optInt("accepted", 0)
        val pending = pendingFile(accepted)
        val pcm = PcmTimeline(saved.optLong("committed", 0L), if (pending.isFile) readF32(pending) else FloatArray(0))
        // Drop what a killed run appended after its last checkpoint.
        if (!pcmFile.exists()) pcmFile.createNewFile()
        RandomAccessFile(pcmFile, "rw").use { it.setLength(pcm.committed * 8) }
        var released = false
        var lastPreview = System.nanoTime()
        for (k in accepted until windows.size) {
            val w = windows[k]
            val start = pcm.pcmStart(w)
            val end = (w.end - w.start).toLong() * SAMPLES_PER_FRAME
            val part = File(ace, "dec_$k.part")
            if (!part.exists()) part.createNewFile()
            var have = part.length() / 8
            RandomAccessFile(part, "rw").use { it.setLength(have * 8) }
            var position = start + have
            while (position < end) {
                if (cancelled) return false
                val program = startAudio()
                if (!released) {
                    program.release()
                    released = true
                }
                progress.onProgress("vae", "Mastering", ((pcm.committed + have) / SAMPLES_PER_FRAME).toInt().coerceAtMost(total), total, "frames")
                val piece = program.decode(ditFile(k).name, position, firstPiece = true)
                if (cancelled) return false
                require(piece.samples.isNotEmpty()) { "The decoder returned no samples" }
                appendF32(part, piece.samples)
                addTiming("vae_seconds", piece.seconds)
                have += piece.samples.size / 2
                position += piece.samples.size / 2
                val now = System.nanoTime()
                if (now - lastPreview > 10_000_000_000L) {
                    lastPreview = now
                    writePreview(pcm, w, start, readF32(part))
                }
            }
            val (begin, committed) = pcm.accept(w, readF32(part), start)
            require(begin * 8 == pcmFile.length()) { "PCM append would overwrite the committed prefix" }
            appendF32(pcmFile, committed)
            // The next pending tail under its own name: decode.json names the checkpoint in force.
            writeF32(pendingFile(k + 1), pcm.pending)
            accepted = k + 1
            writeAtomic(decodeFile, JSONObject().put("accepted", accepted).put("committed", pcm.committed).toString())
            pendingFile(k).delete()
            part.delete()
            progress.onProgress("vae", "Mastering", (pcm.committed / SAMPLES_PER_FRAME).toInt().coerceAtMost(total), total, "frames")
        }
        if (!saved.optBoolean("finished", false)) {
            val (begin, tail) = pcm.finish()
            require(begin * 8 == pcmFile.length()) { "PCM append would overwrite the committed prefix" }
            appendF32(pcmFile, tail)
            writeAtomic(decodeFile, JSONObject().put("accepted", accepted).put("committed", pcm.committed).put("finished", true).toString())
            pendingFile(accepted).delete()
        }
        audio?.close()
        audio = null
        return true
    }

    /** work/preview.wav: the committed audio and what is decoded of the current window. */
    private fun writePreview(pcm: PcmTimeline, w: Window, start: Long, partial: FloatArray) {
        runCatching {
            val offset = (pcm.committed - w.start.toLong() * SAMPLES_PER_FRAME - start).toInt()
            val continuation = if (offset * 2 <= partial.size) partial.copyOfRange(offset * 2, partial.size) else FloatArray(0)
            val fade = minOf(pcm.pending.size, continuation.size) / 2
            if (fade > 0) PcmTimeline.blend(pcm.pending, continuation, fade)
            val committed = mapF32(pcmFile)
            val all = FloatBuffer.allocate(committed.limit() + continuation.size)
            all.put(committed.duplicate()).put(continuation).flip()
            if (all.limit() < SAMPLE_RATE * 2) return
            AudioOutput.writePreview16(all, File(work, "preview.wav"))
        }
    }

    // ------------------------------------------------------------------ the song layout

    private fun saveSong() {
        val audioBuffer = mapF32(pcmFile)
        require(audioBuffer.limit() > 0) { "ACE Music produced no audio" }
        val gain = AudioOutput.writeWav24(audioBuffer, File(dir, "audio.wav"), maxOf(1, environment.threads))
        val tokens = state.musicTokens
        writeAtomic(File(dir, "tokens.csv"), tokens.joinToString(","))
        val abc = state.abc
        if (abc != null && abc.isNotBlank()) writeAtomic(File(dir, "score.abc"), abc) else File(dir, "score.abc").delete()
        val b = base()
        val request = JSONObject()
            .put("model", MODEL_ID)
            .put("style", options.caption).put("lyrics", options.lyrics)
            .put("seed", options.seed).put("steps", options.steps)
            .put("duration", options.duration ?: JSONObject.NULL)
            .put("abc", options.abc)
            .put("plan", state.plan ?: JSONObject.NULL)
            .put("metadata", state.metadata?.let { Json.map(it) } ?: JSONObject())
            .put("condition", state.condition ?: JSONObject.NULL)
            .put("bits", 4)
        if (kind == "rerender") request.put("rerender_of", sourceDir?.path ?: JSONObject.NULL)
        if (kind == "extend" && b != null) request.put(if (extending) "extend_of" else "retake_of", sourceDir?.path ?: JSONObject.NULL).put("cut_seconds", b.optInt("cut_frame") / FRAME_RATE.toDouble())
        writeAtomic(File(work, "request.json"), request.toString(2))
        writeAtomic(File(work, "config.json"), JSONObject().put("backend", "ace").put("audio_backend", "cpp").put("lm_backend", "cpp")
            .put("steps", options.steps).put("sampler", options.sampler).put("bits", 4).toString(2))
        val result = JSONObject()
            .put("audio_seconds", audioBuffer.limit() / 2 / SAMPLE_RATE.toDouble())
            .put("token_frames", tokens.size)
            .put("gain", gain)
            .put("truncated_semantic", state.musicReason == "length" && options.duration == null)
        writeAtomic(resultFile, result.toString())
        // The windows are in latent.npy and the PCM in pcm.f32 now (a later redo starts from them).
        ace.listFiles().orEmpty().filter { it.name.startsWith("dit_") || it.name.startsWith("dec_") || it.name == "music_tokens.npy" || it.name == "reference.npy" || it.name == "window_latent.npy" || it.name == "pcm.npy" }.forEach { it.delete() }
        File(work, "preview.wav").delete()
    }

    /** After a successful run: the result fields for song.json (as Yue2Job.finish). */
    fun finish(o: JSONObject) {
        val result = JSONObject(resultFile.readText())
        val st = LmState.fromJson(JSONObject(lmFile.readText()))
        val opts = JSONObject(optionsFile.readText())
        val t = runCatching { JSONObject(timingFile.readText()) }.getOrDefault(JSONObject())
        o.put("audio", "audio.wav")
        o.put("render", JSONObject.NULL)
        o.put("audio_seconds", result.optDouble("audio_seconds"))
        o.put("token_frames", result.optInt("token_frames"))
        o.put("truncated", JSONObject().put("semantic", result.optBoolean("truncated_semantic")))
        val semanticSeconds = st.musicSeconds
        o.put("engine_timing", JSONObject()
            .put("seconds", round2(t.optDouble("seconds", 0.0)))
            .put("semantic", JSONObject()
                .put("output_tokens", if (st.musicSampled > 0) st.musicSampled else JSONObject.NULL)
                .put("seconds", if (semanticSeconds > 0) semanticSeconds else JSONObject.NULL)
                .put("output_tps", if (semanticSeconds > 0 && st.musicSampled > 0) st.musicSampled / semanticSeconds else JSONObject.NULL))
            .put("nar_seconds", round2(t.optDouble("nar_seconds", 0.0)))
            .put("vae_seconds", round2(t.optDouble("vae_seconds", 0.0)))
            .put("gain", result.optDouble("gain")))
        val plan = JSONObject()
        st.metadata?.let { meta ->
            for (key in listOf("bpm", "keyscale", "timesignature", "language", "duration")) {
                val v = meta[key] ?: continue
                plan.put(key, if (v is Double && v == floor(v) && key != "duration") v.toLong() else v)
            }
        }
        o.put("plan", plan)
        val b = base()
        if (kind == "extend" && b != null) {
            // The section starts at the even frame acemusic cut at (server._job_extend); an
            // extension's section ends no earlier.
            val a = b.optInt("frame")
            val n = b.optInt("source_frames")
            val end = b.optInt("end_frame", n).let { if (extending) maxOf(a, it) else it }
            val frames = result.optInt("token_frames")
            o.put("section", JSONObject()
                .put("start_frame", a).put("end_frame", end)
                .put("start_seconds", a / FRAME_RATE.toDouble()).put("end_seconds", end / FRAME_RATE.toDouble())
                .put("source_frames", n).put("new_frames", maxOf(0, frames - a))
                .put("add_seconds", extend.opt("add_seconds") ?: JSONObject.NULL))
            o.put("seam", JSONObject().put("seam_sample", a.toLong() * SAMPLES_PER_FRAME).put("crossfade_samples", 0).put("used", "retake"))
        }
    }

    // ------------------------------------------------------------------ files

    @Synchronized
    private fun addTiming(key: String, seconds: Double) {
        if (!ace.isDirectory) return
        timing.put(key, timing.optDouble(key, 0.0) + seconds)
        runCatching { writeAtomic(timingFile, timing.toString()) }
    }

    private fun readRequest(src: File): JSONObject {
        for (f in listOf(File(src, "work/request.json"), File(src, "request.json"))) {
            if (f.isFile) return JSONObject(f.readText())
        }
        return JSONObject()
    }

    /** A source song's own ACE session: this port's work/ace, or the desktop's state.npz. */
    class SourceSession(
        val options: JSONObject,
        val state: LmState,
        private val latentLoader: () -> FloatArray,
        private val pcm: File,
        val musicFirst: Int?,
    ) {
        fun latent(): FloatArray = latentLoader()
        fun pcmSamples(): Long = pcm.length() / 8

        fun copyPcm(to: File, fromSample: Long, toSample: Long) {
            RandomAccessFile(pcm, "r").use { input ->
                input.seek(fromSample * 8)
                val bytes = ByteArray(((toSample - fromSample) * 8).toInt())
                input.readFully(bytes)
                val tmp = File(to.parentFile, to.name + ".tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(to)) { to.delete(); tmp.renameTo(to) }
            }
        }

        companion object {
            fun load(src: File): SourceSession? {
                val ace = File(src, "work/ace")
                val lm = File(ace, "lm.json")
                if (lm.isFile && File(ace, "latent.npy").isFile && File(ace, "pcm.f32").isFile && File(ace, "options.json").isFile) {
                    val state = LmState.fromJson(JSONObject(lm.readText()))
                    return SourceSession(JSONObject(File(ace, "options.json").readText()), state,
                        { Npy.read(File(ace, "latent.npy")).floats() }, File(ace, "pcm.f32"), musicFirstOf(state))
                }
                val npz = File(ace, "state.npz")
                if (npz.isFile && File(ace, "audio.f32").isFile) {
                    val meta = JSONObject(Npy.readFromNpz(npz, "metadata").unicode())
                    val st = meta.optJSONObject("state") ?: return null
                    val state = LmState.fromJson(st)
                    state.musicReason = musicReasonOf(File(ace, "events.jsonl"))
                    val range = st.optJSONArray("music_id_range")
                    return SourceSession(meta.getJSONObject("options"), state,
                        { Npy.readFromNpz(npz, "latent").floats() }, File(ace, "audio.f32"),
                        range?.optInt(0) ?: musicFirstOf(state))
                }
                return null
            }

            /** Why the desktop session's music stage last ended ("stop", "length"), if it did. */
            fun musicReasonOf(events: File): String? {
                if (!events.isFile) return null
                var reason: String? = null
                events.forEachLine { line ->
                    if ("\"stage_end\"" !in line) return@forEachLine
                    val e = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                    if (e.optString("event") == "stage_end" && e.optString("stage") == "music") reason = e.optNullString("reason")
                }
                return reason
            }

            /** The first music-token id: ids minus the codes they carry agree on it. */
            private fun musicFirstOf(state: LmState): Int? {
                if (state.musicTokens.isEmpty() || state.ids.isEmpty()) return null
                val tail = state.ids.takeLast(state.musicTokens.size)
                return if (tail.size == state.musicTokens.size) tail[0] - state.musicTokens[0] else null
            }
        }
    }

    companion object {
        const val MODEL_ID = "ace-music-v1-flash"
        const val DEFAULT_STEPS = 15
        const val FRAME_RATE = TimelineConst.FRAME_RATE
        const val SAMPLE_RATE = TimelineConst.SAMPLE_RATE
        const val SAMPLES_PER_FRAME = TimelineConst.SAMPLES_PER_FRAME

        private fun round2(v: Double) = Math.round(v * 100) / 100.0

        /** An extension of a song the model ended itself starts this far before the end (4 s). */
        const val BACK_OFF_FRAMES = 100

        /** Python's round(x, 2): the exact binary value, half to even. */
        fun pyRound2(x: Double): Double = java.math.BigDecimal(x).setScale(2, java.math.RoundingMode.HALF_EVEN).toDouble()

        /** common.section_frames' end: the picked section's last frame, the song's end for none. */
        fun sectionEndFrame(endSeconds: Double?, n: Int): Int =
            if (endSeconds == null || endSeconds < 0) n else Math.rint(endSeconds * FRAME_RATE).toLong().coerceIn(0L, n.toLong()).toInt()

        /**
         * Where an extension goes on: at [end], except that a song the model ended itself would
         * only be ended again there, so it goes back to 4 s before its end and plays those
         * seconds again on the way into the new part.
         */
        fun extensionCut(end: Int, frames: Int, endedByStop: Boolean): Int =
            if (endedByStop && end > frames - BACK_OFF_FRAMES) maxOf(0, frames - BACK_OFF_FRAMES) else end

        /**
         * The extension's words: [given] (the song's words with any new verses). Words the song
         * has already sung would make the model end it again, so with no new verses the new
         * part is an instrumental section.
         */
        fun extensionLyrics(old: String, given: String): String {
            val words = old.pyStrip()
            return if (words.isNotEmpty() && words != "[Instrumental]" && given.pyStrip() == words) "$words\n\n[Instrumental]\n" else given
        }

        /**
         * The section the extension starts with: the first tag in the words the song had not yet
         * reached ([before] are its words before the extension), lowercased; "" for none.
         */
        fun nextSection(lyrics: String, before: String): String {
            val old = before.pyStrip()
            val added = if (old.isNotEmpty() && lyrics.startsWith(old)) lyrics.substring(old.length) else ""
            return Regex("\\[([A-Za-z][A-Za-z \\-]*)").find(added)?.groupValues?.get(1)?.pyStrip()?.lowercase() ?: ""
        }

        /** The written score with its next section opened: "% chorus 2" for the model to fill. */
        fun continuedScore(decoded: String, section: String): String {
            var written = decoded.substringBefore("</abc>")
            if (!written.endsWith("\n")) written += "\n"
            return written + "% " + (if (section.isNotEmpty()) "$section\n" else "")
        }

        fun scorePrefixText(chat: String, plan: String): String = chat + plan + "\n<abc>\n"

        /** The music stage's prompt: the score (without its closing tag) closed, or none. */
        fun musicPrefixText(chat: String, plan: String, score: String?): String =
            chat + plan + if (!score.isNullOrEmpty()) "\n<abc>\n" + score + "</abc>\n\n" else "\n\n"

        fun readTokens(f: File): List<Int> = f.readText().replace("\n", ",").split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { it.toInt() }

        fun writeAtomic(f: File, text: String) {
            val tmp = File(f.parentFile, f.name + ".tmp")
            FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            if (!tmp.renameTo(f)) {
                f.delete()
                require(tmp.renameTo(f)) { "cannot write $f" }
            }
        }

        fun readF32(f: File): FloatArray {
            val bytes = f.readBytes()
            val out = FloatArray(bytes.size / 4)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
            return out
        }

        fun writeF32(f: File, data: FloatArray) {
            val b = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            b.asFloatBuffer().put(data)
            val tmp = File(f.parentFile, f.name + ".tmp")
            FileOutputStream(tmp).use { it.write(b.array()); it.fd.sync() }
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }

        fun appendF32(f: File, data: FloatArray) {
            val b = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            b.asFloatBuffer().put(data)
            FileOutputStream(f, true).use { it.write(b.array()); it.fd.sync() }
        }

        /** The file as little-endian floats, memory-mapped (a 10-minute song is 230 MB). */
        fun mapF32(f: File): FloatBuffer {
            if (f.length() == 0L) return FloatBuffer.allocate(0)
            RandomAccessFile(f, "r").use { raf ->
                return raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length() / 8 * 8).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            }
        }
    }
}

/** JSON for values with Python's types: integral floats keep their ".0" as text. */
object Json {
    fun value(v: Any?): Any = when (v) {
        null -> JSONObject.NULL
        is Double -> if (v.isFinite() && v == floor(v)) Py.str(v) else v
        else -> v
    }

    fun read(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is Int -> v.toLong()
        is java.math.BigDecimal -> v.toDouble()
        is java.math.BigInteger -> v.toLong()
        else -> v
    }

    fun map(m: Map<String, Any?>): JSONObject = JSONObject().also { o -> m.forEach { (k, v) -> o.put(k, value(v)) } }

    fun toMap(o: JSONObject): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (k in o.keys()) out[k] = read(o.opt(k))
        return out
    }

    fun ints(a: JSONArray?): ArrayList<Int> {
        val out = ArrayList<Int>(a?.length() ?: 0)
        if (a != null) for (i in 0 until a.length()) out.add(a.getInt(i))
        return out
    }
}

internal fun JSONObject.optNullString(key: String): String? = if (!has(key) || isNull(key)) null else optString(key)
internal fun JSONObject.optNullDouble(key: String): Double? = if (!has(key) || isNull(key)) null else optDouble(key).takeIf { !it.isNaN() }
