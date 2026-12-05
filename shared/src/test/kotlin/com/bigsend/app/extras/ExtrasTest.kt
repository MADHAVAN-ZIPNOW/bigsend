package com.bigsend.app.extras

import com.bigsend.app.net.NetState
import com.bigsend.app.net.Transport
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class ExtrasTest {
    @get:Rule val tmp = TemporaryFolder()
    private val wifi = NetState(Transport.WIFI, metered = false)
    private val mobile = NetState(Transport.MOBILE, metered = true)

    // ---- scheduled send ----
    @Test fun scheduledSendWaitsForTimeWifiAndPower() {
        val s = ScheduledSend("1", listOf("a"), atEpochMs = 1_000_000, wifiOnly = true)
        assertTrue(Scheduler.decide(s, 500_000, DeviceNow(wifi, true, 90)) is RunDecision.Wait)
        assertEquals(1_000_000L, (Scheduler.decide(s, 500_000, DeviceNow(wifi, true, 90)) as RunDecision.Wait).retryAtEpochMs)
        assertTrue((Scheduler.decide(s, 1_000_001, DeviceNow(mobile, true, 90)) as RunDecision.Wait).reason.contains("Wi-Fi"))
        assertTrue((Scheduler.decide(s, 1_000_001, DeviceNow(NetState(Transport.WIFI, metered = true), true, 90)) as RunDecision.Wait).reason.contains("unmetered"))
        assertTrue((Scheduler.decide(s, 1_000_001, DeviceNow(wifi, false, 10)) as RunDecision.Wait).reason.contains("Battery"))
        assertTrue((Scheduler.decide(s, 1_000_001, DeviceNow(wifi, false, 80, lowPowerMode = true)) as RunDecision.Wait).reason.contains("Battery"))
        assertSame(RunDecision.RunNow, Scheduler.decide(s, 1_000_001, DeviceNow(wifi, false, 80)))
        assertTrue((Scheduler.decide(s.copy(onlyWhileCharging = true), 1_000_001, DeviceNow(wifi, false, 80)) as RunDecision.Wait).reason.contains("charging"))
        assertSame(RunDecision.RunNow, Scheduler.decide(s.copy(wifiOnly = false), 1_000_001, DeviceNow(mobile, true, 90)))
    }

    @Test fun missedSchedulesAreNotRunAtSurprisingTimes() {
        val a = ScheduledSend("a", listOf("x"), 1_000); val b = ScheduledSend("b", listOf("y"), 50_000_000)
        val now = 1_000 + Scheduler.MISSED_AFTER_MS + 1
        assertTrue(Scheduler.missed(a, now)); assertEquals("b", Scheduler.next(listOf(a, b), now)?.id); assertNull(Scheduler.next(listOf(a), now))
    }

    // ---- delta send ----
    @Test fun deltaSendsOnlyChangedChunksForAnEditedFile() {
        val cs = 1 shl 20; val base = ByteArray(10 * cs).also { Random(1).nextBytes(it) }
        val old = tmp.newFile().also { it.writeBytes(base) }
        val edited = base.copyOf().also { it[3 * cs + 5] = (it[3 * cs + 5] + 1).toByte(); it[7 * cs] = (it[7 * cs] + 1).toByte() }   // edit inside chunks 3 and 7 (same length)
        val newF = tmp.newFile().also { it.writeBytes(edited) }
        val p = DeltaPlan.plan(DeltaPlan.chunkHashes(old, cs), DeltaPlan.chunkHashes(newF, cs), cs, newF.length())
        assertEquals(listOf(3, 7), p.changed); assertEquals(8, p.unchanged.size); assertEquals(2L * cs, p.bytesToSend); assertEquals(80, p.savedPercent)
        val appended = tmp.newFile().also { it.writeBytes(base + ByteArray(cs / 2) { 9 }) }                                          // appended data: only the tail is new
        val q = DeltaPlan.plan(DeltaPlan.chunkHashes(old, cs), DeltaPlan.chunkHashes(appended, cs), cs, appended.length())
        assertEquals(listOf(10), q.changed); assertEquals((cs / 2).toLong(), q.bytesToSend)
    }

    @Test fun deltaHonestlyFindsNothingToReuseAfterAnInsertionAtTheStart() {
        val cs = 1 shl 20; val base = ByteArray(5 * cs).also { Random(2).nextBytes(it) }
        val old = tmp.newFile().also { it.writeBytes(base) }; val shifted = tmp.newFile().also { it.writeBytes(byteArrayOf(1) + base) }
        val p = DeltaPlan.plan(DeltaPlan.chunkHashes(old, cs), DeltaPlan.chunkHashes(shifted, cs), cs, shifted.length())
        assertEquals(0, p.unchanged.size); assertEquals(0, p.savedPercent)
    }

    // ---- history ----
    @Test fun historyKeepsNewestAndSurvivesHostileNamesAndDamage() {
        val f = File(tmp.root, "h/history.tsv"); val h = HistoryStore(f, max = 3)
        for (i in 1..5) h.add(HistoryEntry(i.toLong(), "file$i", i * 100L, Direction.SENT, Outcome.DONE, "Phone", "Wi-Fi"))
        assertEquals(listOf(5L, 4L, 3L), h.newestFirst().map { it.atEpochMs })
        h.add(HistoryEntry(9, "evil\t1\tSENT\tDONE\tx\ty\nINJECT", 1, Direction.RECEIVED, Outcome.FAILED, "p\tq", "v\nw"))
        val last = h.newestFirst().first(); assertEquals(9L, last.atEpochMs); assertEquals(3, h.list().size); assertFalse(last.name.contains('\t')); assertFalse(last.name.contains('\n'))
        f.appendText("garbage line\n1\t2\n"); assertEquals(3, h.list().size)
        h.remove(9, last.name); assertEquals(2, h.list().size); h.clear(); assertTrue(h.list().isEmpty())
    }

    // ---- feedback log ----
    @Test fun feedbackLogHidesNamesAddressesCodesAndKeys() {
        val log = FeedbackLog(capacity = 3)
        log.add("net", "connected to 192.168.1.23:5555 and 2001:db8::7 ssid=HomeWifi-Priya"); log.add("pair", "code ABCDEFGHJK accepted for file=\"Salary 2026.xlsx\" at C:\\Users\\Priya\\Docs\\a.pdf")
        log.add("store", "key " + "ab".repeat(32) + " token=sender-device-token-xyz"); log.add("x", "4th line pushes out the first")
        assertEquals(3, log.raw().size)
        val out = log.export("1.0", "Pixel 8", "Android 15")
        for (secret in listOf("192.168", "2001:db8", "HomeWifi", "ABCDEFGHJK", "Salary", "Priya", "abab", "sender-device-token")) assertFalse("leaked $secret", out.contains(secret))
        assertTrue(out.contains("app=1.0 device=Pixel 8")); assertTrue(out.contains("<code>")); assertTrue(out.contains("<hex>"))
    }

    // ---- video policy ----
    private val strong = VideoCaps(hevcEncoder = true, av1Encoder = true, strongDevice = true)
    private val h264 = VideoInfo(VideoCodec.H264, 20_000_000, 60_000, 3840, 2160, 150L * 1024 * 1024)

    @Test fun lossyVideoIsOffByDefaultAndNeverAppliedUnasked() {
        assertFalse(VideoPolicy.DEFAULT_ENABLED)
        assertSame(VideoDecision.KeepOriginal, VideoPolicy.plan(h264, VideoPreset.SMALL, strong))                      // default off
        assertSame(VideoDecision.KeepOriginal, VideoPolicy.plan(h264, VideoPreset.ORIGINAL, strong, enabled = true))   // preset Original
    }

    @Test fun lossyVideoSkipsAlreadyEfficientSmallLowBatteryAndUnsupported() {
        for (c in listOf(VideoCodec.HEVC, VideoCodec.AV1, VideoCodec.VP9)) assertTrue(VideoPolicy.plan(h264.copy(codec = c), VideoPreset.BALANCED, strong, true) is VideoDecision.Skip)
        assertTrue(VideoPolicy.plan(h264.copy(sizeBytes = 10L shl 20), VideoPreset.BALANCED, strong, true) is VideoDecision.Skip)
        assertTrue((VideoPolicy.plan(h264, VideoPreset.BALANCED, strong.copy(batteryPercent = 15), true) as VideoDecision.Skip).why.contains("Battery"))
        assertTrue(VideoPolicy.plan(h264, VideoPreset.BALANCED, strong.copy(batteryPercent = 15, charging = true), true) is VideoDecision.Shrink)
        assertTrue(VideoPolicy.plan(h264, VideoPreset.BALANCED, strong.copy(hevcEncoder = false), true) is VideoDecision.Skip)
    }

    @Test fun lossyVideoPicksHevcAndAv1OnlyOnStrongDevicesAndEstimatesSize() {
        val a = VideoPolicy.plan(h264, VideoPreset.BALANCED, strong, true) as VideoDecision.Shrink
        assertEquals(VideoCodec.HEVC, a.codec); assertEquals(1080, a.maxHeight); assertTrue(a.estimatedBytes < h264.sizeBytes); assertTrue(a.savedPercent in 1..99); assertTrue(a.note.contains("original stays untouched"))
        assertEquals(VideoCodec.AV1, (VideoPolicy.plan(h264, VideoPreset.SMALL, strong, true, preferAv1 = true) as VideoDecision.Shrink).codec)
        assertEquals(VideoCodec.HEVC, (VideoPolicy.plan(h264, VideoPreset.SMALL, strong.copy(strongDevice = false), true, preferAv1 = true) as VideoDecision.Shrink).codec)
        val small = VideoPolicy.plan(h264, VideoPreset.SMALL, strong, true) as VideoDecision.Shrink; assertTrue(small.estimatedBytes < a.estimatedBytes)
        assertNull((VideoPolicy.plan(h264.copy(height = 720), VideoPreset.SMALL, strong, true) as VideoDecision.Shrink).maxHeight)
    }

    @Test fun wifiDirectGuideCoversEveryProblemWithStepsAndAFallback() {
        for (p in WifiDirectGuide.Problem.values()) { val h = WifiDirectGuide.help(p); assertTrue(h.headline.isNotBlank()); assertTrue(h.steps.isNotEmpty()); assertTrue(h.fallback.contains("same Wi-Fi")) }
    }
}
