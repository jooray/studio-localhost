package io.github.jooray.localhoststudio.ace

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * The .npy arrays the ACE programs exchange: little-endian float32 or int32/int64, C order,
 * written exactly as numpy.save writes them (version 1 header padded to 64 bytes).
 */
object Npy {
    class Array(val shape: IntArray, val descr: String, val data: ByteArray) {
        val count: Int get() = shape.fold(1) { a, b -> a * b }

        fun floats(): FloatArray {
            require(descr == "<f4") { "expected float32, got $descr" }
            val out = FloatArray(count)
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
            return out
        }

        fun ints(): IntArray = when (descr) {
            "<i4" -> IntArray(count).also { ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(it) }
            "<i8" -> {
                val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
                IntArray(count) { b.get(it).toInt() }
            }
            else -> error("expected int32 or int64, got $descr")
        }

        /** A numpy unicode scalar or array (dtype <U n): UTF-32LE, NUL padded. */
        fun unicode(): String {
            require(descr.startsWith("<U")) { "expected a unicode array, got $descr" }
            val text = String(data, Charsets.UTF_32LE)
            return text.trimEnd('\u0000')
        }
    }

    fun read(file: File): Array = file.inputStream().buffered().use { read(it) }

    fun read(input: InputStream): Array {
        val head = input.readNBytes(10)
        require(head.size == 10 && head[0] == 0x93.toByte() && String(head, 1, 5, Charsets.US_ASCII) == "NUMPY") { "not a .npy file" }
        val major = head[6].toInt()
        var length = (head[8].toInt() and 0xff) or ((head[9].toInt() and 0xff) shl 8)
        if (major > 1) {
            val more = input.readNBytes(2)
            length = length or ((more[0].toInt() and 0xff) shl 16) or ((more[1].toInt() and 0xff) shl 24)
        }
        val header = String(input.readNBytes(length), Charsets.ISO_8859_1)
        val descr = Regex("'descr':\\s*'([^']*)'").find(header)?.groupValues?.get(1) ?: error("npy header without descr")
        require(!header.contains("'fortran_order': True")) { "Fortran-ordered .npy is not supported" }
        val shapeText = Regex("'shape':\\s*\\(([^)]*)\\)").find(header)?.groupValues?.get(1) ?: error("npy header without shape")
        val shape = shapeText.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { it.toInt() }.toIntArray()
        val width = when {
            descr.startsWith("<U") -> 4 * descr.substring(2).toInt()
            descr == "<f4" || descr == "<i4" -> 4
            descr == "<i8" || descr == "<f8" -> 8
            else -> error("unsupported npy dtype $descr")
        }
        val count = shape.fold(1) { a, b -> a * b }
        val data = input.readNBytes(count * width)
        require(data.size == count * width) { "truncated .npy file" }
        return Array(shape, descr, data)
    }

    /** An array saved by numpy.savez, read from inside the .npz zip. */
    fun readFromNpz(npz: File, name: String): Array = ZipFile(npz).use { zip ->
        val entry = zip.getEntry("$name.npy") ?: error("$npz has no $name")
        zip.getInputStream(entry).buffered().use { read(it) }
    }

    private fun header(descr: String, shape: IntArray): ByteArray {
        val dims = when (shape.size) {
            1 -> "${shape[0]},"
            else -> shape.joinToString(", ")
        }
        val sb = StringBuilder("{'descr': '$descr', 'fortran_order': False, 'shape': ($dims), }")
        // numpy pads so that the data starts on a 64-byte boundary, the header ending in '\n'.
        val total = 10 + sb.length + 1
        val pad = (64 - total % 64) % 64
        repeat(pad) { sb.append(' ') }
        sb.append('\n')
        val text = sb.toString().toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte(), 1, 0))
        out.write(text.size and 0xff)
        out.write((text.size shr 8) and 0xff)
        out.write(text)
        return out.toByteArray()
    }

    fun writeFloats(file: File, data: FloatArray, shape: IntArray) {
        require(shape.fold(1) { a, b -> a * b } == data.size) { "shape does not match the data" }
        val bytes = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(data)
        atomicWrite(file, header("<f4", shape), bytes.array())
    }

    fun writeInts(file: File, data: IntArray) {
        val bytes = ByteBuffer.allocate(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asIntBuffer().put(data)
        atomicWrite(file, header("<i4", intArrayOf(data.size)), bytes.array())
    }

    private fun atomicWrite(file: File, head: ByteArray, body: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use { it.write(head); it.write(body) }
        if (!tmp.renameTo(file)) {
            file.delete()
            require(tmp.renameTo(file)) { "cannot write $file" }
        }
    }
}
