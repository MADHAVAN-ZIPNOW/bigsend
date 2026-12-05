package com.bigsend.app.net

import com.bigsend.app.nearby.Kind

enum class Transport { WIFI, MOBILE, ETHERNET, LOCAL_DIRECT, UNKNOWN }

/** What the phone says about the network the bytes would use. */
data class NetState(val transport: Transport, val metered: Boolean, val roaming: Boolean = false, val systemDataSaver: Boolean = false) {
    /** Could this transfer cost the user money? A phone-to-phone local link never does. */
    val costsData get() = transport != Transport.LOCAL_DIRECT && (metered || transport == Transport.MOBILE || roaming)
}

sealed interface NetDecision {
    object Go : NetDecision
    /** Show [message] and let the user choose "Send anyway". */
    data class Ask(val message: String) : NetDecision
    data class Block(val message: String) : NetDecision
}

/** Phase 6 network awareness: metered, roaming, Android Data Saver, "Wi-Fi only", and confirmation before big sends on mobile data. */
object NetPolicy {
    const val ASK_ABOVE = 20L * 1024 * 1024
    const val ROAMING_ASK_ABOVE = 1L * 1024 * 1024
    const val DATA_SAVER_ASK_ABOVE = 5L * 1024 * 1024

    fun decide(n: NetState, bytes: Long, wifiOnly: Boolean, askBeforeMobile: Boolean, appDataSaver: Boolean = false, confirmed: Boolean = false, human: (Long) -> String = { "$it bytes" }): NetDecision {
        if (!n.costsData) return NetDecision.Go
        if (wifiOnly) return NetDecision.Block("Wi-Fi only is switched on, and this connection can cost data. Nothing was sent.")
        if (confirmed) return NetDecision.Go
        if (n.roaming && bytes > ROAMING_ASK_ABOVE) return NetDecision.Ask("You are roaming, which can be expensive. About ${human(bytes)} will be sent. Send anyway?")
        if ((n.systemDataSaver || appDataSaver) && bytes > DATA_SAVER_ASK_ABOVE)
            return NetDecision.Ask("Data Saver is on and this connection can cost data. About ${human(bytes)} will be sent. Send anyway?")
        if (askBeforeMobile && bytes > ASK_ABOVE)
            return NetDecision.Ask("This connection can cost money (mobile data or metered). About ${human(bytes)} will be sent. Send anyway?")
        return NetDecision.Go
    }
}

/** Data used per month, split by what it cost. Kept as a small string in settings; resets when the month changes. */
data class DataUsage(val month: String = "", val mobile: Long = 0, val wifi: Long = 0, val local: Long = 0) {
    fun add(n: NetState, bytes: Long, monthNow: String): DataUsage {
        val base = if (month == monthNow) this else DataUsage(monthNow)
        return when {
            n.transport == Transport.LOCAL_DIRECT -> base.copy(local = base.local + bytes)
            n.costsData -> base.copy(mobile = base.mobile + bytes)
            else -> base.copy(wifi = base.wifi + bytes)
        }
    }
    fun encode() = "$month|$mobile|$wifi|$local"
    companion object {
        fun decode(s: String): DataUsage = runCatching {
            val p = s.split('|'); if (p.size != 4) return DataUsage()
            DataUsage(p[0], p[1].toLong().coerceAtLeast(0), p[2].toLong().coerceAtLeast(0), p[3].toLong().coerceAtLeast(0))
        }.getOrDefault(DataUsage())
        fun monthOf(epochMs: Long): String { val c = java.util.Calendar.getInstance().apply { timeInMillis = epochMs }; return "%04d%02d".format(c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH) + 1) }
    }
}

// ---------------------------------------------------------------- role-neutral connection planning

