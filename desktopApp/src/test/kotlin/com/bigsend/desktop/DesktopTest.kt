package com.bigsend.desktop

import com.bigsend.app.data.ChunkEntity
import com.bigsend.app.data.ChunkState
import com.bigsend.app.net.*
import com.bigsend.app.pairing.PairingGate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Random

class DesktopTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(180)

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    private fun settings(dir: File) = DesktopSettings(File(dir, "settings.properties")).also { it.receiveDir = File(dir, "received") }

    private fun pair(): Pair<PairedSession, PairedSession> = runBlocking {
        val code = "ABCDEFGHJK"; val gate = PairingGate(MemPairingDao()).also { it.issue(code, 10) }
        val server = NearbyServer(code, gate, bindAddress = InetAddress.getByName("127.0.0.1"))
        val s = async(Dispatchers.IO) { server.run { e -> if (e is NearbyServer.Event.AwaitingApproval) e.decision.complete(true) } }
        val r = NearbyClient(code).connect(listOf("127.0.0.1"), server.port) {}
        val sender = s.await()!!; server.close(); sender to r
    }

    @Test fun chunkLogSurvivesRestartAndIgnoresATornLastLine() = runBlocking {
        val dir = tmp.newFolder("state"); val a = FileChunkDao(dir)
        a.insertAll((0 until 4).map { ChunkEntity("t-1", it, it * 100L, 100, "ab".repeat(32)) })
        a.setState("t-1", 0, ChunkState.DONE, 1, 5); a.setState("t-1", 2, ChunkState.DONE, 1, 6); a.setState("t-1", 3, ChunkState.IN_FLIGHT, 1, 7)
        File(dir, "t-1.chunks").appendText("S 1 DO")                       // power cut in the middle of a write
        val b = FileChunkDao(dir)
        assertEquals(listOf(0, 2), b.doneIndexes("t-1")); assertEquals(listOf(1), b.nextPending("t-1", 10).map { it.idx })
        b.resetInFlight("t-1"); assertEquals(listOf(1, 3), b.nextPending("t-1", 10).map { it.idx })
        b.deleteFor("t-1"); assertTrue(FileChunkDao(dir).all("t-1").isEmpty())
    }

    @Test fun foldersExpandWithRelativePathsAndUnsafeOrEmptyFilesAreSkipped() {
        val root = tmp.newFolder("Trip"); File(root, "Day 1").mkdirs(); File(root, "Day 1/a.txt").writeText("x"); File(root, "b.txt").writeText("y"); File(root, "empty.txt").writeText("")
        val (items, skipped) = Items.expand(listOf(root, tmp.newFile("solo.bin").also { it.writeText("z") }))
        assertEquals(setOf("Trip/Day 1/a.txt", "Trip/b.txt", "solo.bin"), items.map { it.rel }.toSet()); assertEquals(1, skipped)
    }

    @Test fun phoneToLaptopFolderArrivesWithStructureAndHostileNamesStayInside() = runBlocking<Unit> {
        val src = tmp.newFolder("src"); val rnd = Random(1)
        val files = mapOf("Album/Day 1/IMG_1.jpg" to 3_300_000, "Album/Day 2/IMG_1.jpg" to 1_200_000, "Album/notes.txt" to 90_000, "CON.txt" to 5_000)
        val items = files.map { (rel, n) -> File(src, rel).also { it.parentFile.mkdirs(); it.writeBytes(ByteArray(n).also { b -> rnd.nextBytes(b) }) }.let { f -> SendItem(f, rel) } }
        val (ss, rs) = pair(); val sdir = tmp.newFolder("s"); val rdir = tmp.newFolder("r")
        val sset = settings(sdir); val rset = settings(rdir)
        val sender = DesktopSender(this, FileChunkDao(File(sdir, "state")), sset); val receiver = DesktopReceiver(this, FileChunkDao(File(rdir, "state")), rset)
        val rjob = launch(Dispatchers.IO) { receiver.receive(rs) }
        withTimeout(60_000) { sender.sendAll(ss, items); rjob.join() }
        for ((rel, _) in files) {
            val want = File(src, rel); val got = File(rset.receiveDir, if (rel == "CON.txt") "_CON.txt" else rel)
            assertTrue("$rel arrived; folder has ${rset.receiveDir.walkTopDown().map { it.relativeTo(rset.receiveDir).path }.toList()}", got.exists()); assertEquals(sha(want), sha(got))
        }
        assertTrue(sender.ui.value.finished); assertNull(receiver.ui.value.error); assertEquals(4, receiver.ui.value.saved.size)
        ss.close(); rs.close()
    }

    @Test fun placeNeverEscapesAndShortensLongPaths() {
        val root = tmp.newFolder("recv")
        val t1 = tmp.newFile("a.part").also { it.writeText("1") }
        val d1 = DesktopReceiver.place(root, "../../evil.txt", t1)
        assertEquals(root.canonicalPath, d1.canonicalFile.parent); assertEquals("evil.txt", d1.name)
        val long = (1..9).joinToString("/") { "d".repeat(25) + it } + "/" + "f".repeat(180) + ".mp4"
        val d2 = DesktopReceiver.place(root, long, tmp.newFile("b.part").also { it.writeText("2") })
        assertTrue(d2.path.length < 260); assertTrue(d2.name.endsWith(".mp4")); assertEquals("2", d2.readText())
        val d3 = DesktopReceiver.place(root, "evil.txt", tmp.newFile("c.part").also { it.writeText("3") }); assertEquals("evil (1).txt", d3.name)
    }

    @Test fun resumeAfterRestartContinuesFromTheSavedLogNotFromZero() = runBlocking<Unit> {
        val src = tmp.newFolder("src2"); val f = File(src, "big.bin").also { it.writeBytes(ByteArray(40 * 1024 * 1024).also { b -> Random(9).nextBytes(b) }) }
        val sdir = tmp.newFolder("s2"); val rdir = tmp.newFolder("r2"); val sset = settings(sdir); val rset = settings(rdir)
        val sdao = FileChunkDao(File(sdir, "state")); val rdaoDir = File(rdir, "state")
        run {                                                                      // first run: the link dies once some chunks are in
            val (ss, rs) = pair()
            val sender = DesktopSender(this, sdao, sset); val receiver = DesktopReceiver(this, FileChunkDao(rdaoDir), rset)
            val rjob = launch(Dispatchers.IO) { receiver.receive(rs) }
            val killer = launch(Dispatchers.IO) { while ((receiver.ui.value.files.firstOrNull()?.done ?: 0L) < 12L * 1024 * 1024) delay(5); rs.close() }
            runCatching { withTimeout(60_000) { sender.sendAll(ss, listOf(SendItem(f, "big.bin"))) } }
            killer.cancel(); rjob.join(); ss.close()
        }
        val saved = FileChunkDao(rdaoDir)                                          // "app restarted": a brand new object reads the log from disk
        val id = rdaoDir.list()!!.first { it.endsWith(".chunks") }.removeSuffix(".chunks")
        val have = saved.all(id).count { it.state == ChunkState.DONE }
        assertTrue("some chunks were saved before the drop (had $have)", have in 1..9)
        val (ss, rs) = pair()
        val sender = DesktopSender(this, sdao, sset); val receiver = DesktopReceiver(this, FileChunkDao(rdaoDir), rset)
        val rjob = launch(Dispatchers.IO) { receiver.receive(rs) }
        withTimeout(60_000) { sender.sendAll(ss, listOf(SendItem(f, "big.bin"))); rjob.join() }
        assertEquals(sha(f), sha(File(rset.receiveDir, "big.bin"))); ss.close(); rs.close()
    }
}
