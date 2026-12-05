package com.bigsend.app.net

import com.bigsend.app.crypto.KeySchedule
import com.bigsend.app.pairing.SessionKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.SocketFactory

/**
 * Phase 6: reconnect after a dropped link WITHOUT a new pairing code.
 *
 * Both phones derive a ticket from the session key they already share, so no ticket is ever sent over the network:
 *   id     = HKDF(sessionKey, "resume-id")      (16 bytes, only a name for the ticket)
 *   secret = HKDF(sessionKey, "resume-secret")  (32 bytes, proves possession of the old session)
 * Rules: valid only for [RESUME_WINDOW_MS] after the link dropped, single use (burned the moment it is looked up, even if the
 * proof then fails), bound to the old session (derived from its key), and the sender's user still has to approve. The new
 * session key mixes both sides' fresh random values, so the resumed session never reuses the old key or nonces.
 */
class ResumeTicket(val id: ByteArray, val secret: ByteArray) {
    companion object {
        fun from(sessionKey: ByteArray) = ResumeTicket(
            KeySchedule.derive(sessionKey, "resume-id", "ticket").copyOf(16),
            KeySchedule.derive(sessionKey, "resume-secret", "ticket"))
    }
}

/** Sender side memory of tickets. In memory only: a ticket is useless after a few minutes, so nothing is written to disk. */
class ResumeTicketStore(private val ttlMs: Long = RESUME_WINDOW_MS, private val clock: () -> Long = System::currentTimeMillis, private val max: Int = 8) {
    private class Entry(val ticket: ResumeTicket, var droppedAt: Long? = null)
    private val m = LinkedHashMap<String, Entry>()

    @Synchronized fun issue(t: ResumeTicket) {
        if (m.size >= max) m.remove(m.keys.first())
        m[hex(t.id)] = Entry(t)
    }
    /** The link carrying this ticket's session went away: the clock starts now. */
    @Synchronized fun linkDropped(t: ResumeTicket) { m[hex(t.id)]?.let { if (it.droppedAt == null) it.droppedAt = clock() } }
    /** Returns the ticket if it is valid and BURNS it either way. */
    @Synchronized fun take(id: ByteArray): ResumeTicket? {
        val e = m.remove(hex(id)) ?: return null
        val d = e.droppedAt ?: return null              // never dropped: nobody should be reconnecting
        return if (clock() - d in 0..ttlMs) e.ticket else null
    }
    @Synchronized fun size() = m.size
    @Synchronized fun purge() { val now = clock(); m.entries.removeIf { val d = it.value.droppedAt; d != null && now - d > ttlMs } }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}

const val RESUME_WINDOW_MS = 5 * 60_000L

internal object ResumeCrypto {
    private val rnd = SecureRandom()
    fun nonce() = ByteArray(32).also { rnd.nextBytes(it) }
    fun mac(secret: ByteArray, label: String, vararg parts: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")); update(label.toByteArray()); parts.forEach { update(it) } }.doFinal()
    fun eq(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
    fun newKeys(t: ResumeTicket, nR: ByteArray, nS: ByteArray): SessionKeys {
        val ctx = (t.id + nR + nS).joinToString("") { "%02x".format(it) }
        val key = KeySchedule.derive(t.secret, "resume-master", ctx)
        val c = KeySchedule.derive(t.secret, "resume-check", ctx).take(4).fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFF) }
        return SessionKeys(key, "%06d".format(c % 1_000_000))
    }
}

