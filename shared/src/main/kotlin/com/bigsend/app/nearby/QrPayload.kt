package com.bigsend.app.nearby

import com.bigsend.app.pairing.PairingCode
import java.net.URLDecoder
import java.net.URLEncoder

enum class Kind { WIFI_DIRECT, HOTSPOT, LAN }

/**
 * What the sender's QR carries: Wi-Fi name + password (random, NOT the pairing code), the sender's
 * addresses and port, and the one-time pairing code. Whoever can see this QR can join, so it is only
 * shown on the sender's screen and expires with the code.
 */
data class QrPayload(
    val kind: Kind, val ssid: String?, val pass: String?,
    val ips: List<String>, val port: Int, val code: String,
) {
    fun encode(): String = buildString {
        append("bigsend://join?v=1&k=").append(kind.name).append("&p=").append(port).append("&c=").append(code)
        ssid?.let { append("&s=").append(enc(it)) }
        pass?.let { append("&w=").append(enc(it)) }
        if (ips.isNotEmpty()) append("&i=").append(ips.joinToString(","))
    }

    companion object {
        private val IPV4 = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun dec(s: String) = URLDecoder.decode(s, "UTF-8")
        private fun validIp(s: String) = IPV4.matchEntire(s)?.groupValues?.drop(1)?.all { it.toInt() in 0..255 } == true

        /** QR content is untrusted input: everything is validated. Returns null if anything is off. */
        fun decode(text: String): QrPayload? = runCatching {
            if (!text.startsWith("bigsend://join?")) return null
            val q = text.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            if (q["v"] != "1") return null
            val kind = Kind.valueOf(q["k"] ?: return null)
            val port = q["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val code = PairingCode.normalize(q["c"] ?: return null) ?: return null
            val ssid = q["s"]?.let(::dec)?.takeIf { it.length in 1..32 }
            val pass = q["w"]?.let(::dec)?.takeIf { it.length in 8..63 }
            val ips = q["i"]?.split(',')?.filter { it.isNotEmpty() } ?: emptyList()
            if (ips.size > 8 || !ips.all(::validIp)) return null
            if (kind != Kind.LAN && (ssid == null || pass == null)) return null
            QrPayload(kind, ssid, pass, ips, port, code)
        }.getOrNull()
    }
}
