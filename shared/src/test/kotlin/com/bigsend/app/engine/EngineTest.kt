package com.bigsend.app.engine

import com.bigsend.app.data.ChunkDao
import com.bigsend.app.data.ChunkEntity
import com.bigsend.app.data.ChunkState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Random

/** In-memory ChunkDao so the engine runs on the plain JVM. */
class FakeChunkDao : ChunkDao {
    val rows = linkedMapOf<Pair<String, Int>, ChunkEntity>()
    override suspend fun insertAll(chunks: List<ChunkEntity>) { chunks.forEach { rows.putIfAbsent(it.transferId to it.idx, it) } }
    override suspend fun deleteFor(id: String) { rows.keys.removeAll { it.first == id } }
    override suspend fun all(id: String) = rows.values.filter { it.transferId == id }.sortedBy { it.idx }
    override suspend fun doneIndexes(id: String) = all(id).filter { it.state == ChunkState.DONE }.map { it.idx }
    override suspend fun nextPending(id: String, limit: Int) =
        all(id).filter { it.state in setOf(ChunkState.PENDING, ChunkState.CORRUPT, ChunkState.FAILED) }.take(limit)
    override suspend fun setState(id: String, idx: Int, state: ChunkState, attemptInc: Int, now: Long) {
        val k = id to idx; rows[k] = rows[k]!!.copy(state = state, attempts = rows[k]!!.attempts + attemptInc, updatedAt = now)
    }
    override suspend fun resetInFlight(id: String) {
        rows.replaceAll { _, v -> if (v.transferId == id && v.state == ChunkState.IN_FLIGHT) v.copy(state = ChunkState.PENDING) else v }
    }
    override fun observeDoneCount(id: String): Flow<Int> = flowOf(rows.values.count { it.transferId == id && it.state == ChunkState.DONE })
}

class EngineTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun data(n: Int, seed: Long = 1) = ByteArray(n).also { Random(seed).nextBytes(it) }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).toHex()

    // ---- planner -------------------------------------------------------------------------
    @Test fun plannerDefaultsAndAdaptive() {
        val mb = ChunkPlanner.MB
        assertEquals(8 * mb, ChunkPlanner.chunkSizeFor(1L shl 30, NetClass.NORMAL))
        assertEquals(1 * mb, ChunkPlanner.chunkSizeFor(1L shl 30, NetClass.WEAK))
        assertEquals(32 * mb, ChunkPlanner.chunkSizeFor(1L shl 30, NetClass.FAST))
        assertEquals(4 * mb, ChunkPlanner.chunkSizeFor(1L shl 30, NetClass.FAST, lowEnd = true))
    }

    @Test fun plannerNeverExceedsPartLimit() {
        for (size in listOf(1L, 5L shl 30, 500L shl 30, 5L shl 40, (5L shl 40) + 12345)) {
            for (net in NetClass.values()) {
                val cs = ChunkPlanner.chunkSizeFor(size, net)
                assertTrue("size=$size net=$net", ChunkPlanner.chunkCount(size, cs) <= ChunkPlanner.MAX_PARTS)
                assertEquals(0, cs % ChunkPlanner.STEP)
            }
        }
    }

    @Test fun lastChunkLength() {
        assertEquals(3, ChunkPlanner.chunkCount(25, 10))
        assertEquals(5, ChunkPlanner.chunkLength(25, 10, 2))
        assertEquals(0, ChunkPlanner.chunkCount(0, 10))
    }

    // ---- single-pass hashing --------------------------------------------------------------
    @Test fun hashesMatchReferenceInOnePass() = runBlocking {
        val bytes = data(10 * 1024 * 1024 + 777)
        val cs = 3 * 1024 * 1024
        val chunks = mutableListOf<ChunkHash>()
        val r = StreamHasher.hash(ByteArrayInputStream(bytes), cs) { chunks += it }
        assertEquals(sha(bytes), r.hex)
        assertEquals(bytes.size.toLong(), r.totalBytes)
        assertEquals(ChunkPlanner.chunkCount(bytes.size.toLong(), cs), chunks.size)
        chunks.forEach { c ->
            assertEquals(sha(bytes.copyOfRange(c.offset.toInt(), c.offset.toInt() + c.length)), c.hex)
            assertEquals(c.idx.toLong() * cs, c.offset)
        }
    }

    @Test fun hashEmptyAndExactMultiple() = runBlocking {
        assertEquals(0, StreamHasher.hash(ByteArrayInputStream(ByteArray(0)), 100).chunks)
        val r = StreamHasher.hash(ByteArrayInputStream(data(300)), 100)
        assertEquals(3, r.chunks)
    }

    // ---- bitmap ---------------------------------------------------------------------------
    @Test fun bitmapRoundTripAndValidation() {
        val bm = ChunkBitmap(13).also { it.set(0); it.set(7); it.set(12) }
        val back = ChunkBitmap.fromBytes(13, bm.toBytes())
        assertEquals(listOf(0, 7, 12), (0 until 13).filter { back[it] })
        assertEquals((1..6) + (8..11), back.missing())
        assertThrows(IllegalArgumentException::class.java) { ChunkBitmap.fromBytes(13, ByteArray(1)) }
        assertThrows(IllegalArgumentException::class.java) { ChunkBitmap.fromBytes(9, byteArrayOf(0, 0xFE.toByte())) }
    }

    // ---- resume ---------------------------------------------------------------------------
    @Test fun resumeSendsOnlyWhatReceiverLacksAndRecoversCrash() = runBlocking {
        val dao = FakeChunkDao(); val eng = ResumeEngine(dao) { 0L }
        val bytes = data(1000)
        eng.prepare("t", ByteArrayInputStream(bytes), 100)   // 10 chunks

        // send 4, "crash" while 3 more are in flight
        eng.claim("t", 4).forEach { eng.markSent("t", it.idx) }
        eng.claim("t", 3)
        eng.recoverAfterCrash("t")
        assertEquals(listOf(0, 1, 2, 3), dao.doneIndexes("t"))

        // receiver also already has chunk 8 (e.g. from an earlier session)
        eng.reconcile("t", ChunkBitmap(10).also { it.set(0); it.set(1); it.set(2); it.set(3); it.set(8) })
        val rest = eng.claim("t", 100).map { it.idx }
        assertEquals(listOf(4, 5, 6, 7, 9), rest)             // not restarted from zero
        assertFalse(eng.isComplete("t"))
        rest.forEach { eng.markSent("t", it) }
        assertTrue(eng.isComplete("t"))
        assertEquals(1000L, eng.bytesDone("t"))
    }

    @Test fun corruptChunkIsTheOnlyOneResent() = runBlocking {
        val dao = FakeChunkDao(); val eng = ResumeEngine(dao) { 0L }
        eng.prepare("t", ByteArrayInputStream(data(500)), 100)
        eng.claim("t", 5).forEach { eng.markSent("t", it.idx) }
        eng.markCorrupt("t", 2)
        assertEquals(listOf(2), eng.claim("t", 10).map { it.idx })
    }

    // ---- receiver: verify, write, assemble ------------------------------------------------
    @Test fun receiverRejectsCorruptChunkThenAssembles() = runBlocking {
        val bytes = data(1050, 7); val cs = 100
        val dao = FakeChunkDao(); ResumeEngine(dao).prepare("t", ByteArrayInputStream(bytes), cs)
        val rows = dao.all("t")
        val temp = tmp.newFile("x.part"); val outDir = tmp.newFolder("out")
        val w = ChunkWriter(temp, bytes.size.toLong(), cs)

        rows.forEach { r ->
            val chunk = bytes.copyOfRange(r.offset.toInt(), r.offset.toInt() + r.length)
            if (r.idx == 4) {
                val bad = chunk.clone().also { it[0] = (it[0] + 1).toByte() }
                assertFalse(w.write(r.idx, bad, r.sha256!!))   // rejected, not written
            }
            assertTrue(w.write(r.idx, chunk, r.sha256!!))
        }
        val whole = sha(bytes)
        val f = w.assemble(outDir, "../../evil/name.bin", whole)   // traversal attempt in the name
        assertEquals(outDir.canonicalFile, f.canonicalFile.parentFile)
        assertEquals("name.bin", f.name)
        assertEquals(whole, sha(f.readBytes()))
        assertFalse(temp.exists())
    }

    @Test fun assembleFailsOnWrongWholeFileHash() {
        val bytes = data(300); val cs = 100
        val temp = tmp.newFile("y.part")
        val w = ChunkWriter(temp, 300, cs)
        for (i in 0 until 3) { val c = bytes.copyOfRange(i * cs, i * cs + cs); w.write(i, c, sha(c)) }
        assertThrows(IOException::class.java) { runBlocking { w.assemble(tmp.newFolder("o"), "a.bin", "00".repeat(32)) } }
        assertTrue(temp.exists())   // kept for chunk-level repair
    }

    // ---- validation -----------------------------------------------------------------------
    @Test fun fileNameSanitising() {
        assertEquals("passwd", Validate.fileName("../../etc/passwd"))
        assertEquals("win.ini", Validate.fileName("..\\..\\windows\\win.ini"))
        assertEquals("file", Validate.fileName(".."))
        assertEquals("file", Validate.fileName("   "))
        assertEquals("abcd.txt", Validate.fileName("a<b>:c|d?.txt"))
        assertEquals("hidden", Validate.fileName(".hidden"))
        assertTrue(Validate.fileName("x".repeat(400) + ".mp4").let { it.length <= Validate.MAX_NAME && it.endsWith(".mp4") })
        assertEquals("ab", Validate.fileName("a\u0000b"))
        assertFalse(Validate.size(0)); assertFalse(Validate.size(-5)); assertTrue(Validate.size(1))
    }

    @Test fun uniqueFileAvoidsOverwrite() {
        val d = tmp.newFolder("u"); java.io.File(d, "a.txt").writeText("1")
        assertEquals("a (1).txt", Validate.uniqueFile(d, "a.txt").name)
    }

    @Test fun diskSpaceCheck() {
        DiskSpace.check(tmp.root, 1024, 0)
        assertThrows(NotEnoughSpaceException::class.java) { DiskSpace.check(tmp.root, Long.MAX_VALUE / 2, 0) }
    }
}
