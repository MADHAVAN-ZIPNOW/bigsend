package com.bigsend.app.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

data class ChunkHash(val idx: Int, val offset: Long, val length: Int, val hex: String)
data class FileHash(val hex: String, val totalBytes: Long, val chunks: Int)

fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val sb = StringBuilder(size * 2)
    for (b in this) { sb.append(digits[(b.toInt() shr 4) and 0xF]).append(digits[b.toInt() and 0xF]) }
    return sb.toString()
}

object StreamHasher {
    const val ALGO = "SHA-256"
    private const val BLOCK = 64 * 1024   // memory use is one 64 KB buffer, whatever the file size

    /**
     * Reads [input] once, computing every chunk hash and the whole-file hash in the same pass.
     * Runs on Dispatchers.Default. [onChunk] is called in order as each chunk completes.
     */
    suspend fun hash(
        input: InputStream,
        chunkSize: Int,
        onChunk: suspend (ChunkHash) -> Unit = {},
    ): FileHash = withContext(Dispatchers.Default) {
        require(chunkSize > 0)
        val fileMd = MessageDigest.getInstance(ALGO)
        val chunkMd = MessageDigest.getInstance(ALGO)
        val buf = ByteArray(BLOCK)
        var idx = 0
        var total = 0L
        var inChunk = 0
        var chunkStart = 0L

        suspend fun finishChunk() {
            if (inChunk == 0) return
            onChunk(ChunkHash(idx, chunkStart, inChunk, chunkMd.digest().toHex()))
            idx++; chunkStart += inChunk; inChunk = 0
        }

        input.use { ins ->
            while (true) {
                coroutineContext.ensureActive()
                val n = ins.read(buf, 0, minOf(BLOCK, chunkSize - inChunk))
                if (n < 0) break
                if (n == 0) continue
                fileMd.update(buf, 0, n)
                chunkMd.update(buf, 0, n)
                inChunk += n; total += n
                if (inChunk == chunkSize) finishChunk()
            }
            finishChunk()
        }
        FileHash(fileMd.digest().toHex(), total, idx)
    }

    fun hashBytes(data: ByteArray, off: Int = 0, len: Int = data.size, algo: String = ALGO): String =
        MessageDigest.getInstance(algo).also { it.update(data, off, len) }.digest().toHex()
}
