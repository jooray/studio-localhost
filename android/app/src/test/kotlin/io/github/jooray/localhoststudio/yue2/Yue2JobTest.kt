package io.github.jooray.localhoststudio.yue2

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.file.Files

class Yue2JobTest {
    private val sampling = """{"abc":{"top_k":50,"max_tokens":3072},"semantic":{"top_k":100,"max_tokens":6000},"cfg_scale":1.6}"""

    private fun job(params: String) =
        Yue2Job(Files.createTempDirectory("yue2job").toFile(), JSONObject("""{"kind":"generate","params":$params}"""))

    @Test
    fun withoutSamplingTheEngineDefaultsStand() {
        val j = job("""{"style":"jazz","lyrics":"[Verse]\nla"}""")
        val req = JSONObject(j.prepare())
        assertFalse(req.has("semantic_sampling") || req.has("abc_sampling") || req.has("cfg_scale"))
        assertEquals(360.0, req.getDouble("duration"), 0.0)
    }

    @Test
    fun theModelsSamplingAndLengthReachTheEngine() {
        val j = job("""{"style":"jazz","lyrics":"[Verse]\nla","sampling":$sampling}""")
        val req = JSONObject(j.prepare())
        assertEquals(100, req.getJSONObject("semantic_sampling").getInt("top_k"))
        assertEquals(50, req.getJSONObject("abc_sampling").getInt("top_k"))
        assertEquals(1.6, req.getDouble("cfg_scale"), 1e-9)
        assertEquals(240.0, req.getDouble("duration"), 0.0)
        // Two caches at 152 KiB a row: what composing needs, no more.
        assertEquals(10240, j.maxSeq())
    }

    @Test
    fun aStyleStrengthWinsOverTheModel() {
        val req = JSONObject(job("""{"style":"jazz","lyrics":"la","cfg_scale":1.0,"sampling":$sampling}""").prepare())
        assertEquals(1.0, req.getDouble("cfg_scale"), 1e-9)
    }
}
