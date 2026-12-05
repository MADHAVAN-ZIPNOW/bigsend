package com.bigsend.app.net

import com.bigsend.app.pairing.JpakeSession
import com.bigsend.app.pairing.PairingGate
import com.bigsend.app.pairing.SessionKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.SocketFactory

object T { const val HELLO = 1; const val PAKE1 = 2; const val PAKE2 = 3; const val PAKE3 = 4
    /** Phase 6 resume ticket exchange. */
    const val RESUME = 5; const val RESUME_OK = 6
    const val APPROVED = 10; const val DENIED = 11; const val ERROR = 12
    /** After pairing, every frame is one of these two and is encrypted. */
    const val DATA = 20; const val CTRL = 21 }

class Frame(val type: Int, val payload: ByteArray)

/** One reliable ordered byte stream between two devices, whatever carries it. Security never depends on the carrier. */
interface Link : Closeable { val input: java.io.InputStream; val output: java.io.OutputStream }

/** Length-prefixed frames: [type:1][len:4][payload]. The peer is untrusted, so length is capped. */
class FrameIO private constructor(rawIn: java.io.InputStream, rawOut: java.io.OutputStream, private val closer: Closeable) {
    /** A TCP socket (nearby Wi-Fi, direct internet path). */
    constructor(socket: Socket) : this(socket.getInputStream(), socket.getOutputStream(), socket)
    /** Any other reliable, ordered byte stream (a relay, a WebRTC data channel adapter, a test pipe). Everything above sees the same frames. */
    constructor(link: Link) : this(link.input, link.output, link)

    val input = DataInputStream(rawIn.buffered(256 * 1024))
    val output = DataOutputStream(rawOut.buffered(256 * 1024))
    /** Closing unblocks any thread stuck reading or writing. */
    fun close() = closer.close()

    /** Frames are written whole under a lock. Pass flush=false while more frames are queued to avoid tiny packets. */
    @Synchronized fun write(type: Int, payload: ByteArray = ByteArray(0), flush: Boolean = true) {
        require(payload.size <= MAX_FRAME)
        output.writeByte(type); output.writeInt(payload.size); output.write(payload)
        if (flush) output.flush()
    }

    @Synchronized fun flush() = output.flush()

    fun read(): Frame {
        val type = input.readUnsignedByte()
        val len = input.readInt()
        if (len !in 0..MAX_FRAME) throw IOException("frame too large")
        return Frame(type, ByteArray(len).also { input.readFully(it) })
    }

    fun expect(type: Int): ByteArray {
        val f = read()
        if (f.type == T.ERROR) throw IOException("peer refused: " + String(f.payload))
        if (f.type != type) throw IOException("unexpected message ${f.type}")
        return f.payload
    }

    companion object { const val MAX_FRAME = 1 shl 20 }
}

/** Socket settings for speed: big buffers (keep the pipe full on higher-latency links) and no Nagle delay for small ACKs. */
object Tuning {
    const val SOCKET_BUFFER = 1 shl 20
    fun apply(s: Socket) {
        runCatching { s.tcpNoDelay = true }
        runCatching { s.sendBufferSize = SOCKET_BUFFER }
        runCatching { s.receiveBufferSize = SOCKET_BUFFER }
        runCatching { s.keepAlive = true }
    }
}

internal val HELLO_BYTES = "BIGSEND\u0001".toByteArray()

/** An authenticated, approved connection. Phase 4 encrypts everything that goes through [io] with [keys]. */
class PairedSession(val io: FrameIO, val keys: SessionKeys) : Closeable {
    override fun close() = io.close()
}

class DeniedException : IOException("The sender declined this device.")
class PairingFailedException(msg: String) : IOException(msg)

