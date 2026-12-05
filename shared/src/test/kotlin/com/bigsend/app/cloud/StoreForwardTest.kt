package com.bigsend.app.cloud

import com.bigsend.app.crypto.AeadException
import com.bigsend.app.net.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.TimeUnit

/** Phase 8 against the REAL helper server (server/src/main.js run by Node on loopback). Skipped if Node is not installed. */
class StoreForwardTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)
    private var proc: Process? = null
    private lateinit var base: String
    private lateinit var data: File
    private val sender by lazy { HelperClient(base, "sender-device-token-" + "a".repeat(20)) }
    private val receiver by lazy { HelperClient(base, "receiver-device-token-" + "b".repeat(18)) }

    @Before fun startServer() {
        val node = listOf("node", "node.exe").firstOrNull { runCatching { ProcessBuilder(it, "--version").start().waitFor() == 0 }.getOrDefault(false) }
        assumeTrue("Node.js not installed: skipping the live-server tests", node != null)
        val script = listOf("../server/src/main.js", "server/src/main.js").map { File(it) }.firstOrNull { it.exists() }
        assumeTrue("server source not found", script != null)
        data = tmp.newFolder("srvdata")
        val pb = ProcessBuilder(node, script!!.absolutePath).redirectErrorStream(true); pb.environment()["PORT"] = "0"; pb.environment()["DATA_DIR"] = data.absolutePath
        proc = pb.start()
        val r = proc!!.inputStream.bufferedReader(); var port = 0; val t0 = System.currentTimeMillis()
        while (port == 0 && System.currentTimeMillis() - t0 < 20_000) { val l = r.readLine() ?: break; Regex("listening on (\\d+)").find(l)?.let { port = it.groupValues[1].toInt() } }
        check(port != 0) { "helper server did not start" }
        Thread { runCatching { while (r.readLine() != null) { } } }.apply { isDaemon = true }.start()
        base = "http://127.0.0.1:$port"
    }

    @After fun stopServer() { proc?.destroy(); proc?.waitFor(5, TimeUnit.SECONDS) }

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    private fun source(mb: Int, seed: Long = 1) = tmp.newFile().also { f -> f.outputStream().use { o -> val r = Random(seed); val b = ByteArray(1 shl 20); repeat(mb) { r.nextBytes(b); o.write(b) } } }
    private fun stored(id: String, n: Int): File = data.walkTopDown().first { it.isFile && it.name == "$n" && it.parentFile.name == id }
    private val part = 1 shl 20

    @Test fun senderOfflineBeforeReceiverStartsThenReceiverGetsABitIdenticalFile() = runBlocking<Unit> {
        val src = source(5); val h = StoreForward(sender).upload(src, "holiday.mov", part)
        // the sender is now "offline": a different device with its own token downloads, knowing only the id and the share key
        val out = File(tmp.root, "got/holiday.mov"); StoreForward(receiver).download(h.id, FileKey.fromLink(h.key.toLink()), out)
        assertEquals(sha(src), sha(out)); assertFalse(File(out.path + ".part").exists()); assertFalse(File(out.path + ".part.state").exists())
    }

    @Test fun theServerHoldsOnlyCiphertextAndNeverTheKey() = runBlocking<Unit> {
        val marker = "SECRET-PLAINTEXT-MARKER-0123456789"; val src = tmp.newFile().also { it.writeText((marker + "\n").repeat(50_000)) }
        val h = StoreForward(sender).upload(src, "n.txt", part)
        val all = data.walkTopDown().filter { it.isFile }.toList(); assertTrue(all.isNotEmpty())
        for (f in all) { val b = f.readBytes(); assertFalse("plaintext leaked into ${f.name}", String(b, Charsets.ISO_8859_1).contains(marker)); assertFalse("key leaked", String(b, Charsets.ISO_8859_1).contains(h.key.toLink())) }
    }

    @Test fun uploadResumesAndSendsOnlyTheMissingParts() = runBlocking<Unit> {
        val src = source(6); val sf = StoreForward(sender); var firstHandle: UploadHandle? = null
        // upload dies when part 3 is about to go (the app was killed)
        val handleHolder = arrayOfNulls<UploadHandle>(1)
        val failed = try { sf.upload(src, "big.bin", part, beforePart = { if (it == 3) throw java.io.IOException("connection dropped") }); false } catch (e: java.io.IOException) { true }
        assertTrue(failed)
        // the caller keeps (id, key) from the start of the upload; find the id the server has and read the parts it holds
        val id = data.walkTopDown().first { it.isDirectory && it.parentFile.name == "files" }.name
        val have = client0(id).have; assertEquals(setOf(0, 1, 2), have)
        firstHandle = UploadHandle(id, FileKey.random(), 0)                    // wrong key would break decrypt: see next test; here use the real flow below
        // Real flow: a handle is returned only on success, so the app stores it BEFORE sending. Simulate with a fresh upload that records the handle.
        val sent = mutableListOf<Int>(); val dropAt = 4
        val src2 = source(6, 2)
        val created = sender.createFile(src2.length() + 7 * 64, 7); val h = UploadHandle(created.id, FileKey.random(), created.expiresAtMs)
        try { sf.upload(src2, "big2.bin", part, resume = h, beforePart = { if (it == dropAt) throw java.io.IOException("drop") }) } catch (e: java.io.IOException) {}
        val done1 = sender.meta(h.id).have; assertEquals(setOf(0, 1, 2, 3), done1)
        sf.upload(src2, "big2.bin", part, resume = h, beforePart = { sent += it })
        assertEquals("only the missing parts were sent again", listOf(4, 5), sent)
        val out = File(tmp.root, "o/big2.bin"); StoreForward(receiver).download(h.id, h.key, out); assertEquals(sha(src2), sha(out))
    }

    private suspend fun client0(id: String) = sender.meta(id)

    @Test fun downloadResumesAndFetchesOnlyWhatIsMissing() = runBlocking<Unit> {
        val src = source(6, 3); val h = StoreForward(sender).upload(src, "d.bin", part); val out = File(tmp.root, "dl/d.bin"); val rf = StoreForward(receiver)
        try { rf.download(h.id, h.key, out, beforePart = { if (it == 4) throw java.io.IOException("link dropped") }) } catch (e: java.io.IOException) {}
        assertTrue(File(out.path + ".part").exists()); assertFalse(out.exists())
        val fetched = mutableListOf<Int>(); rf.download(h.id, h.key, out, beforePart = { fetched += it })
        assertEquals(listOf(4, 5), fetched); assertEquals(sha(src), sha(out))
    }

    @Test fun aCorruptedStoredPartIsDetectedAndNamedAndTheRestIsKept() = runBlocking<Unit> {
        val src = source(5, 4); val h = StoreForward(sender).upload(src, "c.bin", part); val out = File(tmp.root, "c/c.bin")
        val f = stored(h.id, 2); val b = f.readBytes(); b[b.size / 2] = (b[b.size / 2] + 1).toByte(); f.writeBytes(b)
        val e = try { StoreForward(receiver).download(h.id, h.key, out); null } catch (x: CorruptStoredPartException) { x }
        assertNotNull("damage must be caught", e); assertEquals(2, e!!.part); assertTrue(e.message!!.contains("Part 3 of 5")); assertFalse(out.exists())
        assertEquals("parts before the damaged one stay saved", listOf(0, 1), File(out.path + ".part.state").readLines().map { it.trim().toInt() })
    }

    @Test fun partsSwappedOrCopiedBetweenFilesAreRejected() = runBlocking<Unit> {
        val a = StoreForward(sender).upload(source(4, 5), "a.bin", part); val bb = StoreForward(sender).upload(source(4, 6), "b.bin", part)
        // swap two parts inside one file
        val p1 = stored(a.id, 1); val p2 = stored(a.id, 2); val t1 = p1.readBytes(); p1.writeBytes(p2.readBytes()); p2.writeBytes(t1)
        assertThrows(CorruptStoredPartException::class.java) { runBlocking { StoreForward(receiver).download(a.id, a.key, File(tmp.root, "x/a.bin")) } }
        // a part from another file (valid ciphertext under a different key) is rejected even if swapped in
        val q = stored(bb.id, 0); stored(a.id, 1).writeBytes(q.readBytes())
        assertThrows(CorruptStoredPartException::class.java) { runBlocking { StoreForward(receiver).download(a.id, a.key, File(tmp.root, "y/a.bin")) } }
    }

    @Test fun theWrongKeyOrAnAlteredManifestIsRefusedBeforeAnyFileIsWritten() = runBlocking<Unit> {
        val h = StoreForward(sender).upload(source(3, 7), "k.bin", part); val out = File(tmp.root, "k/k.bin")
        val e = try { StoreForward(receiver).download(h.id, FileKey.random(), out); null } catch (x: AeadException) { x }
        assertNotNull(e); assertTrue(e!!.message!!.contains("share key")); assertFalse(out.exists())
        val m = stored(h.id, 3); val b = m.readBytes(); b[b.size - 1] = (b[b.size - 1] + 1).toByte(); m.writeBytes(b)
        assertThrows(AeadException::class.java) { runBlocking { StoreForward(receiver).download(h.id, h.key, out) } }
    }

    @Test fun downloadingBeforeTheSenderIsDoneSaysSoPlainly() = runBlocking<Unit> {
        val c = sender.createFile(1000, 2)
        val e = try { StoreForward(receiver).download(c.id, FileKey.random(), File(tmp.root, "z/z.bin")); null } catch (x: java.io.IOException) { x }
        assertNotNull(e); assertTrue(e!!.message!!.contains("hasn't finished uploading"))
    }

    @Test fun quotaAndSizeRefusalsAreInPlainLanguageAndFlaggedRetryableOrNot() = runBlocking<Unit> {
        val big = try { sender.createFile(3L shl 30, 2); null } catch (e: HelperException) { e }
        assertNotNull(big); assertEquals(413, big!!.status); assertTrue(big.message!!.contains("bigger than the free limit")); assertFalse(big.retryable)
        val missing = try { receiver.meta("0".repeat(32)); null } catch (e: HelperException) { e }
        assertEquals(404, missing!!.status); assertTrue(missing.message!!.contains("expired or was removed"))
        val down = HelperClient("http://127.0.0.1:1", "z".repeat(20)); val ex = try { down.usage(); null } catch (e: HelperException) { e }
        assertEquals(0, ex!!.status); assertTrue(ex.retryable); assertTrue(ex.message!!.contains("progress is kept"))
    }

    @Test fun onlyTheSenderCanUploadOrDeleteAndUsageIsVisible() = runBlocking<Unit> {
        val c = sender.createFile(100 + 2 * 64, 2)
        val e = try { receiver.putPart(c.id, 0, ByteArray(10), "0".repeat(64)); null } catch (x: HelperException) { x }
        assertEquals(403, e!!.status)
        val bad = try { sender.putPart(c.id, 0, ByteArray(10), "0".repeat(64)); null } catch (x: HelperException) { x }
        assertEquals(422, bad!!.status); assertTrue(bad.message!!.contains("damaged"))
        val u = sender.usage(); assertTrue(u.limitBytes > 0); assertTrue(u.storedBytes >= 100)
        sender.remove(c.id)
    }

    @Test fun introductionServiceCarriesCandidatesBetweenTwoDevices() = runBlocking<Unit> {
        val intro = Introducer(sender); val joiner = Introducer(receiver)
        val sid = intro.host("AB7K", listOf(Candidate(RemotePath.DIRECT_IPV6, "2001:db8::7", 5555)))
        val (sid2, got) = joiner.join("AB7K", listOf(Candidate(RemotePath.DIRECT_IPV4, "198.51.100.9", 6666)))
        assertEquals(sid, sid2); assertEquals(listOf(Candidate(RemotePath.DIRECT_IPV6, "2001:db8::7", 5555)), got)
        val fromJoiner = sender.poll(sid, "host", -1, 1); assertEquals(1, fromJoiner.size)
        assertEquals(listOf(Candidate(RemotePath.DIRECT_IPV4, "198.51.100.9", 6666)), intro.decode(fromJoiner[0].body))
        assertThrows(java.io.IOException::class.java) { runBlocking { joiner.join("ZZZZ") } }
    }
}
