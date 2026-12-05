package com.bigsend.app.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bigsend.app.data.*
import com.bigsend.app.engine.*
import com.bigsend.app.net.LinkInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

/** Phase 1: only stores queue rows. The engine that moves bytes arrives in phase 2+. */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val db = AppDatabase.get(app)
    private val store = SettingsStore(app)
    private val resume = ResumeEngine(db.chunks())
    private val device = AndroidDeviceState(app) { settings.value.lowEndMode }
    private val outgoing = Outgoing(app, db, device)

    /** The connection this phone is on right now (updated when the Send screen opens). Estimates use it. */
    val link = MutableStateFlow(LinkDetector.detect(app))
    val selfTest = MutableStateFlow<String?>(null)
    val selfTestRunning = MutableStateFlow(false)
    fun runSelfTest() = viewModelScope.launch {
        selfTestRunning.value = true
        val r = SelfTest.run(getApplication())
        BenchReport.append(getApplication(), BenchReport.header(getApplication(), "self-test (no network)") + "\n" + r)
        selfTest.value = r; selfTestRunning.value = false
    }
    fun shareReport() = BenchReport.shareIntent(getApplication())
    fun reportText() = BenchReport.read(getApplication())
    fun clearReport() = BenchReport.clear(getApplication())

    fun refreshLink() { link.value = LinkDetector.detect(getApplication()) }

    val settings = store.flow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings())
    val active = db.transfers().observeActive().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val history = db.transfers().observeHistory().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val mobileBytes = db.transfers().observeMobileBytes().stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    val wifiBytes = db.transfers().observeWifiBytes().stateIn(viewModelScope, SharingStarted.Eagerly, 0L)

    fun updateSettings(block: (Settings) -> Settings) = viewModelScope.launch { store.update(block) }

    fun enqueue(uris: List<Uri>) = viewModelScope.launch { uris.forEach { addOne(it, null) } }

    /** Result of the last folder pick, in plain words ("Added 120 files. Skipped 2 (unreadable names)."). */
    val folderNote = MutableStateFlow<String?>(null)

    /** Folder transfer: every file inside the picked folder is queued with its relative path, so the other phone rebuilds the same structure. */
    fun enqueueFolder(tree: Uri) = viewModelScope.launch {
        val files = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { scanFolder(tree) }
        files.found.forEach { (uri, rel) -> addOne(uri, rel) }
        folderNote.value = buildString {
            append("Added ${files.found.size} file(s) from the folder.")
            if (files.skipped > 0) append(" Skipped ${files.skipped} (empty folders, unreadable names, or too many files).")
            if (files.truncated) append(" Only the first $MAX_FOLDER_FILES files were added; send the rest as a second folder.")
        }
    }

    private class Scan(val found: List<Pair<Uri, String>>, val skipped: Int, val truncated: Boolean)

    /** Walks a folder picked with the system folder picker (depth and count are capped; names that are not safe are skipped). */
    private fun scanFolder(tree: Uri): Scan {
        val cr = getApplication<Application>().contentResolver
        val out = ArrayList<Pair<Uri, String>>(); var skipped = 0; var truncated = false
        fun walk(docId: String, prefix: List<String>, depth: Int) {
            if (depth > com.bigsend.app.engine.Validate.MAX_DEPTH - 1) { skipped++; return }
            val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            cr.query(kids, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    if (out.size >= MAX_FOLDER_FILES) { truncated = true; return }
                    val id = c.getString(0); val name = c.getString(1) ?: continue; val mime = c.getString(2)
                    if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) { walk(id, prefix + name, depth + 1); continue }
                    val rel = (prefix + name).joinToString("/")
                    if (com.bigsend.app.engine.Validate.relativePath(rel) == null) { skipped++; continue }
                    out += android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id) to rel
                }
            }
        }
        val rootId = android.provider.DocumentsContract.getTreeDocumentId(tree)
        val rootName = tree.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "Folder"
        walk(rootId, listOf(com.bigsend.app.engine.Validate.fileName(rootName)), 0)
        return Scan(out, skipped, truncated)
    }

    private suspend fun addOne(uri: Uri, nameOverride: String?) {
        val cr = getApplication<Application>().contentResolver
        val now = System.currentTimeMillis()
        run {
            var name = "file"
            var size = 0L
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
                }
            }
            if (nameOverride != null) name = nameOverride
            val id = UUID.randomUUID().toString()
            val chunk = ChunkPlanner.chunkSizeFor(size, NetClass.NORMAL, settings.value.lowEndMode)
            db.transfers().upsert(
                TransferEntity(
                    id = id, direction = Direction.SEND,
                    fileName = name, fileUri = uri.toString(), mimeType = cr.getType(uri),
                    fileSize = size, chunkSize = chunk,
                    totalChunks = ChunkPlanner.chunkCount(size, chunk),
                    status = if (size > 0) TransferStatus.VERIFYING else TransferStatus.FAILED,
                    errorMessage = if (size > 0) null else "This file is empty or its size is unknown.",
                    createdAt = now, updatedAt = now,
                )
            )
            if (size > 0) prepare(id, uri)
        }
    }

    private companion object { const val MAX_FOLDER_FILES = 5000 }

    /** Single streaming pass: hashes every chunk and the whole file, off the main thread. */
    private fun prepare(id: String, uri: Uri) = viewModelScope.launch {
        val t = db.transfers()
        val t0 = db.transfers().get(id) ?: return@launch
        try {
            val input = getApplication<Application>().contentResolver.openInputStream(uri)
                ?: error("Can't open the file")
            val r = resume.prepare(id, input, t0.chunkSize)
            t.setFileHash(id, r.hex, StreamHasher.ALGO, System.currentTimeMillis())
            t.setStatus(id, TransferStatus.QUEUED, null, System.currentTimeMillis())
            // Estimate for the Send screen. A failure here must never stop the file from being sent.
            runCatching {
                refreshLink()
                val l = link.value
                val mbps = settings.value.speedFor(l.type.name) ?: l.profile.typicalMBps
                val row = t.get(id)!!
                val p = outgoing.estimate(row, settings.value.compressionAuto, mbps)
                t.setPlan(id, p.mode.name, p.estWire, p.note, System.currentTimeMillis())
            }
        } catch (e: Exception) {
            t.setStatus(id, TransferStatus.FAILED, "Couldn't read the file: ${e.message}", System.currentTimeMillis())
        }
    }

    fun cancel(id: String) = viewModelScope.launch {
        outgoing.forgetPayload(id)
        db.transfers().setStatus(id, TransferStatus.CANCELLED, null, System.currentTimeMillis())
    }

    /** Re-queue a failed/cancelled item. Phase 2 makes this resume from saved chunks, never from zero. */
    fun retry(id: String) = viewModelScope.launch {
        db.transfers().setStatus(id, TransferStatus.QUEUED, null, System.currentTimeMillis())
    }

    fun setPriority(id: String, p: Int) = viewModelScope.launch { db.transfers().setPriority(id, p) }
    fun clearHistory() = viewModelScope.launch { db.transfers().clearHistory() }
}
