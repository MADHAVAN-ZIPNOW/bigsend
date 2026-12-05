package com.bigsend.app.compress

import com.github.luben.zstd.Zstd
import java.io.IOException
import java.security.MessageDigest

/** How a record (or a whole transfer) is encoded. Part of the authenticated data, so it can't be changed in transit. */
enum class CMode(val id: Int) {
    STORE(0), ZSTD(1), JXL_JPEG(2);
    companion object { fun of(id: Int) = entries.firstOrNull { it.id == id } }
}

object ZstdCodec {
    fun compress(src: ByteArray, off: Int, len: Int, level: Int): ByteArray {
        val dst = ByteArray(Zstd.compressBound(len.toLong()).toInt())
        val n = Zstd.compressByteArray(dst, 0, dst.size, src, off, len, level)
        if (Zstd.isError(n)) throw IOException("zstd: ${Zstd.getErrorName(n)}")
        return dst.copyOf(n.toInt())
    }

    /**
     * Decompression-bomb safe: the frame must DECLARE exactly [expected] bytes (checked before any big
     * allocation), and the output must be exactly that long. Frames without a declared size are refused.
     */
    fun decompressExact(src: ByteArray, expected: Int): ByteArray {
        require(expected in 1..(1 shl 22)) { "unreasonable expected size" }
        val declared = Zstd.decompressedSize(src)
        if (declared != expected.toLong()) throw IOException("compressed record declares $declared bytes, expected $expected")
        val out = ByteArray(expected)
        val n = Zstd.decompressByteArray(out, 0, expected, src, 0, src.size)
        if (Zstd.isError(n) || n != expected.toLong()) throw IOException("compressed record is damaged")
        return out
    }
}

fun sha256Hex(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
