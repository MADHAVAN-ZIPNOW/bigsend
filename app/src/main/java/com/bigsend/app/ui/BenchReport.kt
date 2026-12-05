package com.bigsend.app.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.bigsend.app.compress.*
import com.bigsend.app.engine.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random

/** The benchmark and self-test results live in ONE plain text file on this phone. Nothing is uploaded; the user may share it. */
object BenchReport {
    private fun file(ctx: Context) = File(ctx.filesDir, "benchmarks/bigsend-benchmark.txt").also { it.parentFile!!.mkdirs() }

    fun append(ctx: Context, text: String) { file(ctx).appendText(text + "\n") }
    fun read(ctx: Context): String = file(ctx).takeIf { it.exists() }?.readText() ?: ""
    fun clear(ctx: Context) { file(ctx).delete() }

    fun header(ctx: Context, link: String): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        return "=== BigSend benchmark $stamp ===\nPhone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ABI ${Build.SUPPORTED_ABIS.firstOrNull()}\nLink: $link"
    }

    fun shareIntent(ctx: Context): Intent? {
        val f = file(ctx).takeIf { it.exists() } ?: return null
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        return Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share benchmark report")
    }
}

/**
 * Checks on THIS phone that the native JPEG XL library and zstd really work: bit-exact round trip of a baseline and a
 * progressive JPEG, a truncated JPEG falling back, and a zstd round trip. Real libjxl can't run in the PC unit tests.
 */
object SelfTest {
    suspend fun run(ctx: Context): String = withContext(Dispatchers.Default) {
        val out = StringBuilder()
        fun line(s: String) { out.append(s).append('\n') }
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHex()
        line("JPEG XL library: " + if (JxlNative.available) "loaded" else "NOT available on this phone (JPEG photos will be sent as-is)")
        var pass = true
        for (name in listOf("baseline", "progressive")) {
            val jpeg = ctx.assets.open("selftest/$name.jpg").use { it.readBytes() }
            if (!JxlNative.available) { line("$name JPEG: skipped (no library)"); continue }
            val t0 = System.nanoTime()
            val r = runCatching { JxlTransport.prepare(jpeg, JxlNative) }.getOrNull()
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (r == null) { line("$name JPEG: FAILED (could not recompress, or round trip not identical)"); pass = false; continue }
            val back = JxlNative.decode(r.payload, jpeg.size, JxlLimits.MAX_PIXELS)
            val same = back != null && sha(back) == sha(jpeg)
            if (!same) pass = false
            line("$name JPEG: ${jpeg.size} -> ${r.payload.size} bytes (%.1f%% smaller), %s, encode+verify %d ms".format(r.saving * 100, if (same) "bit-exact" else "NOT identical", ms))
            val cut = jpeg.copyOf(jpeg.size - 200)
            val fallback = runCatching { JxlTransport.prepare(cut, JxlNative) }.getOrNull() == null
            if (!fallback) pass = false
            line("  truncated copy: " + if (fallback) "refused, would be sent as-is (correct)" else "WRONGLY accepted")
        }
        val text = ByteArray(1 shl 20).also { b -> val w = "alpha bravo charlie delta echo foxtrot ".toByteArray(); for (i in b.indices) b[i] = w[i % w.size] }
        val z = ZstdCodec.compress(text, 0, 256 * 1024, 3)
        val zok = ZstdCodec.decompressExact(z, 256 * 1024).contentEquals(text.copyOf(256 * 1024))
        line("zstd: 256 KB text -> ${z.size} bytes, round trip " + if (zok) "ok" else "FAILED"); if (!zok) pass = false
        val rnd = ByteArray(256 * 1024).also { Random(1).nextBytes(it) }
        val rz = ZstdCodec.compress(rnd, 0, rnd.size, 3)
        line("random data: ${rnd.size} -> ${rz.size} bytes (not compressible, would be sent as-is)")
        line(if (pass) "RESULT: all checks passed" else "RESULT: SOMETHING FAILED, do not rely on compression on this phone")
        out.toString()
    }
}
