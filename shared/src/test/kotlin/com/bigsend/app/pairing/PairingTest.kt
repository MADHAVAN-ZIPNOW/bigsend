package com.bigsend.app.pairing

import com.bigsend.app.data.PairingCodeDao
import com.bigsend.app.data.PairingCodeEntity
import com.bigsend.app.nearby.Kind
import com.bigsend.app.nearby.QrPayload
import com.bigsend.app.net.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket

class FakePairingDao : PairingCodeDao {
    val rows = mutableMapOf<String, PairingCodeEntity>()
    override suspend fun insert(c: PairingCodeEntity) { rows[c.codeHash] = c }
    override suspend fun get(hash: String) = rows[hash]
    override suspend fun bumpAttempts(hash: String) { rows[hash] = rows[hash]!!.let { it.copy(attempts = it.attempts + 1) } }
    override suspend fun markUsed(hash: String) { rows[hash] = rows[hash]!!.copy(used = true) }
    override suspend fun purge(now: Long) { rows.values.removeAll { it.expiresAt < now || it.used } }
}

class PairingTest {
    // ---- code format ----
    @Test fun codeFormat() {
        val c = PairingCode.generate()
        assertEquals(PairingCode.LEN, c.length)
        assertTrue(c.all { it in PairingCode.ALPHABET })
        assertEquals(c, PairingCode.normalize(PairingCode.display(c).lowercase()))
        assertNull(PairingCode.normalize("ABC"))
        assertNull(PairingCode.normalize("ABCD-0OIL1X")) // look-alikes not in alphabet
        assertNotEquals(PairingCode.generate(), PairingCode.generate())
    }

    // ---- J-PAKE through BouncyCastle ----
    private fun runPake(codeA: String, codeB: String): Pair<SessionKeys, SessionKeys> {
        val s = JpakeSession(JpakeSession.Role.SENDER, codeA)
        val r = JpakeSession(JpakeSession.Role.RECEIVER, codeB)
        val r1s = s.round1Out(); val r1r = r.round1Out(); s.round1In(r1r); r.round1In(r1s)
        val r2s = s.round2Out(); val r2r = r.round2Out(); s.round2In(r2r); r.round2In(r2s)
        val r3s = s.round3Out(); val r3r = r.round3Out(); s.round3In(r3r); r.round3In(r3s)
        return s.keys() to r.keys()
    }

    @Test fun samePasswordGivesSameKeysAndCheckCode() {
        val (a, b) = runPake("ABCD-EFGHJK", "ABCD-EFGHJK")
        assertArrayEquals(a.key, b.key)
        assertEquals(32, a.key.size)
        assertEquals(a.checkCode, b.checkCode)
        assertEquals(6, a.checkCode.length)
    }

    @Test fun differentSessionsGiveDifferentKeys() {
        assertFalse(runPake("AAAA", "AAAA").first.key.contentEquals(runPake("AAAA", "AAAA").first.key))
    }

    @Test fun wrongPasswordIsRejected() {
        assertThrows(Exception::class.java) { runPake("ABCD-EFGHJK", "ABCD-EFGHJM") }
    }

    @Test fun garbagePayloadIsRejected() {
        val s = JpakeSession(JpakeSession.Role.SENDER, "X")
        assertThrows(Exception::class.java) { s.round1In(ByteArray(40) { 7 }) }
        assertThrows(Exception::class.java) { s.round1In(ByteArray(0)) }
    }

    // ---- gate ----
    @Test fun gateLimitsAttemptsExpiryAndReuse() = runBlocking {
        var now = 1_000L
        val dao = FakePairingDao(); val g = PairingGate(dao) { now }
        g.issue("CODE", 10, maxAttempts = 3)
        repeat(3) { assertEquals(PairingGate.Verdict.OK, g.beginAttempt("CODE")) }
        assertEquals(PairingGate.Verdict.LOCKED, g.beginAttempt("CODE"))
        assertEquals(PairingGate.Verdict.UNKNOWN, g.beginAttempt("OTHER"))

        g.issue("FRESH", 10)
        now += 11 * 60_000
        assertEquals(PairingGate.Verdict.EXPIRED, g.beginAttempt("FRESH"))

        g.issue("ONCE", 10)
        assertEquals(PairingGate.Verdict.OK, g.beginAttempt("ONCE"))
        g.succeeded("ONCE")
        assertEquals(PairingGate.Verdict.UNKNOWN, g.beginAttempt("ONCE"))
        assertTrue(dao.rows.keys.none { it.contains("ONCE") }) // only hashes are stored
    }

