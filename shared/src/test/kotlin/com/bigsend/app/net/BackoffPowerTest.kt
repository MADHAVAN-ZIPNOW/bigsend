package com.bigsend.app.net

import org.junit.Assert.*
import org.junit.Test

class BackoffPowerTest {
    @Test fun backoffDoublesThenCaps() {
        val b = Backoff(1_000, 8_000, jitter = 0.0)
        assertEquals(listOf(1000L, 2000, 4000, 8000, 8000, 8000), List(6) { b.nextDelayMs() })
        b.reset(); assertEquals(1000L, b.nextDelayMs())
    }
    @Test fun jitterStaysInsideTheBand() {
        repeat(200) { val d = Backoff(1_000, 8_000, 0.2).nextDelayMs(); assertTrue(d in 800..1200) }
        val big = Backoff(1_000, 8_000, 0.2); repeat(60) { assertTrue(big.nextDelayMs() <= 9_600) }
    }
    @Test fun veryHotPhonePausesAndCools() = assertTrue(PowerGuard.decide(80, true, 3, false) is PowerDecision.Pause)
    @Test fun emptyBatteryPausesUnlessCharging() {
        assertTrue(PowerGuard.decide(4, false, 0, false) is PowerDecision.Pause)
        assertEquals(PowerDecision.Run, PowerGuard.decide(4, true, 0, false))
    }
    @Test fun warmOrLowBatteryThrottles() {
        assertEquals(2, (PowerGuard.decide(80, false, 2, false) as PowerDecision.Throttle).maxWindow)
        assertEquals(2, (PowerGuard.decide(12, false, 0, false) as PowerDecision.Throttle).maxWindow)
        assertEquals(PowerDecision.Run, PowerGuard.decide(12, true, 0, false))
    }
    @Test fun lowEndModeThrottlesToThree() = assertEquals(3, (PowerGuard.decide(90, true, 0, true) as PowerDecision.Throttle).maxWindow)
    @Test fun healthyPhoneRunsFreely() = assertEquals(PowerDecision.Run, PowerGuard.decide(90, true, 0, false))
}
