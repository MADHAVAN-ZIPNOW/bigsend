package com.bigsend.app.compress

import java.io.File
import java.io.IOException

/** Lossless JPEG recompression. The real one is [JxlNative]; tests can supply a fake. */
interface JpegRecompressor {
    val available: Boolean
    /** .jxl bytes, or null if this JPEG can't be recompressed exactly. */
    fun encode(jpeg: ByteArray): ByteArray?
    /** The original JPEG, or null on any problem. Must never produce more than [maxOut] bytes. */
    fun decode(jxl: ByteArray, maxOut: Int, maxPixels: Long): ByteArray?
}

object JxlLimits {
    const val MAX_ORIGINAL = 64 * 1024 * 1024      // bigger JPEGs are sent as-is (the whole file is held in memory)
    const val MAX_PIXELS = 100_000_000L            // 100 megapixels
    const val MIN_SAVING = 0.05                    // below 5% the JXL step isn't worth it
    const val MAX_RATIO = 6.0                      // a hostile "photo" claiming a bigger ratio is refused
}

class JxlResult(val payload: ByteArray, val saving: Double)

/**
 * Whole-file JPEG XL step. The compressed file becomes the transfer's payload: it is chunked, hashed and
 * resumed on its own, and the ORIGINAL file's SHA-256 is checked again after the receiver rebuilds the JPEG.
 */
object JxlTransport {
    /** Null means "send the original unchanged". The round trip is verified here, BEFORE anything is sent. */
    fun prepare(original: ByteArray, rc: JpegRecompressor): JxlResult? {
        if (!rc.available || original.size > JxlLimits.MAX_ORIGINAL) return null
        val jxl = runCatching { rc.encode(original) }.getOrNull() ?: return null
        if (jxl.size >= original.size * (1 - JxlLimits.MIN_SAVING)) return null
        val back = runCatching { rc.decode(jxl, original.size, JxlLimits.MAX_PIXELS) }.getOrNull() ?: return null
        if (back.size != original.size || sha256Hex(back) != sha256Hex(original)) return null
        return JxlResult(jxl, 1.0 - jxl.size.toDouble() / original.size)
    }

    /**
     * Receiver: payload file -> original JPEG file. Output is capped at the declared original size and the
     * result must match the declared SHA-256 or it is deleted and an error is thrown (a changed file is never kept).
     */
    fun reconstruct(payload: File, out: File, expectedSize: Long, expectedSha: String, rc: JpegRecompressor): File {
        if (!rc.available) throw IOException("This phone can't unpack compressed photos")
        if (expectedSize !in 1..JxlLimits.MAX_ORIGINAL.toLong()) throw IOException("bad original size")
        if (payload.length() > JxlLimits.MAX_ORIGINAL) throw IOException("payload too large")
        val jpeg = rc.decode(payload.readBytes(), expectedSize.toInt(), JxlLimits.MAX_PIXELS)
            ?: throw IOException("The compressed photo could not be unpacked")
        if (jpeg.size.toLong() != expectedSize || !sha256Hex(jpeg).equals(expectedSha, ignoreCase = true)) {
            throw IOException("The unpacked photo did not match the original")
        }
        out.writeBytes(jpeg)
        return out
    }
}
