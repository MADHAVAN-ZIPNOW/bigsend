package com.bigsend.desktop

import com.bigsend.app.compress.*
import com.bigsend.app.crypto.Role
import com.bigsend.app.data.ChunkDao
import com.bigsend.app.data.PairingCodeDao
import com.bigsend.app.data.PairingCodeEntity
import com.bigsend.app.engine.*
import com.bigsend.app.nearby.Kind
import com.bigsend.app.nearby.QrPayload
import com.bigsend.app.net.*
import com.bigsend.app.pairing.PairingCode
import com.bigsend.app.pairing.PairingGate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Pairing codes live in memory on a computer: they last minutes and are single use. */
class MemPairingDao : PairingCodeDao {
    private val m = HashMap<String, PairingCodeEntity>()
    override suspend fun insert(c: PairingCodeEntity) { synchronized(this) { m[c.codeHash] = c } }
    override suspend fun get(hash: String) = synchronized(this) { m[hash] }
    override suspend fun bumpAttempts(hash: String) { synchronized(this) { m[hash]?.let { m[hash] = it.copy(attempts = it.attempts + 1) } } }
    override suspend fun markUsed(hash: String) { synchronized(this) { m[hash]?.let { m[hash] = it.copy(used = true) } } }
    override suspend fun purge(now: Long) { synchronized(this) { m.entries.removeIf { it.value.expiresAt < now || it.value.used } } }
}

/** One file to send. [rel] is the name the other side sees: "photo.jpg" or, for folders, "Trip/Day 1/photo.jpg". */
class SendItem(val file: File, val rel: String)

object Items {
    /** Files and folders dropped or chosen. Folders are walked (depth and count capped); hostile or odd names are skipped. */
    fun expand(paths: List<File>, maxFiles: Int = 5000): Pair<List<SendItem>, Int> {
        val out = ArrayList<SendItem>(); var skipped = 0
        fun walk(f: File, prefix: List<String>, depth: Int) {
            if (out.size >= maxFiles) { skipped++; return }
            if (f.isDirectory) {
                if (depth >= Validate.MAX_DEPTH - 1) { skipped++; return }
                f.listFiles()?.sortedBy { it.name }?.forEach { walk(it, prefix + f.name, depth + 1) }
            } else if (f.isFile && f.length() > 0) {
                val rel = (prefix + f.name).joinToString("/")
                if (Validate.relativePath(rel) == null) skipped++ else out += SendItem(f, rel)
            } else skipped++
        }
        for (p in paths) if (p.isDirectory) p.listFiles()?.sortedBy { it.name }?.forEach { walk(it, listOf(p.name), 1) } ?: Unit else walk(p, emptyList(), 0)
        return out to skipped
    }
}

data class FileState(val name: String, val size: Long, val done: Long = 0, val status: String = "Waiting")

data class SendUi(
    val step: String = "", val code: String = "", val qrText: String = "", val ips: List<String> = emptyList(), val port: Int = 0,
    val checkCode: String? = null, val approval: CompletableDeferred<Boolean>? = null,
    val files: List<FileState> = emptyList(), val note: String? = null, val error: String? = null, val running: Boolean = false, val finished: Boolean = false,
)

/** Sender: shows a code (and QR), waits for the other device, asks for approval, then sends every item with resume. */
class DesktopSender(private val scope: CoroutineScope, private val chunks: ChunkDao, private val settings: DesktopSettings) {
    val ui = MutableStateFlow(SendUi())
    private var job: Job? = null
    private var server: NearbyServer? = null
    private var announcer: LanDiscovery.Announcer? = null

    fun decide(ok: Boolean) { ui.value.approval?.complete(ok); ui.update { it.copy(approval = null) } }

