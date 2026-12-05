package com.bigsend.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface TransferDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(t: TransferEntity)
    @Update suspend fun update(t: TransferEntity)

    @Query("SELECT * FROM transfers ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<TransferEntity>>

    @Query("SELECT * FROM transfers WHERE status IN ('QUEUED','SCHEDULED','CONNECTING','WAITING_FOR_APPROVAL','TRANSFERRING','WAITING_FOR_SIGNAL','RETRYING','PAUSED','VERIFYING','RECEIVED','RESTORING','DELIVERED') ORDER BY priority DESC, createdAt ASC")
    fun observeActive(): Flow<List<TransferEntity>>

    @Query("SELECT * FROM transfers WHERE status IN ('COMPLETED','FAILED','CANCELLED') ORDER BY updatedAt DESC")
    fun observeHistory(): Flow<List<TransferEntity>>

    @Query("SELECT * FROM transfers WHERE id = :id")
    suspend fun get(id: String): TransferEntity?

    @Query("UPDATE transfers SET status = :status, errorMessage = :error, updatedAt = :now WHERE id = :id")
    suspend fun setStatus(id: String, status: TransferStatus, error: String?, now: Long)

    @Query("UPDATE transfers SET bytesDone = :done, updatedAt = :now WHERE id = :id")
    suspend fun setProgress(id: String, done: Long, now: Long)

    @Query("UPDATE transfers SET fileSha256 = :sha, fileHashAlgo = :algo, updatedAt = :now WHERE id = :id")
    suspend fun setFileHash(id: String, sha: String, algo: String, now: Long)

    /** Targeted update: never REPLACE a transfer row, that would cascade-delete its chunk rows. */
    @Query("UPDATE transfers SET status = 'COMPLETED', route = :route, bytesDone = fileSize, bytesOnWifi = fileSize, bytesOnWire = :wire, fileUri = COALESCE(:uri, fileUri), errorMessage = NULL, phasePct = -1, updatedAt = :now WHERE id = :id")
    suspend fun markDone(id: String, route: Route, wire: Long, uri: String?, now: Long)

    @Query("UPDATE transfers SET compression = :mode, estWireBytes = :est, compressionNote = :note, updatedAt = :now WHERE id = :id")
    suspend fun setPlan(id: String, mode: String, est: Long, note: String?, now: Long)

    /** JPEG XL: the chunk rows now describe the .jxl payload; pass size=0, sha=null to go back to the original file. */
    @Query("UPDATE transfers SET payloadSize = :size, payloadSha256 = :sha, chunkSize = :chunkSize, totalChunks = :chunks, updatedAt = :now WHERE id = :id")
    suspend fun setPayload(id: String, size: Long, sha: String?, chunkSize: Int, chunks: Int, now: Long)

    /** After a send: what really happened, and which network the bytes used (for the data-used counters). */
    @Query("UPDATE transfers SET compressionNote = :note, linkType = :link, speedMBps = :speed, bytesOnWifi = :wifi, bytesOnMobile = :mobile, updatedAt = :now WHERE id = :id")
    suspend fun setReport(id: String, note: String?, link: String?, speed: Double, wifi: Long, mobile: Long, now: Long)

    @Query("UPDATE transfers SET status = :status, phasePct = :pct, updatedAt = :now WHERE id = :id")
    suspend fun setPhase(id: String, status: TransferStatus, pct: Int, now: Long)

    @Query("UPDATE transfers SET compressionNote = :note, updatedAt = :now WHERE id = :id")
    suspend fun setNote(id: String, note: String?, now: Long)

    @Query("UPDATE transfers SET priority = :priority WHERE id = :id")
    suspend fun setPriority(id: String, priority: Int)

    @Query("DELETE FROM transfers WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM transfers WHERE status IN ('COMPLETED','FAILED','CANCELLED')")
    suspend fun clearHistory()

    @Query("SELECT COALESCE(SUM(bytesOnMobile),0) FROM transfers")
    fun observeMobileBytes(): Flow<Long>

    @Query("SELECT COALESCE(SUM(bytesOnWifi),0) FROM transfers")
    fun observeWifiBytes(): Flow<Long>
}

@Dao
interface ChunkRowDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertAll(chunks: List<ChunkRow>)

    @Query("SELECT * FROM chunks WHERE transferId = :id ORDER BY idx")
    suspend fun all(id: String): List<ChunkRow>

    @Query("DELETE FROM chunks WHERE transferId = :id")
    suspend fun deleteFor(id: String)

    @Query("SELECT idx FROM chunks WHERE transferId = :id AND state = 'DONE' ORDER BY idx")
    suspend fun doneIndexes(id: String): List<Int>

    @Query("SELECT * FROM chunks WHERE transferId = :id AND state IN ('PENDING','CORRUPT','FAILED') ORDER BY idx LIMIT :limit")
    suspend fun nextPending(id: String, limit: Int): List<ChunkRow>

    @Query("UPDATE chunks SET state = :state, attempts = attempts + :attemptInc, updatedAt = :now WHERE transferId = :id AND idx = :idx")
    suspend fun setState(id: String, idx: Int, state: ChunkState, attemptInc: Int, now: Long)

    @Query("UPDATE chunks SET state = 'PENDING' WHERE transferId = :id AND state = 'IN_FLIGHT'")
    suspend fun resetInFlight(id: String)

    @Query("SELECT COUNT(*) FROM chunks WHERE transferId = :id AND state = 'DONE'")
    fun observeDoneCount(id: String): Flow<Int>
}

/** Lets the shared engine use Room through its plain [ChunkDao] interface. */
class RoomChunkDao(private val d: ChunkRowDao) : ChunkDao {
    override suspend fun insertAll(chunks: List<ChunkEntity>) = d.insertAll(chunks.map(ChunkRow::of))
    override suspend fun all(id: String) = d.all(id).map(ChunkRow::model)
    override suspend fun deleteFor(id: String) = d.deleteFor(id)
    override suspend fun doneIndexes(id: String) = d.doneIndexes(id)
    override suspend fun nextPending(id: String, limit: Int) = d.nextPending(id, limit).map(ChunkRow::model)
    override suspend fun setState(id: String, idx: Int, state: ChunkState, attemptInc: Int, now: Long) = d.setState(id, idx, state, attemptInc, now)
    override suspend fun resetInFlight(id: String) = d.resetInFlight(id)
    override fun observeDoneCount(id: String) = d.observeDoneCount(id)
}

@Dao
interface PairingRowDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insert(c: PairingRow)

    @Query("SELECT * FROM pairing_codes WHERE codeHash = :hash")
    suspend fun get(hash: String): PairingRow?

    @Query("UPDATE pairing_codes SET attempts = attempts + 1 WHERE codeHash = :hash")
    suspend fun bumpAttempts(hash: String)

    @Query("UPDATE pairing_codes SET used = 1 WHERE codeHash = :hash")
    suspend fun markUsed(hash: String)

    @Query("DELETE FROM pairing_codes WHERE expiresAt < :now OR used = 1")
    suspend fun purge(now: Long)
}

class RoomPairingDao(private val d: PairingRowDao) : PairingCodeDao {
    override suspend fun insert(c: PairingCodeEntity) = d.insert(PairingRow.of(c))
    override suspend fun get(hash: String) = d.get(hash)?.model()
    override suspend fun bumpAttempts(hash: String) = d.bumpAttempts(hash)
    override suspend fun markUsed(hash: String) = d.markUsed(hash)
    override suspend fun purge(now: Long) = d.purge(now)
}
