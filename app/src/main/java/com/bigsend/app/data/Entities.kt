package com.bigsend.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class Direction { SEND, RECEIVE }

enum class TransferStatus {
    QUEUED, SCHEDULED, CONNECTING, WAITING_FOR_APPROVAL, TRANSFERRING,
    WAITING_FOR_SIGNAL, RETRYING, PAUSED, VERIFYING, COMPLETED, FAILED, CANCELLED,
    /** Receiver: every chunk is in. Then VERIFYING (hash of the tail) and RESTORING (JPEG XL photo rebuild). */
    RECEIVED, RESTORING,
    /** Sender: all data acknowledged and sent; the receiver is verifying / restoring. */
    DELIVERED
}

/** Which route carried (or will carry) the bytes. Filled in by later phases. */
enum class Route {
    NONE, WIFI_DIRECT, HOTSPOT, LAN, WEBRTC_DIRECT_V6, WEBRTC_HOLE_PUNCH, WEBRTC_TURN, STORE_AND_FORWARD
}


/** One file being sent or received. */
@Entity(tableName = "transfers", indices = [Index("status"), Index("createdAt")])
data class TransferEntity(
    @PrimaryKey val id: String,
    val direction: Direction,
    val fileName: String,
    /** content:// URI on the sender; final saved URI/path on the receiver (set after verify). */
    val fileUri: String?,
    val mimeType: String?,
    val fileSize: Long,
    /** Whole-file SHA-256 (hex). Null until computed. */
    val fileSha256: String? = null,
    /** Algorithm name for [fileSha256]; stored so the algorithm can change later. */
    @ColumnInfo(defaultValue = "'SHA-256'") val fileHashAlgo: String = "SHA-256",
    val chunkSize: Int,
    val totalChunks: Int,
    val status: TransferStatus = TransferStatus.QUEUED,
    val route: Route = Route.NONE,
    /** Higher number = sent first in the queue. */
    val priority: Int = 0,
    val bytesDone: Long = 0,
    val bytesOnWifi: Long = 0,
    val bytesOnMobile: Long = 0,
    /** Bytes actually put on the wire (after compression/encryption overhead). */
    val bytesOnWire: Long = 0,
    val compression: String = "NONE",
    /** Planner's size estimate on the wire (after compression), shown before sending. 0 = not estimated. */
    @ColumnInfo(defaultValue = "0") val estWireBytes: Long = 0,
    /** Plain-language reason for the chosen mode, then the result after sending ("saved 41 MB, 23 MB/s over Wi-Fi 5 GHz"). */
    val compressionNote: String? = null,
    /** LinkType name the transfer actually used. */
    val linkType: String? = null,
    @ColumnInfo(defaultValue = "0") val speedMBps: Double = 0.0,
    /** JPEG XL only: size and SHA-256 of the .jxl payload that the chunk rows describe (0/null otherwise). */
    @ColumnInfo(defaultValue = "0") val payloadSize: Long = 0,
    val payloadSha256: String? = null,
    /** Progress of the verifying / restoring phase after the last chunk (0-100), -1 = not applicable or unknown. */
    @ColumnInfo(defaultValue = "-1") val phasePct: Int = -1,
    val peerLabel: String? = null,
    /** Epoch millis. Send-later / night sending. */
    val scheduledAt: Long? = null,
    val wifiOnly: Boolean = false,
    /** Delta send: id of the earlier transfer this one is based on. */
    val baseTransferId: String? = null,
    val errorMessage: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

/** Room row for a chunk (the table is unchanged). The shared code sees it as [ChunkEntity]. */
@Entity(
    tableName = "chunks",
    primaryKeys = ["transferId", "idx"],
    foreignKeys = [ForeignKey(
        entity = TransferEntity::class, parentColumns = ["id"],
        childColumns = ["transferId"], onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("transferId", "state")]
)
data class ChunkRow(
    val transferId: String,
    val idx: Int,
    val offset: Long,
    val length: Int,
    val sha256: String? = null,
    @ColumnInfo(defaultValue = "'SHA-256'") val hashAlgo: String = "SHA-256",
    val state: ChunkState = ChunkState.PENDING,
    val attempts: Int = 0,
    val updatedAt: Long = 0,
) {
    fun model() = ChunkEntity(transferId, idx, offset, length, sha256, hashAlgo, state, attempts, updatedAt)
    companion object { fun of(c: ChunkEntity) = ChunkRow(c.transferId, c.idx, c.offset, c.length, c.sha256, c.hashAlgo, c.state, c.attempts, c.updatedAt) }
}

/** Room row for a pairing code (table unchanged). Only a hash of the code is stored. */
@Entity(tableName = "pairing_codes")
data class PairingRow(
    @PrimaryKey val codeHash: String,
    val createdAt: Long,
    val expiresAt: Long,
    val attempts: Int = 0,
    val maxAttempts: Int = 5,
    val used: Boolean = false,
) {
    fun model() = PairingCodeEntity(codeHash, createdAt, expiresAt, attempts, maxAttempts, used)
    companion object { fun of(c: PairingCodeEntity) = PairingRow(c.codeHash, c.createdAt, c.expiresAt, c.attempts, c.maxAttempts, c.used) }
}
