package com.bigsend.desktop

import java.io.File
import java.util.Properties

/** A few settings in a plain text file in the user's profile. Nothing is sent anywhere. */
class DesktopSettings(private val file: File = defaultFile()) {
    private val p = Properties().also { if (file.exists()) runCatching { file.inputStream().use(it::load) } }

    var receiveDir: File
        get() = File(p.getProperty("receiveDir") ?: File(System.getProperty("user.home"), "Downloads/BigSend").path)
        set(v) { p.setProperty("receiveDir", v.path); save() }
    var compression: Boolean
        get() = p.getProperty("compression", "true") == "true"
        set(v) { p.setProperty("compression", v.toString()); save() }
    var minimizeToTray: Boolean
        get() = p.getProperty("minimizeToTray", "true") == "true"
        set(v) { p.setProperty("minimizeToTray", v.toString()); save() }

    val dataDir: File get() = file.parentFile
    private fun save() { file.parentFile.mkdirs(); file.outputStream().use { p.store(it, "BigSend settings") } }

    companion object {
        fun defaultFile(): File {
            val base = System.getenv("APPDATA")?.let(::File) ?: File(System.getProperty("user.home"), ".config")
            return File(base, "BigSend/settings.properties")
        }
    }
}
