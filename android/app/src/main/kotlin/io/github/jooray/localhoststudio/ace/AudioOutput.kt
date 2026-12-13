package io.github.jooray.localhoststudio.ace

import java.io.BufferedOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sign

/**
 * The 48 kHz stereo listening master (acemusic/audio_output.py): one track gain to -16 LUFS
 * (BS.1770 K-weighting, gated 400 ms blocks), then the oversampled soft clip, written as 24-bit
 * PCM in 4 s blocks that share their filter tails. Audio is interleaved stereo float.
 */
object AudioOutput {
    const val RATE = 48000
    const val BLOCK = RATE * 4
    const val HOP = RATE / 10
    const val TARGET_LUFS = -16.0
    const val CONTEXT = 70

    private val K_WEIGHT = arrayOf(
        doubleArrayOf(1.53512485958697, -2.69169618940638, 1.19839281085285, 1.0, -1.69065929318241, 0.73248077421585),
        doubleArrayOf(1.0, -2.0, 1.0, 1.0, -1.99004745483398, 0.99007225036621),
    )

    /** 4x Hann-windowed sinc (width 32, rolloff 0.95), float32 as in Python. */
    val FIR: FloatArray = FloatArray(271) { i ->
        val phase = (i - 135) * (0.95 / 4)
        val sinc = if (phase == 0.0) 1.0 else sin(PI * phase) / (PI * phase)
        val c = cos(phase.coerceIn(-32.0, 32.0) * PI / 64)
        (sinc * c * c * (0.95 / 4)).toFloat()
    }
    private const val HALF = 135

    fun trackGain(audio: FloatArray): Double = trackGain(FloatBuffer.wrap(audio))

    fun trackGain(audio: FloatBuffer): Double {
        val n = audio.limit() / 2
        if (n == 0) return 1.0
        val energies = ArrayList<Double>()
        // sosfilt state per section and channel, carried across blocks.
        val z = Array(2) { Array(2) { DoubleArray(2) } }
        var start = 0
        while (start < n) {
            val end = minOf(n, start + BLOCK)
            var power = DoubleArray(end - start)
            for (i in start until end) {
                var p = 0.0
                for (ch in 0..1) {
                    val v = audio.get(2 * i + ch)
                    require(v.isFinite()) { "Non-finite decoder PCM" }
                    var x = v.toDouble()
                    for (s in 0..1) {
                        val sos = K_WEIGHT[s]
                        val zs = z[s][ch]
                        val y = sos[0] * x + zs[0]
                        zs[0] = sos[1] * x - sos[4] * y + zs[1]
                        zs[1] = sos[2] * x - sos[5] * y
                        x = y
                    }
                    p += x * x
                }
                power[i - start] = p
            }
            if (n < 4 * HOP) power = power.copyOf(4 * HOP)
            val hops = power.size / HOP
            for (h in 0 until hops) {
                var sum = 0.0
                for (k in h * HOP until (h + 1) * HOP) sum += power[k]
                energies.add(sum / HOP)
            }
            start = end
        }
        if (energies.size < 4) return 1.0
        val blocks = DoubleArray(energies.size - 3) { i -> 0.25 * energies[i] + 0.25 * energies[i + 1] + 0.25 * energies[i + 2] + 0.25 * energies[i + 3] }
        val floor = 10.0.pow((-70 + 0.691) / 10)
        val audible = blocks.filter { it > floor }
        if (audible.isEmpty()) return 1.0
        val mean = audible.average()
        val gated = audible.filter { it >= mean * 0.1 }
        val loudness = -0.691 + 10 * log10(gated.average())
        return 10.0.pow((TARGET_LUFS - loudness) / 20)
    }

    /** soft_clip of one channel: resample_poly x4 with FIR, the exponential knee, back /4, clip. */
    fun softClipChannel(x: FloatArray): FloatArray {
        val n = x.size
        if (n == 0) return x
        val m = 4 * n
        val up = FloatArray(m)
        val h4 = FloatArray(FIR.size) { FIR[it] * 4f }
        // up[i] = sum_j h4[j] * x[(i + 135 - j) / 4] over (i + 135 - j) divisible by 4, summed in
        // float32 from the oldest input sample on, as scipy's upfirdn does.
        for (i in 0 until m) {
            val t = i + HALF
            var j = t and 3
            var idx = (t - j) shr 2
            // The last tap of this phase that stays inside the filter, and its input sample.
            val taps = (h4.size - 1 - j) / 4
            var jj = j + 4 * taps
            var ii = idx - taps
            var acc = 0f
            while (jj >= j) {
                if (ii in 0 until n) acc += h4[jj] * x[ii]
                jj -= 4
                ii++
            }
            up[i] = acc
        }
        // NumPy 2 keeps float32 arrays float32 against Python floats (NEP 50): float32 math here.
        val threshold = 10.0.pow(-0.01 / 20).toFloat()
        val knee = 10.0.pow(-2.0 / 20).toFloat()
        val room = (10.0.pow(-0.01 / 20) - 10.0.pow(-2.0 / 20)).toFloat()
        for (i in 0 until m) {
            val v = up[i]
            val mag = abs(v)
            if (mag > knee) {
                val e = exp((-(mag - knee) / room).toDouble()).toFloat()
                up[i] = sign(v) * (threshold - room * e)
            }
        }
        val out = FloatArray(n)
        for (i in 0 until n) {
            val c = 4 * i + HALF
            var acc = 0f
            val jFrom = maxOf(0, c - (m - 1))
            val jTo = minOf(FIR.size - 1, c)
            for (j in jTo downTo jFrom) acc += FIR[j] * up[c - j]
            out[i] = acc.coerceIn(-1f, 1f)
        }
        return out
    }

