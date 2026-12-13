package io.github.jooray.localhoststudio.ace

import android.content.Context
import io.github.jooray.localhoststudio.yue2.CpuInfo
import java.io.File

/**
 * The phone's side of AceJob: the two programs, packaged as libacemusic_lm_<variant>.so and
 * libacemusic_audio_<variant>.so in nativeLibraryDir (PIE executables), and the thread count.
 * The variant is "i8mm" (armv8.6) when the CPU has i8mm and that build is installed, else
 * "dotprod" (armv8.2 with dotprod and fp16).
 */
object AceAndroid {
    fun hasI8mm(): Boolean = runCatching {
        File("/proc/cpuinfo").readLines().any { line ->
            line.startsWith("Features") && line.substringAfter(':').split(' ', '\t').any { it == "i8mm" }
        }
    }.getOrDefault(false)

    fun variant(libDir: File): String =
        if (hasI8mm() && File(libDir, "libacemusic_lm_i8mm.so").isFile && File(libDir, "libacemusic_audio_i8mm.so").isFile) "i8mm" else "dotprod"

    fun environment(ctx: Context): AceEnvironment {
        val libDir = File(ctx.applicationInfo.nativeLibraryDir)
        val v = variant(libDir)
        val lm = File(libDir, "libacemusic_lm_$v.so")
        val audio = File(libDir, "libacemusic_audio_$v.so")
        require(lm.isFile && audio.isFile) { "The ACE Music engine is not installed in this build." }
        return AceEnvironment(
            lmExecutable = lm.path,
            audioExecutable = audio.path,
            threads = CpuInfo.bigCores.size.coerceAtLeast(1),
            lmContext = null,
            env = mapOf("LD_LIBRARY_PATH" to libDir.path, "TMPDIR" to ctx.cacheDir.path),
        )
    }
}
