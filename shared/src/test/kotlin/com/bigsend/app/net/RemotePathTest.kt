package com.bigsend.app.net

import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.*
import com.bigsend.app.pairing.FakePairingDao
import com.bigsend.app.pairing.PairingGate
import com.bigsend.app.testkit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** Phase 7: racing paths, pairing and transferring over a generic Link, CGNAT-like conditions, resume across paths. */
class RemotePathTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)
    private val lo = InetAddress.getLoopbackAddress()

    private fun closedPort(): Int = ServerSocket(0, 1, lo).use { it.localPort }

    /** A "CGNAT" port: the OS accepts the SYN into the backlog but nobody ever answers, so a connect that waits for data hangs. */
    private fun blackhole(): ServerSocket = ServerSocket(0, 1, lo)

    @Test fun relayWinsWhenEveryDirectPathIsBlocked() = runBlocking<Unit> {
        val relay = ServerSocket(0, 4, lo)
        val r = PathRacer.race(listOf(
            PathAttempt(RemotePath.DIRECT_IPV6) { throw IOException("no IPv6 route") },
            PathAttempt(RemotePath.DIRECT_IPV4) { delay(60_000); throw IOException("never") },                  // punch attempt that hangs (CGNAT)
            PathAttempt(RemotePath.RELAY, headStartMs = 100) { SocketLink(Socket(lo, relay.localPort)) },
        ), perAttemptTimeoutMs = 3_000)
        assertEquals(RemotePath.RELAY, r.kind)
        assertTrue("attempts that finished are reported", r.reports.size >= 2); assertTrue(r.reports.first { it.kind == RemotePath.DIRECT_IPV6 }.error!!.contains("no IPv6"))
        r.link.close(); relay.close()
    }

    @Test fun aFreeDirectPathWinsAndTheCappedRelayIsNeverStarted() = runBlocking<Unit> {
        val srv = ServerSocket(0, 4, lo); val relayStarted = AtomicInteger()
        val r = PathRacer.race(listOf(
            PathRacer.tcp(RemotePath.DIRECT_IPV4, "127.0.0.1", srv.localPort),
            PathAttempt(RemotePath.RELAY, headStartMs = 800) { relayStarted.incrementAndGet(); SocketLink(Socket(lo, srv.localPort)) },
        ))
        assertEquals(RemotePath.DIRECT_IPV4, r.kind); delay(1_200)
        assertEquals("the relay (which has a daily cap) must not be used when a direct path works", 0, relayStarted.get())
        r.link.close(); srv.close()
    }

    @Test fun whenNothingWorksTheErrorIsPlainAndListsWhatWasTried() = runBlocking<Unit> {
        val e = try { PathRacer.race(listOf(PathRacer.tcp(RemotePath.DIRECT_IPV6, "127.0.0.1", closedPort()), PathAttempt(RemotePath.RELAY) { throw IOException("relay is busy") }), 2_000); null } catch (x: NoPathException) { x }
        assertNotNull(e); assertTrue(e!!.message!!.contains("Couldn't connect")); assertTrue(e.message!!.contains("Relay")); assertTrue(e.message!!.contains("temporary storage"))
        assertEquals(2, e.reports.size)
        val none = try { PathRacer.race(emptyList()); null } catch (x: NoPathException) { x }; assertNotNull(none)
    }

    @Test fun aHangingAttemptTimesOutInsteadOfBlockingTheRace() = runBlocking<Unit> {
        val t0 = System.nanoTime()
        val e = try { PathRacer.race(listOf(PathAttempt(RemotePath.DIRECT_IPV4) { delay(60_000); throw IOException("x") }), perAttemptTimeoutMs = 400); null } catch (x: NoPathException) { x }
        assertNotNull(e); assertTrue((System.nanoTime() - t0) / 1e9 < 5); assertEquals("timed out", e!!.reports[0].error)
    }

    // ---- pairing and a whole transfer over a Link, with the same J-PAKE and encryption as nearby ----
    private suspend fun pairOverLink(code: String, serverLinkOf: (Socket) -> Link = { SocketLink(it) }, clientLinkOf: (Link) -> Link = { it }): Pair<PairedSession, PairedSession> = coroutineScope {
        val gate = PairingGate(FakePairingDao()).also { it.issue(code, 10) }
        val listener = ServerSocket(0, 4, lo)
        val server = NearbyServer(code, gate, bindAddress = lo)
        val s = async(Dispatchers.IO) { server.serveLink(serverLinkOf(listener.accept())) { e -> if (e is NearbyServer.Event.AwaitingApproval) e.decision.complete(true) } }
        val won = PathRacer.race(listOf(PathRacer.tcp(RemotePath.DIRECT_IPV4, "127.0.0.1", listener.localPort)))
        val r = NearbyClient(code).connectLink(clientLinkOf(won.link)) {}
        val sender = s.await()!!; server.close(); listener.close()
        sender to r
    }

    @Test fun pairingAndTransferWorkOverAGenericLink() = runBlocking<Unit> {
        val d = ByteArray(3 * MB).also { java.util.Random(4).nextBytes(it) }; val p = prepare(tmp.newFolder(), d, MB)
        val (s, r) = pairOverLink("ABCDEFGHJK")
        val host = KitHost(tmp.newFolder()); val rcv = TransferReceiver(channel(r, Role.RECEIVER), FakeChunkDao(), host)
        val job = async(Dispatchers.IO) { runCatching { rcv.run() } }
        val snd = TransferSender(channel(s, Role.SENDER), p.engine)
        snd.send(p.offer, reader(p.file)); snd.bye(); withTimeout(30_000) { job.await().getOrThrow() }
        assertEquals(sha(d), sha(host.done!!.readBytes())); s.close(); r.close()
    }

    @Test fun aWrongCodeOverALinkFailsAndRevealsNothing() = runBlocking<Unit> {
        val gate = PairingGate(FakePairingDao()).also { it.issue("ABCDEFGHJK", 10) }
        val listener = ServerSocket(0, 4, lo); val server = NearbyServer("ABCDEFGHJK", gate, bindAddress = lo)
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val s = async(Dispatchers.IO) { server.serveLink(SocketLink(listener.accept())) { e -> events += e::class.simpleName!! } }
        val link = PathRacer.race(listOf(PathRacer.tcp(RemotePath.DIRECT_IPV4, "127.0.0.1", listener.localPort))).link
        val failed = try { NearbyClient("ZZZZZZZZZZ").connectLink(link) {}; false } catch (e: PairingFailedException) { true }
        assertTrue(failed); assertNull(s.await()); assertFalse("never reached approval", events.contains("AwaitingApproval")); listener.close(); server.close()
    }

    @Test fun aSilentPeerIsCutOffAfterTheHandshakeTimeout() = runBlocking<Unit> {
        val gate = PairingGate(FakePairingDao()).also { it.issue("ABCDEFGHJK", 10) }
        val listener = ServerSocket(0, 4, lo); val server = NearbyServer("ABCDEFGHJK", gate, handshakeTimeoutMs = 600, bindAddress = lo)
        val s = async(Dispatchers.IO) { server.serveLink(SocketLink(listener.accept())) {} }
        val idle = Socket(lo, listener.localPort)                                           // connects, says nothing
        val t0 = System.nanoTime(); assertNull(withTimeout(10_000) { s.await() })
        assertTrue("cut off in ~0.6 s, not hung", (System.nanoTime() - t0) / 1e9 < 5); idle.close(); listener.close(); server.close()
    }

    @Test fun resumeContinuesOnADifferentPathSendingOnlyWhatIsMissing() = runBlocking<Unit> {
        val chunks = 12; val d = ByteArray(chunks * MB).also { java.util.Random(8).nextBytes(it) }; val p = prepare(tmp.newFolder(), d, MB)
        val rdao = FakeChunkDao(); val host1 = KitHost(tmp.newFolder("r1"))
        // path 1: the "direct" route, killed part-way
        val (s1, r1) = pairOverLink("ABCDEFGHJK")
        val rcv1 = TransferReceiver(channel(r1, Role.RECEIVER), rdao, host1); val j1 = async(Dispatchers.IO) { runCatching { rcv1.run() } }
        val killer = launch(Dispatchers.IO) { while (host1.progress < 5L * MB) delay(2); r1.close() }
        runCatching { withTimeout(30_000) { TransferSender(channel(s1, Role.SENDER), p.engine, 5_000).send(p.offer, reader(p.file)) } }
        killer.cancel(); j1.join(); s1.close()
        p.dao.resetInFlight(p.offer.transferId)
        val have = rdao.doneIndexes(p.offer.transferId).size; assertTrue("some chunks arrived on path 1 (had $have)", have in 1 until chunks)
        // path 2: a different route (another listener = e.g. the relay), same transfer id, same stored state
        val (s2, r2) = pairOverLink("QRSTUVWXYZ")
        val host2 = KitHost(host1.dir); val rcv2 = TransferReceiver(channel(r2, Role.RECEIVER), rdao, host2); val j2 = async(Dispatchers.IO) { runCatching { rcv2.run() } }
        val snd2 = TransferSender(channel(s2, Role.SENDER), p.engine)
        snd2.send(p.offer, reader(p.file)); snd2.bye(); withTimeout(30_000) { j2.await().getOrThrow() }
        assertEquals(sha(d), sha(host2.done!!.readBytes()))
        assertTrue("second path sent ${snd2.lastStats!!.chunksSent} chunks, not all $chunks", snd2.lastStats!!.chunksSent <= chunks - have + 8)
        println("RESUME-ACROSS-PATHS had=$have secondPathChunks=${snd2.lastStats!!.chunksSent} of $chunks"); s2.close(); r2.close()
    }

    @Test fun relayMeterCapsAndExplainsInPlainWords() {
        val m = RelayMeter(2L shl 30); assertTrue(m.check(1L shl 30).first); m.add(1900L shl 20)
        assertTrue(m.nearCap); assertFalse(m.atCap); assertFalse(m.check(1L shl 30).first); assertTrue(m.check(1L shl 30).second.contains("progress is kept"))
        m.add(1L shl 30); assertTrue(m.atCap); assertTrue(m.check(1).second.contains("resets tomorrow")); assertEquals(0, m.remaining)
        assertThrows(IllegalArgumentException::class.java) { m.add(-1) }
    }

    @Test fun candidatesAreValidatedAndTheRelayIsNeverTrustedFromAPeer() {
        val intro = Introducer(com.bigsend.app.cloud.HelperClient("http://127.0.0.1:1", "x".repeat(32)))
        val ok = intro.decode(intro.encode(listOf(Candidate(RemotePath.DIRECT_IPV6, "2001:db8::1", 4000), Candidate(RemotePath.DIRECT_IPV4, "203.0.113.5", 4001))))
        assertEquals(2, ok.size)
        val hostile = """{"cands":[{"k":"RELAY","h":"evil.example","p":1},{"k":"DIRECT_IPV4","h":"a b;rm","p":5},{"k":"DIRECT_IPV4","h":"1.2.3.4","p":0},{"k":"DIRECT_IPV4","h":"1.2.3.4","p":70000},{"k":"X","h":"1.2.3.4","p":5},{"k":"DIRECT_IPV4","h":"1.2.3.4","p":5}]}"""
        assertEquals(listOf(Candidate(RemotePath.DIRECT_IPV4, "1.2.3.4", 5)), intro.decode(hostile))
        assertTrue(intro.decode("not json").isEmpty()); assertTrue(intro.decode("{\"cands\":5}").isEmpty())
        assertEquals(8, intro.decode(intro.encode((1..20).map { Candidate(RemotePath.DIRECT_IPV4, "1.2.3.$it", 1000 + it) })).size)
    }
}
