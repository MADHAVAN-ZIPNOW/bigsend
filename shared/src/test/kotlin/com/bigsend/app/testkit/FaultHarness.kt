package com.bigsend.app.testkit

import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.*
import com.bigsend.app.net.*
import kotlinx.coroutines.*
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Phase 5B: a reusable loopback "bad network" for every later phase.
 *
 * What is simulated (be honest about the limits):
 *  - bandwidth cap and one-way latency: modelled exactly like [ShapedProxy].
 *  - packet loss: loopback TCP never loses packets, so loss is MODELLED. Each 16 KB block is ~11 packets; every lost packet adds
 *    a retransmit stall ([FaultSpec.lossStallMs]), which is how TCP loss shows up to the application (lower throughput, jitter).
 *  - disconnects: the connection is cut after N bytes or after a random byte count (both directions together).
 *  - handover: the link goes silent for [FaultSpec.handoverGapMs], then the connection is reset, because switching Wi-Fi to
 *    mobile changes the phone's IP address and the old TCP connection cannot survive that.
 * Nothing here measures a real radio. Real Wi-Fi/mobile behaviour still needs phones.
 */
data class FaultSpec(
    val bytesPerSec: Double = 1e12,
    val oneWayMs: Long = 0,
    val lossPct: Double = 0.0,
    val lossStallMs: Long = 0,
    /** Cut the connection once this many bytes (both directions) have crossed, counted after [armAfterBytes]. */
    val disconnectAfterBytes: Long? = null,
    /** Handover: after this many bytes, stall [handoverGapMs] then reset. */
    val handoverAfterBytes: Long? = null,
    val handoverGapMs: Long = 1500,
    /** Do not fault pairing: faults only start after this many bytes crossed. */
    val armAfterBytes: Long = 48 * 1024,
)

/** One connection through the fault model. */
class FaultProxy(private val targetPort: Int, private val spec: FaultSpec, seed: Long = 1) : Closeable {
    private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    val port get() = server.localPort
    private val socks = CopyOnWriteArrayList<Socket>()
    private val crossed = AtomicLong()
    private val rnd = Random(seed)
    @Volatile var cut = false; private set
    @Volatile var handedOver = false; private set
    val bytesCrossed get() = crossed.get()

    init {
        thread(isDaemon = true) {
            try {
                val c = server.accept(); val t = Socket("127.0.0.1", targetPort)
                c.tcpNoDelay = true; t.tcpNoDelay = true
                socks += c; socks += t
                pipe(c, t); pipe(t, c)
            } catch (_: Exception) {}
        }
    }

    private fun kill() { cut = true; socks.forEach { runCatching { it.close() } } }

    private fun pipe(a: Socket, b: Socket) {
        val q = LinkedBlockingQueue<Pair<Long, ByteArray>>()
        thread(isDaemon = true) {
            try {
                val ins = a.getInputStream(); val buf = ByteArray(16 * 1024); var clock = System.nanoTime()
                while (true) {
                    val n = ins.read(buf); if (n < 0) break
                    val total = crossed.addAndGet(n.toLong()); val armed = total - spec.armAfterBytes
                    val cutAt = spec.disconnectAfterBytes
                    if (cutAt != null && armed >= cutAt) { kill(); break }
                    val hoAt = spec.handoverAfterBytes
                    if (hoAt != null && armed >= hoAt && !handedOver) { handedOver = true; Thread.sleep(spec.handoverGapMs); kill(); break }
                    var stall = 0L
                    if (spec.lossPct > 0 && armed > 0) {
                        val packets = (n + 1399) / 1400
                        var lost = 0; repeat(packets) { if (synchronized(rnd) { rnd.nextDouble() } < spec.lossPct / 100.0) lost++ }
                        stall = lost * spec.lossStallMs
                    }
                    clock = maxOf(clock, System.nanoTime() - 2_000_000) + (n / spec.bytesPerSec * 1e9).toLong() + stall * 1_000_000
                    val ahead = clock - System.nanoTime()
                    if (ahead > 1_000_000) Thread.sleep(ahead / 1_000_000, (ahead % 1_000_000).toInt())
                    q.put((System.nanoTime() + spec.oneWayMs * 1_000_000) to buf.copyOf(n))
                }
            } catch (_: Exception) {} finally { q.put(0L to ByteArray(0)) }
        }
        thread(isDaemon = true) {
            try {
                val outs = b.getOutputStream()
                while (true) {
                    val (due, bytes) = q.take(); if (bytes.isEmpty()) break
                    val wait = due - System.nanoTime()
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    outs.write(bytes); outs.flush()
                }
            } catch (_: Exception) {} finally { runCatching { b.close() }; runCatching { a.close() } }
        }
    }

