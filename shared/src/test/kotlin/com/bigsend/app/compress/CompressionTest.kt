package com.bigsend.app.compress

import com.bigsend.app.net.RangeReader
import org.junit.Assert.*
import org.junit.Test
import java.util.Random

class CompressionTest {
    private val MB = 1024 * 1024
    private fun reader(b: ByteArray) = RangeReader { off, buf, len -> System.arraycopy(b, off.toInt(), buf, 0, len) }
    private fun text(n: Int): ByteArray {
        val w = listOf("alpha", "bravo", "charlie", "delta", "echo", "foxtrot"); val r = Random(3); val sb = StringBuilder()
        while (sb.length < n) sb.append(w[r.nextInt(w.size)]).append(if (r.nextInt(8) == 0) '\n' else ' ')
        return sb.toString().toByteArray().copyOf(n)
    }
    private fun random(n: Int) = ByteArray(n).also { Random(1).nextBytes(it) }
    private val planner = CompressionPlanner()

    /** Real baseline and progressive JPEG files made once by tools/GenJpegs.java. */
    private fun jpeg(progressive: Boolean, @Suppress("UNUSED_PARAMETER") w: Int = 0, @Suppress("UNUSED_PARAMETER") h: Int = 0): ByteArray =
        javaClass.getResourceAsStream("/jpeg/" + (if (progressive) "progressive" else "baseline") + ".jpg")!!.readBytes()

    @Test fun zstdRoundTripForTextAndPlannerPicksZstd() {
        val d = text(3 * MB)
        val plan = planner.plan(d.size.toLong(), "notes.txt", reader(d), true, 30.0)
        assertEquals(CMode.ZSTD, plan.mode)
        assertTrue("estimate shows a real saving", plan.estWire < d.size / 2)
        for (off in listOf(0, 256 * 1024, 2 * MB)) {
            val n = 256 * 1024
            val c = ZstdCodec.compress(d, off, n, plan.level)
            assertArrayEquals(d.copyOfRange(off, off + n), ZstdCodec.decompressExact(c, n))
        }
    }

    @Test fun randomDataIsClassifiedStore() {
        val d = random(3 * MB)
        val plan = planner.plan(d.size.toLong(), "blob.dat", reader(d), true, 30.0)
        assertEquals(CMode.STORE, plan.mode)
        assertTrue(plan.note, plan.note.contains("as-is") || plan.note.contains("No savings"))
    }

    @Test fun compressibleStartButRandomBodyIsCaughtByTheMiddleProbe() {
        val d = ByteArray(6 * MB).also { Random(5).nextBytes(it); text(1 * MB).copyInto(it) }
        val plan = planner.plan(d.size.toLong(), "mixed.dat", reader(d), true, 30.0)
        assertEquals(CMode.STORE, plan.mode)
    }

    @Test fun jpegSamplesAreRecognisedBaselineAndProgressive() {
        for (prog in listOf(false, true)) {
            val j = jpeg(prog)
            assertEquals(0xFF.toByte(), j[0]); assertEquals(0xD8.toByte(), j[1])
            val plan = planner.plan(j.size.toLong(), "IMG_0001.jpg", reader(j), true, 30.0)
            assertTrue("JPEG gets the whole-file JPEG XL attempt (progressive=$prog)", plan.tryJxl)
            assertEquals(CMode.STORE, plan.mode)                         // zstd is never run on a JPEG
        }
        // the two really are different JPEG flavours
        assertFalse(jpeg(false).contentEquals(jpeg(true)))
    }

    @Test fun renamedFilesAreJudgedByContentNotExtension() {
        val j = jpeg(false)
        assertTrue(planner.plan(j.size.toLong(), "holiday.dat", reader(j), true, 30.0).tryJxl)
        val d = text(300_000)
        assertEquals(CMode.ZSTD, planner.plan(d.size.toLong(), "weird.jpg", reader(d), true, 30.0).mode)
    }

