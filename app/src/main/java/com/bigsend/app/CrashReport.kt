package com.bigsend.app

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/** Saves the stack trace of a crash so the next start can show it on screen (nothing is sent anywhere). */
object CrashReport {
    private fun file(c: Context) = File(c.applicationContext.filesDir, "last_crash.txt")

    fun install(c: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                file(c).writeText("BigSend ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nAndroid ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}, ABIs ${Build.SUPPORTED_ABIS.joinToString()}\nthread ${t.name}\n\n" + e.stackTraceToString().take(6000))
            }
            previous?.uncaughtException(t, e)
        }
    }

    fun pending(c: Context): String? = runCatching { file(c).takeIf { it.exists() }?.readText() }.getOrNull()
    fun clear(c: Context) { runCatching { file(c).delete() } }
}

class BigSendApp : Application() {
    override fun attachBaseContext(base: Context) { super.attachBaseContext(base); CrashReport.install(base) }
}
