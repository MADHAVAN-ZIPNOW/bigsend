package com.bigsend.app.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.IOException
import java.nio.ByteBuffer
import java.util.BitSet

/** Which end of the transfer a key or message belongs to. */
enum class Role(val id: Int) {
    SENDER(1), RECEIVER(2);
    val peer get() = if (this == SENDER) RECEIVER else SENDER
}

open class AeadException(msg: String, cause: Throwable? = null) : IOException(msg, cause)
/** A valid record seen twice (network duplicate or replay attack). Authentic, so safe to just drop. */
class ReplayException(msg: String) : AeadException(msg)

/**
 * Key schedule. The J-PAKE session key is never used directly: every purpose gets its own key from
 * HKDF-SHA256, and the info string binds the purpose, the transfer id and both roles.
 *   data-s2r / data-r2s : file bytes, one key per direction, per transfer
 *   ctrl                : control messages (offers, acks), per session
 */
object KeySchedule {
    fun derive(master: ByteArray, label: String, contextId: String): ByteArray {
        require(master.size == 32) { "session key must be 32 bytes" }
        val info = "bigsend/v1|$label|$contextId|sender,receiver".toByteArray()
        return ByteArray(32).also {
            HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(master, null, info)) }.generateBytes(it, 0, 32)
        }
    }
}

/** ChaCha20-Poly1305 (RFC 8439), the only cipher in v1. A fresh cipher object per message. */
object Aead {
    const val TAG = 16

    fun seal(key: ByteArray, nonce: ByteArray, aad: ByteArray, pt: ByteArray, off: Int = 0, len: Int = pt.size): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(true, AEADParameters(KeyParameter(key), TAG * 8, nonce, aad))
        val out = ByteArray(c.getOutputSize(len))
        var n = c.processBytes(pt, off, len, out, 0)
        n += c.doFinal(out, n)
        check(n == out.size)
        return out
    }

    /** @throws AeadException if the message was altered, came from another key, or has different associated data. */
    fun open(key: ByteArray, nonce: ByteArray, aad: ByteArray, ct: ByteArray, off: Int = 0, len: Int = ct.size): ByteArray {
        if (len < TAG) throw AeadException("message too short")
        try {
            val c = ChaCha20Poly1305()
            c.init(false, AEADParameters(KeyParameter(key), TAG * 8, nonce, aad))
            val out = ByteArray(c.getOutputSize(len))
            var n = c.processBytes(ct, off, len, out, 0)
            n += c.doFinal(out, n)
            return out.copyOf(n)
        } catch (e: InvalidCipherTextException) {
            throw AeadException("Message failed authentication", e)
        }
    }

    /** 12-byte nonce = 4-byte prefix || 8-byte counter. */
    fun nonce(prefix: Int, counter: Long): ByteArray = ByteBuffer.allocate(12).putInt(prefix).putLong(counter).array()
}

/** Hands out 0, 1, 2, ... exactly once each, thread-safe. A resend of the same chunk gets a NEW counter. */
class NonceCounter {
    private var next = 0L
    @Synchronized fun take(): Long { check(next >= 0) { "nonce counter exhausted" }; return next++ }
}

/** Rejects a counter value it has already accepted (sliding window, like IPsec). Call only AFTER authentication. */
class ReplayGuard(private val window: Int = 4096) {
    private var highest = -1L
    private val seen = BitSet(window)

    @Synchronized fun accept(c: Long): Boolean {
        if (c < 0) return false
        if (c > highest) {
            if (c - highest >= window) seen.clear() else for (i in highest + 1 until c) seen.clear((i % window).toInt())
            seen.set((c % window).toInt()); highest = c
            return true
        }
        if (highest - c >= window) return false
        val p = (c % window).toInt()
        if (seen[p]) return false
        seen.set(p); return true
    }
}

/**
 * File data, sent as records of at most 256 KB so memory stays small whatever the chunk size.
 * Record layout: idx(4) recNo(4) counter(8) flags(1) ciphertext+tag.
 * Nonce = idx || counter. Associated data covers role, transfer id, chunk index, record number, last-flag
 * and total file size, so records can't be moved to another chunk, reordered, replayed or cut short.
 */
