package io.github.jooray.localhoststudio.ace

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A stage was paused by its cancel file (stages.Paused). */
class Paused : Exception("paused")

/**
 * A resident program answering line commands (acemusic/backend/cpp/engine.py Program). Its
 * diagnostics go to [log]; the protocol is read as bytes so binary payloads stay exact.
 */
open class NativeProgram(command: List<String>, env: Map<String, String>, cwd: File?, private val log: File) {
    val name: String = File(command[0]).name
    val process: Process
    private val input: BufferedOutputStream
    private val output: BufferedInputStream
    val ready: List<String>

    init {
        log.parentFile?.mkdirs()
        val builder = ProcessBuilder(command)
            .redirectError(ProcessBuilder.Redirect.appendTo(log))
        if (cwd != null) builder.directory(cwd)
        builder.environment().putAll(env)
        process = builder.start()
        input = BufferedOutputStream(process.outputStream, 1 shl 16)
        output = BufferedInputStream(process.inputStream, 1 shl 16)
        ready = line().split(" ").filter { it.isNotEmpty() }
        if (ready.isEmpty() || ready[0] != "ready") throw IOException("$name did not start${lastLog()}")
    }

    fun send(bytes: ByteArray) {
        try {
            input.write(bytes)
            input.flush()
        } catch (e: IOException) {
            throw IOException("$name stopped${lastLog()}", e)
        }
    }

    fun send(text: String) = send(text.toByteArray(Charsets.UTF_8))

    /** One answer line without its newline; an exited program is an error. */
    fun line(): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = output.read()
            if (b < 0) throw IOException("$name exited${lastLog()}")
            if (b == '\n'.code) break
            buf.write(b)
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    fun words(): List<String> = line().split(' ', '\t').filter { it.isNotEmpty() }

    fun readExact(n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = output.read(out, got, n - got)
            if (r < 0) throw IOException("$name exited${lastLog()}")
            got += r
        }
        return out
    }

    /** Send one command line and return the words of its "ok" answer. */
    fun ask(text: String): List<String> {
        send(text + "\n")
        val answer = words()
        if (answer.isEmpty() || answer[0] != "ok") {
            throw IOException("The C++ program failed on: ${text.split(" ")[0]}${if (answer.isNotEmpty()) " (" + answer.joinToString(" ") + ")" else ""}${lastLog()}")
        }
        return answer.drop(1)
    }

    /** End of input is the program's own exit condition; wait, then end it. */
    fun close() {
        if (!process.isAlive) return
        runCatching { input.close() }
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroy()
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor()
            }
        }
    }

    fun kill() {
        process.destroyForcibly()
        runCatching { process.waitFor(5, TimeUnit.SECONDS) }
    }

    /** The log's last FATAL/error line, for the user-facing message. */
    fun lastLog(): String {
        val lines = runCatching { log.readLines().takeLast(200) }.getOrDefault(emptyList())
        val pick = lines.lastOrNull { "FATAL" in it || "error" in it.lowercase() } ?: return ""
        return ": " + pick.trim().take(300)
    }
}

/** Quote paths containing spaces for C++ std::quoted (lm.protocol_path). */
fun protocolPath(path: String): String =
    if (path.any { it.isWhitespace() } || '"' in path) "\"" + path.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" else path

/**
 * acemusic-lm: the tokenizer and the stage sampler (backend/cpp/lm.py AceMusicFlashLoopLM and
 * engine.py Tokenizer, ported literally). Draft length is always 0: the phone has no drafter.
 */
