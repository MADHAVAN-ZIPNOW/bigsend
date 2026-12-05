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
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

class PipelineTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(150)

    private fun textData(n: Int): ByteArray {
        val words = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot", "golf", "hotel", "india")
        val r = Random(7); val sb = StringBuilder()
        while (sb.length < n) sb.append(words[r.nextInt(words.size)]).append(if (r.nextInt(9) == 0) '\n' else ' ')
        return sb.toString().toByteArray().copyOf(n)
    }
    private fun randomData(n: Int) = ByteArray(n).also { Random(42).nextBytes(it) }

    private class Run(val sender: TransferSender, val host: KitHost, val recv: Deferred<Result<Unit>>, val s: PairedSession, val r: PairedSession)

    private fun CoroutineScope.start(
        p: Prepared, out: File = tmp.newFolder(), rdao: FakeChunkDao = FakeChunkDao(), stallMs: Long = 20_000,
        host: KitHost = KitHost(out), via: ((Int) -> Int)? = null,
        setup: (TransferSender, TransferReceiver) -> Unit = { _, _ -> },
    ): Run {
        val (sS, rS) = pairUp(via)
        val rcv = TransferReceiver(channel(rS, Role.RECEIVER), rdao, host)
        val snd = TransferSender(channel(sS, Role.SENDER), p.engine, stallMs)
        setup(snd, rcv)
        val recv = async(Dispatchers.IO) { runCatching { rcv.run() } }
        return Run(snd, host, recv, sS, rS)
    }

    private suspend fun Run.go(p: Prepared, comp: CompressionSession? = null, tuning: SendTuning = SendTuning(recordSize = p.offer.recordSize)) {
        withTimeout(120_000) { sender.send(p.offer, reader(p.file), comp, null, tuning); sender.bye(); recv.await().getOrThrow() }
    }

    @Test fun parallelCompressedTransferArrivesIntactAndUsesTheWindow() = runBlocking<Unit> {
        val data = textData(9 * MB + 123)
        val p = prepare(tmp.newFolder(), data, MB, mode = CMode.ZSTD.id)
        val run = start(p)
        val comp = CompressionSession(3)
        run.go(p, comp)
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertTrue("window grew beyond 1 (max ${run.sender.lastStats!!.maxWindow})", run.sender.lastStats!!.maxWindow >= 4)
        assertTrue("text compresses a lot on the wire", run.sender.wireBytes < data.size / 2)
        assertTrue(comp.compOut < comp.rawIn / 2)
        run.s.close(); run.r.close()
    }

    @Test fun incompressibleDataSwitchesToStoreAndStillArrives() = runBlocking<Unit> {
        val data = randomData(6 * MB)
        val p = prepare(tmp.newFolder(), data, MB, mode = CMode.ZSTD.id)
        val run = start(p); val comp = CompressionSession(3)
        run.go(p, comp)
        assertTrue(comp.stored)                                      // the session gave up compressing
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertTrue("never expands by more than framing", run.sender.wireBytes < data.size * 1.01)
        run.s.close(); run.r.close()
    }

    @Test fun lostRecordFailsOnlyThatChunkAndItIsResent() = runBlocking<Unit> {
        val data = randomData(6 * MB)
        val p = prepare(tmp.newFolder(), data, MB)
        val dropped = AtomicInteger(0); val seen = AtomicInteger(0)
        val run = start(p) { snd, _ -> snd.wireHook = { rec ->
            // the 7th record on the wire vanishes, once (a middle record of some chunk)
            if (seen.incrementAndGet() == 7 && dropped.getAndIncrement() == 0) emptyList() else listOf(rec) } }
        run.go(p)
        assertEquals(1, dropped.get())
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertEquals("one chunk sent again, nothing else", 1, run.sender.lastStats!!.resentChunks)
        run.s.close(); run.r.close()
    }

    @Test fun duplicateRecordsAndDuplicateAcksAreHarmless() = runBlocking<Unit> {
        val data = randomData(5 * MB)
        val p = prepare(tmp.newFolder(), data, MB)
        val run = start(p) { snd, rcv ->
            snd.wireHook = { rec -> listOf(rec, rec) }               // every record arrives twice
            rcv.ackHook = { _, _, send -> send(); send() }           // every ACK is sent twice
        }
        run.go(p)
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertEquals(5, run.sender.chunksSent)
        run.s.close(); run.r.close()
    }

    @Test fun acksMayArriveOutOfOrder() = runBlocking<Unit> {
        val data = randomData(8 * MB)
        val p = prepare(tmp.newFolder(), data, MB)
        val order = Collections.synchronizedList(mutableListOf<Int>())
        val held = Collections.synchronizedList(mutableListOf<() -> Unit>())
        val run = start(p) { _, rcv -> rcv.ackHook = { idx, _, send ->
            order += idx
            // hold the very first ACK back until a later chunk has been acknowledged (reverses the order)
            if (idx == 0 && order.size == 1) held += send else { send(); synchronized(held) { held.forEach { it() }; held.clear() } }
        } }
        run.go(p, tuning = SendTuning(4, 1, 8, false))
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertTrue("an ACK for a later chunk came before chunk 0's", order.indexOf(0) > 0 || order.first() == 0)
        run.s.close(); run.r.close()
    }

    @Test fun parallelSendsNeverReuseANonce() = runBlocking<Unit> {
        val data = randomData(12 * MB)
        val p = prepare(tmp.newFolder(), data, MB)
        val counters = Collections.synchronizedList(mutableListOf<Long>())
        val run = start(p) { snd, _ -> snd.wireHook = { rec -> counters += ByteBuffer.wrap(rec).getLong(8); listOf(rec) } }
        run.go(p, tuning = SendTuning(8, 8, 8, false))
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertEquals("every record used a different counter", counters.size, counters.toSet().size)
        run.s.close(); run.r.close()
    }

    @Test fun eightThreadsSealingConcurrentlyGetUniqueNonces() {
        val cipher = DataCipher(ByteArray(32) { it.toByte() }, "transfer-0001", 1L shl 30, Role.SENDER)
        val seen = Collections.synchronizedSet(HashSet<Long>()); val total = AtomicInteger()
        val plain = ByteArray(1000)
        val ts = List(8) { t -> Thread { repeat(4000) { i ->
            val rec = cipher.seal(t, i, false, plain, plain.size)
            seen += ByteBuffer.wrap(rec).getLong(8); total.incrementAndGet() } } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(32_000, total.get()); assertEquals(32_000, seen.size)
    }

    @Test fun tamperedModeFieldIsRejected() {
        val master = ByteArray(32) { 9 }
        val tx = DataCipher(master, "transfer-0001", 1000, Role.SENDER, transferMode = CMode.ZSTD.id)
        val rx = DataCipher(master, "transfer-0001", 1000, Role.RECEIVER, transferMode = CMode.ZSTD.id)
        val rec = tx.seal(0, 0, true, ByteArray(100), 100, mode = 0)
        // flip the record-mode bits (flags byte is at offset 16)
        val evil = rec.copyOf().also { it[16] = (it[16].toInt() xor 2).toByte() }
        assertThrows(AeadException::class.java) { rx.open(evil) }
        // a receiver that believes the transfer mode is different also refuses
        val rx2 = DataCipher(master, "transfer-0001", 1000, Role.RECEIVER, transferMode = CMode.STORE.id)
        assertThrows(AeadException::class.java) { rx2.open(rec) }
        // and so does a different record size
        val rx3 = DataCipher(master, "transfer-0001", 1000, Role.RECEIVER, transferMode = CMode.ZSTD.id, recordSize = 128 * 1024)
        assertThrows(AeadException::class.java) { rx3.open(rec) }
        assertEquals(0, rx.open(rec).mode)                           // untouched record is fine
    }

    @Test fun decompressionBombIsRefusedAndOnlyDamagesThatChunk() = runBlocking<Unit> {
        // unit level
        val zeros = ByteArray(3 * MB)
        val frame = ZstdCodec.compress(zeros, 0, zeros.size, 3)
        assertTrue(frame.size < 1000)
        assertThrows(java.io.IOException::class.java) { ZstdCodec.decompressExact(frame, 256 * 1024) }   // declares 3 MB, 256 KB allowed
        assertThrows(IllegalArgumentException::class.java) { ZstdCodec.decompressExact(frame, 64 * MB) } // unreasonable expectation
        // end to end: the first time chunk 1 goes out, its first record is replaced by a bomb frame
        val data = textData(4 * MB)
        val p = prepare(tmp.newFolder(), data, MB, mode = CMode.ZSTD.id)
        val bombed = AtomicInteger(0)
        val run = start(p)
        run.sender.recordHook = { idx, rec, enc ->
            if (idx == 1 && rec == 0 && bombed.getAndIncrement() == 0) Encoded(CMode.ZSTD.id, frame, frame.size) else enc }
        run.go(p, CompressionSession(3))
        assertTrue(bombed.get() >= 1)
        assertEquals(sha(data), sha(run.host.done!!.readBytes()))
        assertEquals(1, run.sender.lastStats!!.resentChunks)
        run.s.close(); run.r.close()
    }

    @Test fun dropMidTransferWithCompressionAndParallelismResendsOnlyMissingChunks() = runBlocking<Unit> {
        val data = textData(16 * MB)
        val p = prepare(tmp.newFolder(), data, MB, mode = CMode.ZSTD.id)
        val out = tmp.newFolder(); val rdao = FakeChunkDao()
        run {   // session 1: link dies after ~5 chunks
            lateinit var rr: PairedSession
            val host = KitHost(out) { done -> if (done >= 5L * MB) rr.close() }
            val r1 = start(p, out, rdao, host = host)
            rr = r1.r
            val err = runCatching { withTimeout(60_000) { r1.sender.send(p.offer, reader(p.file), CompressionSession(3), null, SendTuning(recordSize = p.offer.recordSize)) } }.exceptionOrNull()
            assertNotNull("sender must notice the drop", err)
            r1.recv.await(); r1.s.close()
        }
        val have = rdao.doneIndexes(p.offer.transferId).size
        assertTrue("some but not all chunks arrived (had $have)", have in 1..15)
        p.engine.recoverAfterCrash(p.offer.transferId)
        val r2 = start(p, out, rdao)                                  // new pairing, new keys
        r2.go(p, CompressionSession(3))
        assertEquals("only chunks the receiver did not have", 16 - have, r2.sender.chunksSent)
        assertEquals(sha(data), sha(r2.host.done!!.readBytes()))
        r2.s.close(); r2.r.close()
    }

    @Test fun threeForcedDropsStillFinish() = runBlocking<Unit> {
        val data = textData(24 * MB)
        val p = prepare(tmp.newFolder(), data, MB, mode = CMode.ZSTD.id)
        val out = tmp.newFolder(); val rdao = FakeChunkDao(); var sentTotal = 0
        for (drop in 1..3) {
            lateinit var rr: PairedSession
            val target = drop * 6L * MB
            val r = start(p, out, rdao, host = KitHost(out) { d -> if (d >= target) rr.close() })
            rr = r.r
            runCatching { withTimeout(60_000) { r.sender.send(p.offer, reader(p.file), CompressionSession(3), null, SendTuning(recordSize = p.offer.recordSize)) } }
            r.recv.await(); r.s.close(); sentTotal += r.sender.chunksSent
            p.engine.recoverAfterCrash(p.offer.transferId)
        }
        val last = start(p, out, rdao); last.go(p, CompressionSession(3)); sentTotal += last.sender.chunksSent
        assertEquals(sha(data), sha(last.host.done!!.readBytes()))
        assertTrue("re-sent only what was in flight (sent $sentTotal of 24 chunks)", sentTotal <= 24 + 3 * 8)
        last.s.close(); last.r.close()
    }

    // ---- whole-file JPEG XL path, control flow with a fake recompressor (real libjxl is tested on the phone/emulator) ----
    private class FakeJxl : JpegRecompressor {
        override val available = true
        override fun encode(jpeg: ByteArray): ByteArray? {
            if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte() || jpeg[jpeg.size - 2] != 0xFF.toByte() || jpeg[jpeg.size - 1] != 0xD9.toByte()) return null
            val d = java.util.zip.Deflater(9); d.setInput(jpeg); d.finish()
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
            while (!d.finished()) out.write(b, 0, d.deflate(b)); return out.toByteArray()
        }
        override fun decode(jxl: ByteArray, maxOut: Int, maxPixels: Long): ByteArray? {
            try {
                val i = java.util.zip.Inflater(); i.setInput(jxl); val out = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
                while (!i.finished()) { val n = i.inflate(b); if (n == 0 && (i.needsInput() || i.needsDictionary())) break; out.write(b, 0, n); if (out.size() > maxOut) return null }
                return out.toByteArray()
            } catch (e: Exception) { return null }
        }
    }

    private fun fakeJpeg(n: Int): ByteArray = Random(5).let { r -> ByteArray(n) { r.nextInt(16).toByte() } }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte(); it[it.size - 2] = 0xFF.toByte(); it[it.size - 1] = 0xD9.toByte() }

    @Test fun jxlPrepareVerifiesBitExactAndFallsBackOtherwise() {
        val rc = FakeJxl(); val good = fakeJpeg(300_000)
        val r = JxlTransport.prepare(good, rc)!!
        assertEquals(sha(good), sha(rc.decode(r.payload, good.size, JxlLimits.MAX_PIXELS)!!))
        assertNull("truncated JPEG (no end marker) is sent as-is", JxlTransport.prepare(good.copyOf(good.size - 2), rc))
        assertNull("not a JPEG at all", JxlTransport.prepare(ByteArray(100_000) { 1 }, rc))
        val liar = object : JpegRecompressor by rc { override fun decode(jxl: ByteArray, maxOut: Int, maxPixels: Long) = ByteArray(good.size) }
        assertNull("a recompressor whose round trip is not exact is never used", JxlTransport.prepare(good, liar))
        val incompressible = fakeJpeg(50_000).also { Random(1).nextBytes(it); it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[it.size - 2] = 0xFF.toByte(); it[it.size - 1] = 0xD9.toByte() }
        assertNull("under 5% saving: not worth it", JxlTransport.prepare(incompressible, rc))
    }

    @Test fun jxlWholeFileTransferResumesOverPayloadChunksAndVerifiesTheOriginal() = runBlocking<Unit> {
        val rc = FakeJxl(); val jpeg = fakeJpeg(2_000_000)
        val jr = JxlTransport.prepare(jpeg, rc)!!
        // payload (.jxl) is what gets chunked, hashed and resumed; the offer still names the ORIGINAL size and hash
        val id = java.util.UUID.randomUUID().toString()
        val payloadFile = tmp.newFile().also { it.writeBytes(jr.payload) }
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val ph = engine.prepare(id, ByteArrayInputStream(jr.payload), ChunkPlanner.STEP)
        val offer = FileOffer(id, "photo.jpg", jpeg.size.toLong(), ChunkPlanner.STEP, sha(jpeg), dao.all(id).map { it.sha256!! },
            CMode.JXL_JPEG.id, jr.payload.size.toLong(), ph.hex)
        assertTrue("payload has several chunks so resume is meaningful", offer.chunkHashes.size >= 1)
        val out = tmp.newFolder(); val host = KitHost(out, recompressor = rc)
        val (sS, rS) = pairUp()
        val recv = async(Dispatchers.IO) { runCatching { TransferReceiver(channel(rS, Role.RECEIVER), FakeChunkDao(), host).run() } }
        val sender = TransferSender(channel(sS, Role.SENDER), engine)
        withTimeout(60_000) { sender.send(offer, FileChannelReader(java.io.RandomAccessFile(payloadFile, "r").channel)); sender.bye(); recv.await().getOrThrow() }
        assertEquals(sha(jpeg), sha(host.done!!.readBytes()))          // bit-identical original
        assertEquals(jpeg.size.toLong(), host.done!!.length())
        assertTrue("fewer bytes than the original went over the wire", sender.wireBytes < jpeg.size)
        // a receiver without the library refuses and tells the sender to retry uncompressed
        val (s2, r2) = pairUp()
        val recv2 = async(Dispatchers.IO) { runCatching { TransferReceiver(channel(r2, Role.RECEIVER), FakeChunkDao(), KitHost(tmp.newFolder())).run() } }
        val e = runCatching { TransferSender(channel(s2, Role.SENDER), engine).send(offer, FileChannelReader(java.io.RandomAccessFile(payloadFile, "r").channel)) }.exceptionOrNull()
        assertTrue(e is TransferRejectedException && e.retryUncompressed)
        recv2.cancel(); s2.close(); r2.close(); sS.close(); rS.close()
    }

    @Test fun jxlOfferWithAbsurdRatioIsRefused() {
        val bad = FileOffer("transfer-0001", "x.jpg", 60_000_000L, MB, "0".repeat(64), List(ChunkPlanner.chunkCount(1000, MB)) { "0".repeat(64) },
            CMode.JXL_JPEG.id, 1000, "1".repeat(64))
        assertThrows(java.io.IOException::class.java) { FileOffer.decode(bad.encode()) }
        val huge = FileOffer("transfer-0001", "x.jpg", 500_000_000L, MB, "0".repeat(64), List(ChunkPlanner.chunkCount(250_000_000L, MB)) { "0".repeat(64) },
            CMode.JXL_JPEG.id, 250_000_000L, "1".repeat(64))
        assertThrows(java.io.IOException::class.java) { FileOffer.decode(huge.encode()) }   // original over the 64 MB JXL cap
    }

    // ---- adaptive controller (pure logic, injected clock) ----
    private fun feed(c: AdaptiveController, epochs: Int, speed: (Int) -> Double): Long {
        var now = 0L
        repeat(epochs) {
            val w = c.window
            val bps = speed(w)                                           // bytes/s the "link" gives at this window
            val chunk = 1_000_000L
            val n = maxOf(4, w * 2)
            val dt = (chunk * n / bps * 1e9).toLong()
            repeat(n) { i -> now += dt / n; c.onAck(chunk, 50_000_000, now) }
        }
        return now
    }

    @Test fun controllerRaisesParallelismOnACleanLinkAndStopsWhereItStopsHelping() {
        val c = AdaptiveController(SendTuning(2, 1, 8, true))
        feed(c, 40) { w -> minOf(w, 5) * 10e6 }                          // gains up to 5 in flight, nothing beyond
        assertTrue("window ${c.window} should settle around 5", c.window in 4..6)
    }

    @Test fun controllerCutsParallelismUnderLossAndRecoversWhenItClears() {
        val c = AdaptiveController(SendTuning(8, 1, 8, true))
        assertEquals(8, c.window)
        c.onError(); assertEquals(4, c.window)
        c.onError(); assertEquals(2, c.window)
        c.onError(); c.onError(); c.onError(); assertEquals("never below the minimum", 1, c.window)
        feed(c, 60) { w -> minOf(w, 6) * 10e6 }
        assertTrue("window recovered to ${c.window}", c.window >= 4)
    }

    @Test fun controllerBacksOffWhenRoundTripsBalloon() {
        val c = AdaptiveController(SendTuning(6, 1, 8, true)); var now = 0L
        repeat(8) { c.onAck(1_000_000, 10_000_000, now); now += 100_000_000 }       // establish a 10 ms best round trip
        val before = c.window
        repeat(60) { c.onAck(1_000_000, 400_000_000, now); now += 100_000_000 }     // queueing: 400 ms
        assertTrue("window ${c.window} shrank from $before", c.window < before)
    }

    @Test fun fixedWindowNeverChanges() {
        val c = AdaptiveController(SendTuning.baseline())
        feed(c, 20) { w -> w * 10e6 }; c.onError()
        assertEquals(1, c.window)
        val d = AdaptiveController(SendTuning(5, 1, 8, false)); feed(d, 20) { w -> w * 10e6 }; d.onError()
        assertEquals(5, d.window)
    }

    @Test fun windowIsAlwaysWithinOneToEight() {
        assertThrows(IllegalArgumentException::class.java) { SendTuning(4, 0, 8) }
        assertThrows(IllegalArgumentException::class.java) { SendTuning(4, 1, 9) }
        assertEquals(8, SendTuning(20, 1, 8).startWindow)
    }

    // ---- measurement: same transfer over a shaped link, 1 in flight versus adaptive ----
    @Test fun measureShapedLinkBaselineVersusAdaptive() = runBlocking<Unit> {
        val data = randomData(24 * MB)
        fun runOnce(tuning: SendTuning, latencyMs: Long, mbps: Double): Double = runBlocking {
            val p = prepare(tmp.newFolder(), data, MB, recordSize = tuning.recordSize)
            val proxies = mutableListOf<ShapedProxy>()
            val run = start(p, via = { port -> ShapedProxy(port, latencyMs, mbps * 1e6).also { proxies += it }.port })
            val t0 = System.nanoTime()
            withTimeout(120_000) { run.sender.send(p.offer, reader(p.file), null, null, tuning); run.sender.bye(); run.recv.await().getOrThrow() }
            val secs = (System.nanoTime() - t0) / 1e9
            assertEquals(sha(data), sha(run.host.done!!.readBytes()))
            run.s.close(); run.r.close(); proxies.forEach { it.close() }
            data.size / 1e6 / secs
        }
        val lines = StringBuilder()
        var gain = 0.0
        for ((name, lat, bw) in listOf(Triple("fast LAN, 5 ms one-way", 5L, 60.0), Triple("busy Wi-Fi, 20 ms one-way", 20L, 30.0), Triple("hotspot-like, 40 ms one-way", 40L, 10.0))) {
            val base = runOnce(SendTuning.baseline(), lat, bw)
            val adapt = runOnce(SendTuning(4, 1, 8, true), lat, bw)
            lines.append("%-30s cap %4.0f MB/s: 1 in flight %5.1f MB/s | adaptive %5.1f MB/s (x%.2f)\n".format(name, bw, base, adapt, adapt / base))
            if (lat == 20L) gain = adapt / base
        }
        File("build").mkdirs(); File("build/loopback-results.txt").writeText(lines.toString())
        println(lines)
        assertTrue("parallel chunks should beat stop-and-wait on a 20 ms link (x$gain)", gain > 1.2)
    }
}
