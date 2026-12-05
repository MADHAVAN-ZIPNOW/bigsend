package com.bigsend.app.compress

/** What the phone is doing right now. Android implementation in ui/AndroidDeviceState.kt. */
interface DeviceState {
    fun batteryPercent(): Int
    fun charging(): Boolean
    /** 0 = normal, 1 = light, 2 = moderate, 3 = severe or worse (PowerManager thermal status). */
    fun thermal(): Int
    fun lowEnd(): Boolean
}

object CoolDevice : DeviceState {
    override fun batteryPercent() = 100
    override fun charging() = true
    override fun thermal() = 0
    override fun lowEnd() = false
}

/** Running estimate of link speed in MB/s, updated from real chunk timings. */
class LinkEstimate(initialMBps: Double) {
    @Volatile var mbps = initialMBps; private set
    fun observe(bytes: Long, nanos: Long) {
        if (bytes <= 0 || nanos <= 0) return
        val sample = bytes / 1e6 / (nanos / 1e9)
        mbps = 0.7 * mbps + 0.3 * sample
    }
}

/** When to compress, and how hard. Pure logic so it is unit-testable. */
class CompressionPolicy(private val device: DeviceState = CoolDevice) {
    fun probeLevel() = if (device.lowEnd()) 1 else 3

    /** Skip compression if compressing the whole file would take longer than the sending time it saves. */
    fun worthIt(sizeBytes: Long, compressMBps: Double, ratio: Double, linkMBps: Double): Boolean {
        if (compressMBps <= 0 || linkMBps <= 0) return false
        val compressSeconds = sizeBytes / 1e6 / compressMBps
        val savedSeconds = sizeBytes * (1 - ratio) / 1e6 / linkMBps
        return compressSeconds <= savedSeconds
    }

    /** Highest zstd level that still keeps up with the link. Level 3 speed is [compressMBpsL3]. */
    fun levelFor(compressMBpsL3: Double, ratio: Double, linkMBps: Double): Int {
        if (device.lowEnd()) return 1
        val needed = linkMBps / ratio.coerceAtLeast(0.05)          // input rate that keeps the link busy
        // rough zstd speed relative to level 3: L1 1.5x, L3 1x, L6 0.4x, L9 0.2x
        for ((level, rel) in listOf(9 to 0.2, 6 to 0.4, 3 to 1.0)) if (compressMBpsL3 * rel >= needed * 1.5) return level
        return if (compressMBpsL3 * 1.0 >= needed) 3 else 1
    }

    /** Called before each chunk. null = pause compression for this chunk (too hot / battery nearly empty). */
    fun throttle(level: Int): Int? {
        val t = device.thermal(); val low = device.batteryPercent() <= 15 && !device.charging()
        return when {
            t >= 3 || (device.batteryPercent() <= 7 && !device.charging()) -> null
            t == 2 || low || device.lowEnd() -> minOf(level, 1)
            t == 1 -> minOf(level, 3)
            else -> level
        }
    }
}
