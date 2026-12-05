package com.bigsend.app.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/** Where received files are saved. */
enum class SaveTarget {
    /** Public "Download/BigSend" (Android 10+ through MediaStore, no permission). Older phones fall back to [APP]. */
    DOWNLOADS,
    /** Photos and videos go to Pictures/BigSend or Movies/BigSend so the Gallery shows them; other files go to Downloads. */
    GALLERY,
    /** A folder the user picked with the system folder picker (stays valid until the user removes it). */
    FOLDER,
    /** BigSend's own folder (always works, but the file manager may hide it and it is removed on uninstall). */
    APP
}

/** What actually happened to one file, in words a person can read. */
/** [where] is for people (a folder path), [uri] is for programs (content:// URI or file path) and is what "open", deep check and history use. */
class SaveResult(val where: String, val displayName: String, val note: String? = null, val uri: String = where)

/** Pure decisions, so they are unit-testable without a phone. */
object SavePlanner {
    enum class Kind { IMAGE, VIDEO, OTHER }
    fun kindOf(mime: String?, name: String): Kind {
        val m = (mime ?: guessMime(name)) ?: return Kind.OTHER
        return when { m.startsWith("image/") -> Kind.IMAGE; m.startsWith("video/") -> Kind.VIDEO; else -> Kind.OTHER }
    }
    fun guessMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"; "heic" -> "image/heic"; "avif" -> "image/avif"
        "mp4", "m4v" -> "video/mp4"; "mkv" -> "video/x-matroska"; "mov" -> "video/quicktime"; "3gp" -> "video/3gpp"; "webm" -> "video/webm"
        "pdf" -> "application/pdf"; "zip" -> "application/zip"; "txt" -> "text/plain"
        else -> null
    }

    /** The real target for this file: the chosen one, or the nearest that works, with a reason when it differs. */
    fun resolve(wanted: SaveTarget, sdk: Int, folderGranted: Boolean, kind: Kind): Pair<SaveTarget, String?> = when {
        wanted == SaveTarget.FOLDER && !folderGranted -> resolve(SaveTarget.DOWNLOADS, sdk, false, kind).let { it.first to "The folder you chose is no longer available, so the file was saved in Downloads." }
        sdk < 29 && wanted != SaveTarget.APP && wanted != SaveTarget.FOLDER -> SaveTarget.APP to "This Android version needs a storage permission for public folders, so the file was saved in BigSend's own folder."
        wanted == SaveTarget.GALLERY && kind == Kind.OTHER -> SaveTarget.DOWNLOADS to null           // not a photo or video: Downloads
        else -> wanted to null
    }

    /** "a.txt", "a (1).txt", ... skipping names for which [exists] is true. Gives up after 10000 and appends a time stamp. */
    fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        for (i in 1..10_000) { val c = "$stem ($i)$ext"; if (!exists(c)) return c }
        return "$stem (${System.currentTimeMillis()})$ext"
    }

    /** Free space needed on the receiving volume: the received copy plus the exported copy (briefly both exist), plus a margin. */
    fun neededBytes(size: Long, target: SaveTarget, margin: Long = 64L * 1024 * 1024): Long = if (target == SaveTarget.APP) size + margin else 2 * size + margin
    fun spaceFactor(target: SaveTarget) = if (target == SaveTarget.APP) 1.0 else 2.0
}

class LowSpaceException(val needed: Long, val available: Long) : IOException("Not enough free space to save the file.")

/** The Android side: copies a finished file from BigSend's private folder to the chosen place, then removes the private copy. */
class AndroidExporter(private val ctx: Context) {
    private val cr get() = ctx.contentResolver