class DataCipher(
    master: ByteArray, val transferId: String, private val totalSize: Long, private val me: Role,
    /** The transfer's declared compression mode (CMode id). Authenticated, so it can't be swapped in transit. */
    private val transferMode: Int = 0,
    /** Plain bytes per record. Fixed for the whole transfer (announced in the offer) and authenticated. */
    val recordSize: Int = RECORD,
) {
    private fun label(r: Role) = if (r == Role.SENDER) "data-s2r" else "data-r2s"
    private val sendKey = KeySchedule.derive(master, label(me), transferId)
    private val recvKey = KeySchedule.derive(master, label(me.peer), transferId)
    private val counter = NonceCounter()
    private val guard = ReplayGuard()

    /** [mode] = how [data] was encoded on the wire (0 = stored, 1 = zstd); [data] is the decrypted record body. */
    class Record(val idx: Int, val recNo: Int, val last: Boolean, val mode: Int, val data: ByteArray)

    // flags byte: bit 0 = last record of the chunk, bits 1-2 = record compression mode. All of it is authenticated.
    private fun aad(sender: Role, idx: Int, recNo: Int, flags: Int): ByteArray {
        val id = transferId.toByteArray()
        return ByteBuffer.allocate(4 + 1 + 2 + id.size + 4 + 4 + 1 + 8 + 1 + 4)
            .put("BSD2".toByteArray()).put(sender.id.toByte()).putShort(id.size.toShort()).put(id)
            .putInt(idx).putInt(recNo).put(flags.toByte()).putLong(totalSize).put(transferMode.toByte())
            .putInt(recordSize).array()
    }

    fun seal(idx: Int, recNo: Int, last: Boolean, plain: ByteArray, len: Int, mode: Int = 0): ByteArray {
        require(mode in 0..1) { "bad record mode" }
        val c = counter.take()
        val flags = (if (last) 1 else 0) or (mode shl 1)
        val ct = Aead.seal(sendKey, Aead.nonce(idx, c), aad(me, idx, recNo, flags), plain, 0, len)
        return ByteBuffer.allocate(HEADER + ct.size).putInt(idx).putInt(recNo).putLong(c).put(flags.toByte()).put(ct).array()
    }

    fun open(p: ByteArray): Record {
        if (p.size < HEADER + Aead.TAG) throw AeadException("record too short")
        val b = ByteBuffer.wrap(p)
        val idx = b.getInt(); val recNo = b.getInt(); val c = b.getLong(); val flags = b.get().toInt()
        if (flags !in 0..3) throw AeadException("bad flags")          // mode 0 or 1 only; 2 and 3 are not record modes
        val plain = Aead.open(recvKey, Aead.nonce(idx, c), aad(me.peer, idx, recNo, flags), p, HEADER, p.size - HEADER)
        if (!guard.accept(c)) throw ReplayException("replayed record")
        return Record(idx, recNo, flags and 1 == 1, flags shr 1, plain)
    }

    companion object { const val HEADER = 4 + 4 + 8 + 1; const val RECORD = 256 * 1024 }
}

/** Control messages. Both directions share one key, so the nonce prefix carries the sender's role. */
class ControlCipher(master: ByteArray, private val me: Role) {
    private val key = KeySchedule.derive(master, "ctrl", "session")
    private val counter = NonceCounter()
    private val guard = ReplayGuard()

    private fun aad(sender: Role) = "BSK1".toByteArray() + byteArrayOf(sender.id.toByte())

    fun seal(msg: ByteArray): ByteArray {
        val c = counter.take()
        val ct = Aead.seal(key, Aead.nonce(me.id, c), aad(me), msg)
        return ByteBuffer.allocate(8 + ct.size).putLong(c).put(ct).array()
    }

    fun open(p: ByteArray): ByteArray {
        if (p.size < 8 + Aead.TAG) throw AeadException("message too short")
        val c = ByteBuffer.wrap(p).getLong()
        val plain = Aead.open(key, Aead.nonce(me.peer.id, c), aad(me.peer), p, 8, p.size - 8)
        if (!guard.accept(c)) throw AeadException("replayed message")
        return plain
    }
}