    @Test fun mixedFolderPicksTheRightModePerFile() {
        val mp4 = ByteArray(2 * MB).also { Random(9).nextBytes(it); byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()).copyInto(it) }
        val zip = ByteArray(2 * MB).also { Random(8).nextBytes(it); byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4).copyInto(it) }
        val jpg = jpeg(true, 640, 480)
        val files = mapOf("readme.txt" to text(2 * MB), "photo.jpg" to jpg, "clip.mp4" to mp4, "bundle.zip" to zip, "tiny.txt" to "hi".toByteArray())
        val plans = files.mapValues { (n, d) -> planner.plan(d.size.toLong(), n, reader(d), true, 30.0) }
        assertEquals(CMode.ZSTD, plans["readme.txt"]!!.mode)
        assertTrue(plans["photo.jpg"]!!.tryJxl)
        assertEquals(CMode.STORE, plans["clip.mp4"]!!.mode); assertTrue(plans["clip.mp4"]!!.note.contains("Already compressed"))
        assertEquals(CMode.STORE, plans["bundle.zip"]!!.mode); assertTrue(plans["bundle.zip"]!!.note.contains("Already compressed"))
        assertEquals(CMode.STORE, plans["tiny.txt"]!!.mode)
        assertEquals(CMode.STORE, planner.plan(2L * MB, "readme.txt", reader(text(2 * MB)), false, 30.0).mode)   // switch off
    }

    @Test fun neverRecompressesKnownCompressedFormats() {
        val heads = mapOf(
            "webp" to "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1),
            "avif" to byteArrayOf(0, 0, 0, 0x1C, 0x66, 0x74, 0x79, 0x70, 0x61, 0x76, 0x69, 0x66),
            "heic" to byteArrayOf(0, 0, 0, 0x18, 0x66, 0x74, 0x79, 0x70, 0x68, 0x65, 0x69, 0x63),
            "mp3" to byteArrayOf(0x49, 0x44, 0x33, 3, 0),
            "7z" to byteArrayOf('7'.code.toByte(), 'z'.code.toByte(), 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C),
            "rar" to "Rar!\u001A\u0007\u0001\u0000".toByteArray(Charsets.ISO_8859_1),
            "apk" to byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4),
        )
        for ((ext, h) in heads) {
            val d = ByteArray(200_000).also { text(200_000).copyInto(it); h.copyInto(it) }       // body would compress; header says no
            val plan = planner.plan(d.size.toLong(), "file.$ext", reader(d), true, 30.0)
            assertEquals("$ext must be sent as-is", CMode.STORE, plan.mode)
        }
    }

    // ---- policy ----
    private class Dev(var battery: Int = 100, var charging: Boolean = false, var thermal: Int = 0, var low: Boolean = false) : DeviceState {
        override fun batteryPercent() = battery; override fun charging() = charging
        override fun thermal() = thermal; override fun lowEnd() = low
    }

    @Test fun skipCompressionWhenCpuTimeExceedsTimeSaved() {
        val p = CompressionPolicy()
        // 100 MB, zstd does 20 MB/s (5 s), saves 10% = 10 MB on a 100 MB/s link (0.1 s): not worth it
        assertFalse(p.worthIt(100_000_000, 20.0, 0.9, 100.0))
        // same file on a 2 MB/s link: saves 5 s of sending for 5 s of CPU... worth it only when it wins
        assertTrue(p.worthIt(100_000_000, 400.0, 0.4, 5.0))
        assertFalse(p.worthIt(100_000_000, 0.0, 0.4, 5.0))
    }

    @Test fun lowerLevelWhenHotOrLowBattery() {
        assertEquals(3, CompressionPolicy(Dev()).throttle(3))
        assertEquals(1, CompressionPolicy(Dev(thermal = 2)).throttle(6))
        assertEquals(1, CompressionPolicy(Dev(battery = 12)).throttle(6))
        assertEquals("charging cancels the battery rule", 6, CompressionPolicy(Dev(battery = 12, charging = true)).throttle(6))
        assertNull("too hot: pause compression", CompressionPolicy(Dev(thermal = 3)).throttle(3))
        assertNull("battery nearly empty", CompressionPolicy(Dev(battery = 5)).throttle(3))
        assertEquals(1, CompressionPolicy(Dev(low = true)).probeLevel())
    }

    @Test fun sessionSwitchesToStoreWhenRecordsStopCompressing() {
        val s = CompressionSession(3)
        val r = random(256 * 1024)
        repeat(CompressionSession.WINDOW + 2) { val e = s.encode(r.copyOf(), r.size); assertEquals(CMode.STORE.id, e.mode) }
        assertTrue(s.stored)
        val t = text(256 * 1024); val s2 = CompressionSession(3)
        assertEquals(CMode.ZSTD.id, s2.encode(t, t.size).mode); assertFalse(s2.stored)
    }

    @Test fun sessionIsThreadSafe() {
        val s = CompressionSession(1); val t = text(256 * 1024)
        val ths = List(8) { Thread { repeat(20) { s.encode(t.copyOf(), t.size) } } }
        ths.forEach { it.start() }; ths.forEach { it.join() }
        assertEquals(8L * 20 * t.size, s.rawIn)
        assertTrue(s.compOut < s.rawIn / 2)
    }

    @Test fun estimatesTrackTheMeasuredLinkSpeed() {
        val l = LinkEstimate(10.0)
        repeat(20) { l.observe(10_000_000, 1_000_000_000) }                 // 10 MB/s
        assertEquals(10.0, l.mbps, 0.5)
        repeat(30) { l.observe(2_000_000, 1_000_000_000) }                  // the link slows to 2 MB/s
        assertEquals(2.0, l.mbps, 0.5)
    }
}
