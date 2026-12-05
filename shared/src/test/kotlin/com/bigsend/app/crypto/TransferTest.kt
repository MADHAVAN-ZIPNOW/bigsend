package com.bigsend.app.crypto

import com.bigsend.app.engine.*
import com.bigsend.app.net.*
import com.bigsend.app.pairing.FakePairingDao
import com.bigsend.app.pairing.PairingGate
import kotlinx.coroutines.*
import org.bouncycastle.crypto.agreement.ecjpake.ECSchnorrZKP
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Random
import java.util.UUID

class TransferTest {
    @get:Rule val tmp = TemporaryFolder()

    private val MB = 1024 * 1024
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHex()

    /** Pairs two "phones" over real loopback sockets with a fresh code, like a real session. */
    private fun pairUp(): Pair<PairedSession, PairedSession> = runBlocking {
        val code = "ABCDEFGHJK"
        val gate = PairingGate(FakePairingDao()).also { it.issue(code, 10) }
        val server = NearbyServer(code, gate, bindAddress = java.net.InetAddress.getLoopbackAddress())
        val s = async(Dispatchers.IO) { server.run { e -> if (e is NearbyServer.Event.AwaitingApproval) e.decision.complete(true) } }
        val r = NearbyClient(code).connect(listOf("127.0.0.1"), server.port) {}
        val sender = s.await()!!; server.close()
        sender to r
    }

    class Host(override val dir: File, val onProg: (Long) -> Unit = {}) : ReceiverHost {
        var done: File? = null; var failed: String? = null; var progress = 0L; var offers = 0
        override suspend fun onOffer(o: FileOffer) { offers++ }
        override suspend fun onProgress(id: String, done: Long) { progress = done; onProg(done) }
        override suspend fun onComplete(id: String, file: File) { done = file }
        override suspend fun onFailed(id: String, message: String) { failed = message }
    }

    private class Prepared(val data: ByteArray, val file: File, val offer: FileOffer, val dao: FakeChunkDao, val engine: ResumeEngine)

    private fun prepare(size: Int, chunk: Int, name: String = "movie.bin", id: String = UUID.randomUUID().toString()): Prepared = runBlocking {
        val data = ByteArray(size).also { Random(42).nextBytes(it) }
        val f = tmp.newFile().also { it.writeBytes(data) }
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val h = engine.prepare(id, ByteArrayInputStream(data), chunk)
        Prepared(data, f, FileOffer(id, name, size.toLong(), chunk, h.hex, dao.all(id).map { it.sha256!! }), dao, engine)
    }

    private fun reader(f: File, wrap: (RangeReader) -> RangeReader = { it }): RangeReader {
        val ch = RandomAccessFile(f, "r").channel
        return wrap(FileChannelReader(ch))
    }

    // ---- end to end ----
    @Test fun encryptedTransferEndToEnd() = runBlocking<Unit> {
        val p = prepare(3 * MB + 777, MB, name = "../../evil.bin")      // hostile name from the "sender"
        val (sS, rS) = pairUp()
        val out = tmp.newFolder("out"); val host = Host(out); val rdao = FakeChunkDao()
        val recv = async(Dispatchers.IO) { TransferReceiver(SecureChannel(rS.io, rS.keys.key, Role.RECEIVER), rdao, host).run() }
        val sender = TransferSender(SecureChannel(sS.io, sS.keys.key, Role.SENDER), p.engine)
        var last = 0L
        withTimeout(60_000) { sender.send(p.offer, reader(p.file)) { last = it }; sender.bye(); recv.await() }
        assertEquals(p.data.size.toLong(), last)
        val f = host.done!!
        assertEquals(out.canonicalFile, f.canonicalFile.parentFile)       // path traversal neutralised
        assertEquals("evil.bin", f.name)
        assertEquals(sha(p.data), sha(f.readBytes()))
        assertEquals(4, sender.chunksSent)
        assertTrue(p.engine.isComplete(p.offer.transferId))
        sS.close(); rS.close()
    }

    @Test fun wireBytesAreNotPlaintext() = runBlocking<Unit> {
        // A recording of the socket must not contain the file's bytes.
        val marker = ByteArray(64) { 0x5A }
        val data = ByteArray(2 * MB) { marker[it % 64] }                 // very recognisable plaintext
        val id = UUID.randomUUID().toString()
        val f = tmp.newFile().also { it.writeBytes(data) }
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val h = engine.prepare(id, ByteArrayInputStream(data), MB)
        val offer = FileOffer(id, "a.bin", data.size.toLong(), MB, h.hex, dao.all(id).map { it.sha256!! })
        val (sS, rS) = pairUp()
        val sealed = SecureChannel(sS.io, sS.keys.key, Role.SENDER)
        val cipher = sealed.dataCipher(id, data.size.toLong())
        val rec = cipher.seal(0, 0, false, data, 1000)
        assertFalse(String(rec, Charsets.ISO_8859_1).contains("ZZZZZZZZZZZZZZZZ"))
        sS.close(); rS.close()
        assertNotNull(offer)
    }

