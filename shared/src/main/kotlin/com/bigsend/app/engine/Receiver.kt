package com.bigsend.app.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Everything received from a peer is untrusted: names, sizes and indexes are checked here. */
object Validate {
    const val MAX_NAME = 150

    /** Strip any path, control and reserved characters. Never returns an empty or dot-only name. */
    fun fileName(raw: String): String {
        var n = raw.substringAfterLast('/').substringAfterLast('\\')
        n = n.filter { it.code >= 32 && it !in "<>:\"|?*" }.trim().trimStart('.').trimEnd('.', ' ')
        if (n.isEmpty()) n = "file"
        if (n.substringBefore('.').trimEnd().uppercase() in RESERVED) n = "_$n"      // CON, NUL, COM1 ... cannot be created on Windows
        if (n.length > MAX_NAME) {
            val ext = n.substringAfterLast('.', "").take(10)
            val stem = n.removeSuffix(if (ext.isEmpty()) "" else ".$ext")
            n = stem.take(MAX_NAME - ext.length - 1) + if (ext.isEmpty()) "" else ".$ext"
        }
        return n
    }

    private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") + (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }
    const val MAX_DEPTH = 12
    const val MAX_PATH = 240

    /**
     * A folder transfer sends names like "Trip/Day 1/photo.jpg". The peer is untrusted: every segment is cleaned like a file
     * name, "." / ".." / empty segments and absolute or drive paths are refused (null), depth and total length are capped.
     * Returns the cleaned segments (the last one is the file name) or null if the path must not be used.
     */
    fun relativePath(raw: String): List<String>? {
        if (raw.isEmpty() || raw.length > 4 * MAX_PATH) return null
        if (raw.startsWith("/") || raw.startsWith("\\") || (raw.length >= 2 && raw[1] == ':')) return null
        val parts = raw.replace('\\', '/').split('/')
        if (parts.size > MAX_DEPTH) return null
        if (parts.any { it.isEmpty() || it == "." || it == ".." || it.all { c -> c == '.' } }) return null
        val clean = parts.map { fileName(it) }
        if (clean.sumOf { it.length + 1 } > MAX_PATH) return null
        return clean
    }

    /**
     * Windows stops working with paths longer than about 260 characters. Returns [name] shortened (keeping the extension and
     * making room for " (99)") so that [dirLength] + separator + name stays within [maxTotal]. Throws if even a 1-letter name cannot fit.
     */
    fun fitLength(dirLength: Int, name: String, maxTotal: Int = 250): String {
        val room = maxTotal - dirLength - 1
        if (name.length <= room) return name
        val ext = name.substringAfterLast('.', "").take(10).let { if (it.isEmpty()) "" else ".$it" }
        val stem = name.removeSuffix(ext)
        val keep = room - ext.length - 5
        if (keep < 1) throw IOException("The folder path is too long to save this file here. Choose a shorter receive folder.")
        return stem.take(keep) + ext
    }

    fun size(size: Long, maxBytes: Long = Long.MAX_VALUE) = size in 1..maxBytes

    /** Pick a name that doesn't exist yet: "a.txt", "a (1).txt", ... */
    fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var i = 1
        while (f.exists()) f = File(dir, "$stem ($i)$ext").also { i++ }
        return f
    }
}

class NotEnoughSpaceException(val needed: Long, val available: Long) : IOException("Not enough free space")

object DiskSpace {
    /** Call before starting. The temp file lives in the same folder as the final file, so 1x the size is needed. */
    fun check(dir: File, fileSize: Long, margin: Long = 64L * 1024 * 1024) {
        val avail = dir.usableSpace
        if (avail < fileSize + margin) throw NotEnoughSpaceException(fileSize + margin, avail)
    }
}

/**
 * Receiver: writes verified chunks into a temp file at their offset, then assembles.
 * A chunk whose hash doesn't match is rejected and NOT written, so only it needs re-sending.
 */
