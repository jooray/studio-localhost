package io.github.jooray.localhoststudio.ace

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * AceJob driving the real programs (the desktop CPU builds of acemusic-lm and acemusic-audio)
 * on a 12 s song. Slow (minutes per song), so it runs only when ACE_CPP_DIR (the folder with
 * both programs) and ACE_GGUF_DIR (lm-Q4_K_M.gguf, dit-Q8_0.gguf, decoder.gguf) are set.
 * ACE_E2E_OUT is the scratch folder; with ACE_REF_DIR (the Python reference run of the same
 * song, see ref.py in the port's notes) the plan and music tokens must match exactly and the
 * audio is compared by SNR. ACE_REF_EXTEND is the folder of the Python reference extensions
 * (ref_extend.py in the port's notes): refa (a score song the model ended itself) and refb
 * (the plan-off song above, extended from its end).
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class AceEndToEndTest {
    private val cpp = System.getenv("ACE_CPP_DIR")
    private val gguf = System.getenv("ACE_GGUF_DIR")
    private val out = File(System.getenv("ACE_E2E_OUT") ?: (System.getProperty("java.io.tmpdir") + "/ace-e2e"))
    private val ref = System.getenv("ACE_REF_DIR")?.let(::File)
    private val refExtend = System.getenv("ACE_REF_EXTEND")?.let(::File)

    private fun environment() = AceEnvironment("$cpp/acemusic-lm", "$cpp/acemusic-audio", threads = 0, lmContext = LmProgram.DEFAULT_CONTEXT)

    private fun song(kind: String, params: JSONObject, extra: (JSONObject) -> Unit = {}): JSONObject = JSONObject()
        .put("format", "studio-localhost/song")
        .put("kind", kind)
        .put("model", JSONObject().put("id", AceJob.MODEL_ID).put("files", JSONObject()
            .put("lm", "$gguf/lm-Q4_K_M.gguf").put("dit", "$gguf/dit-Q8_0.gguf").put("decoder", "$gguf/decoder.gguf")))
        .put("params", params)
        .also(extra)

    private fun params(seed: Long) = JSONObject()
        .put("style", "Warm acoustic folk, gentle guitar, male vocal")
        .put("lyrics", "[Verse]\nMorning light across the hill\nThe kettle sings, the house is still")
        .put("instrumental", false).put("mode", "off").put("seed", seed).put("steps", 8).put("max_seconds", 12)

    private class Log : AceProgress {
        val events = ArrayList<String>()
        var last = ""
        override fun onProgress(stage: String, label: String, done: Int, total: Int, unit: String) {
            val line = "$stage $label $done/$total $unit"
            if (stage != last) println("  [progress] $line")
            last = stage
            synchronized(events) { events.add("$stage:$done") }
        }
    }

    private fun run(dir: File, song: JSONObject, onProgress: (AceJob, String, Int) -> Unit = { _, _, _ -> }): Pair<AceJob.Outcome, JSONObject> {
        dir.mkdirs()
        File(dir, "song.json").writeText(song.toString(2))
        val job = AceJob(dir, song, environment())
        val log = Log()
        val started = System.nanoTime()
        val outcome = job.run { stage, label, done, total, unit ->
            log.onProgress(stage, label, done, total, unit)
            onProgress(job, stage, done)
        }
        val result = JSONObject(song.toString())
        if (outcome == AceJob.Outcome.DONE) job.finish(result)
        println("  ${dir.name}: $outcome in %.1f s".format((System.nanoTime() - started) / 1e9))
        lastEvents = log.events
        return outcome to result
    }

    private var lastEvents: List<String> = emptyList()

    private fun assumePrograms() {
        assumeTrue("set ACE_CPP_DIR and ACE_GGUF_DIR to run the end-to-end test", cpp != null && gguf != null)
    }

    private fun compareAudio(name: String, mine: File, theirs: File) {
        val a = AceJob.readF32(mine)
        val b = AceJob.readF32(theirs)
        val n = minOf(a.size, b.size)
        var signal = 0.0
        var noise = 0.0
        var ab = 0.0
        var aa = 0.0
        for (i in 0 until n) {
            signal += b[i].toDouble() * b[i]
            noise += (a[i] - b[i]).toDouble() * (a[i] - b[i])
            ab += a[i].toDouble() * b[i]
            aa += a[i].toDouble() * a[i]
        }
        val snr = 10 * log10(signal / maxOf(noise, 1e-30))
        val corr = ab / sqrt(aa * signal)
        println("  $name audio: ${a.size / 2} vs ${b.size / 2} samples, SNR %.1f dB, correlation %.6f".format(snr, corr))
        assertEquals("$name sample count", b.size, a.size)
        assertTrue("$name SNR $snr dB", snr > 40)
    }

    @Test fun a_generateMatchesPython() {
        assumePrograms()
        val dir = File(out, "gen").apply { deleteRecursively() }
        val (outcome, result) = run(dir, song("generate", params(7)))
        assertEquals(AceJob.Outcome.DONE, outcome)
        val tokens = AceJob.readTokens(File(dir, "tokens.csv"))
        assertEquals(300, tokens.size)
        assertTrue(File(dir, "audio.wav").length() > 300 * 1920 * 6)
        println("  result: " + result.toString().take(1500))
        val request = JSONObject(File(dir, "work/request.json").readText())
        if (ref != null) {
            val r = File(ref, "gen-out")
            assertEquals("plan", File(r, "plan.txt").readText(), request.getString("plan"))
            assertEquals("music tokens", AceJob.readTokens(File(r, "tokens.csv")), tokens)
            val condition = JSONObject(File(r, "condition.json").readText())
            assertEquals("condition caption", condition.getString("caption"), request.getJSONObject("condition").getString("caption"))
            compareAudio("generate", File(dir, "work/ace/pcm.f32"), File(r, "audio.f32").takeIf { it.isFile } ?: File(ref, "gen/audio.f32"))
        }
    }

    @Test fun b_cancelThenResumeContinues() {
        assumePrograms()
        val dir = File(out, "cancel").apply { deleteRecursively() }
        val s = song("generate", params(21))
        // 1. cancel while recording the music tokens
        var (outcome, _) = run(dir, s) { job, stage, done -> if (stage == "semantic" && done >= 80) job.cancel() }
        assertEquals(AceJob.Outcome.CANCELLED, outcome)
        val saved = AceJob.LmState.fromJson(JSONObject(File(dir, "work/ace/lm.json").readText()))
        println("  cancelled at ${saved.musicTokens.size} music tokens (stage ${saved.stage})")
        assertEquals("music", saved.stage)
        assertTrue(saved.musicTokens.size >= 80)
        val plan = saved.plan
        // 2. resume, and cancel again while the DiT renders (the audio program is killed)
        s.put("resume", true)
        outcome = run(dir, s) { job, stage, _ -> if (stage == "nar") thread { Thread.sleep(3000); job.cancel() } }.first
        assertEquals(AceJob.Outcome.CANCELLED, outcome)
        assertTrue("the plan was not written again", lastEvents.none { it.startsWith("plan:") })
        val resumed = AceJob.LmState.fromJson(JSONObject(File(dir, "work/ace/lm.json").readText()))
        assertTrue(resumed.lmComplete)
        assertEquals(plan, resumed.plan)
        assertEquals("the music tokens continue the saved cursor", saved.musicTokens, resumed.musicTokens.subList(0, saved.musicTokens.size))
        // 3. resume, and cancel after the first decoded piece
        var cancelling = false
        outcome = run(dir, s) { job, stage, done ->
            if (stage == "vae" && done > 0 && !cancelling) { cancelling = true; job.cancel() }
        }.first
        assertEquals(AceJob.Outcome.CANCELLED, outcome)
        assertTrue("the music tokens were not sampled again", lastEvents.none { it.startsWith("semantic:") || it.startsWith("plan:") })
        val part = File(dir, "work/ace/dec_0.part")
        println("  decoded before the cancel: ${part.length() / 8} samples")
        assertTrue(part.length() > 0)
        // 4. resume to the end: no window is rendered again and decoding goes on from the piece
        val result = run(dir, s).let { (o, r) -> assertEquals(AceJob.Outcome.DONE, o); r }
        assertTrue("the DiT window was not rendered again", lastEvents.none { it.startsWith("nar:") })
        val firstVae = lastEvents.first { it.startsWith("vae:") }.substringAfter(':').toInt()
        assertTrue("decoding continued from the saved piece ($firstVae)", firstVae > 0)
        assertEquals(300, result.getInt("token_frames"))
        assertEquals(AceJob.readTokens(File(dir, "tokens.csv")), resumed.musicTokens)
    }

    @Test fun c_redoFromCutMatchesPython() {
        assumePrograms()
        assumeTrue("needs the generated song", File(out, "gen/work/ace/latent.npy").isFile)
        val dir = File(out, "redo").apply { deleteRecursively() }
        val s = song("extend", params(11)) {
            it.put("source_dir", File(out, "gen").path)
            it.put("extend", JSONObject().put("section_start", 6.0).put("redo", true))
        }
        val (outcome, result) = run(dir, s)
        assertEquals(AceJob.Outcome.DONE, outcome)
        println("  section ${result.getJSONObject("section")} seam ${result.getJSONObject("seam")}")
        val tokens = AceJob.readTokens(File(dir, "tokens.csv"))
        val source = AceJob.readTokens(File(out, "gen/tokens.csv"))
        assertEquals("the song up to the cut stays", source.subList(0, 150), tokens.subList(0, 150))
        assertEquals(150, result.getJSONObject("section").getInt("start_frame"))
        assertEquals(150L * 1920, result.getJSONObject("seam").getLong("seam_sample"))
        if (ref != null) {
            val r = File(ref, "retake-out")
            assertEquals("music tokens after the cut", AceJob.readTokens(File(r, "tokens.csv")), tokens)
            compareAudio("redo", File(dir, "work/ace/pcm.f32"), File(r, "audio.f32"))
        }
    }

    private fun extendSong(source: File, lyrics: String, seed: Long, add: Int) = song("extend", JSONObject()
        .put("style", "Warm acoustic folk, gentle guitar, male vocal").put("lyrics", lyrics)
        .put("seed", seed).put("steps", 8)) {
        it.put("source_dir", source.path)
        it.put("extend", JSONObject().put("section_start", 2.0).put("section_end", JSONObject.NULL).put("add_seconds", add))
    }

    /** The extension against ref_extend.py's: plan, score, music tokens, audio, cut and length. */
    private fun compareExtension(dir: File, source: File, result: JSONObject, r: File) {
        val info = JSONObject(File(r, "info.json").readText())
        val a = info.getInt("cut_frame")
        val tokens = AceJob.readTokens(File(dir, "tokens.csv"))
        val request = JSONObject(File(dir, "work/request.json").readText())
        val section = result.getJSONObject("section")
        println("  section $section seam ${result.getJSONObject("seam")}, ${tokens.size} frames (Python ${info.getInt("frames_before")} -> cut ${info.getInt("a")}, total ${info.getDouble("total")} s)")
        assertEquals("cut", a, section.getInt("start_frame"))
        assertEquals("the song up to the cut stays", AceJob.readTokens(File(source, "tokens.csv")).subList(0, a), tokens.subList(0, a))
        assertEquals("seam", a.toLong() * 1920, result.getJSONObject("seam").getLong("seam_sample"))
        assertEquals("new frames", info.getInt("new_frames"), section.getInt("new_frames"))
        assertEquals("plan", File(r, "plan.txt").readText(), request.getString("plan"))
        assertEquals("lyrics", info.getString("lyrics").trim(), request.getString("lyrics"))
        val condition = JSONObject(File(r, "condition.json").readText())
        val mine = request.getJSONObject("condition")
        for (k in condition.keys()) {
            val (theirs, ours) = condition.get(k) to mine.get(k)
            if (theirs is Number && ours is Number) assertEquals("condition $k", theirs.toDouble(), ours.toDouble(), 0.0)
            else assertEquals("condition $k", theirs.toString(), ours.toString())
        }
        val score = File(r, "score.abc").readText()
        val myScore = File(dir, "score.abc").takeIf { it.isFile }?.readText() ?: ""
        if (score.isNotEmpty()) println("  score written on from: ...${info.getString("written").takeLast(60).replace("\n", "|")} -> ${score.length} chars")
        assertEquals("score", score, myScore)
        assertEquals("music tokens", AceJob.readTokens(File(r, "tokens.csv")), tokens)
        compareAudio("extend", File(dir, "work/ace/pcm.f32"), File(r, "audio.f32"))
    }

    @Test fun d_extendPlanOffMatchesPython() {
        assumePrograms()
        assumeTrue("needs the generated song", File(out, "gen/work/ace/latent.npy").isFile)
        val dir = File(out, "extend-b").apply { deleteRecursively() }
        val lyrics = "[Verse]\nMorning light across the hill\nThe kettle sings, the house is still\n\n[Chorus]\nCome home, come home\nThe road is long"
        val (outcome, result) = run(dir, extendSong(File(out, "gen"), lyrics, 11, 8))
        assertEquals(AceJob.Outcome.DONE, outcome)
        assertTrue("an extension", JSONObject(File(dir, "work/request.json").readText()).has("extend_of"))
        refExtend?.let { compareExtension(dir, File(out, "gen"), result, File(it, "refb/ext-out")) }
    }

    private val scoreLyrics = "[Verse]\nMorning light across the hill\n\n[Outro]"

    /** A score song of the model's own length, which it ends itself (34.2 s with this seed). */
    @Test fun ea_scoreSongMatchesPython() {
        assumePrograms()
        val dir = File(out, "gen-score").apply { deleteRecursively() }
        val p = params(1).put("lyrics", scoreLyrics).put("mode", "score").apply { remove("max_seconds") }
        val (outcome, _) = run(dir, song("generate", p))
        assertEquals(AceJob.Outcome.DONE, outcome)
        val st = AceJob.LmState.fromJson(JSONObject(File(dir, "work/ace/lm.json").readText()))
        println("  ${st.musicTokens.size} frames, music ended by ${st.musicReason}")
        refExtend?.let {
            val r = File(it, "refa-src/srca-out")
            assertEquals("plan", File(r, "plan.txt").readText(), st.plan)
            assertEquals("score", File(r, "score.abc").readText(), File(dir, "score.abc").readText())
            assertEquals("music tokens", AceJob.readTokens(File(r, "tokens.csv")), st.musicTokens)
            assertEquals("stop", st.musicReason)
            compareAudio("score song", File(dir, "work/ace/pcm.f32"), File(r, "audio.f32"))
        }
    }

    /** Extended from 4 s before the end the model chose, the score written on first. */
    @Test fun eb_extendScoreSongMatchesPython() {
        assumePrograms()
        assumeTrue("needs the score song", File(out, "gen-score/work/ace/latent.npy").isFile)
        val dir = File(out, "extend-a").apply { deleteRecursively() }
        val (outcome, result) = run(dir, extendSong(File(out, "gen-score"), "$scoreLyrics\n\n[Chorus]\nCome home, come home", 11, 8))
        assertEquals(AceJob.Outcome.DONE, outcome)
        val n = AceJob.readTokens(File(out, "gen-score/tokens.csv")).size
        assertEquals("backed off 4 s and cut at an even frame", (n - 100) / 2 * 2, result.getJSONObject("section").getInt("start_frame"))
        assertEquals(n, result.getJSONObject("section").getInt("end_frame"))
        refExtend?.let { compareExtension(dir, File(out, "gen-score"), result, File(it, "refa/ext-out")) }
    }

    @Test fun f_desktopSessionsKeepTheirStopReason() {
        assumeTrue("needs the Python reference", ref != null)
        assertEquals("length", AceJob.SourceSession.musicReasonOf(File(ref, "gen/events.jsonl")))
        refExtend?.let { assertEquals("stop", AceJob.SourceSession.musicReasonOf(File(it, "refa-src/srca/events.jsonl"))) }
    }
}
