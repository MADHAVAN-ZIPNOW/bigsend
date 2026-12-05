package com.bigsend.app.extras

import com.bigsend.app.net.NetState
import com.bigsend.app.net.Transport

/** A send the person asked to run later (for example overnight on home Wi-Fi). Stored locally; nothing is sent anywhere until it runs. */
data class ScheduledSend(
    val id: String, val paths: List<String>, val atEpochMs: Long,
    val wifiOnly: Boolean = true, val onlyWhileCharging: Boolean = false,
    /** Chosen receiver, by the label shown on this phone. The pairing still needs the receiver to be there and approve. */
    val receiverLabel: String? = null,
)

data class DeviceNow(val net: NetState, val charging: Boolean, val batteryPercent: Int, val lowPowerMode: Boolean = false)

sealed interface RunDecision {
    object RunNow : RunDecision
    /** Not now; look again at [retryAtEpochMs] (or when conditions change). [reason] is shown in the schedule list. */
    data class Wait(val reason: String, val retryAtEpochMs: Long) : RunDecision
}

object Scheduler {
    const val RECHECK_MS = 15 * 60_000L
    const val MIN_BATTERY = 20
    /** A schedule more than this late is shown as missed instead of silently running at a surprising time. */
    const val MISSED_AFTER_MS = 12 * 3_600_000L

    fun due(s: ScheduledSend, now: Long) = now >= s.atEpochMs
    fun missed(s: ScheduledSend, now: Long) = now - s.atEpochMs > MISSED_AFTER_MS

    fun decide(s: ScheduledSend, now: Long, d: DeviceNow): RunDecision {
        if (now < s.atEpochMs) return RunDecision.Wait("Waiting for the chosen time.", s.atEpochMs)
        if (s.wifiOnly && (d.net.transport != Transport.WIFI || d.net.metered))
            return RunDecision.Wait("Waiting for an unmetered Wi-Fi connection.", now + RECHECK_MS)
        if (s.onlyWhileCharging && !d.charging) return RunDecision.Wait("Waiting for the phone to be charging.", now + RECHECK_MS)
        if (!d.charging && (d.batteryPercent < MIN_BATTERY || d.lowPowerMode))
            return RunDecision.Wait("Battery is low; waiting until it is charging.", now + RECHECK_MS)
        return RunDecision.RunNow
    }

    /** Next schedule that should be looked at, ignoring ones that are missed. */
    fun next(list: List<ScheduledSend>, now: Long): ScheduledSend? = list.filter { !missed(it, now) }.minByOrNull { it.atEpochMs }
}