class ChunkWriter(val tempFile: File, private val fileSize: Long, private val chunkSize: Int) : AutoCloseable {
    private val raf = RandomAccessFile(tempFile, "rw").also { if (it.length() != fileSize) it.setLength(fileSize) }

    /** @return true if written, false if the hash didn't match (caller reports CORRUPT to the sender). */
    @Synchronized
    fun write(idx: Int, data: ByteArray, expectedHex: String, algo: String = StreamHasher.ALGO): Boolean {
        val offset = idx.toLong() * chunkSize
        require(idx >= 0 && offset < fileSize) { "chunk index out of range" }
        require(data.size == ChunkPlanner.chunkLength(fileSize, chunkSize, idx)) { "wrong chunk length" }
        if (!StreamHasher.hashBytes(data, algo = algo).equals(expectedHex, ignoreCase = true)) return false
        raf.seek(offset); raf.write(data)
        return true
    }

    /**
     * Streaming write for big chunks: bytes go straight to their place in the temp file while the hash is
     * computed on the fly, so memory stays at one record. If the hash is wrong the chunk is simply not marked
     * done and gets overwritten when it is re-sent.
     */
    inner class Sink(private val idx: Int) {
        private val expected = ChunkPlanner.chunkLength(fileSize, chunkSize, idx)
        private val base = idx.toLong() * chunkSize
        private val md = java.security.MessageDigest.getInstance(StreamHasher.ALGO)
        var written = 0; private set

        fun write(b: ByteArray) {
            require(written + b.size <= expected) { "chunk $idx is longer than announced" }
            synchronized(this@ChunkWriter) { raf.seek(base + written); raf.write(b) }
            md.update(b); written += b.size
        }

        fun finish(expectedHex: String): Boolean =
            written == expected && md.digest().toHex().equals(expectedHex, ignoreCase = true)
    }

    fun begin(idx: Int): Sink {
        require(idx >= 0 && idx.toLong() * chunkSize < fileSize) { "chunk index out of range" }
        return Sink(idx)
    }

    override fun close() = raf.close()

