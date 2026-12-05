package com.bigsend.app.net

import com.bigsend.app.engine.Validate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

class LanDiscoveryTest {
    private fun parse(s: String) = s.toByteArray(Charsets.US_ASCII).let { LanDiscovery.parse(it, it.size) }

    @Test fun parsesOnlyWellFormedAnnouncements() {
        assertEquals("K7QM" to 40123, parse("BIGSEND1|K7QM|40123"))
        for (bad in listOf("", "BIGSEND1|k7qm|40123", "BIGSEND1|K7QM|0", "BIGSEND1|K7QM|99999", "BIGSEND1|K7QM|-1", "BIGSEND2|K7QM|40123", "BIGSEND1|K7QMX|40123", "BIGSEND1|K7QM|40123|extra", "BIGSEND1|K7QM|abc", "x".repeat(200), "BIGSEND1|K7Q\u0000|1234"))
            assertNull("must refuse \"$bad\"", parse(bad))
        assertNull(LanDiscovery.parse(ByteArray(64) { 0xFF.toByte() }, 64))
    }

    @Test fun finderGetsTheSenderAddressAndPortOverLoopback() = runBlocking {
        val port = DatagramSocket(0).use { it.localPort }
        val listen = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
        LanDiscovery.Announcer("K7QM", 40555, listen).use { a ->
            assertEquals("127.0.0.1" to 40555, LanDiscovery.find("K7QM", 5000, listen))
        }
    }

    @Test fun otherIdsAndGarbageAreIgnoredAndTimeoutIsClean() = runBlocking {
        val port = DatagramSocket(0).use { it.localPort }
        val listen = InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)
        DatagramSocket().use { s ->
            for (m in listOf("BIGSEND1|ZZZZ|1111", "garbage", "BIGSEND1|K7QM|99999999")) { val b = m.toByteArray(); s.send(DatagramPacket(b, b.size, listen)) }
        }
        LanDiscovery.Announcer("AAAA", 2222, listen).use { assertNull(LanDiscovery.find("K7QM", 1500, listen)) }
    }

    @Test fun longWindowsPathsAreShortenedNotRefusedAndKeepTheExtension() {
        val dir = "C:\\Users\\someone\\Downloads\\BigSend\\" + "d".repeat(150)
        val n = Validate.fitLength(dir.length, "x".repeat(200) + ".mp4")
        assertTrue(n.endsWith(".mp4")); assertTrue(dir.length + 1 + n.length + " (99)".length <= 250)
        assertEquals("short.txt", Validate.fitLength(20, "short.txt"))
        assertThrows(java.io.IOException::class.java) { Validate.fitLength(245, "a.txt") }
    }
}
