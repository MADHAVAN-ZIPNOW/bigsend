package com.bigsend.app

import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bigsend.app.crypto.Role
import com.bigsend.app.data.*
import com.bigsend.app.engine.*
import com.bigsend.app.net.*
import com.bigsend.app.pairing.PairingGate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Random
import java.util.UUID

/** Measures "last chunk -> done" on an Android CPU and file system: the old re-read-everything end versus the background hasher. */
@RunWith(AndroidJUnit4::class)
class EndTimingTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** Plain in-memory pairing store: pairing isn't what is measured here. */
    private class MemPairingDao : PairingCodeDao {
        private val m = HashMap<String, PairingCodeEntity>()
        override suspend fun insert(c: PairingCodeEntity) { m[c.codeHash] = c }
        override suspend fun get(hash: String) = m[hash]
        override suspend fun bumpAttempts(hash: String) { m[hash]?.let { m[hash] = it.copy(attempts = it.attempts + 1) } }
        override suspend fun markUsed(hash: String) { m[hash]?.let { m[hash] = it.copy(used = true) } }
        override suspend fun purge(now: Long) { m.entries.removeIf { it.value.expiresAt < now || it.value.used } }
    }

    private class Host(override val dir: File, val dbR: AppDatabase) : ReceiverHost {
        var done: File? = null; var timings: AssembleTimings? = null; val events = mutableListOf<String>()
        override suspend fun onOffer(o: FileOffer) {
            val now = System.currentTimeMillis()
            dbR.transfers().upsert(TransferEntity(id = o.transferId, direction = Direction.RECEIVE, fileName = o.name, fileUri = null, mimeType = null,
                fileSize = o.size, chunkSize = o.chunkSize, totalChunks = o.chunkHashes.size, createdAt = now, updatedAt = now))
        }
        override suspend fun onProgress(id: String, done: Long) {}
        override suspend fun onComplete(id: String, file: File) { done = file; events += "SAVED" }
        override suspend fun onFailed(id: String, message: String) { events += "FAILED:$message" }
        override suspend fun onPhase(id: String, phase: ReceivePhase, pct: Int) { if (events.lastOrNull() != phase.name) events += phase.name }
        override suspend fun onTimings(id: String, t: AssembleTimings) { timings = t }
    }

    @Test fun endOfTransferOldVersusNew() = runBlocking<Unit> {
        val mb = 96; val chunk = 16 * 1024 * 1024
        val dir = File(ctx.cacheDir, "endtiming").also { it.deleteRecursively(); it.mkdirs() }
        val src = File(dir, "src.bin")
        src.outputStream().buffered(1 shl 20).use { o -> val r = Random(3); val b = ByteArray(1 shl 20); repeat(mb) { r.nextBytes(b); o.write(b) } }
        val want = FileInputStream(src).use { s -> val md = MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 20); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }; md.digest().toHex() }
        val out = StringBuilder("End-of-transfer timing on this device/emulator: $mb MB, 16 MB chunks, loopback\n")
        for ((label, incremental) in listOf("OLD" to false, "NEW" to true)) {
            val dbS = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
            val dbR = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).build()
            val id = UUID.randomUUID().toString(); val now = System.currentTimeMillis()
            dbS.transfers().upsert(TransferEntity(id = id, direction = Direction.SEND, fileName = "big.bin", fileUri = null, mimeType = null,
                fileSize = src.length(), chunkSize = chunk, totalChunks = ChunkPlanner.chunkCount(src.length(), chunk), createdAt = now, updatedAt = now))
            val engine = ResumeEngine(dbS.chunks())
            Log.i("BigSendEndTiming", "$label: rows inserted")
            val h = FileInputStream(src).use { engine.prepare(id, it, chunk) }
            Log.i("BigSendEndTiming", "$label: prepared")
            val offer = FileOffer(id, "big-$label.bin", src.length(), chunk, h.hex, dbS.chunks().all(id).map { it.sha256!! })

            val code = "ABCDEFGHJK"
            val gate = PairingGate(MemPairingDao()).also { it.issue(code, 10) }
            val server = NearbyServer(code, gate, bindAddress = InetAddress.getByName("127.0.0.1"))
            val sAsync = async(Dispatchers.IO) { server.run { e -> Log.i("BigSendEndTiming", "server event: " + e.javaClass.simpleName + (if (e is NearbyServer.Event.Failed) " " + e.reason else "")); if (e is NearbyServer.Event.AwaitingApproval) e.decision.complete(true) } }
            val rSession = try { withTimeout(60_000) { NearbyClient(code).connect(listOf("127.0.0.1"), server.port) {} } } catch (e: Throwable) { Log.e("BigSendEndTiming", "client connect failed", e); throw e }
            val sSession = withTimeout(30_000) { sAsync.await()!! }; server.close()
            Log.i("BigSendEndTiming", "$label: paired")

            val outDir = File(dir, "out-$label").also { it.mkdirs() }
            val host = Host(outDir, dbR)
            val rcv = TransferReceiver(SecureChannel(rSession.io, rSession.keys.key, Role.RECEIVER), dbR.chunks(), host)
            val rcvField = TransferReceiver::class.java.getDeclaredField("incrementalVerify").also { it.isAccessible = true }
            rcvField.setBoolean(rcv, incremental)
            val recv = async(Dispatchers.IO) { runCatching { rcv.run() } }
            val sender = TransferSender(SecureChannel(sSession.io, sSession.keys.key, Role.SENDER), engine)
            withTimeout(300_000) { sender.send(offer, FileChannelReader(java.io.RandomAccessFile(src, "r").channel)); sender.bye(); recv.await().getOrThrow() }
            Log.i("BigSendEndTiming", "$label: sent")
            val st = sender.lastStats!!; val t = host.timings!!
            val got = FileInputStream(host.done!!).use { s -> val md = MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 20); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }; md.digest().toHex() }
            assertEquals("file arrives bit-identical ($label)", want, got)
            assertEquals(listOf("RECEIVED", "VERIFYING", "SAVED"), host.events)
            out.append("$label: ${st.tailMs} ms from last acknowledged chunk to done; receiver ${t.summary()}\n")
            sSession.close(); rSession.close(); dbS.close(); dbR.close()
            host.done!!.delete()
        }
        Log.i("BigSendEndTiming", out.toString()); dir.deleteRecursively()
    }
}
