package com.bigsend.app.net

import com.bigsend.app.testkit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

/** Phase 5B: the fault harness driving the real sender/receiver with realistic 8-32 MB chunks. */
class FaultTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(900)

    private fun file(mb: Int) = FaultRunner.makeFile(File(tmp.root, "src-$mb.bin"), mb)
    private fun log(name: String, r: FaultReport) { println("FAULT[$name] $r"); File("build").mkdirs(); File("build/fault-report.txt").appendText("$name: $r\n") }

    /** The sender window is at most 8 chunks, so a drop can only force roughly that many chunks to be re-sent. */
    private fun assertOnlyInFlightResent(r: FaultReport) =
        assertTrue("re-sent ${r.resentChunks} chunks over ${r.drops} drops", r.resentChunks <= r.drops * (8 + 2))

    @Test fun cleanLinkBaseline() {
        val r = FaultRunner.run(tmp.root, file(64), 8 shl 20, specFor = { FaultSpec() })
        log("clean 64MB/8MB chunks", r)
        assertTrue(r.completed && r.verified); assertEquals(1, r.attempts); assertEquals(0, r.resentChunks)
    }

    @Test fun slowLossyLinkStillCompletes() {
        // 20 MB/s cap, 40 ms each way, 5% packet loss (modelled as retransmit stalls)
        val spec = FaultSpec(bytesPerSec = 20e6, oneWayMs = 40, lossPct = 5.0, lossStallMs = 8)
        val r = FaultRunner.run(tmp.root, file(48), 8 shl 20, specFor = { spec })
        log("lossy 48MB 5% loss 40ms 20MB/s", r)
        assertTrue(r.completed && r.verified); assertEquals(0, r.resentChunks)
    }

    @Test fun randomDisconnectsResumeWithoutRestartingFromZero() {
        val r = FaultRunner.run(tmp.root, file(160), 16 shl 20, specFor = { n -> if (n <= 3) FaultSpec(disconnectAfterBytes = 25L * n * (1 shl 20)) else FaultSpec() })
        log("3 cuts 160MB/16MB chunks", r)
        assertTrue(r.completed && r.verified); assertEquals(3, r.drops); assertOnlyInFlightResent(r)
    }

    @Test fun wifiToMobileHandoverResumes() {
        // the link goes silent for 1.5 s, then the old connection dies (new IP after the switch); the next attempt is on a slower "mobile" link
        val r = FaultRunner.run(tmp.root, file(96), 8 shl 20, specFor = { n ->
            if (n == 1) FaultSpec(handoverAfterBytes = 30L shl 20, handoverGapMs = 1500) else FaultSpec(bytesPerSec = 12e6, oneWayMs = 30) })
        log("handover 96MB/8MB chunks", r)
        assertTrue(r.completed && r.verified); assertEquals(1, r.drops); assertOnlyInFlightResent(r)
    }

    @Test fun completionRateOverRandomFaults() {
        val seeds = 6; var ok = 0; val reports = mutableListOf<FaultReport>()
        for (s in 1..seeds) {
            val rnd = Random(s.toLong())
            val cuts = List(3) { 8L * (1 shl 20) + rnd.nextInt(40) * (1L shl 20) }
            val f = FaultRunner.makeFile(File(tmp.root, "rate-$s.bin"), 96, seed = s.toLong())
            val r = FaultRunner.run(tmp.root, f, 8 shl 20, seed = s.toLong(), specFor = { n ->
                if (n <= cuts.size) FaultSpec(disconnectAfterBytes = cuts[n - 1], bytesPerSec = 60e6, oneWayMs = 10, lossPct = 2.0, lossStallMs = 5) else FaultSpec(bytesPerSec = 60e6, oneWayMs = 10) })
            log("random seed $s", r); reports += r; if (r.completed && r.verified) ok++
            File(tmp.root, "fault-out").deleteRecursively(); f.delete()
        }
        println("FAULT[completion rate] $ok/$seeds")
        assertEquals("every run finishes bit-identical", seeds, ok)
        reports.forEach { assertOnlyInFlightResent(it) }
    }

    /** Target A. Opt-in because it writes 2 GB twice: BIGSEND_BIG=1 gradlew :app:testDebugUnitTest --tests "*FaultTest.target*" */
    @Test fun targetA_twoGigabyteFileSurvivesThreeForcedDrops() {
        assumeTrue("set BIGSEND_BIG=1 to run the 2 GB test", System.getenv("BIGSEND_BIG") == "1")
        val src = FaultRunner.makeFile(File(tmp.root, "big.bin"), 2048)
        val r = FaultRunner.run(tmp.root, src, 16 shl 20, maxAttempts = 8, attemptTimeoutMs = 900_000,
            specFor = { n -> if (n <= 3) FaultSpec(disconnectAfterBytes = 300L * n * (1 shl 20)) else FaultSpec() })
        log("TARGET A 2GB/16MB chunks 3 drops", r)
        assertTrue(r.completed && r.verified); assertEquals(3, r.drops); assertOnlyInFlightResent(r)
    }
}
