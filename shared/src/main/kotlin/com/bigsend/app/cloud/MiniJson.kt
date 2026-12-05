package com.bigsend.app.cloud

/**
 * A tiny strict JSON reader/writer for the helper-server messages (no library, so it behaves the same on Android and Windows).
 * Parsed values: Map<String, Any?>, List<Any?>, String, Long/Double (numbers), Boolean, null. Anything malformed throws.
 * Depth and size are capped because the server is not trusted with the contents of its replies.
 */
object MiniJson {
    private const val MAX_DEPTH = 32
    private const val MAX_CHARS = 4 * 1024 * 1024

    fun parse(text: String): Any? {
        require(text.length <= MAX_CHARS) { "json too large" }
        val p = P(text); p.ws(); val v = p.value(0); p.ws()
        require(p.i == text.length) { "trailing data" }
        return v
    }

    @Suppress("UNCHECKED_CAST")
    fun obj(text: String): Map<String, Any?> = parse(text) as? Map<String, Any?> ?: throw IllegalArgumentException("expected an object")

    fun str(v: Any?): String = buildString { write(v, this) }

    private fun write(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is Boolean, is Int, is Long -> sb.append(v.toString())
            is Double -> { require(v.isFinite()); sb.append(v.toString()) }
            is String -> quote(v, sb)
            is Map<*, *> -> { sb.append('{'); var f = true; for ((k, x) in v) { if (!f) sb.append(','); f = false; quote(k as String, sb); sb.append(':'); write(x, sb) }; sb.append('}') }
            is List<*> -> { sb.append('['); v.forEachIndexed { i, x -> if (i > 0) sb.append(','); write(x, sb) }; sb.append(']') }
            else -> throw IllegalArgumentException("unsupported json value ${v::class}")
        }
    }

    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        sb.append('"')
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        fun fail(m: String): Nothing = throw IllegalArgumentException("bad json at $i: $m")
        fun peek(c: Char) = i < s.length && s[i] == c
        fun expect(c: Char) { if (!peek(c)) fail("expected '$c'"); i++ }

        fun value(d: Int): Any? {
            if (d > MAX_DEPTH) fail("too deep")
            if (i >= s.length) fail("unexpected end")
            val c = s[i]
            return when {
                c == '{' -> obj(d)
                c == '[' -> arr(d)
                c == '"' -> string()
                c == 't' -> lit("true", true)
                c == 'f' -> lit("false", false)
                c == 'n' -> lit("null", null)
                c == '-' || c in '0'..'9' -> number()
                else -> fail("unexpected '$c'")
            }
        }

        fun obj(d: Int): Map<String, Any?> {
            i++; val m = LinkedHashMap<String, Any?>(); ws()
            if (peek('}')) { i++; return m }
            while (true) {
                ws(); val k = string(); ws(); expect(':'); ws(); m[k] = value(d + 1); ws()
                if (peek(',')) { i++; continue }
                expect('}'); return m
            }
        }

        fun arr(d: Int): List<Any?> {
            i++; val l = ArrayList<Any?>(); ws()
            if (peek(']')) { i++; return l }
            while (true) {
                ws(); l += value(d + 1); ws()
                if (peek(',')) { i++; continue }
                expect(']'); return l
            }
        }

        fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) fail("bad literal"); i += w.length; return v }

        fun number(): Any {
            val st = i; if (peek('-')) i++
            while (i < s.length && (s[i] in '0'..'9' || s[i] in ".eE+-")) i++
            val t = s.substring(st, i)
            return t.toLongOrNull() ?: t.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("bad number")
        }

        fun string(): String {
            expect('"'); val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("unterminated string")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail("bad escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'u' -> {
                                if (i + 4 > s.length) fail("bad unicode escape")
                                sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("bad unicode escape")); i += 4
                            }
                            else -> fail("bad escape '$e'")
                        }
                    }
                    c < ' ' -> fail("control character in string")
                    else -> sb.append(c)
                }
            }
        }
    }
}
