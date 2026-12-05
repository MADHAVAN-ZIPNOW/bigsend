package com.bigsend.app.cloud

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit

/** The browser client (web/bscore.js) and the apps (StoreForward.kt) must read each other's files. Runs both against the real helper server; skipped without Node. */
class WebInteropTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)
    private var proc: Process? = null
    private lateinit var base: String
    private lateinit var node: String
    private lateinit var interop: File
    private val client by lazy { HelperClient(base, "kotlin-device-token-" + "c".repeat(20)) }

    @Before fun start() {
        node = listOf("node", "node.exe").firstOrNull { runCatching { ProcessBuilder(it, "--version").start().waitFor() == 0 }.getOrDefault(false) } ?: ""
        assumeTrue("Node.js not installed", node.isNotEmpty())
        val script = listOf("../server/src/main.js", "server/src/main.js").map { File(it) }.firstOrNull { it.exists() }
        interop = listOf("../web/test/interop.mjs", "web/test/interop.mjs").map { File(it) }.firstOrNull { it.exists() } ?: File("none")
        assumeTrue("sources not found", script != null && interop.exists())
        val pb = ProcessBuilder(node, script!!.absolutePath).redirectErrorStream(true); pb.environment()["PORT"] = "0"; pb.environment()["DATA_DIR"] = tmp.newFolder("srv").absolutePath
        proc = pb.start(); val r = proc!!.inputStream.bufferedReader(); var port = 0; val t0 = System.currentTimeMillis()
        while (port == 0 && System.currentTimeMillis() - t0 < 20_000) { val l = r.readLine() ?: break; Regex("listening on ([0-9]+)").find(l)?.let { port = it.groupValues[1].toInt() } }
        check(port != 0) { "helper server did not start" }
        Thread { runCatching { while (r.readLine() != null) { } } }.apply { isDaemon = true }.start(); base = "http://127.0.0.1:$port"
    }
    @After fun stop() { proc?.destroy(); proc?.waitFor(5, TimeUnit.SECONDS) }

    private fun run(vararg args: String): String { val p = ProcessBuilder(listOf(node, interop.absolutePath) + args).redirectErrorStream(true).start(); val out = p.inputStream.bufferedReader().readText(); assertTrue(out, p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0); return out }
    private fun src(bytes: Int) = tmp.newFile().also { it.writeBytes(ByteArray(bytes).also { b -> Random(7).nextBytes(b) }) }

    @Test fun appOpensAFileTheBrowserUploaded() = runBlocking {
        val f = src(2_500_000); val out = run("up", base, f.absolutePath)
        val id = Regex("\"id\":\"([0-9a-f]+)\"").find(out)!!.groupValues[1]; val key = Regex("\"key\":\"([0-9a-f]+)\"").find(out)!!.groupValues[1]
        val dest = File(tmp.root, "from-web.bin"); StoreForward(client).download(id, FileKey.fromLink(key), dest)
        assertArrayEquals(f.readBytes(), dest.readBytes())
    }

    @Test fun browserOpensAFileTheAppUploaded() = runBlocking {
        val f = src(2_500_000); val h = StoreForward(client).upload(f, "from-app.bin", partSize = 1 shl 20)
        val dest = File(tmp.root, "from-app.out"); val out = run("down", base, h.id, h.key.toLink(), dest.absolutePath)
        assertTrue(out, out.contains("from-app.bin")); assertArrayEquals(f.readBytes(), dest.readBytes())
    }
}
