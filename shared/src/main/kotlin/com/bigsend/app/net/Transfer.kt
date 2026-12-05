package com.bigsend.app.net

import com.bigsend.app.compress.*
import com.bigsend.app.crypto.*
import com.bigsend.app.data.ChunkDao
import com.bigsend.app.data.ChunkEntity
import com.bigsend.app.data.ChunkState
import com.bigsend.app.engine.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** After pairing, all traffic goes through here: control and file records are both ChaCha20-Poly1305 sealed. */
class SecureChannel(val io: FrameIO, private val master: ByteArray, val role: Role) {
    private val ctrl = ControlCipher(master, role)
    fun sendControl(msg: ByteArray) = io.write(T.CTRL, ctrl.seal(msg))
    fun openControl(payload: ByteArray): ByteArray = ctrl.open(payload)
    fun readControl(): ByteArray = openControl(io.expect(T.CTRL))
    fun sendRecord(sealed: ByteArray) = io.write(T.DATA, sealed)
    fun readFrame(): Frame = io.read()
    fun dataCipher(transferId: String, payloadSize: Long, mode: Int = 0, recordSize: Int = DataCipher.RECORD) =
        DataCipher(master, transferId, payloadSize, role, mode, recordSize)
    /** Unblocks any thread stuck reading or writing this connection. */
    fun abort() { runCatching { io.close() } }
}

fun interface RangeReader { fun readFully(offset: Long, buf: ByteArray, len: Int) }

class FileChannelReader(private val ch: FileChannel) : RangeReader {
    override fun readFully(offset: Long, buf: ByteArray, len: Int) {
        val bb = ByteBuffer.wrap(buf, 0, len); var pos = offset
        while (bb.hasRemaining()) { val n = ch.read(bb, pos); if (n < 0) throw IOException("file ended early"); pos += n }
    }
}

class TransferRejectedException(msg: String, val retryUncompressed: Boolean = false) : IOException(msg)

