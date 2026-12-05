package com.bigsend.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bigsend.app.compress.*
import com.bigsend.app.ui.SelfTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Runs the REAL libjxl and zstd native code on an Android CPU (the PC unit tests can only use a fake JXL). */
@RunWith(AndroidJUnit4::class)
class JxlDeviceTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun asset(n: String) = ctx.assets.open("selftest/$n.jpg").use { it.readBytes() }

    @Test fun nativeLibraryLoads() = assertTrue("libbigsend_jxl.so must load", JxlNative.available)

    @Test fun baselineAndProgressiveJpegsRoundTripBitExact() {
        for (n in listOf("baseline", "progressive")) {
            val jpeg = asset(n)
            val r = JxlTransport.prepare(jpeg, JxlNative)
            assertNotNull("$n: JPEG XL should accept and shrink this photo", r)
            val back = JxlNative.decode(r!!.payload, jpeg.size, JxlLimits.MAX_PIXELS)!!
            assertEquals(sha(jpeg), sha(back))
            assertTrue("$n saving ${r.saving}", r.saving >= JxlLimits.MIN_SAVING)
        }
    }

    @Test fun truncatedOrGarbageJpegFallsBackWithoutCrashing() {
        val jpeg = asset("baseline")
        assertNull(JxlTransport.prepare(jpeg.copyOf(jpeg.size / 2), JxlNative))
        assertNull(JxlTransport.prepare(ByteArray(50_000) { it.toByte() }, JxlNative))
        assertNull(JxlNative.decode(ByteArray(1000) { 7 }, 1 shl 20, JxlLimits.MAX_PIXELS))      // not a JXL file
    }

    @Test fun decoderRefusesToProduceMoreThanTheCap() {
        val jpeg = asset("baseline"); val r = JxlTransport.prepare(jpeg, JxlNative)!!
        assertNull("output cap smaller than the real size", JxlNative.decode(r.payload, jpeg.size / 2, JxlLimits.MAX_PIXELS))
        assertNull("pixel cap smaller than the image (640x480)", JxlNative.decode(r.payload, jpeg.size, 1000))
    }

    @Test fun zstdWorksOnThisCpu() {
        val d = ByteArray(256 * 1024) { (it % 31).toByte() }
        assertArrayEquals(d, ZstdCodec.decompressExact(ZstdCodec.compress(d, 0, d.size, 3), d.size))
    }

    @Test fun inAppSelfTestPasses() = runBlocking {
        val out = SelfTest.run(ctx)
        android.util.Log.i("BigSendSelfTest", out)
        assertTrue(out.contains("RESULT: all checks passed"))
    }
}
