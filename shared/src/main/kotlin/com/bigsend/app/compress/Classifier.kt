package com.bigsend.app.compress

enum class Kind { JPEG, TEXT, ALREADY_COMPRESSED, UNKNOWN }
data class Classification(val kind: Kind, val label: String)

/** Decides what a file is from its first bytes (magic numbers), not from its name. The name is only a hint for text. */
object Classifier {
    private fun ByteArray.at(i: Int) = if (i < size) this[i].toInt() and 0xFF else -1
    private fun ByteArray.starts(vararg b: Int, off: Int = 0) = b.indices.all { at(off + it) == b[it] }
    private fun ByteArray.ascii(off: Int, len: Int) = if (off + len <= size) String(this, off, len, Charsets.ISO_8859_1) else ""

    private val TEXT_EXT = setOf("txt", "json", "xml", "csv", "tsv", "log", "md", "html", "htm", "css", "js", "ts", "kt", "java",
        "py", "c", "h", "cpp", "cs", "go", "rs", "sql", "yml", "yaml", "ini", "cfg", "conf", "srt", "svg", "tex", "sh", "bat", "ps1",
        "db", "sqlite", "sqlite3", "wav", "bmp", "tiff", "tif")

    /** @param head the first bytes of the file (at least 4096 if the file is that long) */
    fun classify(head: ByteArray, n: Int, name: String): Classification {
        val h = head.copyOf(n)
        if (h.starts(0xFF, 0xD8, 0xFF)) return Classification(Kind.JPEG, "JPEG")
        if (h.ascii(4, 4) == "ftyp") {
            return when (val brand = h.ascii(8, 4)) {
                "avif", "avis" -> Classification(Kind.ALREADY_COMPRESSED, "AVIF")
                "heic", "heix", "hevc", "heim", "heis", "mif1", "msf1" -> Classification(Kind.ALREADY_COMPRESSED, "HEIC")
                "qt  " -> Classification(Kind.ALREADY_COMPRESSED, "MOV video")
                else -> Classification(Kind.ALREADY_COMPRESSED, if (brand.startsWith("M4A") || brand == "M4B ") "M4A audio" else "MP4 video")
            }
        }
        if (h.starts(0x1A, 0x45, 0xDF, 0xA3)) return Classification(Kind.ALREADY_COMPRESSED, "MKV/WebM video")
        if (h.ascii(0, 4) == "RIFF") when (h.ascii(8, 4)) {
            "WEBP" -> return Classification(Kind.ALREADY_COMPRESSED, "WebP")
            "AVI " -> return Classification(Kind.ALREADY_COMPRESSED, "AVI video")
        }
        if (h.ascii(0, 4) == "OggS") return Classification(Kind.ALREADY_COMPRESSED, "Ogg audio/video")
        if (h.ascii(0, 4) == "fLaC") return Classification(Kind.ALREADY_COMPRESSED, "FLAC")
        if (h.ascii(0, 3) == "ID3" || (h.at(0) == 0xFF && h.at(1) >= 0xE0 && h.at(1) and 0x06 != 0))
            return Classification(Kind.ALREADY_COMPRESSED, "MP3/AAC audio")
        if (h.starts(0x50, 0x4B, 0x03, 0x04) || h.starts(0x50, 0x4B, 0x05, 0x06)) return Classification(Kind.ALREADY_COMPRESSED, "ZIP/APK/Office")
        if (h.starts(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)) return Classification(Kind.ALREADY_COMPRESSED, "7z")
        if (h.ascii(0, 6) == "Rar!\u001A\u0007") return Classification(Kind.ALREADY_COMPRESSED, "RAR")
        if (h.starts(0x1F, 0x8B)) return Classification(Kind.ALREADY_COMPRESSED, "gzip")
        if (h.ascii(0, 3) == "BZh") return Classification(Kind.ALREADY_COMPRESSED, "bzip2")
        if (h.starts(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00)) return Classification(Kind.ALREADY_COMPRESSED, "xz")
        if (h.starts(0x28, 0xB5, 0x2F, 0xFD)) return Classification(Kind.ALREADY_COMPRESSED, "zstd")
        if (h.starts(0x89, 0x50, 0x4E, 0x47)) return Classification(Kind.ALREADY_COMPRESSED, "PNG")
        if (h.ascii(0, 4) == "GIF8") return Classification(Kind.ALREADY_COMPRESSED, "GIF")
        if (h.ascii(0, 15) == "SQLite format 3") return Classification(Kind.TEXT, "SQLite database")
        // PDFs may or may not have compressed streams: let the probe decide instead of guessing.
        if (h.ascii(0, 4) == "%PDF") return Classification(Kind.UNKNOWN, "PDF")
        val ext = name.substringAfterLast('.', "").lowercase()
        if (looksLikeText(h, n)) return Classification(Kind.TEXT, "text")
        return Classification(if (ext in TEXT_EXT) Kind.TEXT else Kind.UNKNOWN, if (ext in TEXT_EXT) ext.uppercase() else "unknown")
    }

    private fun looksLikeText(h: ByteArray, n: Int): Boolean {
        if (n == 0) return false
        val m = minOf(n, 4096)
        var odd = 0
        for (i in 0 until m) {
            val b = h[i].toInt() and 0xFF
            if (b == 0) return false
            if (b < 0x20 && b != 9 && b != 10 && b != 13) odd++
        }
        return odd * 100 < m * 2   // fewer than 2% control bytes; high bytes allowed (UTF-8)
    }
}