    /**
     * @param rel cleaned path segments from the sender; the last is the file name, earlier ones are sub-folders (folder transfers)
     */
    fun export(src: File, rel: List<String>, mime: String?, wanted: SaveTarget, folderUri: String?): SaveResult {
        val name = rel.last(); val dirs = rel.dropLast(1)
        val kind = SavePlanner.kindOf(mime, name)
        val granted = folderUri != null && cr.persistedUriPermissions.any { it.uri.toString() == folderUri && it.isWritePermission }
        val (target, why) = SavePlanner.resolve(wanted, Build.VERSION.SDK_INT, granted, kind)
        val free = freeSpace(target)
        if (target != SaveTarget.APP && free < src.length() + 16L * 1024 * 1024) throw LowSpaceException(src.length(), free)   // the private copy already exists, so only the export copy is needed
        val r = when (target) {
            SaveTarget.APP -> toAppFolder(src, dirs, name)
            SaveTarget.FOLDER -> toTree(src, Uri.parse(folderUri!!), dirs, name, mime)
            else -> toMediaStore(src, dirs, name, mime, kind, target)
        }
        return SaveResult(r.first, r.second, why, r.third)
    }

    fun freeSpace(target: SaveTarget): Long = runCatching {
        val dir = if (target == SaveTarget.APP) ctx.getExternalFilesDir(null) ?: ctx.filesDir else Environment.getExternalStorageDirectory()
        dir.usableSpace
    }.getOrDefault(Long.MAX_VALUE)

    private fun toAppFolder(src: File, dirs: List<String>, name: String): Triple<String, String, String> {
        val base = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
        val dir = dirs.fold(base) { d, s -> File(d, s) }.also { it.mkdirs() }
        val dest = File(dir, SavePlanner.uniqueName(name) { File(dir, it).exists() })
        require(dest.canonicalPath.startsWith(base.canonicalPath)) { "path escape" }
        if (src.canonicalPath != dest.canonicalPath) { src.copyTo(dest); src.delete() }
        return Triple(dest.absolutePath, dest.name, dest.absolutePath)
    }

    private fun toMediaStore(src: File, dirs: List<String>, name: String, mime: String?, kind: SavePlanner.Kind, target: SaveTarget): Triple<String, String, String> {
        val (collection, root) = when {
            target == SaveTarget.GALLERY && kind == SavePlanner.Kind.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
            target == SaveTarget.GALLERY && kind == SavePlanner.Kind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_DOWNLOADS
        }
        val relPath = (listOf(root, "BigSend") + dirs).joinToString("/") + "/"
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            (mime ?: SavePlanner.guessMime(name))?.let { put(MediaStore.MediaColumns.MIME_TYPE, it) }
            put(MediaStore.MediaColumns.IS_PENDING, 1)                  // invisible to other apps until the copy is complete
        }
        val uri = cr.insert(collection, v) ?: throw IOException("Couldn't create the file in $relPath")
        try {
            cr.openOutputStream(uri)!!.use { o -> src.inputStream().use { it.copyTo(o, 1 shl 20) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { cr.delete(uri, null, null) }; throw e }
        val shown = cr.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: name   // Android renames duplicates itself: "a (1).jpg"
        src.delete()
        return Triple("$relPath$shown", shown, uri.toString())
    }

    private fun toTree(src: File, tree: Uri, dirs: List<String>, name: String, mime: String?): Triple<String, String, String> {
        var parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        for (d in dirs) parent = child(parent, d, true) ?: throw IOException("Couldn't create the folder \"$d\"")
        val shown = SavePlanner.uniqueName(name) { child(parent, it, false, create = false) != null }
        val doc = DocumentsContract.createDocument(cr, parent, mime ?: SavePlanner.guessMime(name) ?: "application/octet-stream", shown) ?: throw IOException("Couldn't create the file in the chosen folder")
        try { cr.openOutputStream(doc)!!.use { o -> src.inputStream().use { it.copyTo(o, 1 shl 20) } } }
        catch (e: Exception) { runCatching { DocumentsContract.deleteDocument(cr, doc) }; throw e }
        src.delete()
        return Triple(DocumentsContract.getDocumentId(parent) + "/" + shown, shown, doc.toString())
    }

    /** Finds (or creates) a direct child of [parent] with this display name. */
    private fun child(parent: Uri, name: String, dir: Boolean, create: Boolean = true): Uri? {
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
        cr.query(kids, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(parent, c.getString(0))
        }
        return if (create && dir) DocumentsContract.createDocument(cr, parent, DocumentsContract.Document.MIME_TYPE_DIR, name) else null
    }
}
