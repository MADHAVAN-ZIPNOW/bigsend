package com.bigsend.app.cloud

import com.bigsend.app.crypto.Aead
import com.bigsend.app.crypto.AeadException
import com.bigsend.app.crypto.KeySchedule
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Phase 8, store and forward. The sender uploads END-TO-END ENCRYPTED parts to the helper's temporary storage; the receiver
 * downloads whenever they are online. The 32-byte [FileKey] travels with the share link / QR / code between the two people and
 * is never sent to the helper, so the helper (and its storage provider) only ever holds ciphertext.
 *
 * Wire format of one stored object: [8-byte random nonce part][ChaCha20-Poly1305 ciphertext+tag]. The 12-byte nonce is
 * [part index (4 bytes)][random (8 bytes)] and a fresh random part is drawn every time a part is sealed, so a resumed or
 * repeated upload never reuses a (key, nonce) pair even if the file changed in between. Associated data binds the part index,
 * the part count, the declared sizes and a purpose tag, so parts cannot be swapped, reordered, truncated or moved between files.
 * The last object is a sealed manifest: name, size, part size, SHA-256 of every part and of the whole file. The receiver
 * checks each part against the manifest as it arrives and the whole file at the end.
 */
class FileKey(val bytes: ByteArray) {
    init { require(bytes.size == 32) { "file key must be 32 bytes" } }
    fun toLink(): String = bytes.joinToString("") { "%02x".format(it) }
    companion object {
        fun random() = FileKey(ByteArray(32).also { SecureRandom().nextBytes(it) })
        fun fromLink(s: String): FileKey {
            val t = s.trim().lowercase()
            require(t.length == 64 && t.all { it in "0123456789abcdef" }) { "That share key isn't valid." }
            return FileKey(ByteArray(32) { t.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        }
    }
}

class CorruptStoredPartException(val part: Int, message: String) : IOException(message)

data class Manifest(val name: String, val size: Long, val partSize: Int, val partHashes: List<String>, val fileSha256: String)

data class UploadHandle(val id: String, val key: FileKey, val expiresAtMs: Long)

class StoreForward(private val client: HelperClient, private val random: SecureRandom = SecureRandom()) {

    companion object {
        const val DEFAULT_PART = 16 * 1024 * 1024
        private const val MAX_MANIFEST = 4 * 1024 * 1024
        fun partCount(size: Long, partSize: Int): Int = ((size + partSize - 1) / partSize).toInt()
    }

    private fun partKey(key: FileKey) = KeySchedule.derive(key.bytes, "store-part", "v1")
    private fun manifestKey(key: FileKey) = KeySchedule.derive(key.bytes, "store-manifest", "v1")

    private fun aad(tag: String, index: Int, total: Int, plainLen: Long, partSize: Int, size: Long): ByteArray =
        ByteBuffer.allocate(4 + tag.length + 4 + 4 + 8 + 4 + 8).put("BSF1".toByteArray()).put(tag.toByteArray()).putInt(index).putInt(total).putLong(plainLen).putInt(partSize).putLong(size).array()

    private fun seal(key: ByteArray, tag: String, index: Int, total: Int, plain: ByteArray, len: Int, partSize: Int, size: Long, aadLen: Long = len.toLong()): ByteArray {
        val rnd = ByteArray(8).also { random.nextBytes(it) }
        val nonce = ByteBuffer.allocate(12).putInt(index).put(rnd).array()
        val ct = Aead.seal(key, nonce, aad(tag, index, total, aadLen, partSize, size), plain, 0, len)
        return rnd + ct
    }

    private fun open(key: ByteArray, tag: String, index: Int, total: Int, plainLen: Long, partSize: Int, size: Long, blob: ByteArray): ByteArray {
        if (blob.size < 8 + Aead.TAG) throw AeadException("stored part too short")
        val nonce = ByteBuffer.allocate(12).putInt(index).put(blob, 0, 8).array()
        return Aead.open(key, nonce, aad(tag, index, total, plainLen, partSize, size), blob, 8, blob.size - 8)
    }

    private fun sha(b: ByteArray, off: Int = 0, len: Int = b.size) = MessageDigest.getInstance("SHA-256").also { it.update(b, off, len) }.digest().hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private fun encodeManifest(m: Manifest) = MiniJson.str(mapOf("name" to m.name, "size" to m.size, "partSize" to m.partSize.toLong(), "parts" to m.partHashes, "sha256" to m.fileSha256)).toByteArray()

    private fun decodeManifest(b: ByteArray): Manifest {
        val m = try { MiniJson.obj(String(b)) } catch (e: IllegalArgumentException) { throw AeadException("manifest unreadable") }
        val parts = (m["parts"] as? List<*>)?.filterIsInstance<String>() ?: throw AeadException("manifest unreadable")
        return Manifest(m["name"] as? String ?: throw AeadException("manifest unreadable"), (m["size"] as? Number)?.toLong() ?: throw AeadException("manifest unreadable"),
            (m["partSize"] as? Number)?.toInt() ?: throw AeadException("manifest unreadable"), parts, m["sha256"] as? String ?: throw AeadException("manifest unreadable"))
    }

    /**
     * Uploads [file]. Pass [resume] (the handle from an earlier, interrupted call) to continue: parts the server already
     * has are skipped, so only the missing ones are sent again. [onProgress] gets bytes of the file that are safely stored.
     */
    suspend fun upload(
        file: File, name: String = file.name, partSize: Int = DEFAULT_PART, resume: UploadHandle? = null,
        onProgress: (Long) -> Unit = {}, beforePart: (Int) -> Unit = {},
    ): UploadHandle {
        val size = file.length(); require(size > 0) { "Nothing to send: the file is empty." }
        val n = partCount(size, partSize); val total = n + 1                       // data parts + manifest
        // One pass to hash every part and the whole file (cheap compared to the upload itself).
        val hashes = ArrayList<String>(n); val whole = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { f ->
            val buf = ByteArray(minOf(partSize, 1 shl 20))
            for (i in 0 until n) {
                val len = minOf(partSize.toLong(), size - i.toLong() * partSize); val d = MessageDigest.getInstance("SHA-256"); var left = len
                f.seek(i.toLong() * partSize)
                while (left > 0) { val r = f.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (r < 0) throw IOException("The file changed while reading."); d.update(buf, 0, r); whole.update(buf, 0, r); left -= r }
                hashes += d.digest().hex()
            }
        }
        val manifest = Manifest(name, size, partSize, hashes, whole.digest().hex())
        val handle = resume ?: client.createFile(size + total.toLong() * 64, total).let { UploadHandle(it.id, FileKey.random(), it.expiresAtMs) }
        val have = runCatching { client.meta(handle.id).have }.getOrElse { if (resume != null) throw it else emptySet() }
        val pk = partKey(handle.key)
        var stored = 0L
        RandomAccessFile(file, "r").use { f ->
            for (i in 0 until n) {
                val len = minOf(partSize.toLong(), size - i.toLong() * partSize).toInt()
                if (i in have) { stored += len; onProgress(stored); continue }
                beforePart(i)
                val plain = ByteArray(len); f.seek(i.toLong() * partSize); f.readFully(plain)
                if (sha(plain) != hashes[i]) throw IOException("The file changed while sending. Start the send again.")
                val blob = seal(pk, "part", i, total, plain, len, partSize, size)
                client.putPart(handle.id, i, blob, sha(blob))
                stored += len; onProgress(stored)
            }
        }
        if (n !in have) {
            val mf = encodeManifest(manifest)
            val blob = seal(manifestKey(handle.key), "manifest", n, total, mf, mf.size, 0, 0, aadLen = 0)   // sizes are inside the sealed manifest, which the receiver reads first
            client.putPart(handle.id, n, blob, sha(blob))
        }
        client.complete(handle.id)
        return handle
    }

    /**
     * Downloads to [dest]. Safe to call again after any interruption: parts already saved (and still matching the manifest on
     * disk) are not fetched again. A damaged or altered stored part is detected and refetched once; if it is still wrong,
     * [CorruptStoredPartException] says which part. The finished file is checked against the whole-file hash.
     */
    suspend fun download(
        id: String, key: FileKey, dest: File, onProgress: (Long) -> Unit = {}, beforePart: (Int) -> Unit = {},
    ): File {
        val meta = client.meta(id)
        if (!meta.complete) throw IOException("The sender hasn't finished uploading yet. Try again in a little while.")
        val total = meta.parts; require(total >= 2) { "bad file" }
        val n = total - 1
        // The manifest comes first: it holds every part's expected hash, so each part can be checked as it arrives.
        val mblob = client.getPart(id, n)
        if (mblob.size > MAX_MANIFEST) throw AeadException("manifest too large")
        val manifest = decodeManifest(try { open(manifestKey(key), "manifest", n, total, 0, 0, 0, mblob) }
            catch (e: AeadException) { throw AeadException("This file can't be opened with that key. Check the share key, or the stored file was altered.", e) })
        if (manifest.partHashes.size != n || partCount(manifest.size, manifest.partSize) != n) throw AeadException("manifest does not match the stored file")
        val tmp = File(dest.path + ".part"); val state = File(dest.path + ".part.state")
        tmp.parentFile?.mkdirs()
        val done = HashSet<Int>()
        if (tmp.exists() && state.exists()) state.readLines().mapNotNullTo(done) { it.trim().toIntOrNull() }
        val pk = partKey(key)
        RandomAccessFile(tmp, "rw").use { out ->
            if (out.length() != manifest.size) out.setLength(manifest.size)
            // Trust the saved list only for parts that still hash correctly on disk.
            val verified = HashSet<Int>(); var got = 0L
            for (i in done.sorted()) if (i in 0 until n) {
                val len = minOf(manifest.partSize.toLong(), manifest.size - i.toLong() * manifest.partSize).toInt(); val b = ByteArray(len)
                out.seek(i.toLong() * manifest.partSize); out.readFully(b)
                if (sha(b) == manifest.partHashes[i]) { verified += i; got += len }
            }
            onProgress(got)
            for (i in 0 until n) {
                if (i in verified) continue
                beforePart(i)
                val len = minOf(manifest.partSize.toLong(), manifest.size - i.toLong() * manifest.partSize).toInt()
                var plain: ByteArray? = null; var lastErr: Exception? = null
                repeat(2) {                                              // one refetch for a transfer glitch; then it is really damaged
                    if (plain != null) return@repeat
                    try {
                        val p = open(pk, "part", i, total, len.toLong(), manifest.partSize, manifest.size, client.getPart(id, i))
                        if (p.size != len || sha(p) != manifest.partHashes[i]) throw AeadException("part does not match the manifest")
                        plain = p
                    } catch (e: AeadException) { lastErr = e }
                }
                val p = plain ?: throw CorruptStoredPartException(i, "Part ${i + 1} of $n was damaged in storage. The download kept everything else; ask the sender to send it again.")
                out.seek(i.toLong() * manifest.partSize); out.write(p)
                verified += i; got += len; state.writeText(verified.sorted().joinToString("\n")); onProgress(got)
            }
        }
        val d = MessageDigest.getInstance("SHA-256")
        tmp.inputStream().use { ins -> val b = ByteArray(1 shl 20); while (true) { val r = ins.read(b); if (r < 0) break; d.update(b, 0, r) } }
        if (d.digest().hex() != manifest.fileSha256) { tmp.delete(); state.delete(); throw CorruptStoredPartException(-1, "The finished file didn't match what the sender hashed. It was not saved; please try the download again.") }
        dest.parentFile?.mkdirs(); if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        state.delete()
        return dest
    }
}
