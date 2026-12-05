package com.bigsend.app.net

import org.junit.Assert.*
import org.junit.Test

class NetPolicyTest {
    private val wifi = NetState(Transport.WIFI, false)
    private val mobile = NetState(Transport.MOBILE, true)
    private val MB = 1024L * 1024

    @Test fun freeWifiAlwaysGoes() = assertEquals(NetDecision.Go, NetPolicy.decide(wifi, 5000 * MB, wifiOnly = true, askBeforeMobile = true))
    @Test fun localPhoneToPhoneLinkNeverCountsAsMobileEvenIfWifiOnly() =
        assertEquals(NetDecision.Go, NetPolicy.decide(NetState(Transport.LOCAL_DIRECT, metered = true, roaming = true), 900 * MB, true, true))
    @Test fun wifiOnlyBlocksMobile() = assertTrue(NetPolicy.decide(mobile, MB, true, true) is NetDecision.Block)
    @Test fun bigSendOnMobileAsksSmallOneDoesNot() {
        assertTrue(NetPolicy.decide(mobile, 100 * MB, false, true) is NetDecision.Ask)
        assertEquals(NetDecision.Go, NetPolicy.decide(mobile, 5 * MB, false, true))
        assertEquals(NetDecision.Go, NetPolicy.decide(mobile, 100 * MB, false, askBeforeMobile = false))
    }
    @Test fun roamingAsksEvenForSmallFilesUnlessConfirmed() {
        val r = mobile.copy(roaming = true)
        assertTrue(NetPolicy.decide(r, 3 * MB, false, askBeforeMobile = false) is NetDecision.Ask)
        assertEquals(NetDecision.Go, NetPolicy.decide(r, 3 * MB, false, false, confirmed = true))
    }
    @Test fun wifiOnlyBeatsConfirmation() = assertTrue(NetPolicy.decide(mobile, MB, true, true, confirmed = true) is NetDecision.Block)
    @Test fun dataSaverAsksAbove5MB() {
        val s = mobile.copy(systemDataSaver = true)
        assertTrue(NetPolicy.decide(s, 6 * MB, false, askBeforeMobile = false) is NetDecision.Ask)
        assertEquals(NetDecision.Go, NetPolicy.decide(s, 4 * MB, false, false))
    }
    @Test fun meteredWifiCountsAsCostingData() = assertTrue(NetPolicy.decide(NetState(Transport.WIFI, metered = true), 50 * MB, false, true) is NetDecision.Ask)

    @Test fun usageCounterSplitsAndRollsOverTheMonth() {
        var u = DataUsage()
        u = u.add(wifi, 10, "202612").add(mobile, 5, "202612").add(NetState(Transport.LOCAL_DIRECT, false), 7, "202612")
        assertEquals(DataUsage("202612", 5, 10, 7), u)
        assertEquals(u, DataUsage.decode(u.encode()))
        assertEquals(DataUsage("202701", 3, 0, 0), u.add(mobile, 3, "202701"))
        assertEquals(DataUsage(), DataUsage.decode("garbage|x"))
        assertEquals(DataUsage(), DataUsage.decode("a|-1|2"))
        assertEquals(0, DataUsage.decode("m|-5|1|1").mobile)
    }

    // ---- connection planner ----
    private val modern = DeviceCaps("Pixel", staApConcurrency = true, onWifi = true, wifiId = "home")
    private val older = DeviceCaps("Old phone", staApConcurrency = false, canJoinLocalOnly = false, onWifi = true, wifiId = "home")

    @Test fun sameWifiUsesTheRouterFirst() {
        val p = ConnectionPlanner.plan(modern, modern.copy(name = "Other"))
        assertEquals(PathKind.SHARED_ROUTER, p.steps.first().kind); assertTrue(p.explanation.contains("same Wi-Fi"))
    }
    @Test fun routerThatBlocksDevicesFallsBackToAPrivateLinkAndSaysWhy() {
        val p = ConnectionPlanner.plan(modern, modern.copy(name = "Other"), routerBlocksDeviceToDevice = true)
        assertTrue(p.steps.none { it.kind == PathKind.SHARED_ROUTER }); assertTrue(p.explanation.contains("blocks devices"))
    }
    @Test fun deviceThatCanKeepItsWifiHostsAndEitherRoleWorks() {
        val a = DeviceCaps("A", staApConcurrency = false, onWifi = false); val b = DeviceCaps("B", staApConcurrency = true, onWifi = false)
        assertEquals("B", ConnectionPlanner.plan(a, b).steps.first().host); assertEquals("B", ConnectionPlanner.plan(b, a).steps.first().host)
    }
    @Test fun phoneThatCannotJoinLocalOnlyNeverBecomesTheJoiner() {
        val p = ConnectionPlanner.plan(DeviceCaps("New", onWifi = false), DeviceCaps("Old", canHostHotspot = true, canJoinLocalOnly = false, onWifi = false))
        assertEquals("Old", p.steps.first { it.kind == PathKind.HOST_HOTSPOT }.host)       // the old phone hosts; the new phone joins
    }
    @Test fun nobodyCanDoAnythingGivesAHelpfulMessage() {
        val x = DeviceCaps("X", canHostHotspot = false, wifiDirect = false)
        val p = ConnectionPlanner.plan(x, x.copy(name = "Y"))
        assertTrue(p.steps.isEmpty()); assertTrue(p.explanation.contains("same Wi-Fi"))
    }
    @Test fun wifiDirectIsOnlyOfferedWhenBothHaveIt() {
        assertTrue(ConnectionPlanner.plan(modern, modern.copy(name = "O", wifiDirect = false)).steps.none { it.kind == PathKind.WIFI_DIRECT })
    }
}