/** What one phone/computer can do for a local connection. Probed at run time on Android (see AndroidCaps). */
data class DeviceCaps(
    val name: String,
    /** Can host a local-only hotspot (Android 8+). */
    val canHostHotspot: Boolean = true,
    /** Can be a Wi-Fi client and run a hotspot at once (so it keeps its own Wi-Fi/internet while hosting). */
    val staApConcurrency: Boolean = false,
    /** Can join a hotspot with WifiNetworkSpecifier without a global Wi-Fi switch (Android 10+). */
    val canJoinLocalOnly: Boolean = true,
    val wifiDirect: Boolean = true,
    /** Is on a normal Wi-Fi network right now. */
    val onWifi: Boolean = false,
    /** Name of the Wi-Fi network it is on (never sent anywhere; only compared on the two devices). */
    val wifiId: String? = null,
)

enum class PathKind { SHARED_ROUTER, HOST_HOTSPOT, WIFI_DIRECT }

data class PathChoice(val kind: PathKind, val host: String?, val why: String)
data class PathPlan(val steps: List<PathChoice>, val explanation: String)

/**
 * Either device can host or join. Decides the order to try and explains it in plain words. This is a pure decision so it
 * can be tested; the real radio calls (hotspot, WifiNetworkSpecifier, Wi-Fi Direct) are in the nearby package and still
 * need real devices.
 */
object ConnectionPlanner {
    fun plan(a: DeviceCaps, b: DeviceCaps, routerBlocksDeviceToDevice: Boolean = false, preferHost: String? = null): PathPlan {
        val steps = mutableListOf<PathChoice>()
        val sameWifi = a.onWifi && b.onWifi && a.wifiId != null && a.wifiId == b.wifiId
        if (sameWifi && !routerBlocksDeviceToDevice)
            steps += PathChoice(PathKind.SHARED_ROUTER, null, "You are both on the same Wi-Fi, so no extra setup is needed.")
        // Who should host: a device that can host AND keep its own Wi-Fi (STA+AP) loses nothing; then whoever can host; ties go to preferHost, then a.
        val hosts = listOf(a, b).filter { it.canHostHotspot }
        val joinerOk = { h: DeviceCaps -> (if (h === a) b else a).canJoinLocalOnly }
        val ranked = hosts.filter(joinerOk).sortedWith(compareByDescending<DeviceCaps> { it.staApConcurrency }.thenByDescending { it.name == preferHost })
        ranked.firstOrNull()?.let { h ->
            steps += PathChoice(PathKind.HOST_HOTSPOT, h.name, if (h.staApConcurrency) "${h.name} can host a private hotspot and stay on its own Wi-Fi at the same time."
                else "${h.name} will host a private hotspot; its own Wi-Fi may pause during the transfer.")
        }
        if (a.wifiDirect && b.wifiDirect) steps += PathChoice(PathKind.WIFI_DIRECT, ranked.firstOrNull()?.name ?: a.name, "Wi-Fi Direct is the fallback if the hotspot cannot start.")
        val text = when {
            steps.isEmpty() -> "These two devices cannot connect directly. Put both on the same Wi-Fi, or turn on a hotspot on one and join it from the other."
            sameWifi && routerBlocksDeviceToDevice && steps.firstOrNull()?.kind != PathKind.SHARED_ROUTER ->
                "Your Wi-Fi blocks devices from talking to each other (common on guest networks), so BigSend will make its own private link. " + steps.first().why
            else -> steps.first().why + (if (steps.size > 1) " If that fails, BigSend tries: " + steps.drop(1).joinToString(", ") { it.kind.label() } + "." else "")
        }
        return PathPlan(steps, text)
    }
    private fun PathKind.label() = when (this) { PathKind.SHARED_ROUTER -> "your shared Wi-Fi"; PathKind.HOST_HOTSPOT -> "a private hotspot"; PathKind.WIFI_DIRECT -> "Wi-Fi Direct" }

    /** Maps the path to what the QR/join code in the nearby package understands. */
    fun toKind(p: PathKind): Kind = when (p) { PathKind.SHARED_ROUTER -> Kind.LAN; PathKind.HOST_HOTSPOT -> Kind.HOTSPOT; PathKind.WIFI_DIRECT -> Kind.WIFI_DIRECT }
}
