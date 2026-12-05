package com.bigsend.app.net

/** How the sender is allowed to behave. [window] = chunks in flight at once (1..8). */
data class SendTuning(
    val initialWindow: Int = 4,
    val minWindow: Int = 1,
    val maxWindow: Int = 8,
    val adaptive: Boolean = true,
    /** Plain bytes per record. Must be one of [RECORD_SIZES]; announced in the offer and authenticated. */
    val recordSize: Int = 256 * 1024,
) {
    init {
        require(minWindow in 1..8 && maxWindow in minWindow..8) { "window range must be within 1..8" }
        require(recordSize in RECORD_SIZES) { "bad record size" }
    }
    val startWindow get() = initialWindow.coerceIn(minWindow, maxWindow)
    companion object {
        val RECORD_SIZES = setOf(64 * 1024, 128 * 1024, 256 * 1024, 512 * 1024)
        /** Baseline for benchmarks: one chunk at a time, no adaptation. */
        fun baseline(recordSize: Int = 256 * 1024) = SendTuning(1, 1, 1, false, recordSize)
    }
}

/**
 * Chooses how many chunks to keep in flight. Works on measured throughput (bytes acknowledged per second) and
 * chunk round-trip time; pure logic with an injectable clock so it is unit-tested without a network.
 *   - every epoch (a few chunks or ~1.5 s) it compares throughput with the previous epoch;
 *   - if more parallelism helped by >= 5%, it adds one; if the last increase did not help, it steps back and holds;
 *   - on any error or stall it halves the window (floor = minWindow) and waits a few epochs before probing again;
 *   - if round-trip time balloons (queueing), it backs off by one.
 */
class AdaptiveController(private val tuning: SendTuning) {
    @Volatile var window: Int = tuning.startWindow; private set
    @Volatile var errors = 0; private set
    private var epochStart = -1L
    private var epochBytes = 0L
    private var epochAcks = 0
    private var lastThroughput = 0.0
    private var lastMove = 0                 // +1 increased, -1 decreased, 0 none
    private var hold = 0
    private var rttMin = Long.MAX_VALUE
    private var rttSum = 0L

    /** Bytes/second of the most recent finished epoch (0 until there is one). */
    @Volatile var throughputBps = 0.0; private set

    /** A chunk was acknowledged: [bytes] original-chunk bytes, [rttNanos] time from first record sent to ACK. */
    @Synchronized fun onAck(bytes: Long, rttNanos: Long, now: Long) {
        if (epochStart < 0) epochStart = now
        epochBytes += bytes; epochAcks++
        if (rttNanos > 0) { rttMin = minOf(rttMin, rttNanos); rttSum += rttNanos }
        val elapsed = now - epochStart
        if (epochAcks >= maxOf(4, window * 2) || elapsed >= 1_500_000_000L) endEpoch(elapsed, now)
    }

    /** Resend request, timeout, stalled link: shrink right away. */
    @Synchronized fun onError() {
        errors++
        if (!tuning.adaptive) return
        window = maxOf(tuning.minWindow, window / 2)
        hold = 4; lastThroughput = 0.0; lastMove = 0
        resetEpoch(-1)
    }

    private fun resetEpoch(now: Long) { epochStart = now; epochBytes = 0; epochAcks = 0; rttSum = 0 }

    private fun endEpoch(elapsed: Long, now: Long) {
        val thr = if (elapsed > 0) epochBytes * 1e9 / elapsed else 0.0
        val avgRtt = if (epochAcks > 0) rttSum / epochAcks else 0L
        throughputBps = thr
        resetEpoch(now)
        if (!tuning.adaptive) return
        if (hold > 0) { hold--; lastThroughput = thr; lastMove = 0; return }
        // queueing delay: round trips much longer than the best seen means more in flight only adds waiting
        if (rttMin != Long.MAX_VALUE && avgRtt > rttMin * 4 && window > tuning.minWindow && lastMove >= 0) {
            window--; lastMove = -1; lastThroughput = thr; return
        }
        when {
            // first look after start/error, or after resting: probe one more chunk in flight
            lastThroughput == 0.0 || lastMove == 0 ->
                if (window < tuning.maxWindow) { window++; lastMove = 1 } else lastMove = 0
            lastMove == 1 && thr < lastThroughput * 1.05 -> {     // the extra chunk didn't help: undo it, rest a while
                window = maxOf(tuning.minWindow, window - 1); lastMove = -1; hold = 3
            }
            lastMove == 1 -> if (window < tuning.maxWindow) window++ else lastMove = 0   // it helped: keep climbing
            else -> lastMove = 0
        }
        lastThroughput = thr
    }
}

/** What kind of connection the data travels over. Starting settings come from [LinkProfiles]. */
enum class LinkType(val label: String) {
    WIFI_5GHZ("Wi-Fi 5 GHz"), WIFI_24GHZ("Wi-Fi 2.4 GHz"), HOTSPOT("Phone hotspot"),
    WIFI_DIRECT("Wi-Fi Direct"), MOBILE("Mobile data"), ETHERNET("Ethernet"), UNKNOWN("Unknown link")
}

data class LinkProfile(
    val type: LinkType, val window: Int, val recordSize: Int,
    /** Rough real-world speed in MB/s, used for estimates until a real measurement exists. */
    val typicalMBps: Double,
    /** Plain-language note shown when this link is slow, or null. */
    val hint: String?,
)

object LinkProfiles {
    fun forType(t: LinkType): LinkProfile = when (t) {
        LinkType.WIFI_5GHZ -> LinkProfile(t, 4, 256 * 1024, 30.0, null)
        LinkType.WIFI_24GHZ -> LinkProfile(t, 3, 128 * 1024, 5.0,
            "This Wi-Fi is 2.4 GHz, which is slow for big files. Switch both phones to the 5 GHz network (often named …-5G) or use Wi-Fi Direct for much more speed.")
        LinkType.HOTSPOT -> LinkProfile(t, 3, 128 * 1024, 8.0,
            "Phone hotspots are often slower than a router. If it is slow, check the hotspot is set to 5 GHz in the hotspot settings.")
        LinkType.WIFI_DIRECT -> LinkProfile(t, 4, 256 * 1024, 25.0, null)
        LinkType.MOBILE -> LinkProfile(t, 6, 128 * 1024, 3.0,
            "Mobile data is slower than Wi-Fi and may cost money. Prefer Wi-Fi for big files.")
        LinkType.ETHERNET -> LinkProfile(t, 4, 256 * 1024, 60.0, null)
        LinkType.UNKNOWN -> LinkProfile(t, 4, 256 * 1024, 10.0, null)
    }
}

/** Detected connection facts. [metered] = the phone's own "network cost" flag (mobile data, or a metered Wi-Fi). */
data class LinkInfo(val type: LinkType, val metered: Boolean, val wifiMhz: Int = 0, val linkMbps: Int = 0) {
    val profile get() = LinkProfiles.forType(type)
}
