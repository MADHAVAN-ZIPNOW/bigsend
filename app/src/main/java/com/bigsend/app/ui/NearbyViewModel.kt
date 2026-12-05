package com.bigsend.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bigsend.app.compress.JxlNative
import com.bigsend.app.compress.LinkEstimate
import com.bigsend.app.crypto.Role
import com.bigsend.app.data.*
import com.bigsend.app.engine.AssembleTimings
import com.bigsend.app.engine.ResumeEngine
import com.bigsend.app.engine.Validate
import com.bigsend.app.nearby.*
import com.bigsend.app.net.*
import com.bigsend.app.pairing.PairingCode
import com.bigsend.app.pairing.PairingGate
import com.bigsend.app.service.AppScope
import com.bigsend.app.storage.AndroidExporter
import com.bigsend.app.storage.LowSpaceException
import com.bigsend.app.storage.SavePlanner
import com.bigsend.app.storage.SaveTarget
import com.bigsend.app.service.TransferService
import com.bigsend.app.work.PendingResume
import com.bigsend.app.work.ResumeCoordinator
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The connected, approved session. Phase 4 encrypts file chunks with its keys; phase 6 moves it into a service. */
object ActiveSession {
    @Volatile private var ch: SecureChannel? = null
    /** Setting a new session drops the old channel. */
    @Volatile var session: PairedSession? = null
        set(v) { synchronized(this) { field = v; ch = null } }

    /**
     * ONE SecureChannel per session. Its control cipher counts nonces from 0, so a second instance on the same keys
     * would repeat nonces. Everything that talks over the session (files, benchmark) must use this.
     */
    /** Phase 6: tickets for reconnecting after a drop without a new code. Memory only. */
    val ticketStore = ResumeTicketStore()
    @Volatile var myTicket: ResumeTicket? = null
    @Volatile var lastCode: String = ""
    @Volatile var lastRoute: Route = Route.LAN

    fun channel(role: Role): SecureChannel = synchronized(this) {
        val ses = session ?: error("not connected")
        ch ?: SecureChannel(ses.io, ses.keys.key, role).also { ch = it }
    }
}

data class HostUi(
    val running: Boolean = false, val step: String = "", val qr: Bitmap? = null,
    val info: HostInfo? = null, val port: Int = 0, val code: String = "",
    val checkCode: String? = null, val approval: CompletableDeferred<Boolean>? = null,
    val paired: Boolean = false, val note: String? = null, val error: String? = null,
    /** Mobile-data warning waiting for the user's decision. */
    val meteredWarning: String? = null,
    /** Plain-language tip when the link is slow (2.4 GHz Wi-Fi, hotspot, mobile data). */
    val slowHint: String? = null,
)

data class JoinUi(
    val busy: Boolean = false, val step: String = "", val checkCode: String? = null,
    val paired: Boolean = false, val error: String? = null, val note: String? = null,
)

class NearbyViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app
    private val db = AppDatabase.get(app)
    private val gate = PairingGate(db.pairingCodes())
    private val settings = SettingsStore(app)
    private val nsd = Nsd(app)
    private val exporter = AndroidExporter(app)

    val host = MutableStateFlow(HostUi())
    val join = MutableStateFlow(JoinUi())

    private var hostJob: Job? = null
    private var joinJob: Job? = null
    private var nearbyHost: NearbyHost? = null
    private var server: NearbyServer? = null
    private var nearbyJoin: NearbyJoin? = null

    // ---------------- sender ----------------
    fun startHosting() {
        if (hostJob?.isActive == true) return
        hostJob = viewModelScope.launch {
            host.value = HostUi(running = true, step = "Starting…")
            try {
                val code = PairingCode.generate()
                gate.issue(code, settings.flow.first().codeExpiryMinutes)
                val h = NearbyHost(ctx).also { nearbyHost = it }
                val info = h.start { s -> host.update { it.copy(step = s) } }
                val srv = NearbyServer(code, gate).also { server = it }
                nsd.advertise(PairingCode.rendezvousId(code), srv.port)
                val qr = QrPayload(info.kind, info.ssid, info.pass, info.ips, srv.port, code)
                host.update {
                    it.copy(step = "Waiting for the other phone…", info = info, port = srv.port, code = code, qr = qrBitmap(qr.encode()))
                }
                val session = srv.run { e ->
                    when (e) {
                        is NearbyServer.Event.AwaitingApproval ->
                            host.update { it.copy(checkCode = e.checkCode, approval = e.decision, step = "A device wants to connect") }
                        is NearbyServer.Event.Failed -> host.update { it.copy(note = e.reason, checkCode = null, approval = null) }
                    }
                }
                if (session != null) {
                    ActiveSession.session = session
                    ActiveSession.lastCode = code; ActiveSession.lastRoute = info.kind.let { Route.valueOf(it.name) }
                    ResumeTicket.from(session.keys.key).let { ActiveSession.myTicket = it; ActiveSession.ticketStore.issue(it) }
                    host.update { it.copy(paired = true, approval = null, step = "Connected and verified", note = null) }
                    nsd.stopAdvertising()
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                host.update { it.copy(running = false, error = e.message ?: "Something went wrong.") }
                teardownHost()
            }
        }
    }

    fun decide(ok: Boolean) { host.value.approval?.complete(ok); host.update { it.copy(approval = null) } }

    fun stopHosting() {
        hostJob?.cancel(); sendJob?.cancel(); resumeJob?.cancel(); ActiveSession.myTicket = null; teardownHost()
        ActiveSession.session?.close(); ActiveSession.session = null
        host.value = HostUi()
    }

    private fun teardownHost() {
        nsd.stopAdvertising(); server?.close(); server = null
        nearbyHost?.stop(); nearbyHost = null
    }

    // ---------------- sending over the approved link ----------------
    private var sendJob: Job? = null

    private val device = AndroidDeviceState(ctx) { lowEndNow }
    @Volatile private var lowEndNow = false
    private val outgoing = Outgoing(ctx, db, device)

    /** User said "send anyway" on the mobile-data warning. */
    fun confirmMetered() { host.update { it.copy(meteredWarning = null) }; sendQueued(confirmedMetered = true) }
    fun dismissMetered() = host.update { it.copy(meteredWarning = null) }

    /**
     * Sends every queued, already-hashed file over the encrypted link. A dropped link resumes later, never from zero.
     * Per file: compression plan (zstd / lossless JPEG XL / as-is), several chunks in flight tuned to the kind of link,
     * and an honest report afterwards (real MB/s, bytes saved, link type).
     */
    fun sendQueued(confirmedMetered: Boolean = false) {
        val session = ActiveSession.session ?: return
        if (sendJob?.isActive == true) return
        TransferService.acquire(ctx, "Sending…")
        sendJob = AppScope.launch {            // not viewModelScope: closing the screen must not cancel a send
            val t = db.transfers(); val engine = ResumeEngine(db.chunks())
            val s = settings.flow.first(); lowEndNow = s.lowEndMode
            val sender = TransferSender(ActiveSession.channel(Role.SENDER), engine)
            val route = host.value.info?.kind?.let { Route.valueOf(it.name) } ?: Route.LAN
            val link = LinkDetector.detect(ctx, route)
            val profile = link.profile
            val queue = t.observeActive().first()
                .filter { it.direction == Direction.SEND && it.status == TransferStatus.QUEUED && it.fileSha256 != null }
                .sortedWith(compareByDescending<TransferEntity> { it.priority }.thenBy { it.createdAt })
            if (queue.isEmpty()) { host.update { it.copy(note = "Nothing queued. Pick files first (they must finish \"Verifying\").") }; return@launch }
            val netState = com.bigsend.app.nearby.AndroidCaps.netState(ctx, localDirect = route == Route.WIFI_DIRECT || route == Route.HOTSPOT)
                .let { n -> if (link.metered && !n.metered) n.copy(metered = true) else n }
            val totalEst = queue.sumOf { if (it.estWireBytes > 0) it.estWireBytes else it.fileSize }
            when (val d = com.bigsend.app.net.NetPolicy.decide(netState, totalEst, s.wifiOnly, s.askBeforeMobile, s.dataSaver, confirmedMetered, ::formatBytes)) {
                is com.bigsend.app.net.NetDecision.Block -> { host.update { it.copy(note = d.message) }; return@launch }
                is com.bigsend.app.net.NetDecision.Ask -> {
                    host.update { it.copy(meteredWarning = d.message + " (${formatBytes(queue.sumOf { q -> q.fileSize })} before compression)") }; return@launch
                }
                com.bigsend.app.net.NetDecision.Go -> {}
            }
            val guard = PowerGuard.decide(device)
            if (guard is PowerDecision.Pause) {
                host.update { it.copy(note = guard.reason) }
                queue.forEach { q -> t.setStatus(q.id, TransferStatus.PAUSED, guard.reason, System.currentTimeMillis()) }
                kotlinx.coroutines.delay(guard.retryAfterMs)                        // automatic resume: look again after the pause
                queue.forEach { q -> if (t.get(q.id)?.status == TransferStatus.PAUSED) t.setStatus(q.id, TransferStatus.QUEUED, null, System.currentTimeMillis()) }
                viewModelScope.launch { sendJob = null; sendQueued(confirmedMetered) }
                return@launch
            }
            val cap = (guard as? PowerDecision.Throttle)?.maxWindow ?: 8
            if (guard is PowerDecision.Throttle) host.update { it.copy(note = guard.reason) }
            val start = (if (s.inFlight in 1..8) s.inFlight else profile.window).coerceAtMost(cap)
            val tuning = SendTuning(initialWindow = start, maxWindow = cap, adaptive = s.adaptive, recordSize = profile.recordSize)
            val speedEst = LinkEstimate(s.speedFor(link.type.name) ?: profile.typicalMBps)
            host.update { it.copy(slowHint = profile.hint) }
            try {
                for (f in queue) {
                    host.update { it.copy(note = "Preparing ${f.fileName}…") }
                    t.setStatus(f.id, TransferStatus.TRANSFERRING, null, System.currentTimeMillis())
                    engine.recoverAfterCrash(f.id)
                    var plan = outgoing.plan(f, s.compressionAuto, speedEst.mbps, tuning, s.lowEndMode)
                    host.update { it.copy(note = "Sending ${f.fileName}… (${plan.note})") }
                    var lastWrite = 0L
                    // After the last chunk: show that the DATA is delivered and the receiver is finishing (not a frozen 100%).
                    val onPhase = { p: SendPhase, pct: Int ->
                        viewModelScope.launch { t.setPhase(f.id, TransferStatus.DELIVERED, pct, System.currentTimeMillis()) }
                        host.update { h -> h.copy(note = "${f.fileName}: all data delivered. " + when (p) {
                            SendPhase.DELIVERED -> "The other phone is finishing the file…"
                            SendPhase.RECEIVED -> "The other phone has everything and is starting to verify…"
                            SendPhase.VERIFYING -> "The other phone is verifying" + (if (pct >= 0) " ($pct%)…" else "…")
                            SendPhase.RESTORING -> "The other phone is restoring the photo…" }) }
                    }
                    val progress = { done: Long ->
                        val now = System.currentTimeMillis()
                        if (now - lastWrite > 400 || done == f.fileSize) {
                            lastWrite = now
                            viewModelScope.launch { t.setProgress(f.id, done, now) }
                            TransferService.update("Sending ${f.fileName}", done, f.fileSize)
                            host.update { h -> h.copy(note = "Sending ${f.fileName}: ${formatBytes(done)} of ${formatBytes(f.fileSize)}" +
                                (sender.controller?.let { c -> " · ${"%.1f".format(c.throughputBps / 1e6)} MB/s, ${c.window} in flight" } ?: "")) }
                        }
                    }
                    try {
                        var attempt = 0
                        while (true) {
                            val (src, closer) = plan.open()
                            try {
                                try { sender.send(plan.offer, src, plan.compression, speedEst, tuning, onPhase, progress); break }
                                catch (e: TransferRejectedException) {
                                    if (!e.retryUncompressed || attempt++ > 0) throw e
                                    // the receiver can't unpack JPEG XL: go back to the original file and send that
                                    closer.close(); outgoing.restoreOriginal(t.get(f.id)!!, s.lowEndMode)
                                    plan = outgoing.plan(t.get(f.id)!!, s.compressionAuto, speedEst.mbps, tuning, s.lowEndMode, allowJxl = false)
                                }
                            } finally { runCatching { closer.close() } }
                        }
                        val st = sender.lastStats
                        val wire = st?.wireBytes ?: f.fileSize
                        val secs = st?.seconds ?: 0.0
                        val wireMBps = if (secs > 0) wire / 1e6 / secs else 0.0
                        val saved = (f.fileSize - wire).coerceAtLeast(0)
                        val note = buildString {
                            append(plan.note).append(". Sent ${formatBytes(wire)} for ${formatBytes(f.fileSize)}")
                            if (saved > 0) append(" (saved ${formatBytes(saved)})")
                            if (wireMBps > 0) append(" · %.1f MB/s over %s".format(wireMBps, link.type.label))
                            if (st != null && st.resentChunks > 0) append(" · ${st.resentChunks} chunk(s) re-sent")
                            if (st != null) append(" · finish took %.1f s".format(st.tailMs / 1000.0))
                        }
                        t.markDone(f.id, route, wire, null, System.currentTimeMillis())
                        val onMobile = link.metered || link.type == LinkType.MOBILE
                        t.setReport(f.id, note, link.type.name, wireMBps, if (onMobile) 0 else wire, if (onMobile) wire else 0, System.currentTimeMillis())
                        if (st != null && wire >= 8L * 1024 * 1024 && secs > 1.0) settings.update { it.withSpeed(link.type.name, wireMBps) }
                        outgoing.forgetPayload(f.id)
                    } catch (e: TransferRejectedException) {
                        t.setStatus(f.id, TransferStatus.FAILED, e.message, System.currentTimeMillis())
                    }
                }
                sender.bye()
                host.update { it.copy(note = "All files sent.") }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val why = "${e.javaClass.simpleName}: ${e.message}"
                queue.forEach { q ->
                    if (t.get(q.id)?.status in listOf(TransferStatus.TRANSFERRING, TransferStatus.DELIVERED))
                        t.setStatus(q.id, TransferStatus.WAITING_FOR_SIGNAL, "The link dropped ($why). Reconnecting by itself for a few minutes; your progress is kept.", System.currentTimeMillis())
                }
                host.update { it.copy(note = "The link dropped. BigSend will reconnect by itself for a few minutes, or pair again: it continues where it stopped.", paired = false, running = false) }
                listenForResume()
            }
        }
        sendJob?.invokeOnCompletion { TransferService.release(ctx) }
    }

    /** Sender side after a drop: wait a few minutes for the same receiver to come back with its ticket (the user still approves). */
    private var resumeJob: Job? = null
    private fun listenForResume() {
        val tk = ActiveSession.myTicket ?: return
        ActiveSession.ticketStore.linkDropped(tk)
        resumeJob?.cancel()
        TransferService.acquire(ctx, "Waiting for the other phone to reconnect…")
        resumeJob = AppScope.launch {
            val rs = ResumeServer(ActiveSession.ticketStore)
            try {
                nsd.advertise(PairingCode.rendezvousId(ActiveSession.lastCode), rs.port)
                val r = kotlinx.coroutines.withTimeoutOrNull(RESUME_WINDOW_MS) {
                    rs.run { e ->
                        when (e) {
                            is NearbyServer.Event.AwaitingApproval -> host.update { it.copy(checkCode = e.checkCode, approval = e.decision, step = "The other phone wants to continue") }
                            is NearbyServer.Event.Failed -> host.update { it.copy(note = e.reason, checkCode = null, approval = null) }
                        }
                    }
                }
                if (r != null) {
                    val (session, next) = r
                    ActiveSession.session = session; ActiveSession.myTicket = next; ActiveSession.ticketStore.issue(next)
                    host.update { it.copy(paired = true, approval = null, checkCode = null, step = "Reconnected and verified", note = "Reconnected. Continuing where it stopped.") }
                    val t = db.transfers()
                    t.observeActive().first().filter { it.direction == Direction.SEND && it.status == TransferStatus.WAITING_FOR_SIGNAL }
                        .forEach { t.setStatus(it.id, TransferStatus.QUEUED, null, System.currentTimeMillis()) }
                    sendJob = null; sendQueued(confirmedMetered = true)
                } else host.update { it.copy(note = "The other phone did not reconnect in time. Pair again to continue; your progress is kept.") }
            } finally { nsd.stopAdvertising(); rs.close(); TransferService.release(ctx) }
        }
    }

    // ---------------- benchmark ----------------
    data class BenchUi(val running: Boolean = false, val progress: String = "", val result: String? = null)
    val bench = MutableStateFlow(BenchUi())

    /**
     * Sends a random (incompressible) test file twice over the connected link: once with ONE chunk in flight (the
     * baseline), once with the adaptive pipeline. Reports MB/s, CPU time, battery drop and temperature into a local
     * text file the user can share. The receiver deletes the test file after checking it. Ends the session.
     */
    fun runBenchmark(sizeMb: Int = 64) {
        if (ActiveSession.session == null) return
        if (sendJob?.isActive == true) return
        sendJob = viewModelScope.launch {
            bench.value = BenchUi(true, "Preparing a $sizeMb MB test file…")
            val t = db.transfers(); val engine = ResumeEngine(db.chunks())
            try {
                val sender = TransferSender(ActiveSession.channel(Role.SENDER), engine)
                val route = host.value.info?.kind?.let { Route.valueOf(it.name) } ?: Route.LAN
                val link = LinkDetector.detect(ctx, route); val profile = link.profile
                val size = sizeMb.toLong() * 1024 * 1024
                val dir = java.io.File(ctx.cacheDir, "bench").also { it.mkdirs() }
                val src = java.io.File(dir, "bigsend-benchmark-src.bin")
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    java.io.FileOutputStream(src).buffered(1 shl 16).use { o ->
                        val r = java.util.Random(System.nanoTime()); val b = ByteArray(1 shl 16); var left = size
                        while (left > 0) { r.nextBytes(b); val n = minOf(left, b.size.toLong()).toInt(); o.write(b, 0, n); left -= n }
                    }
                }
                val cs = com.bigsend.app.engine.ChunkPlanner.chunkSizeFor(size, com.bigsend.app.engine.NetClass.NORMAL, false)
                val report = StringBuilder(BenchReport.header(ctx, "${link.type.label}" +
                    (if (link.wifiMhz > 0) " (${link.wifiMhz} MHz, phone says ${link.linkMbps} Mbit/s)" else "") + (if (link.metered) ", metered" else "")))
                report.append("\nTest file: $sizeMb MB random data (not compressible), chunk ${cs / (1024 * 1024)} MB, record ${profile.recordSize / 1024} KB, encrypted end to end\n")
                val rounds = listOf("1 in flight (baseline)" to SendTuning.baseline(profile.recordSize),
                    "Adaptive (start ${profile.window}, range 1-8)" to SendTuning(profile.window, 1, 8, true, profile.recordSize))
                val mbps = mutableListOf<Double>()
                for ((label, tuning) in rounds) {
                    bench.update { it.copy(progress = "Running: $label…") }
                    val id = java.util.UUID.randomUUID().toString(); val now = System.currentTimeMillis()
                    val name = "bigsend-benchmark-${id.take(8)}.bin"
                    t.upsert(TransferEntity(id = id, direction = Direction.SEND, fileName = name, fileUri = android.net.Uri.fromFile(src).toString(),
                        mimeType = null, fileSize = size, chunkSize = cs, totalChunks = com.bigsend.app.engine.ChunkPlanner.chunkCount(size, cs),
                        status = TransferStatus.TRANSFERRING, route = route, createdAt = now, updatedAt = now))
                    val h = src.inputStream().use { engine.prepare(id, it, cs) }
                    t.setFileHash(id, h.hex, com.bigsend.app.engine.StreamHasher.ALGO, now)
                    val offer = FileOffer(id, name, size, cs, h.hex, db.chunks().all(id).map { it.sha256!! }, recordSize = tuning.recordSize)
                    val cpu0 = android.os.Process.getElapsedCpuTime(); val bat0 = device.batteryPercent(); val temp0 = device.batteryTempC()
                    val raf = java.io.RandomAccessFile(src, "r")
                    try {
                        raf.use { sender.send(offer, FileChannelReader(it.channel), null, null, tuning) { done ->
                            bench.update { b -> b.copy(progress = "Running: $label… ${formatBytes(done)} of ${formatBytes(size)}") } } }
                    } finally { runCatching { raf.close() } }
                    val st = sender.lastStats!!
                    val cpuMs = android.os.Process.getElapsedCpuTime() - cpu0
                    val rate = size / 1e6 / st.seconds; mbps += rate
                    t.markDone(id, route, st.wireBytes, null, System.currentTimeMillis())
                    t.setReport(id, "Speed test: %.1f MB/s (%s)".format(rate, label), link.type.name, rate, 0, 0, System.currentTimeMillis())
                    report.append("\n$label\n  time %.1f s  ·  %.1f MB/s (file bytes)  ·  %.1f MB/s on the wire\n".format(st.seconds, rate, st.wireMBps))
                    report.append("  end of transfer: ${st.tailMs} ms from the last acknowledged chunk to done; ${st.remote?.summary() ?: "receiver timings not available"}\n")
                    report.append("  chunks in flight: peak ${st.maxWindow}, at end ${st.finalWindow}  ·  chunks re-sent ${st.resentChunks}  ·  errors ${st.errors}\n")
                    report.append("  CPU time used by BigSend: $cpuMs ms (%.0f%% of one core)  ·  battery %d%% -> %d%%  ·  temperature %s -> %s\n".format(
                        cpuMs * 100.0 / (st.seconds * 1000), bat0, device.batteryPercent(),
                        temp0?.let { "%.1f C".format(it) } ?: "n/a", device.batteryTempC()?.let { "%.1f C".format(it) } ?: "n/a"))
                }
                if (mbps.size == 2 && mbps[0] > 0) report.append("\nAdaptive vs baseline: x%.2f\n".format(mbps[1] / mbps[0]))
                report.append("Note: one run each, so treat small differences as noise; battery % moves in 1% steps; the real limit is the slowest link between the two phones.\n")
                sender.bye(); src.delete()
                BenchReport.append(ctx, report.toString())
                bench.value = BenchUi(false, "", report.toString())
                ActiveSession.session?.close(); ActiveSession.session = null
                host.update { it.copy(paired = false, running = false, note = "Speed test finished. Connect again to send files.") }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                bench.value = BenchUi(false, "", "Speed test stopped: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    fun clearBench() { bench.value = BenchUi() }

    // ---------------- receiving over the approved link ----------------
    private fun startReceiving(route: Route) {
        val session = ActiveSession.session ?: return
        val dir = ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
        val t = db.transfers()
        val rh = object : ReceiverHost {
            override val dir = dir
            @Volatile var target = SaveTarget.DOWNLOADS
            override val spaceFactor: Double get() = SavePlanner.spaceFactor(target)
            override val recompressor: com.bigsend.app.compress.JpegRecompressor? get() = if (JxlNative.available) JxlNative else null
            override suspend fun onOffer(o: FileOffer) {
                target = runCatching { SaveTarget.valueOf(settings.flow.first().saveTarget) }.getOrDefault(SaveTarget.DOWNLOADS)
                val now = System.currentTimeMillis()
                if (t.get(o.transferId) == null) t.upsert(TransferEntity(
                    id = o.transferId, direction = Direction.RECEIVE, fileName = Validate.relativePath(o.name)?.joinToString("/") ?: Validate.fileName(o.name), fileUri = null, mimeType = null,
                    fileSize = o.size, fileSha256 = o.fileSha256, chunkSize = o.chunkSize, totalChunks = o.chunkHashes.size,
                    status = TransferStatus.TRANSFERRING, route = route, createdAt = now, updatedAt = now))
                else t.setStatus(o.transferId, TransferStatus.TRANSFERRING, null, now)
                join.update { it.copy(note = "Receiving ${Validate.fileName(o.name)}…") }
            }
            override suspend fun onProgress(id: String, done: Long) {
                t.setProgress(id, done, System.currentTimeMillis())
                join.update { it.copy(note = "Received ${formatBytes(done)}") }
            }
            override suspend fun onComplete(id: String, file: java.io.File) {
                t.markDone(id, route, file.length(), file.absolutePath, System.currentTimeMillis())
                if (file.name.startsWith("bigsend-benchmark")) {            // test files from the benchmark never pile up on the phone
                    file.delete(); t.setPlan(id, "NONE", 0, "Speed-test file: checked, then deleted", System.currentTimeMillis())
                    join.update { it.copy(note = "Speed test received and checked (test file deleted).") }
                    return
                }
                // Move the finished file to where the user wants it (Downloads, Gallery, a chosen folder or BigSend's folder).
                val row = t.get(id); val st = settings.flow.first()
                val rel = Validate.relativePath(row?.fileName ?: file.name) ?: listOf(Validate.fileName(file.name))
                val saved = try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { exporter.export(file, rel, row?.mimeType, target, st.saveFolderUri.ifEmpty { null }) }
                } catch (e: LowSpaceException) {
                    join.update { it.copy(note = "Not enough free space to copy ${file.name} to your chosen place. It is kept in BigSend's own folder; free some space and tap it to move it.") }; null
                } catch (e: Exception) {
                    join.update { it.copy(note = "Couldn't save ${file.name} to your chosen place (${e.message}). It is kept in BigSend's own folder.") }; null
                }
                if (saved != null) {
                    t.markDone(id, route, file.length(), saved.uri, System.currentTimeMillis())
                    join.update { it.copy(note = "Saved ${saved.displayName} in ${saved.where}" + (saved.note?.let { n -> ". $n" } ?: "")) }
                } else join.update { it.copy(note = it.note ?: "Saved ${file.name} in ${dir.absolutePath}") }
                if (st.deepVerify) viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    // Optional extra check, after "done": read the SAVED file back and compare with the original hash.
                    val want = t.get(id)?.fileSha256
                    val got = (if (saved != null && saved.uri.startsWith("content:")) ctx.contentResolver.openInputStream(android.net.Uri.parse(saved.uri))!! else java.io.File(saved?.uri ?: file.absolutePath).inputStream()).buffered(1 shl 16).use { s ->
                        val md = java.security.MessageDigest.getInstance("SHA-256"); val b = ByteArray(1 shl 16)
                        while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) }
                        md.digest().joinToString("") { "%02x".format(it) } }
                    if (want != null && !got.equals(want, ignoreCase = true)) {
                        if (saved != null && saved.uri.startsWith("content:")) runCatching { ctx.contentResolver.delete(android.net.Uri.parse(saved.uri), null, null) } else java.io.File(saved?.uri ?: file.absolutePath).delete()
                        t.setStatus(id, TransferStatus.FAILED, "The deep check found that the saved file differs from the original, so it was removed. Ask the sender to send it again.", System.currentTimeMillis())
                    } else t.setNote(id, (t.get(id)?.compressionNote?.plus(" · ") ?: "") + "Deep check passed", System.currentTimeMillis())
                }
            }
            override suspend fun onPhase(id: String, phase: ReceivePhase, pct: Int) {
                val st = when (phase) { ReceivePhase.RECEIVED -> TransferStatus.RECEIVED; ReceivePhase.VERIFYING -> TransferStatus.VERIFYING; ReceivePhase.RESTORING -> TransferStatus.RESTORING }
                t.setPhase(id, st, pct, System.currentTimeMillis())
                join.update { it.copy(note = when (phase) {
                    ReceivePhase.RECEIVED -> "All data received. Checking the file…"
                    ReceivePhase.VERIFYING -> "Verifying the file" + (if (pct >= 0) " ($pct%)…" else "…")
                    ReceivePhase.RESTORING -> "Restoring the photo to its original bytes…" }) }
            }
            override suspend fun onTimings(id: String, tm: AssembleTimings) {
                val line = "End of transfer: ${tm.summary()}"
                t.setNote(id, line, System.currentTimeMillis())
                BenchReport.append(ctx, "[receive] ${t.get(id)?.fileName ?: id}: $line")      // local file only; shared by hand if at all
            }
            override suspend fun onFailed(id: String, message: String) {
                t.setStatus(id, TransferStatus.FAILED, message, System.currentTimeMillis())
            }
        }
        TransferService.acquire(ctx, "Receiving…")
        recvJob = AppScope.launch {              // not viewModelScope: closing the screen must not cancel a receive
            try {
                TransferReceiver(ActiveSession.channel(Role.RECEIVER), db.chunks(), rh).run()
                join.update { it.copy(note = "All files received.") }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                join.update { it.copy(paired = false, note = "The link dropped. BigSend will try to reconnect by itself for a few minutes; your progress is kept. (${e.javaClass.simpleName})") }
                armReceiverResume()
            }
        }
        recvJob?.invokeOnCompletion { TransferService.release(ctx) }
    }

    /** Receiver side after a drop: WorkManager retries with backoff; each try uses the single-use ticket and the sender must approve again. */
    private fun armReceiverResume() {
        if (ActiveSession.myTicket == null) return
        ResumeCoordinator.pending = PendingResume(ActiveSession.lastCode, System.currentTimeMillis() + RESUME_WINDOW_MS)
        ResumeCoordinator.onTry = { resumeAsReceiver() }
        viewModelScope.launch { ResumeCoordinator.schedule(ctx, settings.flow.first().wifiOnly) }
    }

    private suspend fun resumeAsReceiver(): Boolean {
        val tk = ActiveSession.myTicket ?: return false
        val found = nsd.find(PairingCode.rendezvousId(ActiveSession.lastCode), 8_000) ?: return false
        return try {
            val (session, next) = ResumeClient().connect(tk, listOf(found.first), found.second) { check ->
                join.update { it.copy(checkCode = check, step = "Waiting for the sender to approve…") }
            }
            ActiveSession.session = session; ActiveSession.myTicket = next
            join.update { it.copy(busy = false, paired = true, checkCode = null, step = "Reconnected and verified", note = "Reconnected. Waiting for the sender to continue…") }
            startReceiving(ActiveSession.lastRoute); true
        } catch (e: DeniedException) {
            join.update { it.copy(error = "The sender declined to continue. Ask them to send again."); }; true     // stop retrying
        } catch (e: Exception) { false }
    }
    private var recvJob: Job? = null

    // ---------------- receiver ----------------
    /** [text] is a scanned QR or a typed code. [manualAddress] is optional "ip:port" if discovery can't find the sender. */
    fun joinWith(text: String, manualAddress: String = "") {
        if (joinJob?.isActive == true) return
        joinJob = viewModelScope.launch {
            join.value = JoinUi(busy = true, step = "Starting…")
            try {
                val nj = NearbyJoin(ctx).also { nearbyJoin = it }
                val payload = QrPayload.decode(text)
                val code: String
                val target: JoinTarget
                if (payload != null) {
                    code = payload.code
                    target = nj.join(payload) { s -> join.update { it.copy(step = s) } }
                } else {
                    code = PairingCode.normalize(text) ?: error("That code doesn't look right. It has 10 letters and digits, like K7QM-3XR9TP.")
                    join.update { it.copy(step = "Looking for the sender on this network…") }
                    val manual = manualAddress.trim().takeIf { it.isNotEmpty() }?.let {
                        val host = it.substringBeforeLast(':'); val port = it.substringAfterLast(':', "").toIntOrNull()
                        if (port == null || port !in 1..65535 || host.isEmpty()) error("Type the address like 192.168.49.1:40123.")
                        host to port
                    }
                    val found = manual ?: nsd.find(PairingCode.rendezvousId(code))
                        ?: error("Couldn't find the sender. Join the same Wi-Fi as the sender, or type the address shown on their screen.")
                    target = JoinTarget(listOf(found.first), found.second, javax.net.SocketFactory.getDefault())
                }
                join.update { it.copy(step = "Verifying the connection…") }
                val session = NearbyClient(code, target.factory).connect(target.hosts, target.port) { check ->
                    join.update { it.copy(checkCode = check, step = "Waiting for the sender to approve…") }
                }
                ActiveSession.session = session
                ActiveSession.lastCode = code; ActiveSession.myTicket = ResumeTicket.from(session.keys.key)
                ActiveSession.lastRoute = payload?.kind?.let { Route.valueOf(it.name) } ?: Route.LAN
                join.update { it.copy(busy = false, paired = true, step = "Connected and verified", note = "Waiting for the sender to start…") }
                startReceiving(payload?.kind?.let { Route.valueOf(it.name) } ?: Route.LAN)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                nearbyJoin?.leave()
                join.update { it.copy(busy = false, error = e.message ?: "Couldn't connect.", checkCode = null) }
            }
        }
    }

    fun leave() {
        joinJob?.cancel(); recvJob?.cancel(); nearbyJoin?.leave(); ResumeCoordinator.cancel(ctx); ActiveSession.myTicket = null
        ActiveSession.session?.close(); ActiveSession.session = null
        join.value = JoinUi()
    }

    override fun onCleared() { teardownHost(); nearbyJoin?.leave() }

    private fun qrBitmap(text: String, size: Int = 640): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size) { if (m[it % size, it / size]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }
}