/** Sender side of a resume. Same events as [NearbyServer]: the user must still approve. */
class ResumeServer(
    private val store: ResumeTicketStore,
    private val approvalTimeoutMs: Long = 120_000,
    private val handshakeTimeoutMs: Int = 15_000,
    bindAddress: java.net.InetAddress? = null,
) : Closeable {
    private val server = ServerSocket().apply { receiveBufferSize = Tuning.SOCKET_BUFFER; bind(InetSocketAddress(bindAddress, 0), 4) }
    val port get() = server.localPort

    /** Returns the new session and its ticket for the next drop, or null when closed. */
    suspend fun run(onEvent: suspend (NearbyServer.Event) -> Unit): Pair<PairedSession, ResumeTicket>? = withContext(Dispatchers.IO) {
        while (isActive) {
            val sock = try { server.accept() } catch (e: IOException) { return@withContext null }
            handle(sock, onEvent)?.let { return@withContext it }
        }
        null
    }

    private suspend fun handle(sock: Socket, onEvent: suspend (NearbyServer.Event) -> Unit): Pair<PairedSession, ResumeTicket>? {
        try {
            sock.soTimeout = handshakeTimeoutMs; Tuning.apply(sock)
            val io = FrameIO(sock)
            if (!io.expect(T.HELLO).contentEquals(HELLO_BYTES)) throw IOException("bad hello")
            io.write(T.HELLO, HELLO_BYTES)
            val req = io.expect(T.RESUME)
            if (req.size != 16 + 32 + 32) throw IOException("bad resume request")
            val id = req.copyOfRange(0, 16); val nR = req.copyOfRange(16, 48); val macR = req.copyOfRange(48, 80)
            val ticket = store.take(id)
            if (ticket == null) { io.write(T.ERROR, "ticket not valid".toByteArray()); sock.close(); onEvent(NearbyServer.Event.Failed("A device tried to resume with an expired or unknown ticket.")); return null }
            if (!ResumeCrypto.eq(macR, ResumeCrypto.mac(ticket.secret, "BSR1", id, nR))) {
                io.write(T.ERROR, "ticket proof wrong".toByteArray()); sock.close(); onEvent(NearbyServer.Event.Failed("A device tried to resume but could not prove it was the original receiver.")); return null
            }
            val nS = ResumeCrypto.nonce()
            io.write(T.RESUME_OK, nS + ResumeCrypto.mac(ticket.secret, "BSS1", id, nR, nS))
            val keys = ResumeCrypto.newKeys(ticket, nR, nS)
            val decision = CompletableDeferred<Boolean>()
            onEvent(NearbyServer.Event.AwaitingApproval(keys.checkCode, decision))
            val ok = withTimeoutOrNull(approvalTimeoutMs) { decision.await() } ?: false
            io.write(if (ok) T.APPROVED else T.DENIED)
            if (!ok) { sock.close(); onEvent(NearbyServer.Event.Failed("Receiver was not approved.")); return null }
            sock.soTimeout = 0
            return PairedSession(io, keys) to ResumeTicket.from(keys.key)
        } catch (e: Exception) {
            onEvent(NearbyServer.Event.Failed("A device tried to resume but the exchange failed."))
            runCatching { sock.close() }
            return null
        }
    }

    override fun close() { runCatching { server.close() } }
}

/** Receiver side of a resume. */
class ResumeClient(private val factory: SocketFactory = SocketFactory.getDefault()) {
    suspend fun connect(
        ticket: ResumeTicket, hosts: List<String>, port: Int, approvalTimeoutMs: Int = 130_000, onCheckCode: (String) -> Unit,
    ): Pair<PairedSession, ResumeTicket> = withContext(Dispatchers.IO) {
        var last: Exception? = null
        for (h in hosts) {
            val sock = try { factory.createSocket().also { Tuning.apply(it); it.connect(InetSocketAddress(h, port), 4_000) } } catch (e: Exception) { last = e; continue }
            try {
                sock.soTimeout = 15_000
                val io = FrameIO(sock)
                io.write(T.HELLO, HELLO_BYTES)
                if (!io.expect(T.HELLO).contentEquals(HELLO_BYTES)) throw IOException("bad hello")
                val nR = ResumeCrypto.nonce()
                io.write(T.RESUME, ticket.id + nR + ResumeCrypto.mac(ticket.secret, "BSR1", ticket.id, nR))
                val rep = io.expect(T.RESUME_OK)
                if (rep.size != 64) throw IOException("bad resume reply")
                val nS = rep.copyOfRange(0, 32)
                if (!ResumeCrypto.eq(rep.copyOfRange(32, 64), ResumeCrypto.mac(ticket.secret, "BSS1", ticket.id, nR, nS))) throw IOException("the sender could not prove it was the original sender")
                val keys = ResumeCrypto.newKeys(ticket, nR, nS)
                onCheckCode(keys.checkCode)
                sock.soTimeout = approvalTimeoutMs
                when (io.read().type) { T.APPROVED -> {}; T.DENIED -> throw DeniedException(); else -> throw IOException("unexpected reply") }
                sock.soTimeout = 0
                return@withContext PairedSession(io, keys) to ResumeTicket.from(keys.key)
            } catch (e: DeniedException) { sock.close(); throw e }
            catch (e: Exception) { sock.close(); throw PairingFailedException("Couldn't reconnect automatically. Pair again with a new code; your progress is kept. (${e.message})") }
        }
        throw PairingFailedException("Couldn't reach the sender (${last?.message ?: "no address"}).")
    }
}
