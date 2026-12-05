package com.bigsend.app.extras

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Delta send for an edited file. Chunks are fixed-size, so when both sides keep the previous version's per-chunk SHA-256
 * list, only the chunks whose hash changed (plus any new tail) need to cross the link. This is the PLAN: it says which chunks
 * are unchanged. The receiver then copies those from its old copy instead of receiving them (and still checks the final
 * whole-file SHA-256, so a wrong plan can only waste time, never corrupt a file).
 * Limitation, stated honestly: an insertion near the start shifts every later byte, which changes every later chunk hash;
 * fixed-size chunking cannot help there (content-defined chunking would, and is not built).
 */
object DeltaPlan {
    class Plan(val total: Int, val unchanged: Set<Int>, val changed: List<Int>, val bytesToSend: Long, val bytesReused: Long) {
        val savedPercent get() = if (bytesToSend + bytesReused == 0L) 0 else (bytesReused * 100 / (bytesToSend + bytesReused)).toInt()
    }

    fun chunkHashes(file: File, chunkSize: Int): List<String> {
        require(chunkSize > 0)
        val out = ArrayList<String>(); val buf = ByteArray(minOf(chunkSize, 1 shl 20))
        RandomAccessFile(file, "r").use { f ->
            var pos = 0L; val len = f.length()
            while (pos < len) {
                val d = MessageDigest.getInstance("SHA-256"); var left = minOf(chunkSize.toLong(), len - pos)
                while (left > 0) { val r = f.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (r < 0) break; d.update(buf, 0, r); left -= r }
                out += d.digest().joinToString("") { "%02x".format(it) }; pos += chunkSize
            }
        }
        return out
    }

    /** [old] = hashes of the version the receiver already has; [new] = hashes of the edited file; both use [chunkSize] and [newSize]. */
    fun plan(old: List<String>, new: List<String>, chunkSize: Int, newSize: Long): Plan {
        val same = HashSet<Int>(); val changed = ArrayList<Int>(); var reused = 0L; var send = 0L
        for (i in new.indices) {
            val len = minOf(chunkSize.toLong(), newSize - i.toLong() * chunkSize)
            if (i < old.size && old[i] == new[i]) { same += i; reused += len } else { changed += i; send += len }
        }
        return Plan(new.size, same, changed, send, reused)
    }
}
