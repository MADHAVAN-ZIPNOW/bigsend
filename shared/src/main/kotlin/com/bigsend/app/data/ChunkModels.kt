package com.bigsend.app.data

import kotlinx.coroutines.flow.Flow

enum class ChunkState { PENDING, IN_FLIGHT, DONE, CORRUPT, FAILED }

/** Per-chunk resume state. The receiver's bitmap is rebuilt from the DONE rows. (Plain data: the phone stores it with Room, the computer in a file.) */
data class ChunkEntity(
    val transferId: String,
    val idx: Int,
    val offset: Long,
    val length: Int,
    /** SHA-256 hex of the plaintext chunk. Null until hashed. */
    val sha256: String? = null,
    /** Algorithm name for [sha256], e.g. "SHA-256". */
    val hashAlgo: String = "SHA-256",
    val state: ChunkState = ChunkState.PENDING,
    val attempts: Int = 0,
    val updatedAt: Long = 0,
)

/** Where chunk state lives. Android: Room (RoomChunkDao). Desktop: a file (FileChunkDao). Tests: FakeChunkDao. */
interface ChunkDao {
    suspend fun insertAll(chunks: List<ChunkEntity>)
    suspend fun all(id: String): List<ChunkEntity>
    suspend fun deleteFor(id: String)
    suspend fun doneIndexes(id: String): List<Int>
    suspend fun nextPending(id: String, limit: Int): List<ChunkEntity>
    suspend fun setState(id: String, idx: Int, state: ChunkState, attemptInc: Int, now: Long)
    /** After a crash/kill, anything left IN_FLIGHT goes back to PENDING. */
    suspend fun resetInFlight(id: String)
    fun observeDoneCount(id: String): Flow<Int>
}

/** One-time pairing code record. Only a hash of the code is stored, never the code. */
data class PairingCodeEntity(
    val codeHash: String,
    val createdAt: Long,
    val expiresAt: Long,
    val attempts: Int = 0,
    val maxAttempts: Int = 5,
    val used: Boolean = false,
)

interface PairingCodeDao {
    suspend fun insert(c: PairingCodeEntity)
    suspend fun get(hash: String): PairingCodeEntity?
    suspend fun bumpAttempts(hash: String)
    suspend fun markUsed(hash: String)
    suspend fun purge(now: Long)
}
