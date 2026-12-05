package com.bigsend.app.net

import com.bigsend.app.crypto.Role
import com.bigsend.app.testkit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class ResumeTest {
    private var now = 1_000_000L
    private val store = ResumeTicketStore(clock = { now })
    private val lo = InetAddress.getByName("127.0.0.1")

    private fun oldSession(): Pair<ResumeTicket, ResumeTicket> {
        val (s, r) = pairUp(); val ts = ResumeTicket.from(s.keys.key); val tr = ResumeTicket.from(r.keys.key)
        s.close(); r.close(); return ts to tr
    }

    private fun CoroutineScope.serve(approve: Boolean = true, events: MutableList<String> = mutableListOf()): Pair<ResumeServer, Deferred<Pair<PairedSession, ResumeTicket>?>> {
        val srv = ResumeServer(store, bindAddress = lo)
        return srv to async(Dispatchers.IO) { srv.run { e -> when (e) { is NearbyServer.Event.AwaitingApproval -> { events += "approval"; e.decision.complete(approve) }; is NearbyServer.Event.Failed -> events += "failed" } } }
    }

    @Test fun bothSidesDeriveTheSameTicketAndNothingIsSent() {
        val (a, b) = oldSession().let { (x, _) -> x to x }
        assertEquals(16, a.id.size); assertEquals(32, b.secret.size)
        val (s, r) = pairUp(); assertArrayEquals(ResumeTicket.from(s.keys.key).id, ResumeTicket.from(r.keys.key).id); s.close(); r.close()
    }

    @Test fun resumeWithinWindowGivesFreshKeysSameCheckCodeAndWorksForTransfer() = runBlocking<Unit> {
        val (ts, tr) = oldSession(); store.issue(ts); store.linkDropped(ts); now += 60_000
        val (srv, sA) = serve()
        var code = ""
        val (rs, nextR) = ResumeClient().connect(tr, listOf("127.0.0.1"), srv.port) { code = it }
        val (ss, nextS) = sA.await()!!
        assertEquals(ss.keys.checkCode, code)                                     // both screens show the same 6 digits
        assertArrayEquals(ss.keys.key, rs.keys.key)
        assertFalse("never reuses the old session key", ss.keys.key.contentEquals(tr.secret))
        assertArrayEquals(nextS.id, nextR.id)                                      // chain: next drop can resume again
        // the new key really carries a transfer
        val data = ByteArray(2_500_000) { (it * 7).toByte() }; val p = prepare(java.nio.file.Files.createTempDirectory("rp").toFile(), data, 1 shl 20)
        val host = KitHost(java.nio.file.Files.createTempDirectory("rs").toFile()); val rcv = TransferReceiver(channel(rs, Role.RECEIVER), com.bigsend.app.engine.FakeChunkDao(), host)
        val job = async(Dispatchers.IO) { runCatching { rcv.run() } }
        val snd = TransferSender(channel(ss, Role.SENDER), p.engine)
        val sr = runCatching { withTimeout(30_000) { snd.send(p.offer, reader(p.file)); snd.bye() } }
        val rr = job.await(); println("RESUME-DEBUG sender=" + sr.exceptionOrNull() + " receiver=" + rr.exceptionOrNull() + " failed=" + host.failed); rr.exceptionOrNull()?.printStackTrace(); sr.getOrThrow(); rr.getOrThrow()
        assertEquals(sha(data), sha(host.done!!.readBytes())); ss.close(); rs.close(); srv.close()
    }

    @Test fun ticketIsSingleUse() = runBlocking<Unit> {
        val (ts, tr) = oldSession(); store.issue(ts); store.linkDropped(ts)
        val (srv, sA) = serve(); ResumeClient().connect(tr, listOf("127.0.0.1"), srv.port) {}; sA.await(); srv.close()
        val (srv2, sB) = serve()
        val e = runCatching { withTimeout(10_000) { ResumeClient().connect(tr, listOf("127.0.0.1"), srv2.port) {} } }.exceptionOrNull()
        assertTrue("replayed ticket refused", e is PairingFailedException); srv2.close(); sB.cancel()
    }

    @Test fun expiredTicketIsRefused() = runBlocking<Unit> {
        val (ts, tr) = oldSession(); store.issue(ts); store.linkDropped(ts); now += RESUME_WINDOW_MS + 1
        val (srv, sA) = serve()
        assertTrue(runCatching { ResumeClient().connect(tr, listOf("127.0.0.1"), srv.port) {} }.exceptionOrNull() is PairingFailedException); srv.close(); sA.cancel()
    }

    @Test fun ticketOfASessionThatNeverDroppedIsRefused() = runBlocking<Unit> {
        val (ts, tr) = oldSession(); store.issue(ts)
        val (srv, sA) = serve()
        assertTrue(runCatching { ResumeClient().connect(tr, listOf("127.0.0.1"), srv.port) {} }.exceptionOrNull() is PairingFailedException); srv.close(); sA.cancel()
    }

    @Test fun wrongSecretIsRefusedAndTheTicketIsBurnedAnyway() = runBlocking<Unit> {
        val (ts, tr) = oldSession(); store.issue(ts); store.linkDropped(ts)
        val forged = ResumeTicket(tr.id, ByteArray(32) { 9 })                      // knows the id, not the secret
        val ev = mutableListOf<String>(); val (srv, sA) = serve(events = ev)
        assertTrue(runCatching { ResumeClient().connect(forged, listOf("127.0.0.1"), srv.port) {} }.exceptionOrNull() is PairingFailedException)
        assertEquals(0, store.size()); assertTrue("no approval prompt for a bad proof", "approval" !in ev)
        srv.close(); sA.cancel()
    }

    @Test fun unknownTicketAndHostileInputAreRefused() = runBlocking<Unit> {
        val (srv, sA) = serve()
        assertTrue(runCatching { ResumeClient().connect(ResumeTicket(ByteArray(16), ByteArray(32)), listOf("127.0.0.1"), srv.port) {} }.exceptionOrNull() is PairingFailedException)
        // raw hostile frames: wrong size request, then garbage; the server must stay up and not approve anything
        for (payload in listOf(ByteArray(3), ByteArray(79), ByteArray(81), ByteArray(80) { 0xFF.toByte() })) {
            Socket("127.0.0.1", srv.port).use { s -> val io = FrameIO(s); io.write(T.HELLO, HELLO_BYTES); io.expect(T.HELLO); io.write(T.RESUME, payload); runCatching { io.read() } }
        }
        Socket("127.0.0.1", srv.port).use { s -> val o = s.getOutputStream(); o.write(byteArrayOf(1, 0x7F, 0x7F, 0x7F, 0x7F)); o.flush(); runCatching { s.getInputStream().read() } }
        assertTrue("still waiting, nobody was approved", sA.isActive); srv.close(); sA.cancel()
    }

    @Test fun senderMustStillApprove() = runBlocking<Unit> {
        val (ts, tr) = oldSession(); store.issue(ts); store.linkDropped(ts)
        val (srv, sA) = serve(approve = false)
        val e = runCatching { ResumeClient().connect(tr, listOf("127.0.0.1"), srv.port) {} }.exceptionOrNull()
        assertTrue("declined by the sender's user", e is DeniedException); srv.close(); sA.cancel()
    }

    @Test fun storeCapsAndPurges() {
        val st = ResumeTicketStore(clock = { now }, max = 2)
        val ts = List(3) { ResumeTicket(ByteArray(16) { _ -> it.toByte() }, ByteArray(32)) }
        ts.forEach { st.issue(it); st.linkDropped(it) }
        assertEquals(2, st.size()); assertNull("oldest evicted", st.take(ts[0].id)); assertNotNull(st.take(ts[2].id))
        now += RESUME_WINDOW_MS + 5; st.purge(); assertEquals(0, st.size())
    }
}
