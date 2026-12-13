package io.github.jooray.localhoststudio.ace

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/**
 * py3langid (langid.py, BSD licence, Marco Lui and Timothy Baldwin; fork by Adrien Barbaresi)
 * restricted to the DiT's 50 training languages, as acemusic/lm/conditions.py dit_language uses
 * it when the plan names no language. The model (byte n-gram automaton and naive Bayes tables)
 * is the package's own, exported to langid.bin.gz next to this class.
 */
object LangId {
    private class Model(
        val classes: List<String>,
        val features: Int,
        val ptc: FloatArray, // features x classes
        val pc: FloatArray,
        val nextMove: CharArray, // uint16 states
        val output: Map<Int, IntArray>,
    )

    private val model: Model by lazy {
        // Absolute: R8 moves and renames this class in release builds, the resource stays put.
        val stream = LangId::class.java.getResourceAsStream("/io/github/jooray/localhoststudio/ace/langid.bin.gz")
            ?: error("langid.bin.gz is missing from the app")
        stream.use { load(it) }
    }

    private fun load(raw: InputStream): Model {
        val input = DataInputStream(GZIPInputStream(raw).buffered(1 shl 16))
        val magic = ByteArray(8).also { input.readFully(it) }
        require(String(magic, Charsets.US_ASCII) == "LANGID1\n") { "bad langid model" }
        fun int(): Int = Integer.reverseBytes(input.readInt())
        fun bytes(n: Int): ByteBuffer = ByteBuffer.wrap(ByteArray(n).also { input.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)
        val nClasses = int()
        val classes = (0 until nClasses).map { String(ByteArray(int()).also { b -> input.readFully(b) }, Charsets.UTF_8) }
        val features = int()
        val ptc = FloatArray(features * nClasses).also { bytes(it.size * 4).asFloatBuffer().get(it) }
        val pc = FloatArray(nClasses).also { bytes(it.size * 4).asFloatBuffer().get(it) }
        val nextMove = CharArray(int()).also { bytes(it.size * 2).asCharBuffer().get(it) }
        val output = HashMap<Int, IntArray>()
        repeat(int()) {
            val state = int()
            val n = int()
            output[state] = IntArray(n).also { bytes(n * 4).asIntBuffer().get(it) }
        }
        return Model(classes, features, ptc, pc, nextMove, output)
    }

    /** The most likely training language of [text] (LanguageIdentifier.classify). */
    fun classify(text: String): String {
        val m = model
        val counts = IntArray(m.features)
        var state = 0
        for (b in text.toByteArray(Charsets.UTF_8)) {
            state = m.nextMove[(state shl 8) + (b.toInt() and 0xff)].code
            m.output[state]?.forEach { counts[it]++ }
        }
        val n = m.classes.size
        val scores = DoubleArray(n) { m.pc[it].toDouble() }
        for (f in 0 until m.features) {
            val c = counts[f]
            if (c == 0) continue
            val row = f * n
            for (k in 0 until n) scores[k] += c * m.ptc[row + k].toDouble()
        }
        var best = 0
        for (k in 1 until n) if (scores[k] > scores[best]) best = k
        return m.classes[best]
    }
}
