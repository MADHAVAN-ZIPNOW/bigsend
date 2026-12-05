package com.bigsend.app.extras

import java.io.File

enum class Direction { SENT, RECEIVED }
enum class Outcome { DONE, FAILED, CANCELLED }

data class HistoryEntry(val atEpochMs: Long, val name: String, val bytes: Long, val direction: Direction, val outcome: Outcome, val peer: String, val via: String)

/**
 * Local transfer history: one tab-separated line per transfer in a file on the phone/computer. Never uploaded. Keeps the newest
 * [max] entries. Tabs and newlines in names are replaced, so a hostile file name cannot forge another history line.
 */
class HistoryStore(private val file: File, private val max: Int = 500) {
    private fun clean(s: String) = s.replace(Regex("[\\t\\r\\n]"), " ").take(200)

    @Synchronized fun add(e: HistoryEntry) {
        val all = (list() + e).takeLast(max)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(all.joinToString("") { "${it.atEpochMs}\t${clean(it.name)}\t${it.bytes}\t${it.direction}\t${it.outcome}\t${clean(it.peer)}\t${clean(it.via)}\n" })
        if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
    }

    /** Oldest first. A damaged line is skipped instead of failing the whole list. */
    @Synchronized fun list(): List<HistoryEntry> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { l ->
            val p = l.split('\t'); if (p.size != 7) return@mapNotNull null
            runCatching { HistoryEntry(p[0].toLong(), p[1], p[2].toLong().coerceAtLeast(0), Direction.valueOf(p[3]), Outcome.valueOf(p[4]), p[5], p[6]) }.getOrNull()
        }
    }

    fun newestFirst() = list().asReversed()
    @Synchronized fun clear() { file.delete() }
    @Synchronized fun remove(atEpochMs: Long, name: String) {
        val keep = list().filterNot { it.atEpochMs == atEpochMs && it.name == name }; file.delete(); keep.forEach { add(it) }
    }
}
