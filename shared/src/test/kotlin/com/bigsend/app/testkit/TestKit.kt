package com.bigsend.app.testkit

import com.bigsend.app.compress.JpegRecompressor
import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.*
import com.bigsend.app.net.*
import com.bigsend.app.pairing.FakePairingDao
import com.bigsend.app.pairing.PairingGate
import kotlinx.coroutines.*
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

const val MB = 1024 * 1024

fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHex()

/** Pairs two "phones" over real loopback sockets with a fresh code. [through] may put a network shaper in between. */
fun pairUp(through: ((serverPort: Int) -> Int)? = null): Pair<PairedSession, PairedSession> = runBlocking {
    val code = "ABCDEFGHJK"
    val gate = PairingGate(FakePairingDao()).also { it.issue(code, 10) }
    val server = NearbyServer(code, gate, bindAddress = InetAddress.getLoopbackAddress())
    val s = async(Dispatchers.IO) { server.run { e -> if (e is NearbyServer.Event.AwaitingApproval) e.decision.complete(true) } }
    val port = through?.invoke(server.port) ?: server.port
    val r = NearbyClient(code).connect(listOf("127.0.0.1"), port) {}
    val sender = s.await()!!; server.close()
    sender to r
}

class KitHost(override val dir: File, override val recompressor: JpegRecompressor? = null, val onProg: (Long) -> Unit = {}) : ReceiverHost {
    @Volatile var done: File? = null
    @Volatile var failed: String? = null
    @Volatile var progress = 0L
    @Volatile var timings: com.bigsend.app.engine.AssembleTimings? = null
    /** Phase names in order, plus "SAVED" when onComplete fired (consecutive repeats collapsed). */
    val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private fun add(e: String) { synchronized(events) { if (events.lastOrNull() != e) events += e } }
    override suspend fun onOffer(o: FileOffer) {}
    override suspend fun onProgress(id: String, done: Long) { progress = done; onProg(done) }
    override suspend fun onComplete(id: String, file: File) { done = file; add("SAVED") }
    override suspend fun onFailed(id: String, message: String) { failed = message }
    override suspend fun onPhase(id: String, phase: ReceivePhase, pct: Int) { add(phase.name) }
    override suspend fun onTimings(id: String, t: com.bigsend.app.engine.AssembleTimings) { timings = t }
}

class Prepared(val data: ByteArray, val file: File, val offer: FileOffer, val dao: FakeChunkDao, val engine: ResumeEngine)

/** Hashes [data] into chunk rows exactly like the app does and builds the offer. */
fun prepare(
    tmp: File, data: ByteArray, chunk: Int, name: String = "movie.bin", id: String = java.util.UUID.randomUUID().toString(),
    mode: Int = 0, recordSize: Int = 256 * 1024,
): Prepared = runBlocking {
    val f = File.createTempFile("src", ".bin", tmp).also { it.writeBytes(data) }
    val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
    val h = engine.prepare(id, ByteArrayInputStream(data), chunk)
    Prepared(data, f, FileOffer(id, name, data.size.toLong(), chunk, h.hex, dao.all(id).map { it.sha256!! }, mode = mode, recordSize = recordSize), dao, engine)
}

fun reader(f: File): RangeReader = FileChannelReader(RandomAccessFile(f, "r").channel)

fun channel(s: PairedSession, role: Role) = SecureChannel(s.io, s.keys.key, role)

/**
 * One-connection TCP proxy that adds fixed one-way latency and a bandwidth cap in both directions, to measure
 * the sender on something that behaves like a real link. Pure test code.
 */
class ShapedProxy(private val targetPort: Int, private val oneWayMs: Long, private val bytesPerSec: Double) : Closeable {
    private val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
    val port get() = server.localPort
    private val socks = CopyOnWriteArrayList<Socket>()
    val cnt = java.util.concurrent.atomic.AtomicLongArray(4)   // diag: [fwd read, fwd written, back read, back written]

    init {
        thread(isDaemon = true) {
            try {
                val c = server.accept(); val t = Socket("127.0.0.1", targetPort)
                c.tcpNoDelay = true; t.tcpNoDelay = true
                socks += c; socks += t
                pipe(c, t, 0); pipe(t, c, 2)
            } catch (_: Exception) {}
        }
    }

    private fun pipe(a: Socket, b: Socket, ci: Int = 0) {
        val q = LinkedBlockingQueue<Pair<Long, ByteArray>>()
        thread(isDaemon = true) {                                   // reader: enforce the bandwidth cap
            try {
                val ins = a.getInputStream(); val buf = ByteArray(16 * 1024); var clock = System.nanoTime()
                while (true) {
                    val n = ins.read(buf); if (n < 0) break; cnt.addAndGet(ci, n.toLong())
                    clock = maxOf(clock, System.nanoTime() - 2_000_000) + (n / bytesPerSec * 1e9).toLong()
                    val ahead = clock - System.nanoTime()
                    if (ahead > 1_000_000) Thread.sleep(ahead / 1_000_000, (ahead % 1_000_000).toInt())
                    q.put((System.nanoTime() + oneWayMs * 1_000_000) to buf.copyOf(n))
                }
            } catch (_: Exception) {} finally { q.put(0L to ByteArray(0)) }
        }
        thread(isDaemon = true) {                                   // writer: deliver after the latency
            try {
                val outs = b.getOutputStream()
                while (true) {
                    val (due, bytes) = q.take(); if (bytes.isEmpty()) break
                    val wait = due - System.nanoTime()
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    outs.write(bytes); outs.flush(); cnt.addAndGet(ci + 1, bytes.size.toLong())
                }
            } catch (_: Exception) {} finally { runCatching { b.close() }; runCatching { a.close() } }
        }
    }

    override fun close() { runCatching { server.close() }; socks.forEach { runCatching { it.close() } } }
}