fun String.hexToBytes(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/**
 * What the sender announces. Everything in it is untrusted by the receiver and validated in [decode].
 *
 * [size] and [fileSha256] always describe the ORIGINAL file. The chunks, their hashes and the resume bitmap
 * describe the PAYLOAD: for STORE and ZSTD transfers the payload is the original file (so [payloadSize] == [size]);
 * for JXL_JPEG it is the .jxl file, which has its own size and hash.
 * [recordSize] = plain bytes per record for this transfer (also bound into every record's authentication).
 */
class FileOffer(
    val transferId: String, val name: String, val size: Long, val chunkSize: Int,
    val fileSha256: String, val chunkHashes: List<String>,
    val mode: Int = CMode.STORE.id, val payloadSize: Long = size, val payloadSha256: String = fileSha256,
    val recordSize: Int = DataCipher.RECORD,
) {
    fun encode(): ByteArray = ByteArrayOutputStream().also { b ->
        DataOutputStream(b).apply {
            writeByte(Msg.OFFER); writeUTF(transferId); writeUTF(name); writeLong(size); writeInt(chunkSize)
            writeUTF(fileSha256); writeInt(chunkHashes.size); chunkHashes.forEach { write(it.hexToBytes()) }
            writeByte(mode); writeLong(payloadSize); writeUTF(payloadSha256); writeInt(recordSize)
        }
    }.toByteArray()

    companion object {
        private val ID = Regex("^[A-Za-z0-9-]{8,64}$")
        private val HEX = Regex("^[0-9a-f]{64}$")

        fun decode(msg: ByteArray): FileOffer {
            val s = DataInputStream(ByteArrayInputStream(msg))
            if (s.readUnsignedByte() != Msg.OFFER) throw IOException("expected an offer")
            val id = s.readUTF(); val name = s.readUTF(); val size = s.readLong(); val chunkSize = s.readInt()
            val sha = s.readUTF(); val n = s.readInt()
            if (!ID.matches(id)) throw IOException("bad transfer id")
            if (name.length > 255) throw IOException("name too long")
            if (!Validate.size(size)) throw IOException("bad size")
            if (chunkSize < ChunkPlanner.STEP || chunkSize > (1 shl 30)) throw IOException("bad chunk size")
            if (!HEX.matches(sha)) throw IOException("bad file hash")
            if (n < 0 || n > ChunkPlanner.MAX_PARTS) throw IOException("bad chunk count")
            // Trailing fields are optional so a plain (uncompressed) offer from an older build still parses.
            var mode = CMode.STORE.id; var payloadSize = size; var payloadSha = sha; var recordSize = DataCipher.RECORD
            val hashBytes = ByteArray(32 * n)
            s.readFully(hashBytes)
            if (s.available() > 0) { mode = s.readUnsignedByte(); payloadSize = s.readLong(); payloadSha = s.readUTF() }
            if (s.available() > 0) recordSize = s.readInt()
            if (recordSize !in SendTuning.RECORD_SIZES) throw IOException("bad record size")
            val m = CMode.of(mode) ?: throw IOException("unknown compression mode")
            if (m == CMode.JXL_JPEG) {
                // decompression-bomb limits for the whole-file JPEG XL path
                if (size > JxlLimits.MAX_ORIGINAL) throw IOException("original too large for compressed photo transfer")
                if (payloadSize !in 1..size) throw IOException("bad payload size")
                if (size.toDouble() / payloadSize > JxlLimits.MAX_RATIO) throw IOException("compression ratio too high")
                if (!HEX.matches(payloadSha)) throw IOException("bad payload hash")
            } else if (payloadSize != size || payloadSha != sha) throw IOException("payload must equal the file")
            if (ChunkPlanner.chunkCount(payloadSize, chunkSize) != n) throw IOException("bad chunk count")
            val hashes = List(n) { hashBytes.copyOfRange(it * 32, it * 32 + 32).toHex() }
            return FileOffer(id, name, size, chunkSize, sha, hashes, mode, payloadSize, payloadSha, recordSize)
        }
    }
}

object Msg { const val OFFER = 1; const val ACCEPT = 2; const val REJECT = 3; const val ACK = 4
    const val FINISH = 5; const val RESULT = 6; const val BYE = 7
    /** Receiver -> sender while it finishes the file: [phase:1][percent:1, 255 = unknown]. Authenticated like every control message. */
    const val STATUS = 8 }

/** What the receiver is doing after the last chunk arrived. */
enum class ReceivePhase(val code: Int) {
    RECEIVED(1), VERIFYING(2), RESTORING(3);
    companion object { fun of(code: Int) = entries.firstOrNull { it.code == code } }
}

/** The sender's view of the same thing. DELIVERED = every chunk acknowledged, FINISH sent, receiver not yet reporting. */
enum class SendPhase { DELIVERED, RECEIVED, VERIFYING, RESTORING }

/** Receiver-side timings of the end of a transfer, reported back to the sender (all milliseconds). */
class RemoteTimings(val waitHashMs: Int, val syncMs: Int, val hashMs: Int, val restoreMs: Int, val moveMs: Int, val totalMs: Int,
                    val reReadBytes: Long, val hashedBeforeEndBytes: Long) {
    fun summary() = "receiver: waited for hash $waitHashMs ms, disk flush $syncMs ms, re-hash $hashMs ms, photo restore $restoreMs ms, move $moveMs ms; " +
        "${totalMs} ms from last chunk to done; re-read ${reReadBytes / 1_000_000} MB, hashed in the background ${hashedBeforeEndBytes / 1_000_000} MB"
}


private fun msg(type: Int, f: DataOutputStream.() -> Unit = {}) =
    ByteArrayOutputStream().also { DataOutputStream(it).apply { writeByte(type); f() } }.toByteArray()

private fun parse(m: ByteArray): Pair<Int, DataInputStream> =
    DataInputStream(ByteArrayInputStream(m)).let { it.readUnsignedByte() to it }

/** What a finished send looked like: used for the "actual speed" report and for the benchmark. */
class SendStats(
    val seconds: Double, val wireBytes: Long, val payloadBytesSent: Long,
    val chunksSent: Int, val resentChunks: Int, val maxWindow: Int, val finalWindow: Int, val errors: Int,
    /** From the last chunk's acknowledgement until the receiver said "done" (the part that used to look like a hang). */
    val tailMs: Long = 0, val remote: RemoteTimings? = null,
) { val wireMBps get() = if (seconds > 0) wireBytes / 1e6 / seconds else 0.0 }

/**
 * Sender. Staged and bounded:
 *   chunk tasks (read -> compress -> encrypt, one task per chunk, at most `window` at once, each holding one record buffer)
 *     -> bounded record queue -> ONE socket-writer (flushes only when the queue runs dry, so no tiny packets)
 *   a separate reader thread collects per-chunk ACKs, which may arrive in any order.
 * A watchdog fails the transfer if neither bytes nor ACKs move for [stallMs]; the connection is then closed and the
 * transfer resumes later from the bitmap. Nonces come from one shared counter, so parallel tasks never reuse one.
 */
class TransferSender(private val ch: SecureChannel, private val engine: ResumeEngine, private val stallMs: Long = 120_000) {
    /** Chunk transmissions in this session, re-sends included. */
    @Volatile var chunksSent = 0; private set
    /** Bytes actually sent for file data (records incl. frame + encryption overhead). */
    @Volatile var wireBytes = 0L; private set
    @Volatile var lastStats: SendStats? = null; private set
    /** Test hook: lets a test damage or replace a record BEFORE it is encrypted. */
    @Volatile internal var recordHook: ((chunkIdx: Int, recNo: Int, rec: Encoded) -> Encoded)? = null
    /** Test hook: sees every sealed record just before it is written; may drop it (empty list) or repeat it. */
    @Volatile internal var wireHook: ((ByteArray) -> List<ByteArray>)? = null
    @Volatile var controller: AdaptiveController? = null; private set

    private sealed interface Event
    private class Ack(val idx: Int, val ok: Boolean) : Event
    private class Result(val ok: Boolean, val message: String, val remote: RemoteTimings? = null) : Event
    private class Peer(val phase: SendPhase, val pct: Int) : Event
    private class Failure(val error: Throwable) : Event
    private object Tick : Event

    suspend fun send(
        offer: FileOffer, source: RangeReader,
        compression: CompressionSession? = null, link: LinkEstimate? = null,
        tuning: SendTuning = SendTuning(recordSize = offer.recordSize),
        onPhase: (SendPhase, Int) -> Unit = { _, _ -> },
        onProgress: (Long) -> Unit = {},
    ) = withContext(Dispatchers.IO) {
        require(tuning.recordSize == offer.recordSize) { "offer and tuning disagree on the record size" }
        ch.sendControl(offer.encode())
        val (type, body) = parse(ch.readControl())
        when (type) {
            Msg.REJECT -> { val reason = body.readUTF(); throw TransferRejectedException(reason, retryUncompressed = body.available() > 0 && body.readBoolean()) }
            Msg.ACCEPT -> {
                val bytes = ByteArray(body.readInt()).also(body::readFully)
                engine.reconcile(offer.transferId, ChunkBitmap.fromBytes(offer.chunkHashes.size, bytes))
            }
            else -> throw IOException("unexpected reply")
        }
        val cipher = ch.dataCipher(offer.transferId, offer.payloadSize, offer.mode, offer.recordSize)
        val scale = offer.size.toDouble() / offer.payloadSize          // progress is shown in ORIGINAL bytes
        var done = engine.bytesDone(offer.transferId)
        onProgress((done * scale).toLong())

        val ctl = AdaptiveController(tuning).also { controller = it }
        val records = Channel<ByteArray>(QUEUE)
        val events = Channel<Event>(Channel.UNLIMITED)
        val lastProgress = AtomicLong(System.nanoTime())
        val startedAt = System.nanoTime()
        val startWire = wireBytes
        var maxWindow = ctl.window; var resent = 0; var sentPayload = 0L
        val started = HashMap<Int, Long>()                              // idx -> time its first record was queued
        val attemptsSeen = HashMap<Int, Int>()
        var lastObsT = startedAt; var lastObsW = wireBytes
        var lastAckAt = startedAt; var tailMs = 0L; var remote: RemoteTimings? = null

        try {
            coroutineScope {
                val writer = launch(Dispatchers.IO) {
                    var next = records.receiveCatching().getOrNull()
                    while (next != null) {
                        for (out in wireHook?.invoke(next) ?: listOf(next)) {
                            ch.io.write(T.DATA, out, flush = false); wireBytes += out.size + 5
                        }
                        lastProgress.set(System.nanoTime())
                        val peek = records.tryReceive().getOrNull()
                        if (peek == null) { ch.io.flush(); next = records.receiveCatching().getOrNull() } else next = peek
                    }
                    ch.io.flush()
                }
                launch(Dispatchers.IO) {                                // ACK reader: blocking reads, any order
                    try {
                        while (true) {
                            val (t, b) = parse(ch.readControl())
                            lastProgress.set(System.nanoTime())
                            when (t) {
                                Msg.ACK -> events.send(Ack(b.readInt(), b.readBoolean()))
                                Msg.STATUS -> {
                                    val ph = ReceivePhase.of(b.readUnsignedByte()) ?: throw IOException("protocol error")
                                    val pc = b.readUnsignedByte()
                                    events.send(Peer(SendPhase.valueOf(ph.name), if (pc == 255) -1 else pc.coerceAtMost(100)))
                                }
                                Msg.RESULT -> {
                                    val ok = b.readBoolean()
                                    val remote = if (ok && b.available() >= 6 * 4 + 16) RemoteTimings(b.readInt(), b.readInt(), b.readInt(), b.readInt(), b.readInt(), b.readInt(), b.readLong(), b.readLong()) else null
                                    events.send(Result(ok, if (ok) "" else b.readUTF(), remote)); return@launch
                                }
                                else -> throw IOException("protocol error")
                            }
                        }
                    } catch (e: Throwable) { events.trySend(Failure(e)); if (e is CancellationException) throw e }
                }

                val ticker = launch { while (true) { delay(1_000); events.trySend(Tick) } }
                val tasks = HashMap<Int, Job>()
                fun fail(msg: String): Nothing = throw IOException(msg)
                while (true) {
                    coroutineContext.ensureActive()
                    while (tasks.size < ctl.window) {
                        val c = engine.claim(offer.transferId, 1).firstOrNull() ?: break
                        if (c.attempts >= MAX_ATTEMPTS) { engine.markFailed(offer.transferId, c.idx); fail("Chunk ${c.idx} keeps failing") }
                        val seen = (attemptsSeen[c.idx] ?: 0) + 1; attemptsSeen[c.idx] = seen
                        if (seen > 1) resent++
                        started[c.idx] = System.nanoTime(); chunksSent++
                        tasks[c.idx] = launch(Dispatchers.IO) { chunkTask(cipher, c, source, compression, records, offer.recordSize) }
                        maxWindow = maxOf(maxWindow, tasks.size)
                    }
                    if (tasks.isEmpty()) break                          // nothing left to claim, nothing in flight: all chunks acknowledged
                    // No receive-with-timeout here: cancelling a receive can drop an element that was just delivered (a lost ACK
                    // then stalls the transfer). A separate ticker sends Tick events instead, so every ACK is always seen.
                    val ev = events.receive()
                    when (ev) {
                        is Tick -> if ((System.nanoTime() - lastProgress.get()) / 1_000_000 > stallMs) { ctl.onError(); fail("The connection stalled (no progress for ${stallMs / 1000}s)") }
                        is Failure -> throw ev.error
                        is Peer -> {}
                        is Result -> fail("receiver closed early: ${ev.message}")
                        is Ack -> {
                            val t0 = started.remove(ev.idx) ?: continue   // duplicate or unknown ACK: ignore
                            tasks.remove(ev.idx)?.join()
                            val clen = ChunkPlanner.chunkLength(offer.payloadSize, offer.chunkSize, ev.idx)
                            val now = System.nanoTime()
                            if (ev.ok) {
                                engine.markSent(offer.transferId, ev.idx); done += clen; sentPayload += clen
                                ctl.onAck(clen.toLong(), now - t0, now)
                                if (now - lastObsT > 200_000_000L) { link?.observe(wireBytes - lastObsW, now - lastObsT); lastObsT = now; lastObsW = wireBytes }
                                onProgress((done * scale).toLong())
                            } else { engine.markCorrupt(offer.transferId, ev.idx); ctl.onError() }   // only this chunk is sent again
                        }
                    }
                }
                records.close(); writer.join()
                lastAckAt = System.nanoTime()
                onPhase(SendPhase.DELIVERED, -1)                          // every chunk acknowledged: from here the receiver is finishing the file
                ch.sendControl(msg(Msg.FINISH))
                while (true) when (val ev = events.receive()) {      // late duplicate ACKs may still be queued: ignore them
                    is Peer -> onPhase(ev.phase, ev.pct)
                    is Result -> { if (!ev.ok) throw IOException(ev.message); remote = ev.remote; break }
                    is Failure -> throw ev.error
                    else -> {}
                }
                ticker.cancel()
                tailMs = (System.nanoTime() - lastAckAt) / 1_000_000
            }
        } catch (e: Throwable) {
            ch.abort()                                                  // unblocks the reader/writer so the scope can finish
            throw e
        }
        lastStats = SendStats(
            (System.nanoTime() - startedAt) / 1e9, wireBytes - startWire, sentPayload, chunksSent, resent,
            maxWindow, ctl.window, ctl.errors, tailMs, remote,
        )
    }

    fun bye() = ch.sendControl(msg(Msg.BYE))

    private suspend fun chunkTask(
        cipher: DataCipher, c: ChunkEntity, source: RangeReader, comp: CompressionSession?,
        out: Channel<ByteArray>, recordSize: Int,
    ) {
        val buf = ByteArray(recordSize)
        var pos = 0; var rec = 0
        comp?.beginChunk()
        while (pos < c.length) {
            coroutineContext.ensureActive()
            val n = minOf(buf.size, c.length - pos)
            source.readFully(c.offset + pos, buf, n)
            var enc = comp?.encode(buf, n) ?: CompressionSession.store(buf, n)
            recordHook?.let { enc = it(c.idx, rec, enc) }
            out.send(cipher.seal(c.idx, rec, pos + n == c.length, enc.data, enc.len, enc.mode))
            pos += n; rec++
        }
    }

    companion object { const val MAX_ATTEMPTS = 4; const val QUEUE = 8 }
}

/** The receiving phone's hooks: where files go, and database/UI updates. */
interface ReceiverHost {
    val dir: File
    /** Needed to accept compressed photos; null = this phone rejects them (the sender then sends the original). */
    val recompressor: JpegRecompressor? get() = null
    /** Free space needed as a multiple of the file size: 1 = the file lives where it was received, 2 = it is copied to a public folder afterwards. */
    val spaceFactor: Double get() = 1.0
    /** Must create the transfer row if it doesn't exist (chunk rows reference it). */
    suspend fun onOffer(o: FileOffer)
    suspend fun onProgress(id: String, done: Long)
    suspend fun onComplete(id: String, file: File)
    suspend fun onFailed(id: String, message: String)
    /** After the last chunk: RECEIVED, then VERIFYING (pct = share of the file hashed, -1 unknown), then RESTORING (photos). */
    suspend fun onPhase(id: String, phase: ReceivePhase, pct: Int) {}
    /** Where the time from the last chunk to "done" went. */
    suspend fun onTimings(id: String, t: AssembleTimings) {}
}

/**
 * Receiver, two stages joined by a bounded queue:
 *   network stage: read frame -> decrypt/authenticate -> basic checks (a record that fails authentication is fatal);
 *   disk stage:    decompress (exact expected size) -> write at the chunk's offset -> hash -> database -> ACK.
 * Chunks from different parts of the file interleave freely; every chunk has its own sink and its own ACK, so the
 * sender may have several in flight. For JXL_JPEG it rebuilds the JPEG and re-checks the ORIGINAL hash.
 */
class TransferReceiver(private val ch: SecureChannel, private val chunks: ChunkDao, private val host: ReceiverHost) {
    /** Test hook: replaces sending an ACK, so tests can send it twice or late. */
    @Volatile internal var ackHook: ((idx: Int, ok: Boolean, send: () -> Unit) -> Unit)? = null
    /** Test/measurement switch: false = the OLD behaviour (re-read the whole file after the last chunk). */
    @Volatile internal var incrementalVerify = true
    /** Total bytes the background hasher covered in the last transfer (== payload size when it did all the work). */
    @Volatile var lastBackgroundHashedBytes = 0L; private set

    suspend fun run() = withContext(Dispatchers.IO) {
        try {
            while (true) {
                val m = ch.readControl()
                when (m[0].toInt()) {
                    Msg.OFFER -> receiveFile(FileOffer.decode(m))
                    Msg.BYE -> return@withContext
                    else -> throw IOException("unexpected message")
                }
            }
        } catch (e: Exception) { ch.abort(); throw e }      // a bad offer or a broken session ends the connection, the sender never waits forever
    }

    private fun reject(reason: String, retryUncompressed: Boolean = false) =
        ch.sendControl(msg(Msg.REJECT) { writeUTF(reason); writeBoolean(retryUncompressed) })

    private class Job(val idx: Int, val recNo: Int, val last: Boolean, val mode: Int, val data: ByteArray)
    private class Inflight(val sink: ChunkWriter.Sink?, var next: Int, var bad: Boolean)

    private suspend fun receiveFile(o: FileOffer) {
        val jxl = o.mode == CMode.JXL_JPEG.id
        if (jxl && host.recompressor?.available != true) {
            reject("This phone can't unpack compressed photos.", retryUncompressed = true); return
        }
        try { DiskSpace.check(host.dir, ((if (jxl) o.payloadSize + o.size else o.size) * host.spaceFactor).toLong()) }
        catch (e: NotEnoughSpaceException) {
            reject("Not enough free space on the receiving phone (needs ${formatSize(e.needed)})."); return
        }
        val temp = File(host.dir, ".${o.transferId}.part")
        val existing = chunks.all(o.transferId)
        val consistent = existing.size == o.chunkHashes.size && temp.exists() && temp.length() == o.payloadSize &&
            existing.indices.all { existing[it].sha256 == o.chunkHashes[it] }
        if (!consistent) { if (existing.isNotEmpty()) chunks.deleteFor(o.transferId); temp.delete() }
        host.onOffer(o)
        if (!consistent) chunks.insertAll(o.chunkHashes.mapIndexed { i, h ->
            ChunkEntity(o.transferId, i, i.toLong() * o.chunkSize, ChunkPlanner.chunkLength(o.payloadSize, o.chunkSize, i), h, StreamHasher.ALGO)
        })

        // The bitmap is over PAYLOAD chunks (original chunks for STORE/ZSTD, .jxl chunks for JXL_JPEG).
        val have = ConcurrentHashMap.newKeySet<Int>().also { it.addAll(chunks.doneIndexes(o.transferId)) }
        val bitmap = ChunkBitmap(o.chunkHashes.size).also { bm -> have.forEach(bm::set) }
        ch.sendControl(msg(Msg.ACCEPT) { val b = bitmap.toBytes(); writeInt(b.size); write(b) })
        var done = have.sumOf { ChunkPlanner.chunkLength(o.payloadSize, o.chunkSize, it).toLong() }
        val scale = o.size.toDouble() / o.payloadSize
        host.onProgress(o.transferId, (done * scale).toLong())

        val writer = ChunkWriter(temp, o.payloadSize, o.chunkSize)
        val hashScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hasher = if (incrementalVerify) PrefixHasher(temp, o.payloadSize, o.chunkSize, o.chunkHashes.size, { it in have }) else null
        val hashJob = hasher?.let { h -> hashScope.async { h.run() } }
        hasher?.poke()                                                  // after a resume this starts hashing the existing prefix right away
        fun sendStatus(p: ReceivePhase, pct: Int) = ch.sendControl(msg(Msg.STATUS) { writeByte(p.code); writeByte(if (pct < 0) 255 else pct.coerceAtMost(100)) })
        try {
            val cipher = ch.dataCipher(o.transferId, o.payloadSize, o.mode, o.recordSize)
            val queue = Channel<Job>(QUEUE)
            val rs = o.recordSize
            coroutineScope {
                val disk = launch(Dispatchers.IO) {
                    try {
                        val state = HashMap<Int, Inflight>()
                        var nacks = 0
                        for (j in queue) {
                            // Exact size this record must expand to: known from the chunk geometry, never from the sender.
                            val chunkLen = ChunkPlanner.chunkLength(o.payloadSize, o.chunkSize, j.idx)
                            val rawLen = minOf(rs.toLong(), chunkLen - j.recNo.toLong() * rs).toInt()
                            if (rawLen <= 0 || j.last != (j.recNo.toLong() * rs + rawLen == chunkLen.toLong())) throw IOException("bad record framing")
                            var st = if (j.recNo == 0) Inflight(writer.begin(j.idx), 0, false).also { state[j.idx] = it } else state[j.idx]
                            // A missing record (gap) only fails THIS chunk: it is reported and sent again.
                            if (st == null) { st = Inflight(null, j.recNo, true); state[j.idx] = st }
                            if (j.recNo != st.next) st.bad = true
                            if (!st.bad) try {
                                val data = when (j.mode) {
                                    CMode.STORE.id -> j.data.also { if (it.size != rawLen) throw IOException("stored record has the wrong size") }
                                    CMode.ZSTD.id -> {
                                        if (o.mode != CMode.ZSTD.id) throw IOException("compressed record in an uncompressed transfer")
                                        ZstdCodec.decompressExact(j.data, rawLen)
                                    }
                                    else -> throw IOException("unknown record mode")
                                }
                                st.sink!!.write(data)
                            } catch (e: IOException) { st.bad = true }       // damaged record: this chunk fails, the link survives
                            st.next = j.recNo + 1
                            if (j.last) {
                                state.remove(j.idx)
                                val ok = !st.bad && st.sink!!.finish(o.chunkHashes[j.idx])   // hash of the ORIGINAL (payload) bytes
                                if (ok) {
                                    chunks.setState(o.transferId, j.idx, ChunkState.DONE, 0, System.currentTimeMillis())
                                    have += j.idx; done += chunkLen
                                    hasher?.poke()
                                    host.onProgress(o.transferId, (done * scale).toLong())
                                } else {
                                    chunks.setState(o.transferId, j.idx, ChunkState.CORRUPT, 0, System.currentTimeMillis())
                                    if (++nacks > MAX_NACKS) throw IOException("too many damaged chunks")
                                }
                                val send = { ch.sendControl(msg(Msg.ACK) { writeInt(j.idx); writeBoolean(ok) }) }
                                ackHook?.invoke(j.idx, ok, send) ?: send()
                            }
                        }
                    } catch (e: Throwable) { ch.abort(); throw e }
                }

                var replays = 0
                try {
                    while (true) {
                        val f = ch.readFrame()
                        if (f.type == T.CTRL) {
                            if (ch.openControl(f.payload).firstOrNull()?.toInt() != Msg.FINISH) throw IOException("unexpected message")
                            break
                        }
                        if (f.type != T.DATA) throw IOException("unexpected frame")
                        val r = try { cipher.open(f.payload) }                 // other AEAD failures are fatal: the link is being tampered with
                        catch (e: ReplayException) { if (++replays > MAX_REPLAYS) throw e; continue }   // authentic duplicate: drop it
                        if (r.idx !in o.chunkHashes.indices || r.idx in have) throw IOException("unexpected chunk ${r.idx}")
                        queue.send(Job(r.idx, r.recNo, r.last, r.mode, r.data))
                    }
                } finally { queue.close() }
                disk.join()
            }
            val lastChunkAt = System.nanoTime()
            if (have.size != o.chunkHashes.size) {
                hashJob?.cancel()
                ch.sendControl(msg(Msg.RESULT) { writeBoolean(false); writeUTF("Some chunks are missing.") }); return
            }
            val timings = AssembleTimings()
            timings.backgroundHashedBytes = hasher?.hashedBytes ?: 0L           // how much the background hasher had done when the last chunk landed
            host.onPhase(o.transferId, ReceivePhase.RECEIVED, -1); sendStatus(ReceivePhase.RECEIVED, -1)
            try {
                // Only the tail is left: wait for the background hasher (showing progress), instead of re-reading everything.
                var verified: String? = null
                if (hashJob != null && hasher != null) {
                    val w0 = System.nanoTime(); var lastSent = 0L
                    while (hashJob.isActive) {
                        val pct = (hasher.hashedBytes * 100 / o.payloadSize).toInt()
                        host.onPhase(o.transferId, ReceivePhase.VERIFYING, pct)
                        val now = System.nanoTime()
                        if (now - lastSent > 400_000_000L) { sendStatus(ReceivePhase.VERIFYING, pct); lastSent = now }
                        withTimeoutOrNull(200) { hashJob.join() }
                    }
                    verified = hashJob.await()
                    lastBackgroundHashedBytes = hasher.hashedBytes
                    timings.waitHashMs = (System.nanoTime() - w0) / 1_000_000
                } else { host.onPhase(o.transferId, ReceivePhase.VERIFYING, -1); sendStatus(ReceivePhase.VERIFYING, -1) }
                val onPhase: suspend (AssemblePhase) -> Unit = { host.onPhase(o.transferId, ReceivePhase.RESTORING, -1); sendStatus(ReceivePhase.RESTORING, -1) }
                val file = if (jxl) writer.assemble(host.dir, o.name, o.fileSha256, o.payloadSha256,
                    transform = { payload -> JxlTransport.reconstruct(payload, File(payload.parentFile, payload.name + ".out"), o.size, o.fileSha256, host.recompressor!!) },
                    verifiedPayloadHex = verified, verifyTransformed = false, timings = timings, onPhase = onPhase)
                else writer.assemble(host.dir, o.name, o.fileSha256, verifiedPayloadHex = verified, timings = timings)
                timings.totalMs = (System.nanoTime() - lastChunkAt) / 1_000_000
                host.onTimings(o.transferId, timings)
                host.onComplete(o.transferId, file)
                ch.sendControl(msg(Msg.RESULT) {
                    writeBoolean(true)
                    fun i(v: Long) = writeInt(v.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
                    i(timings.waitHashMs); i(timings.syncMs); i(timings.hashMs); i(timings.restoreMs); i(timings.moveMs); i(timings.totalMs)
                    writeLong(timings.reReadBytes); writeLong(timings.backgroundHashedBytes)
                })
            } catch (e: IOException) {
                // A whole-file hash that doesn't match (or a photo that can't be restored exactly) means the data is wrong: discard it.
                if (e is HashMismatchException || jxl) { chunks.deleteFor(o.transferId); temp.delete() }
                host.onFailed(o.transferId, "The finished file didn't match the original. Try again.")
                ch.sendControl(msg(Msg.RESULT) { writeBoolean(false); writeUTF("File check failed.") })
            }
        } catch (e: Exception) {
            host.onFailed(o.transferId, "Stopped (${e.javaClass.simpleName}: ${e.message}). Reconnect and send again: it continues where it stopped.")
            ch.abort()                                                  // the connection is no longer in a known state: close it so the sender stops waiting
            throw e
        } finally { hashScope.cancel(); runCatching { writer.close() } }
    }

    private fun formatSize(b: Long) = "%.1f GB".format(b / 1e9)

    companion object { const val MAX_NACKS = 16; const val MAX_REPLAYS = 64; const val QUEUE = 16 }
}
