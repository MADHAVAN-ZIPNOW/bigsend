package com.bigsend.app.engine

import com.bigsend.app.data.ChunkDao
import com.bigsend.app.data.ChunkEntity
import com.bigsend.app.data.ChunkState
import java.io.InputStream

/**
 * Sender-side bookkeeping on top of the chunk table (Room in the app, a fake in tests).
 * The network layer (phase 3+) calls claim / markSent / markCorrupt / markFailed.
 */
class ResumeEngine(private val dao: ChunkDao, private val clock: () -> Long = System::currentTimeMillis) {

    /**
     * Hash the file in one streaming pass and persist a row per chunk.
     * Safe to run again after a crash: existing rows are kept (insert is IGNORE).
     */
    suspend fun prepare(transferId: String, input: InputStream, chunkSize: Int): FileHash {
        val batch = ArrayList<ChunkEntity>(256)
        val result = StreamHasher.hash(input, chunkSize) { c ->
            batch += ChunkEntity(transferId, c.idx, c.offset, c.length, c.hex, StreamHasher.ALGO)
            if (batch.size >= 256) { dao.insertAll(batch.toList()); batch.clear() }
        }
        if (batch.isNotEmpty()) dao.insertAll(batch.toList())
        return result
    }

    /** Call on service start: anything that was mid-flight when the app died goes back to pending. */
    suspend fun recoverAfterCrash(transferId: String) = dao.resetInFlight(transferId)

    /** Receiver side: the bitmap to send back when the sender asks which chunks we already have. */
    suspend fun localBitmap(transferId: String, totalChunks: Int): ChunkBitmap =
        ChunkBitmap(totalChunks).also { bm -> dao.doneIndexes(transferId).forEach { bm.set(it) } }

    /** Sender side: the receiver said what it has, so mark those done and never send them again. */
    suspend fun reconcile(transferId: String, receiverHas: ChunkBitmap) {
        val have = dao.doneIndexes(transferId).toHashSet()
        for (i in 0 until receiverHas.count) {
            if (receiverHas[i] && i !in have) dao.setState(transferId, i, ChunkState.DONE, 0, clock())
        }
    }

    /** Take up to [n] chunks that still need sending and mark them in flight. */
    suspend fun claim(transferId: String, n: Int): List<ChunkEntity> {
        val next = dao.nextPending(transferId, n)
        next.forEach { dao.setState(transferId, it.idx, ChunkState.IN_FLIGHT, 1, clock()) }
        return next
    }

    suspend fun markSent(transferId: String, idx: Int) = dao.setState(transferId, idx, ChunkState.DONE, 0, clock())
    /** Receiver reported a hash mismatch: only this chunk goes back in the queue. */
    suspend fun markCorrupt(transferId: String, idx: Int) = dao.setState(transferId, idx, ChunkState.CORRUPT, 0, clock())
    suspend fun markFailed(transferId: String, idx: Int) = dao.setState(transferId, idx, ChunkState.FAILED, 0, clock())

    suspend fun bytesDone(transferId: String): Long =
        dao.all(transferId).filter { it.state == ChunkState.DONE }.sumOf { it.length.toLong() }

    suspend fun isComplete(transferId: String): Boolean = dao.all(transferId).all { it.state == ChunkState.DONE }
}
