package com.bigsend.app.net

import com.bigsend.app.compress.DeviceState

/** Exponential backoff with a cap and jitter: 5 s, 10 s, 20 s ... up to [capMs]. Pure, so it can be tested. */
class Backoff(private val baseMs: Long = 5_000, private val capMs: Long = 5 * 60_000, private val jitter: Double = 0.2, private val rnd: () -> Double = Math::random) {
    private var attempt = 0
    fun reset() { attempt = 0 }
    val attempts get() = attempt
    fun nextDelayMs(): Long {
        val raw = (baseMs.toDouble() * Math.pow(2.0, attempt.coerceAtMost(30).toDouble())).coerceAtMost(capMs.toDouble())
        attempt++
        val j = 1.0 + (rnd() * 2 - 1) * jitter
        return (raw * j).toLong().coerceIn(1, (capMs * (1 + jitter)).toLong())
    }
}

sealed interface PowerDecision {
    object Run : PowerDecision
    /** Keep going but with at most [maxWindow] chunks in flight. */
    data class Throttle(val maxWindow: Int, val reason: String) : PowerDecision
    /** Stop sending for now and look again after [retryAfterMs]. Progress is kept. */
    data class Pause(val reason: String, val retryAfterMs: Long) : PowerDecision
}

/** Battery and heat guard, plus low-end mode. Looked at before each file and while sending. */
object PowerGuard {
    fun decide(d: DeviceState): PowerDecision = decide(d.batteryPercent(), d.charging(), d.thermal(), d.lowEnd())

    fun decide(batteryPct: Int, charging: Boolean, thermal: Int, lowEnd: Boolean): PowerDecision = when {
        thermal >= 3 -> PowerDecision.Pause("The phone is very hot. Paused to let it cool down; it will continue by itself.", 60_000)
        batteryPct <= 5 && !charging -> PowerDecision.Pause("Battery is almost empty. Paused; plug in the charger and it will continue.", 5 * 60_000)
        thermal == 2 -> PowerDecision.Throttle(2, "The phone is getting warm, so BigSend is sending more gently.")
        batteryPct <= 15 && !charging -> PowerDecision.Throttle(2, "Battery is low, so BigSend is sending more gently.")
        lowEnd -> PowerDecision.Throttle(3, "Low-end mode: fewer things at once to keep this phone responsive.")
        else -> PowerDecision.Run
    }
}
