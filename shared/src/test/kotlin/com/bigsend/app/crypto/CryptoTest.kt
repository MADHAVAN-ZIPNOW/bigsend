package com.bigsend.app.crypto

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Collections
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CryptoTest {
    private val master = ByteArray(32) { (it * 7 + 1).toByte() }
    private fun plain(n: Int) = ByteArray(n).also { Random(5).nextBytes(it) }
    private fun pair(id: String = "transfer-0001", size: Long = 10_000_000) =
        DataCipher(master, id, size, Role.SENDER) to DataCipher(master, id, size, Role.RECEIVER)

    // ---- key schedule ----
    @Test fun keysAreSeparatedAndBound() {
        val keys = listOf(
            KeySchedule.derive(master, "data-s2r", "t1"), KeySchedule.derive(master, "data-r2s", "t1"),
            KeySchedule.derive(master, "ctrl", "session"), KeySchedule.derive(master, "data-s2r", "t2"),
        )
        assertEquals(4, keys.map { it.toList() }.toSet().size)           // all different
        keys.forEach { assertFalse(it.contentEquals(master)); assertEquals(32, it.size) }
        assertArrayEquals(keys[0], KeySchedule.derive(master, "data-s2r", "t1"))   // deterministic
        assertFalse(KeySchedule.derive(ByteArray(32) { 9 }, "ctrl", "session").contentEquals(keys[2]))
    }

    // ---- AEAD basics ----
    @Test fun aeadRoundTripAndTamper() {
        val key = ByteArray(32) { 1 }; val nonce = Aead.nonce(1, 1); val aad = byteArrayOf(1, 2)
        val ct = Aead.seal(key, nonce, aad, plain(1000))
        assertArrayEquals(plain(1000), Aead.open(key, nonce, aad, ct))
        assertThrows(AeadException::class.java) { Aead.open(key, nonce, aad, ct.clone().also { it[10] = (it[10] + 1).toByte() }) }
        assertThrows(AeadException::class.java) { Aead.open(key, nonce, byteArrayOf(1, 3), ct) }
        assertThrows(AeadException::class.java) { Aead.open(key, Aead.nonce(1, 2), aad, ct) }
        assertThrows(AeadException::class.java) { Aead.open(ByteArray(32) { 2 }, nonce, aad, ct) }
        assertThrows(AeadException::class.java) { Aead.open(key, nonce, aad, ct.copyOf(8)) }
    }

    @Test fun rfc8439KnownAnswer() {
        // RFC 8439 section 2.8.2 test vector: proves we are using standard ChaCha20-Poly1305.
        val key = ByteArray(32) { (0x80 + it).toByte() }
        val nonce = byteArrayOf(0x07, 0, 0, 0, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47)
        val aad = byteArrayOf(0x50, 0x51, 0x52, 0x53, 0xc0.toByte(), 0xc1.toByte(), 0xc2.toByte(), 0xc3.toByte(), 0xc4.toByte(), 0xc5.toByte(), 0xc6.toByte(), 0xc7.toByte())
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray()
        val out = Aead.seal(key, nonce, aad, pt)
        val tag = out.copyOfRange(out.size - 16, out.size).joinToString("") { "%02x".format(it) }
        assertEquals("1ae10b594f09e26a7e902ecbd0600691", tag)
    }

    // ---- data records ----
    @Test fun recordRoundTrip() {
        val (s, r) = pair()
        val p = plain(DataCipher.RECORD)
        val rec = r.open(s.seal(3, 0, false, p, p.size))
        assertEquals(3, rec.idx); assertEquals(0, rec.recNo); assertFalse(rec.last); assertArrayEquals(p, rec.data)
        assertTrue(r.open(s.seal(3, 1, true, p, 100)).last)
    }

    @Test fun headerFieldsCannotBeAltered() {
        val (s, _) = pair()
        val sealed = s.seal(5, 2, false, plain(500), 500)
        fun tamper(f: (ByteBuffer) -> Unit): ByteArray = sealed.clone().also { f(ByteBuffer.wrap(it)) }
        val cases = mapOf<String, ByteArray>(
            "chunk index (swap to another chunk)" to tamper { it.putInt(0, 6) },
            "record number (reorder)" to tamper { it.putInt(4, 3) },
            "last flag (truncate/extend)" to tamper { it.put(16, 1) },
            "counter (nonce)" to tamper { it.putLong(8, 99) },
            "ciphertext" to tamper { it.put(30, (it.get(30) + 1).toByte()) },
        )
        for ((what, bad) in cases) {
            val (_, fresh) = pair()
            assertThrows("tampered $what accepted", AeadException::class.java) { fresh.open(bad) }
        }
    }

    @Test fun recordFromAnotherTransferOrSizeIsRejected() {
        val (s, _) = pair("transfer-0001", 10_000_000)
        val sealed = s.seal(1, 0, true, plain(100), 100)
        assertThrows(AeadException::class.java) { pair("transfer-0002", 10_000_000).second.open(sealed) }
        assertThrows(AeadException::class.java) { pair("transfer-0001", 10_000_001).second.open(sealed) }
    }

    @Test fun senderRecordCannotBeReflectedBackToSender() {
        val (s, _) = pair()
        val sealed = s.seal(1, 0, true, plain(100), 100)
        assertThrows(AeadException::class.java) { s.open(sealed) }   // direction keys differ
    }

    @Test fun replayIsRejected() {
        val (s, r) = pair()
        val sealed = s.seal(1, 0, true, plain(100), 100)
        r.open(sealed)
        assertThrows(AeadException::class.java) { r.open(sealed) }
    }

    // ---- nonce uniqueness (the test you asked for) ----
    private fun counterOf(sealed: ByteArray) = ByteBuffer.wrap(sealed).getLong(8)
    private fun nonceOf(sealed: ByteArray) = ByteBuffer.wrap(sealed).let { b -> Aead.nonce(b.getInt(0), b.getLong(8)).toList() }

    @Test fun nonceNeverRepeatsEvenForResendsAndThreads() {
        val (s, _) = pair()
        val used = Collections.synchronizedList(mutableListOf<List<Byte>>())
        val counters = Collections.synchronizedList(mutableListOf<Long>())
        val pool = Executors.newFixedThreadPool(8)
        repeat(8) { t ->
            pool.execute {
                repeat(2000) { i ->
                    // many threads re-sending the SAME chunk index over and over
                    val sealed = s.seal(i % 3, 0, true, plain(32), 32)
                    used += nonceOf(sealed); counters += counterOf(sealed)
                }
            }
        }
        pool.shutdown(); assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(16000, used.size)
        assertEquals("a nonce was used twice", 16000, used.toSet().size)
        assertEquals((0L until 16000L).toList(), counters.sorted())      // counter is gap-free and never repeats
    }

    @Test fun nonceCounterRefusesToWrap() {
        val c = NonceCounter()
        NonceCounter::class.java.getDeclaredField("next").apply { isAccessible = true }.setLong(c, Long.MAX_VALUE)
        assertEquals(Long.MAX_VALUE, c.take())
        assertThrows(IllegalStateException::class.java) { c.take() }
    }

    @Test fun replayGuardWindow() {
        val g = ReplayGuard(8)
        assertTrue(g.accept(0)); assertFalse(g.accept(0))
        assertTrue(g.accept(5)); assertTrue(g.accept(3)); assertFalse(g.accept(3))
        assertTrue(g.accept(20)); assertFalse(g.accept(5))     // fell out of the window
        assertTrue(g.accept(19)); assertFalse(g.accept(19))
        assertFalse(g.accept(-1))
    }

    // ---- control messages ----
    @Test fun controlRoundTripBothDirections() {
        val a = ControlCipher(master, Role.SENDER); val b = ControlCipher(master, Role.RECEIVER)
        assertArrayEquals(byteArrayOf(1, 2, 3), b.open(a.seal(byteArrayOf(1, 2, 3))))
        assertArrayEquals(byteArrayOf(9), a.open(b.seal(byteArrayOf(9))))
    }

    @Test fun controlCannotBeReflectedOrReplayed() {
        val a = ControlCipher(master, Role.SENDER); val b = ControlCipher(master, Role.RECEIVER)
        val m = a.seal(byteArrayOf(1))
        assertThrows(AeadException::class.java) { a.open(m) }       // nonce prefix/AAD carry the sender role
        b.open(m)
        assertThrows(AeadException::class.java) { b.open(m) }
    }

    @Test fun controlSameCounterInBothDirectionsGivesDifferentNonces() {
        val a = ControlCipher(master, Role.SENDER); val b = ControlCipher(master, Role.RECEIVER)
        val x = a.seal(byteArrayOf(1)); val y = b.seal(byteArrayOf(1))
        // Control payload = counter(8) + ciphertext; both sides start at counter 0 with the SAME shared key...
        assertEquals(0L, ByteBuffer.wrap(x).getLong(0)); assertEquals(0L, ByteBuffer.wrap(y).getLong(0))
        // ...so the nonce prefix (sender role) is what keeps the two nonces apart.
        assertNotEquals(Aead.nonce(Role.SENDER.id, 0).toList(), Aead.nonce(Role.RECEIVER.id, 0).toList())
        assertFalse(x.contentEquals(y))
    }
}
