package com.bigsend.app.extras

/**
 * A local, in-memory (and optionally file-backed by the app) event log the person can share by hand when something goes wrong.
 * Nothing is sent anywhere by BigSend. [export] masks what could identify a person or a network before it is shown for sharing:
 * IP addresses, pairing codes, share keys, file and folder names, Wi-Fi names and device tokens.
 */
class FeedbackLog(private val capacity: Int = 400) {
    private val lines = ArrayDeque<String>()

    @Synchronized fun add(tag: String, message: String, atEpochMs: Long = System.currentTimeMillis()) {
        if (lines.size >= capacity) lines.removeFirst()
        lines.addLast("$atEpochMs $tag ${message.take(300)}")
    }

    @Synchronized fun raw(): List<String> = lines.toList()
    @Synchronized fun clear() = lines.clear()

    fun export(appVersion: String, device: String, androidOrOs: String): String = buildString {
        appendLine("BigSend feedback log (share it yourself; BigSend never sends it)")
        appendLine("app=$appVersion device=$device os=$androidOrOs")
        appendLine("Names, addresses and codes are hidden.")
        appendLine("----")
        raw().forEach { appendLine(redact(it)) }
    }

    companion object {
        private val ipv4 = Regex("\\b(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\b")
        private val ipv6 = Regex("\\b(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}\\b")
        private val hex64 = Regex("\\b[0-9a-fA-F]{32,}\\b")
        private val code = Regex("\\b[A-HJ-NP-Z2-9]{10}\\b")
        private val path = Regex("(?:[A-Za-z]:\\\\|/)[^\\s,;\"']+")
        private val quoted = Regex("\"[^\"]{1,200}\"|'[^']{1,200}'")
        private val kv = Regex("(?i)\\b(ssid|wifi|network|name|file|folder|token|key|code)=([^\\s,;]+)")

        fun redact(s: String): String = s
            .replace(kv) { "${it.groupValues[1]}=<hidden>" }
            .replace(quoted, "\"<hidden>\"")
            .replace(path, "<path>")
            .replace(hex64, "<hex>")
            .replace(ipv6, "<ip>")
            .replace(ipv4, "<ip>")
            .replace(code, "<code>")
    }
}
