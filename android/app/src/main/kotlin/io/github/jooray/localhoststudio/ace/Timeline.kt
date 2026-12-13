package io.github.jooray.localhoststudio.ace

/**
 * Absolute music-token, latent and PCM coordinates of a song (acemusic/timeline.py).
 *
 * Latents are [frames x 128] row-major FloatArrays, PCM is interleaved stereo float. The phone
 * renders every DiT window first and decodes afterwards, so the latent side (window plan,
 * references) and the PCM side (blending, the committed prefix) are kept apart here; run in
 * order over the same windows they give exactly what Timeline.accept gives window by window.
 */
object TimelineConst {
    const val FRAME_RATE = 25
    const val SAMPLE_RATE = 48_000
    const val SAMPLES_PER_FRAME = SAMPLE_RATE / FRAME_RATE
    const val CONTEXT = 256
    const val HOP = 512
    const val WINDOW_FRAMES = CONTEXT + HOP
    const val CHANNELS = 128
}

data class Window(val start: Int, val end: Int, val overlap: Int, val redo: Int, val final: Boolean) {
    val locked: Int get() = overlap - redo

    /** Absolute sample boundary safe to publish before the next window arrives. */
    val stablePcmEnd: Long
        get() {
            val frames = if (final) end else maxOf(0, end - TimelineConst.CONTEXT)
            return frames.toLong() * TimelineConst.SAMPLES_PER_FRAME
        }
}

/** The latent side: which windows the DiT renders and the reference each one continues. */
class LatentTimeline(val redo: Int = 16, val fixedWindow: Boolean = true) {
    init {
        require(redo in listOf(12, 16, 32)) { "redo must be 12, 16 or 32 frames" }
    }

    var latent = FloatArray(0)
    val frames: Int get() = latent.size / TimelineConst.CHANNELS
    var retake = false

    fun nextWindow(available: Int, closed: Boolean): Window? {
        val previous = frames
        if (available <= previous) return null
        val overlap = minOf(previous, TimelineConst.CONTEXT)
        val target = if (fixedWindow) previous - overlap + TimelineConst.WINDOW_FRAMES
        else if (previous > 0 || retake) previous + TimelineConst.HOP else TimelineConst.CONTEXT
        if (!closed && available < target) return null
        val end = minOf(available, target)
        val r = if (!retake) minOf(overlap, redo) else 0
        return Window(previous - overlap, end, overlap, r, closed && end == available)
    }

    fun reference(w: Window): FloatArray =
        latent.copyOfRange(w.start * TimelineConst.CHANNELS, (w.start + w.overlap) * TimelineConst.CHANNELS)

    /** Timeline.accept's latent half. */
    fun accept(w: Window, windowLatent: FloatArray) {
        require(frames == w.start + w.overlap) { "stale DiT window" }
        require(windowLatent.size == (w.end - w.start) * TimelineConst.CHANNELS) { "invalid latent range" }
        require(windowLatent.all { it.isFinite() }) { "non-finite latent" }
        val ref = reference(w)
        for (k in 0 until w.locked * TimelineConst.CHANNELS) {
            if (windowLatent[k] != ref[k]) throw IllegalStateException("locked prefix changed")
        }
        val head = w.start * TimelineConst.CHANNELS
        latent = latent.copyOf(head + windowLatent.size).also { System.arraycopy(windowLatent, 0, it, head, windowLatent.size) }
        retake = false
    }

    /** Every window of a closed song with [available] music tokens, from the current state. */
    fun plan(available: Int): List<Window> {
        val out = ArrayList<Window>()
        // Only the latent length matters for the plan: walk it with a counter.
        var previous = frames
        var isRetake = retake
        while (true) {
            if (available <= previous) break
            val overlap = minOf(previous, TimelineConst.CONTEXT)
            val target = if (fixedWindow) previous - overlap + TimelineConst.WINDOW_FRAMES
            else if (previous > 0 || isRetake) previous + TimelineConst.HOP else TimelineConst.CONTEXT
            val end = minOf(available, target)
            val r = if (!isRetake) minOf(overlap, redo) else 0
            out.add(Window(previous - overlap, end, overlap, r, end == available))
            previous = end
            isRetake = false
        }
        return out
    }
}

/** The PCM side: blend each decoded window into the committed prefix (Timeline.accept). */
class PcmTimeline(var committed: Long = 0, var pending: FloatArray = FloatArray(0)) {
    /** The decode of [w] starts here, relative to the window (pipeline.render_window). */
    fun pcmStart(w: Window): Long = committed - w.start.toLong() * TimelineConst.SAMPLES_PER_FRAME

    /** Returns (first absolute sample, interleaved stereo samples now committed). */
    fun accept(w: Window, pcm: FloatArray, pcmStart: Long, codecTail: Int = 0): Pair<Long, FloatArray> {
        val length = (w.end - w.start).toLong()
        val expected = length * TimelineConst.SAMPLES_PER_FRAME - codecTail
        require(pcmStart in 0..expected && pcm.size.toLong() == (expected - pcmStart) * 2) { "invalid decoded sample range" }
        require(pcm.all { it.isFinite() }) { "non-finite PCM" }
        val offset = committed - w.start.toLong() * TimelineConst.SAMPLES_PER_FRAME - pcmStart
        require(offset >= 0 && offset * 2 <= pcm.size) { "decoded window does not cover next PCM sample" }
        val continuation = pcm.copyOfRange((offset * 2).toInt(), pcm.size)
        val fade = minOf(pending.size, continuation.size) / 2
        if (fade > 0) blend(pending, continuation, fade)
        val samples = continuation.size / 2
        val count = minOf(samples.toLong(), maxOf(0L, w.stablePcmEnd - committed)).toInt()
        val begin = committed
        committed += count
        pending = continuation.copyOfRange(count * 2, continuation.size)
        return begin to continuation.copyOfRange(0, count * 2)
    }

    fun finish(): Pair<Long, FloatArray> {
        val begin = committed
        val pcm = pending
        committed += pcm.size / 2
        pending = FloatArray(0)
        return begin to pcm
    }

    companion object {
        /** continuation[:fade] = (1 - w) * pending + w * continuation, w = linspace(0, 1, fade) in float32. */
        fun blend(pending: FloatArray, continuation: FloatArray, fade: Int) {
            val step = if (fade > 1) 1.0 / (fade - 1) else 0.0
            for (i in 0 until fade) {
                val w = if (fade > 1 && i == fade - 1) 1.0f else (i * step).toFloat()
                val a = 1.0f - w
                for (c in 0..1) {
                    val k = 2 * i + c
                    continuation[k] = a * pending[k] + w * continuation[k]
                }
            }
        }
    }
}