/** Sender side. Waits for a receiver, runs J-PAKE with the one-time code, then asks the user to approve. */
class NearbyServer(
    private val code: String,
    private val gate: PairingGate,
    private val approvalTimeoutMs: Long = 120_000,
    private val handshakeTimeoutMs: Int = 30_000,
    bindAddress: java.net.InetAddress? = null,
) : Closeable {
    sealed interface Event {
        /** Show [checkCode], let the user compare it with the receiver's screen, then complete [decision]. */
        class AwaitingApproval(val checkCode: String, val decision: CompletableDeferred<Boolean>) : Event
        class Failed(val reason: String) : Event
    }

    // Buffers are set before bind so accepted sockets inherit large TCP windows.
    private val server = ServerSocket().apply { receiveBufferSize = Tuning.SOCKET_BUFFER; bind(InetSocketAddress(bindAddress, 0), 4) }
    val port get() = server.localPort

    /** Serves receivers one at a time until one is approved. Returns null if closed. */
    suspend fun run(onEvent: suspend (Event) -> Unit): PairedSession? = withContext(Dispatchers.IO) {
        while (isActive) {
            val sock = try { server.accept() } catch (e: IOException) { return@withContext null }
            handle(sock, onEvent)?.let { return@withContext it }
        }
        null
    }

    /**
     * The same pairing over any other carrier (relay, data channel). The J-PAKE exchange and approval are identical, so the
     * carrier, and whoever runs it, can never read or change anything. A silent peer is cut off after the handshake timeout.
     */
    suspend fun serveLink(link: Link, onEvent: suspend (Event) -> Unit): PairedSession? = withContext(Dispatchers.IO) {
        val dog = launch { delay(handshakeTimeoutMs.toLong()); runCatching { link.close() } }
        val io = FrameIO(link)
        try { serve(io, { dog.cancel() }, onEvent) } finally { dog.cancel() }
    }

    private suspend fun handle(sock: Socket, onEvent: suspend (Event) -> Unit): PairedSession? {
        sock.soTimeout = handshakeTimeoutMs
        Tuning.apply(sock)
        return serve(FrameIO(sock), { sock.soTimeout = 0 }, onEvent)
    }

    private suspend fun serve(io: FrameIO, handshakeDone: () -> Unit, onEvent: suspend (Event) -> Unit): PairedSession? {
        try {
            val verdict = gate.beginAttempt(code)
            if (verdict != PairingGate.Verdict.OK) {
                runCatching { io.write(T.ERROR, verdict.name.toByteArray()) }
                onEvent(Event.Failed(when (verdict) {
                    PairingGate.Verdict.EXPIRED -> "The code expired."
                    PairingGate.Verdict.LOCKED -> "Too many wrong attempts. Start again with a new code."
                    else -> "Unknown code." }))
                io.close(); return null
            }
            if (!io.expect(T.HELLO).contentEquals(HELLO_BYTES)) throw IOException("bad hello")
            io.write(T.HELLO, HELLO_BYTES)

            val s = JpakeSession(JpakeSession.Role.SENDER, code)
            // BouncyCastle requires creating our payload for a round BEFORE validating the peer's.
            val out1 = s.round1Out()
            s.round1In(io.expect(T.PAKE1)); io.write(T.PAKE1, out1)
            val out2 = s.round2Out()
            s.round2In(io.expect(T.PAKE2)); io.write(T.PAKE2, out2)
            val out3 = s.round3Out()
            s.round3In(io.expect(T.PAKE3))          // wrong code fails here, before we reveal anything more
            io.write(T.PAKE3, out3)
            val keys = s.keys()

            val decision = CompletableDeferred<Boolean>()
            onEvent(Event.AwaitingApproval(keys.checkCode, decision))
            val ok = withTimeoutOrNull(approvalTimeoutMs) { decision.await() } ?: false
            io.write(if (ok) T.APPROVED else T.DENIED)
            if (!ok) { io.close(); onEvent(Event.Failed("Receiver was not approved.")); return null }
            gate.succeeded(code)
            handshakeDone()
            return PairedSession(io, keys)
        } catch (e: Exception) {
            onEvent(Event.Failed("A device tried to connect but the code didn't match."))
            runCatching { io.close() }
            return null
        }
    }

    override fun close() { runCatching { server.close() } }
}

/** Receiver side. Tries each candidate address, runs J-PAKE, then waits for the sender's approval. */
class NearbyClient(private val code: String, private val factory: SocketFactory = SocketFactory.getDefault()) {

    suspend fun connect(
        hosts: List<String>, port: Int,
        approvalTimeoutMs: Int = 130_000,
        onCheckCode: (String) -> Unit,
    ): PairedSession = withContext(Dispatchers.IO) {
        var last: Exception? = null
        for (h in hosts) {
            val sock = try {
                factory.createSocket().also { Tuning.apply(it); it.connect(InetSocketAddress(h, port), 4_000) }
            } catch (e: Exception) { last = e; continue }
            try { return@withContext handshake(sock, approvalTimeoutMs, onCheckCode) }
            catch (e: DeniedException) { sock.close(); throw e }
            catch (e: Exception) {
                sock.close()
                throw PairingFailedException("Couldn't pair. Check the code and try again. (${e.message})")
            }
        }
        throw PairingFailedException("Couldn't reach the sender (${last?.message ?: "no address"}).")
    }

    /** Pair over any other carrier. Bounded by [handshakeMs] before the sender's approval, then [approvalTimeoutMs] for the approval itself. */
    suspend fun connectLink(link: Link, approvalTimeoutMs: Int = 130_000, handshakeMs: Long = 30_000, onCheckCode: (String) -> Unit): PairedSession = withContext(Dispatchers.IO) {
        var dog: Job = launch { delay(handshakeMs); runCatching { link.close() } }
        try {
            handshake(FrameIO(link), { dog.cancel(); dog = launch { delay(approvalTimeoutMs.toLong()); runCatching { link.close() } } }, onCheckCode)
        } catch (e: DeniedException) { runCatching { link.close() }; throw e
        } catch (e: Exception) { runCatching { link.close() }; throw PairingFailedException("Couldn't pair. Check the code and try again. (${e.message})")
        } finally { dog.cancel() }
    }

    private fun handshake(sock: Socket, approvalTimeoutMs: Int, onCheckCode: (String) -> Unit): PairedSession {
        sock.soTimeout = 30_000
        return handshake(FrameIO(sock), { sock.soTimeout = approvalTimeoutMs }, onCheckCode).also { sock.soTimeout = 0 }
    }

    private fun handshake(io: FrameIO, beforeApproval: () -> Unit, onCheckCode: (String) -> Unit): PairedSession {
        io.write(T.HELLO, HELLO_BYTES)
        if (!io.expect(T.HELLO).contentEquals(HELLO_BYTES)) throw IOException("bad hello")
        val s = JpakeSession(JpakeSession.Role.RECEIVER, code)
        io.write(T.PAKE1, s.round1Out()); s.round1In(io.expect(T.PAKE1))
        io.write(T.PAKE2, s.round2Out()); s.round2In(io.expect(T.PAKE2))
        io.write(T.PAKE3, s.round3Out()); s.round3In(io.expect(T.PAKE3))
        val keys = s.keys()
        onCheckCode(keys.checkCode)
        beforeApproval()
        when (io.read().type) {
            T.APPROVED -> {}
            T.DENIED -> throw DeniedException()
            else -> throw IOException("unexpected reply")
        }
        return PairedSession(io, keys)
    }
}
