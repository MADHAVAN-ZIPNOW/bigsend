package com.bigsend.app.cloud

import org.junit.Assert.*
import org.junit.Test

class MiniJsonTest {
    @Test fun roundTripsAndEscapes() {
        val v = mapOf("a" to listOf(1L, 2L, "x\"y\\z\n\u0001é"), "b" to mapOf("c" to true, "d" to null), "e" to 1.5)
        val back = MiniJson.parse(MiniJson.str(v)) as Map<*, *>
        assertEquals(v["a"], back["a"]); assertEquals(true, (back["b"] as Map<*, *>)["c"]); assertEquals(1.5, back["e"])
        assertEquals("é", MiniJson.parse("\"\\u00e9\""))
    }

    @Test fun hostileInputIsRejectedNotCrashedOn() {
        for (bad in listOf("", "{", "[1,", "{\"a\"}", "{\"a\":1,}", "[1 2]", "nul", "\"\\x\"", "\"\u0001\"", "1e", "{} x", "-", "[" .repeat(200) + "]".repeat(200), "\"\\u12\"", "{\"a\":\"b}"))
            assertThrows("should reject: ${bad.take(20)}", IllegalArgumentException::class.java) { MiniJson.parse(bad) }
        assertThrows(IllegalArgumentException::class.java) { MiniJson.parse("\"" + "a".repeat(5 * 1024 * 1024) + "\"") }
        assertThrows(IllegalArgumentException::class.java) { MiniJson.obj("[1]") }
        assertThrows(IllegalArgumentException::class.java) { MiniJson.str(Any()) }
    }
}