    /** processed_range: samples [start, end) after gain and soft clip, with both filter tails. */
    fun processedRange(audio: FloatArray, start: Int, end: Int, gain: Double): FloatArray =
        processedRange(FloatBuffer.wrap(audio), start, end, gain)

    fun processedRange(audio: FloatBuffer, start: Int, end: Int, gain: Double): FloatArray {
        val n = audio.limit() / 2
        val left = maxOf(0, start - CONTEXT)
        val right = minOf(n, end + CONTEXT)
        val g = gain.toFloat()
        val out = FloatArray((end - start) * 2)
        for (ch in 0..1) {
            val x = FloatArray(right - left) { audio.get(2 * (left + it) + ch) * g }
            val y = softClipChannel(x)
            for (i in start until end) out[2 * (i - start) + ch] = y[i - left]
        }
        return out
    }

    /** write_wav: the 24-bit listening master, written atomically; returns the gain. */
    fun writeWav24(audio: FloatArray, destination: File, threads: Int = Runtime.getRuntime().availableProcessors()): Double =
        writeWav24(FloatBuffer.wrap(audio), destination, threads)

    fun writeWav24(audio: FloatBuffer, destination: File, threads: Int = Runtime.getRuntime().availableProcessors()): Double {
        val gain = trackGain(audio)
        val n = audio.limit() / 2
        val tmp = File(destination.parentFile, destination.name + ".tmp")
        val pool = Executors.newFixedThreadPool(threads.coerceIn(1, 8))
        try {
            val blocks = ArrayList<Future<ByteArray>>()
            var start = 0
            while (start < n) {
                val s = start
                val e = minOf(start + BLOCK, n)
                blocks.add(pool.submit<ByteArray> {
                    val chunk = processedRange(audio.duplicate(), s, e, gain)
                    val bytes = ByteArray(chunk.size * 3)
                    for (k in chunk.indices) {
                        val v = Math.rint((chunk[k] * 8388608f).toDouble()).coerceIn(-8388608.0, 8388607.0).toInt()
                        bytes[3 * k] = v.toByte()
                        bytes[3 * k + 1] = (v shr 8).toByte()
                        bytes[3 * k + 2] = (v shr 16).toByte()
                    }
                    bytes
                })
                start = e
            }
            BufferedOutputStream(tmp.outputStream(), 1 shl 16).use { out ->
                out.write(wavHeader(n.toLong(), 3))
                for (b in blocks) out.write(b.get())
            }
        } finally {
            pool.shutdown()
        }
        replace(tmp, destination)
        return gain
    }

    /** A quick 16-bit listening copy of the audio so far: the track gain, hard limited. */
    fun writePreview16(audio: FloatBuffer, destination: File, gainOf: FloatBuffer = audio) {
        val gain = trackGain(gainOf).toFloat()
        val n = audio.limit() / 2
        val tmp = File(destination.parentFile, destination.name + ".tmp")
        BufferedOutputStream(tmp.outputStream(), 1 shl 16).use { out ->
            out.write(wavHeader(n.toLong(), 2))
            val buf = ByteArray(8192)
            var p = 0
            for (k in 0 until n * 2) {
                val v = Math.rint((audio.get(k) * gain).coerceIn(-1f, 1f) * 32767.0).toInt()
                buf[p++] = v.toByte()
                buf[p++] = (v shr 8).toByte()
                if (p == buf.size) { out.write(buf); p = 0 }
            }
            out.write(buf, 0, p)
        }
        replace(tmp, destination)
    }

    fun wavHeader(frames: Long, bytesPerSample: Int): ByteArray {
        val data = frames * 2 * bytesPerSample
        val b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()); b.putInt((36 + data).toInt()); b.put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()); b.putInt(16); b.putShort(1); b.putShort(2); b.putInt(RATE)
        b.putInt(RATE * 2 * bytesPerSample); b.putShort((2 * bytesPerSample).toShort()); b.putShort((8 * bytesPerSample).toShort())
        b.put("data".toByteArray()); b.putInt(data.toInt())
        return b.array()
    }

    /** Interleaved stereo PCM from a 16- or 24-bit PCM WAV (tests, and reading a master back). */
    fun readWav(file: File): FloatArray {
        RandomAccessFile(file, "r").use { f ->
            val bytes = ByteArray(f.length().toInt()).also { f.readFully(it) }
            val bb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var bits = 16
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val size = bb.getInt(pos + 4)
                if (id == "fmt ") bits = bb.getShort(pos + 8 + 14).toInt()
                if (id == "data") {
                    val width = bits / 8
                    val count = size / width
                    return FloatArray(count) { k ->
                        val o = pos + 8 + k * width
                        if (width == 3) {
                            val v = (bytes[o].toInt() and 0xff) or ((bytes[o + 1].toInt() and 0xff) shl 8) or (bytes[o + 2].toInt() shl 16)
                            v / 8388608f
                        } else bb.getShort(o) / 32768f
                    }
                }
                pos += 8 + size
            }
        }
        error("no data chunk in $file")
    }

    private fun replace(tmp: File, destination: File) {
        if (!tmp.renameTo(destination)) {
            destination.delete()
            require(tmp.renameTo(destination)) { "cannot write $destination" }
        }
    }
}
