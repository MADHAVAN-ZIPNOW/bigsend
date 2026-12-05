package com.bigsend.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class UpdateInfo(val versionCode: Int, val versionName: String, val apkUrl: String, val sha256: String, val notes: String)

/**
 * In-app updates from a static version.json. Nothing is sent except a plain GET for that file.
 * Android itself refuses to install an APK that isn't signed with the same key as the installed app,
 * and we also check the SHA-256 listed in version.json before offering to install.
 */
object Updater {
    private val HEX = Regex("^[0-9a-fA-F]{64}$")

    /** Untrusted input: https only, hash must be well-formed. Returns null if anything is off. */
    fun parse(text: String): UpdateInfo? = runCatching {
        val j = JSONObject(text)
        val apk = j.getString("apkUrl")
        val sha = j.getString("sha256")
        if (!apk.startsWith("https://") || !HEX.matches(sha)) return null
        UpdateInfo(j.getInt("versionCode"), j.optString("versionName", "").take(40), apk, sha.lowercase(), j.optString("notes", "").take(600))
    }.getOrNull()

    /** Reads at most [max] bytes (works on every Android version). */
    internal fun readUpTo(ins: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
        while (out.size() < max) { val r = ins.read(buf, 0, minOf(buf.size, max - out.size())); if (r < 0) break; out.write(buf, 0, r) }
        return out.toByteArray()
    }

    /** @return the update if one newer than [currentCode] exists, else null. Throws IOException if offline. */
    suspend fun check(url: String, currentCode: Int): UpdateInfo? = withContext(Dispatchers.IO) {
        require(url.startsWith("https://")) { "update address must be https" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000; c.readTimeout = 8_000; c.useCaches = false
        try {
            if (c.responseCode != 200) throw IOException("update server answered ${c.responseCode}")
            val text = c.inputStream.use { readUpTo(it, 64 * 1024).toString(Charsets.UTF_8) }   // not readNBytes: that needs Java 11, missing on Android 10 and 11
            parse(text)?.takeIf { it.versionCode > currentCode }
        } finally { c.disconnect() }
    }

    /** Downloads to the app cache, hashing as it goes. Deletes the file and throws if the hash doesn't match. */
    suspend fun download(ctx: Context, info: UpdateInfo, onProgress: (Long, Long) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(ctx.cacheDir, "updates").also { it.mkdirs(); it.listFiles()?.forEach(File::delete) }
        val out = File(dir, "BigSend-${info.versionCode}.apk")
        val c = URL(info.apkUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        try {
            if (c.responseCode != 200) throw IOException("download failed (${c.responseCode})")
            val total = c.contentLengthLong
            val md = MessageDigest.getInstance("SHA-256")
            var done = 0L; var lastReport = 0L
            c.inputStream.use { ins -> out.outputStream().use { os ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val n = ins.read(buf); if (n < 0) break
                    os.write(buf, 0, n); md.update(buf, 0, n); done += n
                    if (done - lastReport > 256 * 1024) { lastReport = done; onProgress(done, total) }
                }
            } }
            onProgress(done, total)
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (got != info.sha256) { out.delete(); throw IOException("The download was damaged. Try again.") }
            out
        } catch (e: Exception) { out.delete(); throw e } finally { c.disconnect() }
    }

    /** Opens Android's installer. The first time, Android asks you to allow BigSend to install apps. */
    fun install(ctx: Context, apk: File) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