class LmProgram(
    executable: String,
    model: String,
    log: File,
    threads: Int = 0,
    val context: Int = DEFAULT_CONTEXT,
    vocabOnly: Boolean = false,
    env: Map<String, String> = emptyMap(),
) : NativeProgram(
    buildList {
        add(executable); add("--model"); add(model); add("--context"); add(context.toString())
        if (threads > 0) { add("--threads"); add(threads.toString()) }
        if (vocabOnly) add("--vocab-only")
    },
    env, null, log,
) {
    val eos: Int = single("<|endoftext|>") ?: error("the tokenizer has no <|endoftext|>")
    val first: Int
    val last: Int
    val thinkId: Int
    val stops: List<Int>
    val textLimit: Int get() = eos

    init {
        val f = single("<|00000|>")
        val l = single("<|32767|>")
        require(f != null && l != null && l - f + 1 == Contract.MUSIC_TOKEN_VOCAB) { "checkpoint tokenizer does not expose the complete music-token range" }
        for (raw in listOf(0, 1, 17, 1024, 32767)) {
            require(single("<|%05d|>".format(raw)) == f + raw) { "music token <|%05d|> is not contiguous".format(raw) }
        }
        first = f
        last = l
        thinkId = single("</think>") ?: error("the tokenizer has no </think>")
        stops = listOfNotNull(eos, single("<|im_end|>")).filter { it >= 0 }.distinct().sorted()
    }

    fun encode(text: String): List<Int> {
        val data = text.toByteArray(Charsets.UTF_8)
        send("tokenize ${data.size}\n".toByteArray() + data + "\n".toByteArray())
        return words().drop(2).map { it.toInt() }
    }

    fun decode(ids: List<Int>): String {
        if (ids.isEmpty()) return ""
        send("detokenize ${ids.size} ${ids.joinToString(" ")}\n")
        val size = words()[1].toInt()
        val bytes = readExact(size + 1)
        return String(bytes, 0, size, Charsets.UTF_8)
    }

    private fun single(token: String): Int? = encode(token).let { if (it.size == 1) it[0] else null }

    class StageEnd(val reason: String, val stopId: Int? = null, val marker: String? = null)

    /**
     * Sample [stage] from prefix + previous. New ids are appended to [previous] (and the music
     * codes to [musicTokens]) and reported to [onToken] with the stage text so far. Throws
     * [Paused] once [cancel] appears.
     */
    fun sample(
        stage: String,
        prefix: List<Int>,
        previous: MutableList<Int>,
        musicTokens: MutableList<Int>,
        seed: Long,
        limit: Int,
        recipe: Contract.Recipe,
        cancel: File,
        onToken: (text: String?) -> Unit,
    ): StageEnd {
        val marker = when (stage) { "plan" -> "</think>"; "abc" -> "</abc>"; else -> null }
        val written = ByteArrayOutputStream()
        if (previous.isNotEmpty()) {
            if (stage == "music" && previous.last() in stops) return StageEnd("stop", previous.last())
            if (stage != "music") {
                val text = decode(previous)
                if (marker != null && marker in text) {
                    return if (stage == "plan") StageEnd("stop", thinkId) else StageEnd("stop", marker = marker)
                }
                written.write(text.toByteArray(Charsets.UTF_8))
            }
        }
        val ids = prefix + previous
        val remaining = minOf(limit - previous.size, context - ids.size)
        if (remaining <= 0) return StageEnd("length")
        val allow = if (stage == "music") first to last else -1 to -1
        val block = if (stage == "music") -1 to -1 else (if (stage == "plan") first else textLimit) to last
        val stageStops = stops + (if (stage == "plan") listOf(thinkId) else emptyList())
        val halt = File(cancel.parentFile, cancel.name + ".halt")
        halt.delete()
        send(
            "sample $seed $remaining ${Py.str(recipe.temperature)} ${recipe.topK} ${Py.str(recipe.topP)} ${Py.str(recipe.penalty)} " +
                "${recipe.window} ${previous.size} " +
                "${allow.first} ${allow.second} ${block.first} ${block.second} ${protocolPath(cancel.path)} ${protocolPath(halt.path)} " +
                "0 ${stageStops.size} ${stageStops.joinToString(" ")}\n" +
                "ids ${ids.size} ${ids.joinToString(" ")}\n",
        )
        var finished = false
        var words: List<String>
        while (true) {
            words = words()
            if (words[0] == "end") break
            if (finished) continue // tokens sampled before the program saw the halt file
            val token = words[1].toInt()
            previous.add(token)
            if (stage == "music") {
                musicTokens.add(token - first)
                onToken(null)
                continue
            }
            if (words.size > 2) written.write(hex(words[2]))
            var text = String(written.toByteArray(), Charsets.UTF_8)
            if (marker != null && marker in text) {
                text = text.substring(0, text.indexOf(marker) + marker.length)
                finished = true
                halt.createNewFile()
            }
            onToken(text.removeSuffix("</abc>"))
        }
        halt.delete()
        if (words[1] == "paused") throw Paused()
        if (finished || (stage == "plan" && words[1] == "stop" && words[2].toInt() == thinkId)) {
            return if (stage == "plan") StageEnd("stop", thinkId) else StageEnd("stop", marker = marker)
        }
        if (words[1] == "stop") return StageEnd("stop", words[2].toInt())
        return StageEnd("length")
    }

    companion object {
        const val DEFAULT_CONTEXT = 24576

        private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { ((Character.digit(s[2 * it], 16) shl 4) or Character.digit(s[2 * it + 1], 16)).toByte() }
    }
}

/**
 * acemusic-audio: the DiT and the audio decoder (backend/cpp/worker.py Audio). Arrays cross as
 * .npy files named relative to [folder], the program's working directory.
 */
class AudioProgram(
    executable: String,
    dit: String,
    decoder: String,
    val folder: File,
    log: File,
    threads: Int = 0,
    lazyDecoder: Boolean = true,
    env: Map<String, String> = emptyMap(),
) : NativeProgram(
    listOf(executable, "--dit", dit, "--decoder", decoder),
    env + buildMap {
        if (lazyDecoder) put("ACEMUSIC_LAZY_DECODER", "1")
        if (threads > 0) put("ACEMUSIC_THREADS", threads.toString())
    },
    folder, log,
) {
    class DitResult(val latent: FloatArray, val frames: Int, val seconds: Double)

    /** One window: the latent [frames x 128] of [musicTokens] continuing [reference]. */
    fun dit(musicTokens: IntArray, reference: FloatArray, seed: Long, redo: Int, steps: Int, sampler: String = "ab3", fullContext: Boolean = false): DitResult {
        Npy.writeInts(File(folder, "music_tokens.npy"), musicTokens)
        Npy.writeFloats(File(folder, "reference.npy"), reference, intArrayOf(reference.size / 128, 128))
        // Not latent.npy: that name is the song's whole latent timeline in the same folder.
        val answer = ask("dit music_tokens.npy prompt.npy lyric.npy reference.npy window_latent.npy $seed $redo $steps $sampler ${if (fullContext) 1 else 0}")
        val latent = Npy.read(File(folder, "window_latent.npy")).floats()
        return DitResult(latent, answer[0].toInt(), answer[3].toDouble())
    }

    /** Free the DiT before the decoder loads (the studio-localhost patch). */
    fun release(): Double = ask("release")[0].toDouble()

    class Pcm(val samples: FloatArray, val seconds: Double)

    /** Decode from [startSample]; [firstPiece] returns only the next decoder chunk's samples. */
    fun decode(latentFile: String, startSample: Long, firstPiece: Boolean): Pcm {
        val answer = ask("decode $latentFile pcm.npy $startSample ${if (firstPiece) 1 else 0}")
        val pcm = Npy.read(File(folder, "pcm.npy")).floats()
        return Pcm(pcm, answer[1].toDouble())
    }
}
