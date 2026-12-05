package com.bigsend.app.net

import com.bigsend.app.compress.*
import com.bigsend.app.crypto.*
import com.bigsend.app.engine.*
import com.bigsend.app.testkit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Phase 5C: the incremental (background) whole-file hash must always equal a one-shot hash, and never let bad data through. */
class VerifyTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(240)

    private val CS = 300 * 1024                                           // chunk size for the pure hasher tests
    private fun randomBytes(n: Int, seed: Long = 1) = ByteArray(n).also { Random(seed).nextBytes(it) }
    private fun oneShot(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHex()

    private class HasherRig(val data: ByteArray, val file: File, chunk: Int) {
        val total = ChunkPlanner.chunkCount(data.size.toLong(), chunk)
        val done: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val hasher = PrefixHasher(file, data.size.toLong(), chunk, total, { it in done }, syncEveryBytes = 1L shl 20)
        fun mark(i: Int) { done += i; hasher.poke() }
    }
    private fun rig(size: Int = 3_300_000): HasherRig {
        val d = randomBytes(size); val f = tmp.newFile().also { it.writeBytes(d) }
        return HasherRig(d, f, CS)
    }

    @Test fun inOrderEqualsOneShot() = runBlocking<Unit> {
        val r = rig(); (0 until r.total).forEach { r.done += it }
        assertEquals(oneShot(r.data), withTimeout(30_000) { r.hasher.run() })
        assertEquals(r.data.size.toLong(), r.hasher.hashedBytes)
    }

    @Test fun outOfOrderEqualsOneShot() = runBlocking<Unit> {
        val r = rig(); val job = async(Dispatchers.IO) { r.hasher.run() }
        for (i in (0 until r.total).shuffled(Random(5))) { r.mark(i); delay(3) }
        assertEquals(oneShot(r.data), withTimeout(30_000) { job.await() })
    }

    @Test fun parallelArrivalEqualsOneShot() = runBlocking<Unit> {
        val r = rig(6_000_000); val job = async(Dispatchers.IO) { r.hasher.run() }
        val order = (0 until r.total).shuffled(Random(9))
        val next = AtomicInteger(0)
        val ts = List(4) { Thread { while (true) { val k = next.getAndIncrement(); if (k >= order.size) break; r.mark(order[k]); Thread.sleep(1) } } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(oneShot(r.data), withTimeout(30_000) { job.await() })
    }

    @Test fun resumedPrefixIsHashedInTheBackground() = runBlocking<Unit> {
        val r = rig(); (0 until 6).forEach { r.done += it }              // chunks a previous session already stored and verified
        val job = async(Dispatchers.IO) { r.hasher.run() }; r.hasher.poke()
        withTimeout(10_000) { while (r.hasher.coveredChunks < 6) delay(5) }   // prefix hashed before any new chunk arrives
        for (i in 6 until r.total) { r.mark(i); delay(2) }
        assertEquals(oneShot(r.data), withTimeout(30_000) { job.await() })
    }

    @Test fun aCorruptChunkIsNeverHashedUntilItIsRepaired() = runBlocking<Unit> {
        val r = rig()
        val good = r.data.copyOfRange(3 * CS, 4 * CS)
        RandomAccessFileWrite(r.file, 3L * CS, ByteArray(CS) { 0x55 })       // chunk 3 arrived damaged: bytes on disk are wrong, chunk NOT marked done
        val job = async(Dispatchers.IO) { r.hasher.run() }
        for (i in (0 until r.total).filter { it != 3 }) r.mark(i)
        delay(400)
        assertEquals("hasher must stop in front of the unverified chunk", 3, r.hasher.coveredChunks)
        assertTrue(job.isActive)
        RandomAccessFileWrite(r.file, 3L * CS, good)                          // chunk re-sent, verified, then marked done
        r.mark(3)
        assertEquals("final digest is of the repaired file, equal to a one-shot hash", oneShot(r.data), withTimeout(30_000) { job.await() })
    }

    @Suppress("FunctionName")
    private fun RandomAccessFileWrite(f: File, at: Long, b: ByteArray) = java.io.RandomAccessFile(f, "rw").use { it.seek(at); it.write(b) }

    // ---------- through the real sender/receiver ----------
    private class Run(val sender: TransferSender, val rcv: TransferReceiver, val host: KitHost, val recv: Deferred<Result<Unit>>, val s: PairedSession, val r: PairedSession)

    private fun CoroutineScope.start(p: Prepared, out: File = tmp.newFolder(), rdao: FakeChunkDao = FakeChunkDao(), host: KitHost = KitHost(out, recompressor = null),
                                     setup: (TransferSender, TransferReceiver) -> Unit = { _, _ -> }): Run {
        val (sS, rS) = pairUp()
        val rcv = TransferReceiver(channel(rS, Role.RECEIVER), rdao, host)
        val snd = TransferSender(channel(sS, Role.SENDER), p.engine, 30_000)
        setup(snd, rcv)
        return Run(snd, rcv, host, async(Dispatchers.IO) { runCatching { rcv.run() } }, sS, rS)
    }

    private suspend fun Run.go(p: Prepared, tuning: SendTuning = SendTuning(recordSize = p.offer.recordSize), phases: MutableList<SendPhase>? = null) {
        withTimeout(120_000) {
            sender.send(p.offer, reader(p.file), null, null, tuning, { ph, _ -> phases?.let { if (it.lastOrNull() != ph) it += ph } }) {}
            sender.bye(); recv.await().getOrThrow()
        }
    }

    private fun data(n: Int) = randomBytes(n, 42)

    @Test fun normalTransferDoesNotRereadTheFileAndHashesEqual() = runBlocking<Unit> {
        val d = data(9 * MB + 5); val p = prepare(tmp.newFolder(), d, MB)
        val run = start(p); run.go(p)
        assertEquals(sha(d), sha(run.host.done!!.readBytes()))
        val t = run.host.timings!!
        assertEquals("nothing re-read after the last chunk", 0L, t.reReadBytes)
        assertEquals("the incremental hash covers every byte", d.size.toLong(), run.rcv.lastBackgroundHashedBytes)
        run.s.close(); run.r.close()
    }

    @Test fun oldBehaviourStillWorksAndRereadsEverything() = runBlocking<Unit> {
        val d = data(6 * MB); val p = prepare(tmp.newFolder(), d, MB)
        val run = start(p) { _, rcv -> rcv.incrementalVerify = false }; run.go(p)
        assertEquals(sha(d), sha(run.host.done!!.readBytes()))
        assertEquals(d.size.toLong(), run.host.timings!!.reReadBytes)
        run.s.close(); run.r.close()
    }

    @Test fun outOfOrderParallelAndCorruptedChunkStillEqualOneShot() = runBlocking<Unit> {
        val d = data(16 * MB); val p = prepare(tmp.newFolder(), d, MB)
        val damaged = AtomicInteger(0)
        val held = Collections.synchronizedList(mutableListOf<() -> Unit>())
        val run = start(p) { snd, rcv ->
            snd.recordHook = { idx, rec, enc ->                           // chunk 5 is damaged once, in flight
                if (idx == 5 && rec == 1 && damaged.getAndIncrement() == 0) Encoded(CMode.STORE.id, enc.data.copyOf().also { it[10] = (it[10] + 1).toByte() }, enc.len) else enc }
            rcv.ackHook = { idx, _, send -> if (idx == 2 && held.isEmpty()) held += send else { send(); synchronized(held) { held.forEach { it() }; held.clear() } } }
        }
        run.go(p, SendTuning(8, 8, 8, false))
        assertEquals(sha(d), sha(run.host.done!!.readBytes()))
        assertEquals(1, run.sender.lastStats!!.resentChunks)
        assertEquals(0L, run.host.timings!!.reReadBytes)
        run.s.close(); run.r.close()
    }

    @Test fun resumeAfterDropHashesTheExistingPrefixInTheBackground() = runBlocking<Unit> {
        val d = data(16 * MB); val p = prepare(tmp.newFolder(), d, MB)
        val out = tmp.newFolder(); val rdao = FakeChunkDao()
        run {
            lateinit var rr: PairedSession
            val r1 = start(p, out, rdao, KitHost(out) { done -> if (done >= 6L * MB) rr.close() })
            rr = r1.r
            runCatching { withTimeout(60_000) { r1.sender.send(p.offer, reader(p.file), null, null, SendTuning(recordSize = p.offer.recordSize)) } }
            r1.recv.await(); r1.s.close()
        }
        val have = rdao.doneIndexes(p.offer.transferId).size
        assertTrue("had $have", have in 1..15)
        p.engine.recoverAfterCrash(p.offer.transferId)
        val r2 = start(p, out, rdao); r2.go(p)
        assertEquals(sha(d), sha(r2.host.done!!.readBytes()))
        assertEquals(0L, r2.host.timings!!.reReadBytes)
        assertEquals(d.size.toLong(), r2.rcv.lastBackgroundHashedBytes)
        r2.s.close(); r2.r.close()
    }

    @Test fun wrongWholeFileHashDiscardsTheFile() = runBlocking<Unit> {
        val d = data(5 * MB); val p = prepare(tmp.newFolder(), d, MB)
        val bad = FileOffer(p.offer.transferId, "x.bin", p.offer.size, p.offer.chunkSize, "0".repeat(64), p.offer.chunkHashes)   // chunk hashes right, whole-file hash wrong
        val out = tmp.newFolder(); val rdao = FakeChunkDao(); val host = KitHost(out)
        val (sS, rS) = pairUp()
        val recv = async(Dispatchers.IO) { runCatching { TransferReceiver(channel(rS, Role.RECEIVER), rdao, host).run() } }
        val err = runCatching { withTimeout(60_000) { TransferSender(channel(sS, Role.SENDER), p.engine).send(bad, reader(p.file)) } }.exceptionOrNull()
        assertNotNull("sender is told the check failed", err)
        assertNull(host.done)
        assertTrue("no finished file and no temp file left", out.listFiles()!!.isEmpty())
        assertTrue("saved chunk rows are discarded too", rdao.all(p.offer.transferId).isEmpty())
        recv.cancel(); sS.close(); rS.close()
    }

    @Test fun statesComeInTheRightOrderForAPlainFile() = runBlocking<Unit> {
        val d = data(8 * MB); val p = prepare(tmp.newFolder(), d, MB)
        val run = start(p); val sendPhases = mutableListOf<SendPhase>()
        run.go(p, phases = sendPhases)
        assertEquals(listOf("RECEIVED", "VERIFYING", "SAVED"), run.host.events.toList())
        assertEquals(SendPhase.DELIVERED, sendPhases.first())
        assertTrue("sender saw the receiver's verifying phase after DELIVERED: $sendPhases", sendPhases.indexOf(SendPhase.DELIVERED) == 0)
        run.s.close(); run.r.close()
    }

    @Test fun statesComeInTheRightOrderForARestoredPhoto() = runBlocking<Unit> {
        val rc = object : JpegRecompressor {
            override val available = true
            override fun encode(jpeg: ByteArray): ByteArray? { val d = java.util.zip.Deflater(9); d.setInput(jpeg); d.finish(); val o = java.io.ByteArrayOutputStream(); val b = ByteArray(8192); while (!d.finished()) o.write(b, 0, d.deflate(b)); return o.toByteArray() }
            override fun decode(jxl: ByteArray, maxOut: Int, maxPixels: Long): ByteArray? = try {
                val i = java.util.zip.Inflater(); i.setInput(jxl); val o = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
                while (!i.finished()) { val n = i.inflate(b); if (n == 0) break; o.write(b, 0, n) }; o.toByteArray() } catch (e: Exception) { null }
        }
        val jpeg = Random(5).let { r -> ByteArray(1_500_000) { r.nextInt(16).toByte() } }.also { it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[it.size - 2] = 0xFF.toByte(); it[it.size - 1] = 0xD9.toByte() }
        val jr = JxlTransport.prepare(jpeg, rc)!!
        val id = java.util.UUID.randomUUID().toString(); val pf = tmp.newFile().also { it.writeBytes(jr.payload) }
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val ph = engine.prepare(id, java.io.ByteArrayInputStream(jr.payload), ChunkPlanner.STEP)
        val offer = FileOffer(id, "p.jpg", jpeg.size.toLong(), ChunkPlanner.STEP, sha(jpeg), dao.all(id).map { it.sha256!! }, CMode.JXL_JPEG.id, jr.payload.size.toLong(), ph.hex)
        val out = tmp.newFolder(); val host = KitHost(out, recompressor = rc)
        val (sS, rS) = pairUp()
        val recv = async(Dispatchers.IO) { runCatching { TransferReceiver(channel(rS, Role.RECEIVER), FakeChunkDao(), host).run() } }
        val sender = TransferSender(channel(sS, Role.SENDER), engine); val sp = mutableListOf<SendPhase>()
        withTimeout(60_000) { sender.send(offer, FileChannelReader(java.io.RandomAccessFile(pf, "r").channel), null, null, SendTuning(recordSize = offer.recordSize), { p, _ -> if (sp.lastOrNull() != p) sp += p }) {}; sender.bye(); recv.await().getOrThrow() }
        assertEquals(sha(jpeg), sha(host.done!!.readBytes()))
        assertEquals(listOf("RECEIVED", "RESTORING", "SAVED"), host.events.filter { it != "VERIFYING" })   // VERIFYING is skipped when the background hasher already finished
        assertEquals(SendPhase.RESTORING, sp.last()); assertEquals(SendPhase.DELIVERED, sp.first())
        assertTrue("payload not re-read after the last chunk", host.timings!!.reReadBytes == 0L)
        sS.close(); rS.close()
    }

    @Test fun peerStatusMessagesAreAuthenticatedAndHostileOnesAreRefused() {
        // STATUS is an ordinary control message: sealed with the session's control key, so a forged or replayed one fails to open.
        val master = ByteArray(32) { 3 }
        val tx = ControlCipher(master, Role.RECEIVER); val rx = ControlCipher(master, Role.SENDER)
        val m = tx.seal(byteArrayOf(Msg.STATUS.toByte(), ReceivePhase.VERIFYING.code.toByte(), 50))
        assertEquals(Msg.STATUS, rx.open(m)[0].toInt())
        assertThrows(AeadException::class.java) { rx.open(m) }                                      // replay
        val forged = tx.seal(byteArrayOf(Msg.STATUS.toByte(), 2, 50)).also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThrows(AeadException::class.java) { rx.open(forged) }                                  // tampered
        assertNull(ReceivePhase.of(99))
    }

    // ---------- measurement: end of transfer, old behaviour versus new, on this PC ----------
    @Test fun measureEndOfTransferOldVersusNew() = runBlocking<Unit> {
        val mb = 384; val chunk = 16 * MB
        val src = tmp.newFile("big.bin")
        java.io.FileOutputStream(src).buffered(1 shl 20).use { o -> val r = Random(3); val b = ByteArray(1 shl 20); repeat(mb) { r.nextBytes(b); o.write(b) } }
        val lines = StringBuilder("Target G check on this PC: $mb MB file, 16 MB chunks, loopback, no network shaping\n")
        for ((label, incremental) in listOf("OLD (re-read the whole file at the end)" to false, "NEW (background hasher)" to true)) {
            val id = java.util.UUID.randomUUID().toString()
            val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
            val h = FileInputStream(src).use { engine.prepare(id, it, chunk) }
            val offer = FileOffer(id, "big.bin", src.length(), chunk, h.hex, dao.all(id).map { it.sha256!! })
            val out = tmp.newFolder(); val host = KitHost(out)
            val (sS, rS) = pairUp()
            val rcv = TransferReceiver(channel(rS, Role.RECEIVER), FakeChunkDao(), host).also { it.incrementalVerify = incremental }
            val recv = async(Dispatchers.IO) { runCatching { rcv.run() } }
            val sender = TransferSender(channel(sS, Role.SENDER), engine)
            withTimeout(200_000) { sender.send(offer, reader(src)); sender.bye(); recv.await().getOrThrow() }
            val st = sender.lastStats!!; val t = host.timings!!
            val got = FileInputStream(host.done!!).use { s -> val md = MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 20); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }; md.digest().toHex() }
            assertEquals(h.hex, got)
            lines.append("$label: ${st.tailMs} ms from the last acknowledged chunk to done (sender view); receiver ${t.summary()}\n")
            sS.close(); rS.close()
        }
        File("build").mkdirs(); File("build/end-timings.txt").writeText(lines.toString()); println(lines)
    }
}