    /**
     * Finish the file. Stages (each timed): flush to disk -> whole-payload SHA-256 -> [restore] -> move into place.
     * If [verifiedPayloadHex] is given (the incremental [PrefixHasher] already hashed every byte of the temp file, in
     * order, while the transfer ran) the payload is NOT read again: that digest is compared with the offered one.
     * @throws IOException if any whole-file hash doesn't match. The caller then discards the temp file.
     */
    suspend fun assemble(
        finalDir: File, rawName: String, expectedFileHex: String,
        expectedPayloadHex: String = expectedFileHex,
        /** For compressed-file payloads: turns the verified payload into the original file (must return a new file). */
        transform: ((File) -> File)? = null,
        verifiedPayloadHex: String? = null,
        /** False when [transform] already checked size and SHA-256 of the exact bytes it wrote (JPEG XL restore does). */
        verifyTransformed: Boolean = true,
        timings: AssembleTimings? = null,
        onPhase: suspend (AssemblePhase) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        suspend fun sha(f: File) = f.inputStream().buffered(64 * 1024).use { StreamHasher.hash(it, Int.MAX_VALUE).hex }
        fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000
        var t = System.nanoTime()
        raf.fd.sync(); close()                      // durable before we say "done"; mostly already flushed by the background syncer
        timings?.syncMs = ms(t)

        t = System.nanoTime()
        val payloadHex = if (verifiedPayloadHex != null) verifiedPayloadHex
        else sha(tempFile).also { timings?.reReadBytes = tempFile.length() }
        timings?.hashMs = ms(t)
        if (!payloadHex.equals(expectedPayloadHex, ignoreCase = true)) throw HashMismatchException("File hash mismatch")

        var source = tempFile
        if (transform != null) {
            onPhase(AssemblePhase.RESTORING)
            t = System.nanoTime()
            source = transform(tempFile)
            // The ORIGINAL file's hash is checked after unpacking; a file that doesn't match is never kept.
            if (verifyTransformed) {
                if (!sha(source).equals(expectedFileHex, ignoreCase = true)) { source.delete(); throw HashMismatchException("Original hash mismatch") }
                timings?.reReadBytes = (timings?.reReadBytes ?: 0) + source.length()
            }
            timings?.restoreMs = ms(t)
        }
        t = System.nanoTime()
        val dest = Validate.uniqueFile(finalDir, Validate.fileName(rawName))
        require(dest.canonicalFile.parentFile == finalDir.canonicalFile) { "path escape" }
        Files.move(source.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        if (source != tempFile) tempFile.delete()
        timings?.moveMs = ms(t)
        dest
    }
}

enum class AssemblePhase { RESTORING }

/** A whole-file hash that does not match the offer: the data is wrong, so the temp file and chunk rows are discarded. */
class HashMismatchException(msg: String) : IOException(msg)

/** Where the time between "last chunk received" and "done" went (milliseconds). Sent to the sender and written to the report. */
class AssembleTimings {
    @Volatile var waitHashMs = 0L      // waiting for the background hasher to finish the tail
    @Volatile var syncMs = 0L
    @Volatile var hashMs = 0L          // 0 when the background hasher had already covered everything
    @Volatile var restoreMs = 0L       // JPEG XL rebuild (+ re-hash of the original)
    @Volatile var moveMs = 0L
    @Volatile var totalMs = 0L
    @Volatile var reReadBytes = 0L     // bytes read AGAIN after the last chunk (0 = nothing re-read)
    @Volatile var backgroundHashedBytes = 0L
    fun summary() = "waited for hash ${waitHashMs} ms, sync $syncMs ms, re-hash $hashMs ms, photo restore $restoreMs ms, move $moveMs ms, total $totalMs ms, re-read ${reReadBytes / 1_000_000} MB"
}

/**
 * Hashes the payload's SHA-256 WHILE chunks arrive. It walks the chunks in file order, and only reads chunk i after chunk i
 * was verified against its own hash and marked done (done chunks are never rewritten), so the digest covers exactly the
 * bytes now sitting in the temp file, in order, whatever the arrival order. Gaps (out of order, parallel, a chunk being
 * re-sent after a bad hash) just make it wait. After a resume it starts at chunk 0 and hashes the existing prefix in the
 * background. It also flushes the file to disk every [syncEveryBytes] so the final flush is small.
 */
class PrefixHasher(
    private val file: File, private val payloadSize: Long, private val chunkSize: Int, private val total: Int,
    private val isDone: (Int) -> Boolean, private val syncEveryBytes: Long = 64L * 1024 * 1024,
) {
    private val md = java.security.MessageDigest.getInstance(StreamHasher.ALGO)
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    @Volatile var hashedBytes = 0L; private set
    @Volatile var coveredChunks = 0; private set

    /** Call after marking a chunk done. */
    fun poke() { wake.trySend(Unit) }

    /** Runs until every chunk is covered; returns the payload digest. Cancel it if the transfer ends incomplete. */
    suspend fun run(): String = withContext(Dispatchers.IO) {
        val buf = ByteArray(1 shl 20)
        RandomAccessFile(file, "r").use { r ->
            RandomAccessFile(file, "rw").use { w ->
                var sinceSync = 0L
                while (coveredChunks < total) {
                    val i = coveredChunks
                    if (!isDone(i)) { wake.receive(); continue }           // cancellable; a poke that raced the check is kept (conflated)
                    var left = ChunkPlanner.chunkLength(payloadSize, chunkSize, i).toLong()
                    r.seek(i.toLong() * chunkSize)
                    while (left > 0) {
                        val n = r.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                        if (n < 0) throw IOException("temp file is shorter than expected")
                        md.update(buf, 0, n); left -= n; hashedBytes += n; sinceSync += n
                    }
                    coveredChunks = i + 1
                    if (sinceSync >= syncEveryBytes) { w.fd.sync(); sinceSync = 0 }
                }
            }
        }
        md.digest().toHex()
    }
}