    fun start(items: List<SendItem>) {
        if (job?.isActive == true || items.isEmpty()) return
        job = scope.launch(Dispatchers.IO) {
            val files = items.map { FileState(it.rel, it.file.length()) }
            ui.value = SendUi(step = "Starting…", files = files, running = true)
            try {
                val code = PairingCode.generate(); val gate = PairingGate(MemPairingDao()).also { it.issue(code, 10) }
                val srv = NearbyServer(code, gate).also { server = it }
                announcer = LanDiscovery.Announcer(PairingCode.rendezvousId(code), srv.port)
                val ips = LanDiscovery.localIpv4()
                ui.update { it.copy(step = "Waiting for the other device…", code = PairingCode.display(code), ips = ips, port = srv.port,
                    qrText = QrPayload(Kind.LAN, null, null, ips, srv.port, code).encode()) }
                val session = srv.run { e -> when (e) {
                    is NearbyServer.Event.AwaitingApproval -> ui.update { it.copy(checkCode = e.checkCode, approval = e.decision, step = "A device wants to connect") }
                    is NearbyServer.Event.Failed -> ui.update { it.copy(note = e.reason, checkCode = null, approval = null) }
                } } ?: return@launch
                announcer?.close(); announcer = null
                ui.update { it.copy(step = "Connected and verified", checkCode = null, approval = null, note = null) }
                sendAll(session, items)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { ui.update { it.copy(running = false, error = "Stopped: ${e.message ?: e.javaClass.simpleName}. Start again and send the same files: the other device keeps what it already has.") } }
            finally { announcer?.close(); server?.close() }
        }
    }

    internal suspend fun sendAll(session: PairedSession, items: List<SendItem>) {
        val engine = ResumeEngine(chunks)
        val sender = TransferSender(SecureChannel(session.io, session.keys.key, Role.SENDER), engine)
        val planner = CompressionPlanner()
        for ((i, it) in items.withIndex()) {
            fun set(status: String, done: Long = 0) = ui.update { u -> u.copy(files = u.files.mapIndexed { j, f -> if (j == i) f.copy(status = status, done = done) else f }) }
            set("Preparing…")
            // The id depends on the file's identity, so a restart finds the same chunk rows and the same resume state.
            val id = UUID.nameUUIDFromBytes("${it.file.canonicalPath}|${it.file.length()}|${it.file.lastModified()}".toByteArray()).toString()
            val chunk = ChunkPlanner.chunkSizeFor(it.file.length(), NetClass.NORMAL, false)
            val h = it.file.inputStream().buffered(1 shl 20).use { s -> engine.prepare(id, s, chunk) }
            engine.recoverAfterCrash(id)
            val rows = chunks.all(id)
            RandomAccessFile(it.file, "r").use { raf ->
                val reader = FileChannelReader(raf.channel)
                val plan = planner.plan(it.file.length(), it.file.name, reader, settings.compression, 25.0)
                val zstd = plan.mode == CMode.ZSTD
                val offer = FileOffer(id, it.rel, it.file.length(), chunk, h.hex, rows.map { r -> r.sha256!! }, if (zstd) CMode.ZSTD.id else CMode.STORE.id)
                set("Sending…")
                sender.send(offer, reader, if (zstd) CompressionSession(plan.level) else null, null, SendTuning(recordSize = offer.recordSize),
                    onPhase = { p, pct -> set(if (p == SendPhase.DELIVERED) "All data delivered, the other device is checking it" else "Checking on the other device" + (if (pct >= 0) " ($pct%)" else ""), it.file.length()) },
                    onProgress = { d -> set("Sending…", d) })
            }
            set("Done", it.file.length())
        }
        sender.bye()
        ui.update { u -> u.copy(running = false, finished = true, step = "All files sent") }
    }

    fun cancel() { job?.cancel(); announcer?.close(); server?.close(); ui.value = SendUi() }
}

data class ReceiveUi(
    val step: String = "", val checkCode: String? = null, val files: List<FileState> = emptyList(), val note: String? = null, val error: String? = null,
    val running: Boolean = false, val saved: List<File> = emptyList(),
)

/** Receiver: finds the sender (multicast id or typed address), pairs, receives and saves into the receive folder, keeping folder structure. */
class DesktopReceiver(private val scope: CoroutineScope, private val chunks: ChunkDao, private val settings: DesktopSettings) {
    val ui = MutableStateFlow(ReceiveUi())
    private var job: Job? = null

