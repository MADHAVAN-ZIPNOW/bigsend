package com.bigsend.app.net

import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.*
import com.bigsend.app.testkit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

/** Phase 6C: several files with paths in one session; hostile names; the receiver never writes outside its folder. */
class FolderTransferTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Seen : ReceiverHost {
        override lateinit var dir: File
        val names = mutableListOf<String>(); val done = mutableListOf<File>()
        override suspend fun onOffer(o: FileOffer) { names += o.name }
        override suspend fun onProgress(id: String, done: Long) {}
        override suspend fun onComplete(id: String, file: File) { done += file }
        override suspend fun onFailed(id: String, message: String) { throw AssertionError(message) }
    }

    @Test fun manyFilesWithSameNamesAndPathsArriveIntactAndNothingEscapes() = runBlocking<Unit> {
        val out = tmp.newFolder("out"); val outer = tmp.root
        val names = listOf("Trip/Day 1/photo.bin", "Trip/Day 2/photo.bin", "Trip/photo.bin", "../../escape.bin", "..\\..\\win-escape.bin", "CON.bin", "Trip/Day 1/photo.bin")
        val datas = names.indices.map { i -> ByteArray(150_000 + i * 1000).also { Random(i.toLong()).nextBytes(it) } }
        val (s, r) = pairUp(); val seen = Seen().also { it.dir = out }
        val rcv = TransferReceiver(channel(r, Role.RECEIVER), FakeChunkDao(), seen)
        val job = async(Dispatchers.IO) { runCatching { rcv.run() } }
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val snd = TransferSender(channel(s, Role.SENDER), engine)                                    // ONE channel, one transfer after another
        for ((i, n) in names.withIndex()) {
            val id = java.util.UUID.randomUUID().toString(); val f = tmp.newFile().also { it.writeBytes(datas[i]) }
            val h = engine.prepare(id, datas[i].inputStream(), MB)
            snd.send(FileOffer(id, n, datas[i].size.toLong(), MB, h.hex, dao.all(id).map { it.sha256!! }), reader(f))
        }
        snd.bye(); withTimeout(30_000) { job.await().getOrThrow() }
        assertEquals(names.size, seen.done.size); assertEquals(names, seen.names)                 // names reach the app unchanged: the APP decides with Validate.relativePath
        seen.done.forEachIndexed { i, f -> assertEquals(sha(datas[i]), sha(f.readBytes())); assertEquals(out.canonicalPath, f.canonicalFile.parent) }
        assertEquals("photo.bin and photo (1).bin ... all distinct", seen.done.map { it.name }.toSet().size, seen.done.size)
        assertFalse(File(outer, "escape.bin").exists()); assertFalse(File(outer, "win-escape.bin").exists())
        assertTrue(seen.done.none { it.name == "CON.bin" }); s.close(); r.close()
        // what the app does with the names:
        assertEquals(listOf("Trip", "Day 1", "photo.bin"), Validate.relativePath(names[0])); assertNull(Validate.relativePath(names[3])); assertNull(Validate.relativePath(names[4]))
    }
}
