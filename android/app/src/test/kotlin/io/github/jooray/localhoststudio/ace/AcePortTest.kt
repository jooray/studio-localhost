package io.github.jooray.localhoststudio.ace

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * The pure parts of the ACE port against fixtures that the acemusic Python package computed for
 * the same inputs (made by make_fixtures.py, see the port's notes): prompts, plan parsing,
 * conditions and language identification, the window plan and blending, loudness and the master.
 */
class AcePortTest {
    private fun resource(name: String): File = File(AcePortTest::class.java.getResource("/ace/$name")!!.toURI())
    private val fx: JSONObject by lazy { JSONObject(resource("fixtures.json").readText()) }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

    // ------------------------------------------------------------------ npy

    @Test fun npyReadsNumpyFiles() {
        assertArrayEquals(intArrayOf(3, -1, 70000), Npy.read(resource("ints.npy")).ints())
        val f = Npy.read(resource("floats.npy"))
        assertArrayEquals(intArrayOf(3, 4), f.shape)
        assertArrayEquals(FloatArray(12) { it / 7f }, f.floats(), 0f)
        val e = Npy.read(resource("empty.npy"))
        assertArrayEquals(intArrayOf(0, 128), e.shape)
        assertEquals(0, e.floats().size)
    }

    @Test fun npyWritesWhatNumpyWrites() {
        val dir = Files.createTempDirectory("npy").toFile()
        Npy.writeInts(File(dir, "i.npy"), intArrayOf(3, -1, 70000))
        Npy.writeFloats(File(dir, "f.npy"), FloatArray(12) { it / 7f }, intArrayOf(3, 4))
        Npy.writeFloats(File(dir, "e.npy"), FloatArray(0), intArrayOf(0, 128))
        assertArrayEquals(resource("ints.npy").readBytes(), File(dir, "i.npy").readBytes())
        assertArrayEquals(resource("floats.npy").readBytes(), File(dir, "f.npy").readBytes())
        assertArrayEquals(resource("empty.npy").readBytes(), File(dir, "e.npy").readBytes())
        dir.deleteRecursively()
    }

    // ------------------------------------------------------------------ prompt contract

    @Test fun chatPromptsMatchPython() {
        for (p in fx.getJSONArray("prompts").objects()) {
            assertEquals(p.getString("chat"), Contract.chatPrompt(p.getString("caption"), p.getString("lyrics"), p.getBoolean("abc")))
        }
    }

    @Test fun planMetadataMatchesPyYaml() {
        for (p in fx.getJSONArray("plans").objects()) {
            val plan = p.getString("plan")
            val error = if (p.isNull("error")) null else p.optString("error")
            if (error != null) {
                try {
                    Contract.parseCotMetadata(plan)
                    fail("expected $error for $plan")
                } catch (e: Contract.PlanError) {
                }
                continue
            }
            val meta = Contract.parseCotMetadata(plan)
            val expected = p.getJSONObject("meta")
            assertEquals(plan, expected.keys().asSequence().toSet(), meta.keys)
            for (k in expected.keys()) {
                val (type, value) = expected.getJSONArray(k).let { it.getString(0) to it.get(1) }
                val got = meta[k]
                when (type) {
                    "int" -> assertEquals(plan, (value as Number).toLong(), got)
                    "float" -> assertEquals(plan, (value as Number).toDouble(), got as Double, 0.0)
                    "bool" -> assertEquals(plan, value, got)
                    else -> assertEquals(plan, value, got)
                }
            }
        }
    }

    @Test fun planEditsMatchPython() {
        for (g in fx.getJSONArray("given").objects()) {
            val given = g.getJSONObject("given").let { o -> o.keys().asSequence().toList().associateWith { k: String -> o.getString(k) } }
            val expected = if (g.isNull("result")) null else g.getString("result")
            assertEquals(expected, Contract.givenPlanPrefix(g.getString("text"), given))
        }
        for (r in fx.getJSONArray("replace_duration").objects()) {
            assertEquals(r.getString("result"), Contract.replaceCotDuration(r.getString("plan"), r.getDouble("seconds")))
        }
        for (f in fx.getJSONArray("format15g").let { a -> (0 until a.length()).map { a.getJSONArray(it) } }) {
            assertEquals(f.getString(1), Py.format15g(f.getDouble(0)))
        }
    }

    @Test fun scoresMatchPython() {
        for (a in fx.getJSONArray("abc").objects()) {
            assertEquals(a.getString("complete"), Contract.completedAbcPrefix(a.getString("text")))
            val metas = Contract.scoreMetas(a.getString("text"))
            val expected = a.getJSONObject("metas")
            assertEquals(expected.keys().asSequence().toSet(), metas.keys)
            for (k in expected.keys()) assertEquals(Py.str(Json.read(expected.get(k))), Py.str(metas[k]))
        }
    }

    // ------------------------------------------------------------------ conditions

    @Test fun conditionTextsMatchPython() {
        for (c in fx.getJSONArray("conditions").objects()) {
            val o = c.getJSONObject("condition")
            val cond = Conditions.Condition(
                caption = o.getString("caption"),
                lyrics = o.getString("lyrics"),
                durationSeconds = o.getDouble("duration_seconds"),
                bpm = if (c.getBoolean("nan_bpm")) Double.NaN else Json.read(o.opt("bpm")),
                timesignature = Json.read(o.opt("timesignature")),
                keyscale = Json.read(o.opt("keyscale")),
                vocalLanguage = Json.read(o.opt("vocal_language")),
            )
            val (prompt, lyric) = Conditions.format(cond)
            assertEquals(c.getString("prompt"), prompt)
            assertEquals(c.getString("lyric"), lyric)
        }
    }

    @Test fun languageIdentificationMatchesPy3langid() {
        val list = fx.getJSONArray("langid")
        for (i in 0 until list.length()) {
            val pair = list.getJSONArray(i)
            assertEquals(pair.getString(0), pair.getString(1), Conditions.ditLanguage(null, pair.getString(0)))
        }
    }

    // ------------------------------------------------------------------ timeline

    private fun latentFor(k: Int, start: Int, end: Int) = FloatArray((end - start) * 128) { sin((start * 128 + it) * 0.0007 + k).toFloat() }

    private fun pcmFor(k: Int, n: Int, offset: Long) = FloatArray(n * 2) {
        val i = (offset + it / 2).toDouble()
        if (it % 2 == 0) sin(i * 0.00031 * (k + 1)).toFloat() else cos(i * 0.00017 * (k + 2)).toFloat()
    }

    /** The phone's order: every DiT window first, then every decode, then the tail. */
    private fun render(latent: LatentTimeline, pcm: PcmTimeline, n: Int, out: MutableList<FloatArray>): List<Pair<Window, Long>> {
        val windows = latent.plan(n)
        for ((k, w) in windows.withIndex()) {
            val lat = latentFor(k, w.start, w.end)
            System.arraycopy(latent.reference(w), 0, lat, 0, w.locked * 128)
            latent.accept(w, lat)
        }
        val starts = ArrayList<Pair<Window, Long>>()
        for ((k, w) in windows.withIndex()) {
            val start = pcm.pcmStart(w)
            val length = (w.end - w.start) * TimelineConst.SAMPLES_PER_FRAME
            starts.add(w to start)
            out.add(pcm.accept(w, pcmFor(k, (length - start).toInt(), start), start).second)
        }
        out.add(pcm.finish().second)
        return starts
    }

    private fun concat(parts: List<FloatArray>): FloatArray {
        val all = FloatArray(parts.sumOf { it.size })
        var p = 0
        for (a in parts) { System.arraycopy(a, 0, all, p, a.size); p += a.size }
        return all
    }

    @Test fun windowsAndBlendingMatchTimeline() {
        for (t in fx.getJSONArray("timeline").objects()) {
            val n = t.getInt("n")
            val parts = ArrayList<FloatArray>()
            val latent = LatentTimeline(16, fixedWindow = true)
            val pcm = PcmTimeline()
            val retake = t.optJSONObject("retake")
            if (retake != null) {
                // The source song, then the fork at the cut (Timeline.fork).
                val srcParts = ArrayList<FloatArray>()
                val srcLatent = LatentTimeline(16, true)
                render(srcLatent, PcmTimeline(), retake.getInt("source"), srcParts)
                val old = concat(srcParts)
                val cut = retake.getInt("cut")
                val sample = cut * TimelineConst.SAMPLES_PER_FRAME
                latent.latent = srcLatent.latent.copyOf(cut * 128)
                latent.retake = true
                pcm.committed = sample.toLong()
                pcm.pending = old.copyOfRange(sample * 2, minOf(old.size, (sample + TimelineConst.CONTEXT * TimelineConst.SAMPLES_PER_FRAME) * 2))
                parts.add(old.copyOfRange(0, sample * 2))
            }
            val starts = render(latent, pcm, n, parts)
            val expected = t.getJSONArray("windows").objects()
            assertEquals(expected.size, starts.size)
            for ((e, ws) in expected.zip(starts)) {
                val (w, start) = ws
                assertEquals(Window(e.getInt("start"), e.getInt("end"), e.getInt("overlap"), e.getInt("redo"), e.getBoolean("final")), w)
                assertEquals(e.getLong("pcm_start"), start)
            }
            assertEquals(t.getInt("latent_frames"), latent.frames)
            assertEquals(t.getDouble("latent_sum"), latent.latent.sumOf { it.toDouble() }, 1e-6 * latent.latent.size)
            val all = concat(parts)
            val s = t.getJSONObject("pcm")
            assertEquals(s.getInt("n"), all.size / 2)
            assertEquals(s.getDouble("sum"), all.sumOf { it.toDouble() }, 1e-5 * all.size)
            assertEquals(s.getDouble("sumsq"), all.sumOf { it.toDouble() * it }, 1e-5 * all.size)
            val samples = s.getJSONArray("samples")
            for (i in 0 until samples.length()) {
                val x = samples.getJSONArray(i)
                val at = x.getInt(0)
                assertEquals(x.getDouble(1), all[2 * at].toDouble(), 2e-6)
                assertEquals(x.getDouble(2), all[2 * at + 1].toDouble(), 2e-6)
            }
        }
    }

    // ------------------------------------------------------------------ loudness and master

    @Test fun trackGainMatchesAudioOutput() {
        val ex = Npy.read(resource("excerpt.npy")).floats()
        assertEquals(fx.getDouble("gain_excerpt"), AudioOutput.trackGain(ex), 1e-9)
        assertEquals(fx.getDouble("gain_short"), AudioOutput.trackGain(ex.copyOf(9000 * 2)), 1e-9)
        assertEquals(fx.getDouble("gain_silence"), AudioOutput.trackGain(FloatArray(100000)), 0.0)
    }

    @Test fun softClipAndMasterMatchAudioOutput() {
        val ex = Npy.read(resource("excerpt.npy")).floats()
        val p = fx.getJSONObject("processed_range")
        val pr = AudioOutput.processedRange(ex, p.getInt("start"), p.getInt("end"), p.getDouble("gain"))
        assertEquals(p.getDouble("sum"), pr.sumOf { it.toDouble() }, 1e-4)
        for (i in 0 until 4) for (c in 0..1) {
            assertEquals(p.getJSONArray("first").getJSONArray(i).getDouble(c), pr[2 * i + c].toDouble(), 1e-6)
            assertEquals(p.getJSONArray("last").getJSONArray(i).getDouble(c), pr[pr.size - 8 + 2 * i + c].toDouble(), 1e-6)
        }
        val dir = Files.createTempDirectory("wav").toFile()
        val out = File(dir, "master.wav")
        AudioOutput.writeWav24(ex, out, 4)
        val mine = out.readBytes()
        val theirs = resource("excerpt_master.wav").readBytes()
        assertEquals(theirs.size, mine.size)
        assertArrayEquals(theirs.copyOf(44), mine.copyOf(44))
        var differing = 0
        var worst = 0
        for (k in 44 until mine.size step 3) {
            fun s(b: ByteArray) = (b[k].toInt() and 0xff) or ((b[k + 1].toInt() and 0xff) shl 8) or (b[k + 2].toInt() shl 16)
            val d = abs(s(mine) - s(theirs))
            if (d > 0) differing++
            worst = maxOf(worst, d)
        }
        println("master: ${(mine.size - 44) / 3} samples, $differing differ, worst ${worst} LSB (24-bit)")
        assertTrue("worst difference $worst LSB", worst <= 1)
        dir.deleteRecursively()
    }

    @Test fun miniYamlTypes() {
        assertEquals(30L, MiniYaml.resolve("30"))
        assertEquals(30.0, MiniYaml.resolve("30."))
        assertEquals(184L, MiniYaml.resolve("3:4"))
        assertEquals("1e5", MiniYaml.resolve("1e5"))
        assertEquals(false, MiniYaml.resolve("off"))
        assertNull(MiniYaml.resolve("~"))
        assertEquals("120.0", Py.str(120.0))
        assertEquals("1e-05", Py.str(1e-5))
    }

    // ------------------------------------------------------------------ extension (engine.py continue_song, _lengthen)

    @Test fun extensionStartsWithTheFirstNewSection() {
        val old = "[Verse]\nMorning light across the hill\nThe kettle sings"
        // The tag name stops at its first digit, as on the desktop.
        assertEquals("chorus", AceJob.nextSection("$old\n\n[Chorus 2]\nRun home\n[Bridge]", old))
        assertEquals("pre-chorus", AceJob.nextSection("$old\n[Pre-Chorus]\nla", "  $old\n"))
        // Tags the song had already reached do not count; a tag must start with a letter.
        assertEquals("", AceJob.nextSection("$old\nmore words, no tag", old))
        assertEquals("outro", AceJob.nextSection("$old\n[00:12][Outro]", old))
        assertEquals("", AceJob.nextSection("[Chorus]\nother words", old))
        assertEquals("", AceJob.nextSection("[Chorus]\nwords", ""))
    }

    @Test fun extensionWithoutNewWordsIsInstrumental() {
        val old = "[Verse]\nMorning light"
        assertEquals("$old\n\n[Instrumental]\n", AceJob.extensionLyrics("  $old\n", old))
        assertEquals("$old\n\n[Instrumental]\n", AceJob.extensionLyrics(old, "$old\n\n"))
        assertEquals("$old\n[Chorus]\nla", AceJob.extensionLyrics(old, "$old\n[Chorus]\nla"))
        assertEquals("", AceJob.extensionLyrics("", ""))
        assertEquals("[Instrumental]", AceJob.extensionLyrics("[Instrumental]", "[Instrumental]"))
        // The forced section then names the score's next part.
        val lyrics = AceJob.Options.build("Folk", AceJob.extensionLyrics(old, old), 20.0, null, false, null, null, null, null, 1, 8).lyrics
        assertEquals("$old\n\n[Instrumental]", lyrics)
        assertEquals("instrumental", AceJob.nextSection(lyrics, old))
    }

    @Test fun extensionBacksOffFromTheModelsOwnEnd() {
        assertEquals(300, AceJob.extensionCut(300, 300, endedByStop = false))
        assertEquals(200, AceJob.extensionCut(300, 300, endedByStop = true))
        assertEquals(200, AceJob.extensionCut(250, 300, endedByStop = true))
        assertEquals(200, AceJob.extensionCut(200, 300, endedByStop = true))
        assertEquals(150, AceJob.extensionCut(150, 300, endedByStop = true))
        assertEquals(0, AceJob.extensionCut(60, 60, endedByStop = true))
        assertEquals(300, AceJob.sectionEndFrame(null, 300))
        assertEquals(250, AceJob.sectionEndFrame(10.0, 300))
        assertEquals(300, AceJob.sectionEndFrame(13.0, 300))
        assertEquals(12.34, AceJob.pyRound2(150 / 25.0 + 6.335), 0.0)
        assertEquals(20.0, AceJob.pyRound2(300 / 25.0 + 8), 0.0)
    }

    @Test fun extensionPromptsAndScore() {
        val chat = Contract.chatPrompt("Folk", "[Verse]\nla\n\n[Chorus]\nlo", true)
        val plan = "<think>\nbpm: 81\nduration: 20\n</think>"
        assertEquals(chat + plan + "\n<abc>\n", AceJob.scorePrefixText(chat, plan))
        // The same text as the music prompt after a score the model wrote itself.
        val score = "X:1\nK:C\n|C D E F|\n"
        assertEquals(chat + plan + "\n<abc>\n" + score + "</abc>" + "\n\n", AceJob.musicPrefixText(chat, plan, score))
        assertEquals(chat + plan + "\n\n", AceJob.musicPrefixText(chat, plan, null))
        assertEquals(chat + plan + "\n\n", AceJob.musicPrefixText(chat, plan, ""))
        assertEquals("X:1\nK:C\n|C D E F|\n% chorus\n", AceJob.continuedScore("X:1\nK:C\n|C D E F|\n</abc>", "chorus"))
        assertEquals("X:1\nK:C\n|C D E F|\n% ", AceJob.continuedScore("X:1\nK:C\n|C D E F|</abc>\n\n", ""))
    }
}
