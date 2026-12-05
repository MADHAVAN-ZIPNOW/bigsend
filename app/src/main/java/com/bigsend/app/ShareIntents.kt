package com.bigsend.app

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build

/** Android share sheet ("Share → BigSend"): turns a SEND / SEND_MULTIPLE intent into the list of content Uris to queue. */
object ShareIntents {
    const val MAX = 500

    fun uris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val out = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> stream(intent)?.let { out += it }
            Intent.ACTION_SEND_MULTIPLE -> streams(intent).forEach { out += it }
            else -> return emptyList()
        }
        intent.clipData?.let { cd: ClipData -> for (i in 0 until cd.itemCount) cd.getItemAt(i).uri?.let { out += it } }
        // Only content:// (a file another app chose to share with us). file:// and anything else are refused: they would let a
        // hostile app point BigSend at private files.
        return out.filter { it.scheme == "content" }.take(MAX)
    }

    @Suppress("DEPRECATION")
    private fun stream(i: Intent): Uri? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri

    @Suppress("DEPRECATION")
    private fun streams(i: Intent): List<Uri> = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()
}
