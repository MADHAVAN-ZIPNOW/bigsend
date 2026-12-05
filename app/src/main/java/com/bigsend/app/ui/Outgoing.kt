package com.bigsend.app.ui

import android.content.Context
import android.net.Uri
import com.bigsend.app.compress.*
import com.bigsend.app.data.*
import com.bigsend.app.engine.ChunkPlanner
import com.bigsend.app.engine.NetClass
import com.bigsend.app.engine.ResumeEngine
import com.bigsend.app.engine.StreamHasher
import com.bigsend.app.engine.toHex
import com.bigsend.app.net.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/** Everything the sender needs for one file, decided and verified BEFORE the first byte goes out. */
class SendPlan(
    val offer: FileOffer, val mode: CMode, val level: Int, val note: String, val estWire: Long,
    val compression: CompressionSession?,
    /** Opens the bytes that are chunked: the original file, or the .jxl payload for JPEG XL. Caller closes. */
    val open: () -> Pair<RangeReader, Closeable>,
)

/**
 * Turns a hashed queue row into an offer. Pipeline per file: classify (magic bytes) -> probe -> choose STORE / ZSTD /
 * JXL_JPEG -> for JPEG XL: encode, decode again and compare SHA-256 with the original (else send the original).
 * Compression always happens BEFORE encryption; chunk hashes always cover the bytes that are chunked (payload).
 */
class Outgoing(private val ctx: Context, private val db: AppDatabase, private val device: DeviceState) {
    private val policy = CompressionPolicy(device)
    private val planner = CompressionPlanner(policy)
    private val resume = ResumeEngine(db.chunks())
    private fun uri(f: TransferEntity) = Uri.parse(f.fileUri)
    private fun jxlFile(id: String) = File(ctx.cacheDir, "jxl/$id.jxl")

    private fun <T> withOriginal(f: TransferEntity, block: (RangeReader) -> T): T {
        val pfd = ctx.contentResolver.openFileDescriptor(uri(f), "r") ?: throw IOException("Can't open ${f.fileName}")
        return pfd.use { block(FileChannelReader(FileInputStream(it.fileDescriptor).channel)) }
    }

    /** Cheap look used when a file is added: shows the estimate on the Send screen. Never runs the JPEG XL encoder. */
    suspend fun estimate(f: TransferEntity, enabled: Boolean, linkMBps: Double): Plan = withContext(Dispatchers.IO) {
        val p = withOriginal(f) { planner.plan(f.fileSize, f.fileName, it, enabled, linkMBps) }
        if (p.tryJxl) Plan(CMode.STORE, 0, (f.fileSize * 0.8).toLong(), "JPEG photo: lossless JPEG XL is tried before sending (usually about 20% smaller, original restored exactly)", true)
        else p
    }

    /** Back to chunk rows that describe the original file (after JPEG XL fell through). */
    suspend fun restoreOriginal(f: TransferEntity, lowEnd: Boolean) = withContext(Dispatchers.IO) {
        val cs = ChunkPlanner.chunkSizeFor(f.fileSize, NetClass.NORMAL, lowEnd)
        db.chunks().deleteFor(f.id)
        val h = ctx.contentResolver.openInputStream(uri(f))!!.use { resume.prepare(f.id, it, cs) }
        if (!h.hex.equals(f.fileSha256, ignoreCase = true)) throw IOException("The file changed after it was added. Remove it and add it again.")
        db.transfers().setPayload(f.id, 0, null, cs, ChunkPlanner.chunkCount(f.fileSize, cs), System.currentTimeMillis())
        jxlFile(f.id).delete()
    }