    override fun close() { runCatching { server.close() }; socks.forEach { runCatching { it.close() } } }
}

/** What one scripted transfer looked like from the outside. */
data class FaultReport(
    val completed: Boolean, val attempts: Int, val drops: Int, val seconds: Double,
    val fileBytes: Long, val wireBytesSent: Long, val chunksSent: Int, val totalChunks: Int,
    val verified: Boolean, val note: String = "",
) {
    /** Bytes sent more than once = everything the sender put on the wire beyond the payload itself (ignores framing overhead). */
    val resentBytes get() = (wireBytesSent - fileBytes).coerceAtLeast(0)
    val resentChunks get() = (chunksSent - totalChunks).coerceAtLeast(0)
    override fun toString() = "completed=$completed attempts=$attempts drops=$drops time=%.1fs file=%dMB wire=%dMB resent~%dMB (%d chunks of %d extra) verified=$verified $note"
        .format(seconds, fileBytes shr 20, wireBytesSent shr 20, resentBytes shr 20, resentChunks, totalChunks)
}

/**
 * Runs one file to completion over a sequence of connections, applying a [FaultSpec] per attempt (the nth attempt uses
 * [specFor] n), re-pairing every time and resuming from the receiver's saved chunks exactly like the app does.
 */
object FaultRunner {
    fun run(
        tmp: File, source: File, chunk: Int, maxAttempts: Int = 12, specFor: (attempt: Int) -> FaultSpec,
        stallMs: Long = 20_000, attemptTimeoutMs: Long = 600_000, seed: Long = 1,
    ): FaultReport = runBlocking {
        val id = java.util.UUID.randomUUID().toString()
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val h = source.inputStream().buffered(1 shl 20).use { engine.prepare(id, it, chunk) }
        val offer = FileOffer(id, "fault.bin", source.length(), chunk, h.hex, dao.all(id).map { it.sha256!! })
        val rdao = FakeChunkDao(); val out = File(tmp, "fault-out").also { it.mkdirs() }
        var wire = 0L; var sent = 0; var drops = 0; var attempts = 0; var done: File? = null
        val t0 = System.nanoTime()
        while (attempts < maxAttempts && done == null) {
            attempts++
            val host = KitHost(out)
            var proxy: FaultProxy? = null
            try {
                val (sS, rS) = pairUp { port -> FaultProxy(port, specFor(attempts), seed + attempts).also { proxy = it }.port }
                val rcv = TransferReceiver(SecureChannel(rS.io, rS.keys.key, Role.RECEIVER), rdao, host)
                val snd = TransferSender(SecureChannel(sS.io, sS.keys.key, Role.SENDER), engine, stallMs)
                val recv = async(Dispatchers.IO) { runCatching { rcv.run() } }
                val ok = runCatching { withTimeout(attemptTimeoutMs) { snd.send(offer, FileChannelReader(RandomAccessFile(source, "r").channel)); snd.bye() } }
                runCatching { withTimeout(30_000) { recv.await() } }
                wire += snd.wireBytes; sent += snd.chunksSent
                if (ok.isFailure || host.done == null) drops++
                done = host.done
                sS.close(); rS.close()
            } catch (e: Throwable) {
                drops++
            } finally { proxy?.close() }
            if (done == null) engine.recoverAfterCrash(id)
        }
        val seconds = (System.nanoTime() - t0) / 1e9
        val verified = done?.let { f -> f.length() == source.length() && sha256(f) == h.hex } ?: false
        FaultReport(done != null, attempts, drops, seconds, source.length(), wire, sent, offer.chunkHashes.size, verified)
    }

    fun sha256(f: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 20)
        f.inputStream().use { s -> while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().toHex()
    }

    /** Writes [mb] MB of incompressible bytes (deterministic) without holding them in memory. */
    fun makeFile(f: File, mb: Int, seed: Long = 11): File {
        f.outputStream().buffered(1 shl 20).use { o -> val r = Random(seed); val b = ByteArray(1 shl 20); repeat(mb) { r.nextBytes(b); o.write(b) } }
        return f
    }
}