    @Test fun resumeAfterConnectionLossSendsOnlyTheRest() = runBlocking<Unit> {
        val p = prepare(6 * MB, MB)
        val out = tmp.newFolder("out"); val rdao = FakeChunkDao()
        // session 1: the receiver's phone loses the connection after 2 chunks
        run {
            val (sS, rS) = pairUp()
            val host = Host(out) { done -> if (done >= 2L * MB) rS.close() }
            val recv = async(Dispatchers.IO) { runCatching { TransferReceiver(SecureChannel(rS.io, rS.keys.key, Role.RECEIVER), rdao, host).run() } }
            val sender = TransferSender(SecureChannel(sS.io, sS.keys.key, Role.SENDER), p.engine)
            val err = runCatching { withTimeout(60_000) { sender.send(p.offer, reader(p.file)) } }.exceptionOrNull()
            assertNotNull("sender should notice the lost connection", err)
            recv.await(); sS.close()
        }
        val have = rdao.doneIndexes(p.offer.transferId).size
        assertTrue("some, not all, chunks arrived (had $have)", have in 1..5)
        p.engine.recoverAfterCrash(p.offer.transferId)     // what the service does on restart

        // session 2: NEW pairing and keys, same transfer id
        val (sS, rS) = pairUp()
        val host = Host(out)
        val recv = async(Dispatchers.IO) { TransferReceiver(SecureChannel(rS.io, rS.keys.key, Role.RECEIVER), rdao, host).run() }
        val sender = TransferSender(SecureChannel(sS.io, sS.keys.key, Role.SENDER), p.engine)
        withTimeout(60_000) { sender.send(p.offer, reader(p.file)); sender.bye(); recv.await() }
        assertEquals("only the missing chunks are sent", 6 - have, sender.chunksSent)
        assertEquals(sha(p.data), sha(host.done!!.readBytes()))
        sS.close(); rS.close()
    }

    @Test fun corruptChunkIsDetectedAndOnlyThatChunkIsResent() = runBlocking<Unit> {
        val p = prepare(4 * MB, MB)
        val (sS, rS) = pairUp()
        val out = tmp.newFolder("out"); val host = Host(out)
        val recv = async(Dispatchers.IO) { TransferReceiver(SecureChannel(rS.io, rS.keys.key, Role.RECEIVER), FakeChunkDao(), host).run() }
        val sender = TransferSender(SecureChannel(sS.io, sS.keys.key, Role.SENDER), p.engine)
        var corrupted = false
        val flaky = reader(p.file) { inner -> RangeReader { off, buf, len ->
            inner.readFully(off, buf, len)
            if (off == 2L * MB && !corrupted) { corrupted = true; buf[5] = (buf[5] + 1).toByte() }   // bad read, once
        } }
        withTimeout(60_000) { sender.send(p.offer, flaky); sender.bye(); recv.await() }
        assertTrue(corrupted)
        assertEquals(5, sender.chunksSent)                                  // 4 chunks + exactly one resend
        assertEquals(sha(p.data), sha(host.done!!.readBytes()))
        sS.close(); rS.close()
    }

    @Test fun receiverRejectsWhenThereIsNoRoom() = runBlocking<Unit> {
        val (sS, rS) = pairUp()
        val host = Host(tmp.newFolder("out"))
        val recv = async(Dispatchers.IO) { runCatching { TransferReceiver(SecureChannel(rS.io, rS.keys.key, Role.RECEIVER), FakeChunkDao(), host).run() } }
        val size = 8L * 1024 * 1024 * 1024 * 1024                              // 8 TB
        val chunk = 1 shl 30
        val offer = FileOffer(UUID.randomUUID().toString(), "huge.bin", size, chunk, "00".repeat(32),
            List(ChunkPlanner.chunkCount(size, chunk)) { "00".repeat(32) })
        val sender = TransferSender(SecureChannel(sS.io, sS.keys.key, Role.SENDER), ResumeEngine(FakeChunkDao()))
        val e = runCatching { sender.send(offer, RangeReader { _, _, _ -> }) }.exceptionOrNull()
        assertTrue(e is TransferRejectedException)
        assertTrue(e!!.message!!.contains("free space"))
        sS.close(); rS.close(); recv.cancel()
    }

    @Test fun malformedOffersAreRefused() {
        fun enc(id: String = "transfer-0001", name: String = "a", size: Long = 10, cs: Int = MB, n: Int = 1, sha: String = "0".repeat(64)) =
            java.io.ByteArrayOutputStream().also { b ->
                java.io.DataOutputStream(b).apply { writeByte(Msg.OFFER); writeUTF(id); writeUTF(name); writeLong(size); writeInt(cs)
                    writeUTF(sha); writeInt(n); write(ByteArray(32 * maxOf(n, 0))) }
            }.toByteArray()
        assertNotNull(FileOffer.decode(enc()))
        for (bad in listOf(enc(id = "../x"), enc(size = 0), enc(size = -1), enc(cs = 10), enc(n = 2), enc(sha = "zz"),
            enc(name = "x".repeat(300)), enc(size = 1L shl 50, n = 1)))
            assertThrows(java.io.IOException::class.java) { FileOffer.decode(bad) }
    }

    // ---- guards for the reflection hack (Phase 3 review point) ----
    @Test fun bouncyCastleIsPinnedAndHiddenConstructorStillExists() {
        assertEquals("BouncyCastle version changed: re-check the J-PAKE reflection shim and the proguard keep rule",
            1.80, BouncyCastleProvider().version, 0.0001)
        val c = ECSchnorrZKP::class.java.getDeclaredConstructor(org.bouncycastle.math.ec.ECPoint::class.java, java.math.BigInteger::class.java)
        assertNotNull(c)
    }
}