    suspend fun plan(f0: TransferEntity, enabled: Boolean, linkMBps: Double, tuning: SendTuning, lowEnd: Boolean, allowJxl: Boolean = true): SendPlan =
        withContext(Dispatchers.IO) {
            var f = f0
            // A JPEG XL transfer that was interrupted: reuse the cached payload (its chunk rows are already saved) if it's intact.
            if (f.payloadSize > 0) {
                val jf = jxlFile(f.id)
                if (allowJxl && jf.exists() && jf.length() == f.payloadSize && sha(jf) == f.payloadSha256) return@withContext jxlPlan(f, tuning, "JPEG XL (resuming)", jf)
                restoreOriginal(f, lowEnd); f = db.transfers().get(f.id)!!
            }
            val now = System.currentTimeMillis()
            val p = withOriginal(f) { planner.plan(f.fileSize, f.fileName, it, enabled, linkMBps) }
            if (p.tryJxl && allowJxl && f.fileSize <= JxlLimits.MAX_ORIGINAL && JxlNative.available) {
                val original = ctx.contentResolver.openInputStream(uri(f))!!.use { it.readBytes() }
                if (original.size.toLong() != f.fileSize || !sha(original).equals(f.fileSha256, ignoreCase = true))
                    throw IOException("The file changed after it was added. Remove it and add it again.")
                val jr = JxlTransport.prepare(original, JxlNative)
                if (jr != null) {
                    val jf = jxlFile(f.id).also { it.parentFile!!.mkdirs(); it.writeBytes(jr.payload) }
                    val cs = ChunkPlanner.chunkSizeFor(jr.payload.size.toLong(), NetClass.NORMAL, lowEnd)
                    db.chunks().deleteFor(f.id)
                    val h = jf.inputStream().use { resume.prepare(f.id, it, cs) }
                    db.transfers().setPayload(f.id, jr.payload.size.toLong(), h.hex, cs, ChunkPlanner.chunkCount(jr.payload.size.toLong(), cs), now)
                    f = db.transfers().get(f.id)!!
                    val note = "JPEG XL: %.0f%% smaller, verified identical before sending".format(jr.saving * 100)
                    db.transfers().setPlan(f.id, CMode.JXL_JPEG.name, jr.payload.size.toLong(), note, now)
                    return@withContext jxlPlan(f, tuning, note, jf)
                }
                val note = "JPEG photo: could not be recompressed exactly, sent as-is"
                db.transfers().setPlan(f.id, CMode.STORE.name, f.fileSize, note, now)
                return@withContext storePlan(f, tuning, note)
            }
            val note = if (p.tryJxl) "JPEG photo: sent as-is" + if (!JxlNative.available) " (JPEG XL isn't available on this phone)" else "" else p.note
            db.transfers().setPlan(f.id, p.mode.name, p.estWire, note, now)
            if (p.mode == CMode.ZSTD) {
                val rows = db.chunks().all(f.id)
                val offer = FileOffer(f.id, f.fileName, f.fileSize, f.chunkSize, f.fileSha256!!, rows.map { it.sha256!! }, CMode.ZSTD.id, recordSize = tuning.recordSize)
                SendPlan(offer, CMode.ZSTD, p.level, note, p.estWire, CompressionSession(p.level, policy)) { openOriginal(f) }
            } else storePlan(f, tuning, note)
        }

    private suspend fun storePlan(f: TransferEntity, tuning: SendTuning, note: String): SendPlan {
        val rows = db.chunks().all(f.id)
        val offer = FileOffer(f.id, f.fileName, f.fileSize, f.chunkSize, f.fileSha256!!, rows.map { it.sha256!! }, CMode.STORE.id, recordSize = tuning.recordSize)
        return SendPlan(offer, CMode.STORE, 0, note, f.fileSize, null) { openOriginal(f) }
    }

    private suspend fun jxlPlan(f: TransferEntity, tuning: SendTuning, note: String, jf: File): SendPlan {
        val rows = db.chunks().all(f.id)
        val offer = FileOffer(f.id, f.fileName, f.fileSize, f.chunkSize, f.fileSha256!!, rows.map { it.sha256!! },
            CMode.JXL_JPEG.id, f.payloadSize, f.payloadSha256!!, tuning.recordSize)
        return SendPlan(offer, CMode.JXL_JPEG, 0, note, f.payloadSize, null) {
            val raf = java.io.RandomAccessFile(jf, "r"); FileChannelReader(raf.channel) to Closeable { raf.close() }
        }
    }

    private fun openOriginal(f: TransferEntity): Pair<RangeReader, Closeable> {
        val pfd = ctx.contentResolver.openFileDescriptor(uri(f), "r") ?: throw IOException("Can't open ${f.fileName}")
        val fis = FileInputStream(pfd.fileDescriptor)
        return FileChannelReader(fis.channel) to Closeable { fis.close(); pfd.close() }
    }

    fun forgetPayload(id: String) { jxlFile(id).delete() }

    private fun sha(f: File): String = f.inputStream().buffered(64 * 1024).use { s ->
        val md = MessageDigest.getInstance(StreamHasher.ALGO); val b = ByteArray(64 * 1024)
        while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }
        md.digest().toHex()
    }
    private fun sha(b: ByteArray) = MessageDigest.getInstance(StreamHasher.ALGO).digest(b).toHex()
}
