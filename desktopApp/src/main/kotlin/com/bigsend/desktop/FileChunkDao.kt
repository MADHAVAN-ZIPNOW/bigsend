package com.bigsend.desktop

import com.bigsend.app.data.ChunkDao
import com.bigsend.app.data.ChunkEntity
import com.bigsend.app.data.ChunkState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/**
 * Resume state on a computer: one small text log per transfer, appended to on every change and replayed when the app starts,
 * so a closed app, a crash or a power cut never restarts a file from zero. Lines: `R idx offset length sha algo` (a chunk row)
 * and `S idx state attempts updatedAt` (a state change). A torn last line (power cut mid-write) is ignored.
 */
class FileChunkDao(private val dir: File) : ChunkDao {
    private val rows = HashMap<String, MutableMap<Int, ChunkEntity>>()
    private val done = HashMap<String, MutableStateFlow<Int>>()
    init { dir.mkdirs() }

    private fun file(id: String) = File(dir, id.filter { it.isLetterOrDigit() || it == '-' } .take(80) + ".chunks")

    @Synchronized private fun load(id: String): MutableMap<Int, ChunkEntity> = rows.getOrPut(id) {
        val m = LinkedHashMap<Int, ChunkEntity>()
        val f = file(id)
        if (f.exists()) f.forEachLine { line ->
            val p = line.split(' ')
            runCatching {
                when (p[0]) {
                    "R" -> if (p.size == 6) m[p[1].toInt()] = ChunkEntity(id, p[1].toInt(), p[2].toLong(), p[3].toInt(), p[4].takeIf { it != "-" }, p[5], ChunkState.PENDING)
                    "S" -> if (p.size == 5) m[p[1].toInt()]?.let { c -> m[c.idx] = c.copy(state = ChunkState.valueOf(p[2]), attempts = p[3].toInt(), updatedAt = p[4].toLong()) }
                }
            }
        }
        m
    }

    private fun append(id: String, text: String) = file(id).appendText(text)
    private fun flow(id: String) = done.getOrPut(id) { MutableStateFlow(0) }
    private fun publish(id: String) { flow(id).value = load(id).values.count { it.state == ChunkState.DONE } }

    override suspend fun insertAll(chunks: List<ChunkEntity>) { synchronized(this) {
        val by = chunks.groupBy { it.transferId }
        for ((id, list) in by) {
            val m = load(id); val sb = StringBuilder()
            for (c in list) if (c.idx !in m) { m[c.idx] = c; sb.append("R ${c.idx} ${c.offset} ${c.length} ${c.sha256 ?: "-"} ${c.hashAlgo}\n") }
            if (sb.isNotEmpty()) append(id, sb.toString()); publish(id)
        }
    } }
    override suspend fun all(id: String) = synchronized(this) { load(id).values.sortedBy { it.idx } }
    override suspend fun deleteFor(id: String) { synchronized(this) { rows.remove(id); file(id).delete(); flow(id).value = 0 } }
    override suspend fun doneIndexes(id: String) = synchronized(this) { load(id).values.filter { it.state == ChunkState.DONE }.map { it.idx }.sorted() }
    override suspend fun nextPending(id: String, limit: Int) = synchronized(this) { load(id).values.filter { it.state == ChunkState.PENDING || it.state == ChunkState.CORRUPT || it.state == ChunkState.FAILED }.sortedBy { it.idx }.take(limit) }
    override suspend fun setState(id: String, idx: Int, state: ChunkState, attemptInc: Int, now: Long) { synchronized(this) {
        val m = load(id); val c = m[idx] ?: return
        val n = c.copy(state = state, attempts = c.attempts + attemptInc, updatedAt = now); m[idx] = n
        append(id, "S $idx $state ${n.attempts} $now\n"); publish(id)
    } }
    override suspend fun resetInFlight(id: String) { synchronized(this) {
        val m = load(id); val sb = StringBuilder()
        for ((i, c) in m.toList()) if (c.state == ChunkState.IN_FLIGHT) { m[i] = c.copy(state = ChunkState.PENDING); sb.append("S $i PENDING ${c.attempts} ${c.updatedAt}\n") }
        if (sb.isNotEmpty()) append(id, sb.toString())
    } }
    override fun observeDoneCount(id: String): Flow<Int> = flow(id)
}