    fun start(codeText: String, manualAddress: String = "") {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            ui.value = ReceiveUi(step = "Starting…", running = true)
            try {
                val code = PairingCode.normalize(codeText) ?: error("That code doesn't look right. It has 10 letters and digits, like K7QM-3XR9TP.")
                val (host, port) = if (manualAddress.isNotBlank()) {
                    val h = manualAddress.trim().substringBeforeLast(':'); val p = manualAddress.trim().substringAfterLast(':', "").toIntOrNull()
                    if (p == null || p !in 1..65535 || h.isEmpty()) error("Type the address like 192.168.1.20:40123."); h to p
                } else {
                    ui.update { it.copy(step = "Looking for the sender on this network…") }
                    LanDiscovery.find(PairingCode.rendezvousId(code)) ?: error("Couldn't find the sender. Is it on the same Wi-Fi or cable? Some routers block this: then type the address shown on the sender's screen. Windows may also have asked about the firewall: allow BigSend on Private networks.")
                }
                ui.update { it.copy(step = "Verifying the connection…") }
                val session = NearbyClient(code).connect(listOf(host), port) { c -> ui.update { it.copy(checkCode = c, step = "Waiting for the sender to approve…") } }
                ui.update { it.copy(checkCode = null, step = "Connected and verified. Receiving…") }
                receive(session)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { ui.update { it.copy(running = false, error = e.message ?: "Couldn't connect.") } }
        }
    }

    internal suspend fun receive(session: PairedSession) {
        val dir = settings.receiveDir.also { it.mkdirs() }
        val names = HashMap<String, String>(); val index = HashMap<String, Int>()
        val host = object : ReceiverHost {
            override val dir: File = dir
            override val spaceFactor get() = 1.0
            override suspend fun onOffer(o: FileOffer) {
                names[o.transferId] = o.name
                ui.update { u -> u.copy(files = u.files + FileState(Validate.relativePath(o.name)?.joinToString("/") ?: Validate.fileName(o.name), o.size, 0, "Receiving…").also { index[o.transferId] = u.files.size }) }
            }
            override suspend fun onProgress(id: String, done: Long) = upd(id) { it.copy(done = done) }
            override suspend fun onPhase(id: String, phase: ReceivePhase, pct: Int) = upd(id) { it.copy(status = when (phase) {
                ReceivePhase.RECEIVED -> "Received, checking…"; ReceivePhase.VERIFYING -> "Checking" + (if (pct >= 0) " ($pct%)" else "…"); ReceivePhase.RESTORING -> "Restoring…" }) }
            override suspend fun onComplete(id: String, file: File) {
                val saved = place(dir, names[id] ?: file.name, file)
                upd(id) { it.copy(status = "Saved", done = it.size) }; ui.update { it.copy(saved = it.saved + saved) }
            }
            override suspend fun onFailed(id: String, message: String) = upd(id) { it.copy(status = "Failed: $message") }
            private fun upd(id: String, f: (FileState) -> FileState) { val i = index[id] ?: return; ui.update { u -> u.copy(files = u.files.mapIndexed { j, s -> if (j == i) f(s) else s }) } }
        }
        try { TransferReceiver(SecureChannel(session.io, session.keys.key, Role.RECEIVER), chunks, host).run(); ui.update { it.copy(running = false, step = "All files received", note = "Saved in ${dir.path}") } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { ui.update { it.copy(running = false, error = "The connection stopped (${e.message ?: e.javaClass.simpleName}). Pair again: the sender continues where it stopped.") } }
    }

    fun cancel() { job?.cancel(); ui.value = ReceiveUi() }

    companion object {
        /** Moves a finished file to receive-folder/<sub folders>/name with safe, short, unique names. Never writes outside the receive folder. */
        fun place(root: File, relName: String, temp: File): File {
            val segs = Validate.relativePath(relName) ?: listOf(Validate.fileName(relName))
            var dir = root
            for (s in segs.dropLast(1)) dir = File(dir, Validate.fitLength(dir.path.length, s, 200))
            dir.mkdirs()
            require(dir.canonicalPath.startsWith(root.canonicalPath)) { "path escape" }
            val name = Validate.fitLength(dir.path.length, segs.last())
            if (File(dir, name).canonicalFile == temp.canonicalFile) return temp     // already where it belongs (top-level file assembled in the receive folder)
            val dest = Validate.uniqueFile(dir, name)
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return dest
        }
    }
}
