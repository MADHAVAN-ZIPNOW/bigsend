package com.bigsend.app.update

import org.junit.Assert.*
import org.junit.Test

class UpdaterTest {
    private val sha = "a".repeat(64)
    private fun json(code: String = "5", apk: String = "https://example.com/BigSend-5.apk", h: String = sha) =
        """{"versionCode":$code,"versionName":"0.5.0","apkUrl":"$apk","sha256":"$h","notes":"Faster"}"""

    @Test fun parsesGoodFile() {
        val i = Updater.parse(json())!!
        assertEquals(5, i.versionCode); assertEquals("0.5.0", i.versionName); assertEquals("Faster", i.notes)
    }

    @Test fun rejectsInsecureOrMalformed() {
        assertNull(Updater.parse(json(apk = "http://example.com/a.apk")))       // no plain http
        assertNull(Updater.parse(json(apk = "file:///sdcard/a.apk")))
        assertNull(Updater.parse(json(h = "xyz")))                              // bad hash
        assertNull(Updater.parse(json(code = "\"five\"")))
        assertNull(Updater.parse("not json"))
        assertNull(Updater.parse("""{"versionCode":5}"""))
    }

    @Test fun readUpToStopsAtTheLimitAndHandlesShortInput() {
        assertEquals(10, Updater.readUpTo(java.io.ByteArrayInputStream(ByteArray(100)), 10).size)
        assertEquals(5, Updater.readUpTo(java.io.ByteArrayInputStream(ByteArray(5)), 64 * 1024).size)
        assertEquals(0, Updater.readUpTo(java.io.ByteArrayInputStream(ByteArray(0)), 10).size)
    }
}