    // ---- QR payload ----
    @Test fun qrRoundTripAndValidation() {
        val code = PairingCode.generate()
        val p = QrPayload(Kind.HOTSPOT, "DIRECT-bs-é &x", "pass word=123", listOf("192.168.43.1", "10.0.0.5"), 40123, code)
        assertEquals(p, QrPayload.decode(p.encode()))
        val lan = QrPayload(Kind.LAN, null, null, listOf("192.168.1.9"), 5000, code)
        assertEquals(lan, QrPayload.decode(lan.encode()))
        assertNull(QrPayload.decode("http://evil"))
        assertNull(QrPayload.decode(p.encode().replace("40123", "99999")))
        assertNull(QrPayload.decode(p.encode().replace("192.168.43.1", "999.1.1.1")))
        assertNull(QrPayload.decode(p.encode().replace("192.168.43.1", "evil.com")))
        assertNull(QrPayload.decode(lan.encode().replace("k=LAN", "k=HOTSPOT"))) // wifi kind without credentials
    }

    // ---- framing ----
    @Test fun oversizeFrameRejected() {
        ServerSocket(0).use { ss ->
            val client = Socket("127.0.0.1", ss.localPort); val srv = ss.accept()
            client.getOutputStream().write(byteArrayOf(1, 0x7f, 0, 0, 0)); client.getOutputStream().flush()
            assertThrows(IOException::class.java) { FrameIO(srv).read() }
            client.close(); srv.close()
        }
    }

    // ---- full handshake over real loopback sockets ----
    private fun withServer(code: String, maxAttempts: Int = 5, block: suspend CoroutineScope.(NearbyServer, PairingGate) -> Unit) = runBlocking {
        val gate = PairingGate(FakePairingDao())
        gate.issue(code, 10, maxAttempts)
        val server = NearbyServer(code, gate, approvalTimeoutMs = 5_000, bindAddress = java.net.InetAddress.getLoopbackAddress())
        try { block(server, gate) } finally { server.close() }   // `this` = runBlocking scope
    }

    @Test fun approvedReceiverGetsSameKeysAndCheckCode() = withServer("ABCDEFGHJK") { server, _ ->
        var senderCheck = ""
        val s = async(Dispatchers.IO) {
            server.run { e -> if (e is NearbyServer.Event.AwaitingApproval) { senderCheck = e.checkCode; e.decision.complete(true) } }
        }
        var recvCheck = ""
        val r = NearbyClient("ABCDEFGHJK").connect(listOf("127.0.0.1"), server.port) { recvCheck = it }
        val sSession = s.await()!!
        assertEquals(senderCheck, recvCheck)
        assertArrayEquals(sSession.keys.key, r.keys.key)
        r.close(); sSession.close()
    }

    @Test fun deniedReceiverIsToldSo() = withServer("ABCDEFGHJK") { server, _ ->
        val s = async(Dispatchers.IO) {
            server.run { e -> if (e is NearbyServer.Event.AwaitingApproval) e.decision.complete(false) }
        }
        assertThrows(DeniedException::class.java) {
            runBlocking { NearbyClient("ABCDEFGHJK").connect(listOf("127.0.0.1"), server.port) {} }
        }
        server.close(); s.cancel()
    }

    @Test fun wrongCodeFailsAndBurnsCodeAfterLimit() = withServer("ABCDEFGHJK", maxAttempts = 2) { server, _ ->
        val events = mutableListOf<String>()
        val s = async(Dispatchers.IO) { server.run { e -> if (e is NearbyServer.Event.Failed) events += e.reason } }
        repeat(3) {
            assertThrows(PairingFailedException::class.java) {
                runBlocking { NearbyClient("ZZZZZZZZZZ").connect(listOf("127.0.0.1"), server.port) {} }
            }
        }
        // Even the right code is now refused: the code is locked.
        assertThrows(PairingFailedException::class.java) {
            runBlocking { NearbyClient("ABCDEFGHJK").connect(listOf("127.0.0.1"), server.port) {} }
        }
        server.close(); s.cancel()
        assertTrue(events.any { it.contains("Too many") })
    }

    @Test fun unreachableHostGivesPlainError() = runBlocking<Unit> {
        val e = runCatching { NearbyClient("ABCDEFGHJK").connect(listOf("127.0.0.1"), 1) {} }.exceptionOrNull()
        assertTrue(e is PairingFailedException)
    }
}
