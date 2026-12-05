package com.bigsend.app.engine

enum class NetClass { WEAK, NORMAL, FAST }

/** Picks a chunk size. Pure functions, no Android types, so it is unit-testable. */
object ChunkPlanner {
    const val MAX_PARTS = 10_000          // object-store style part-count limit
    const val STEP = 256 * 1024           // chunk sizes are multiples of 256 KB
    const val MB = 1024 * 1024

    fun baseSize(net: NetClass, lowEnd: Boolean): Int {
        val base = when (net) { NetClass.WEAK -> 1 * MB; NetClass.NORMAL -> 8 * MB; NetClass.FAST -> 32 * MB }
        return if (lowEnd) minOf(base, 4 * MB) else base
    }

    /** Chunk size in bytes, scaled up when needed so the part count never exceeds [MAX_PARTS]. */
    fun chunkSizeFor(fileSize: Long, net: NetClass = NetClass.NORMAL, lowEnd: Boolean = false): Int {
        require(fileSize >= 0) { "negative size" }
        val needed = (fileSize + MAX_PARTS - 1) / MAX_PARTS
        val rounded = (needed + STEP - 1) / STEP * STEP
        val size = maxOf(baseSize(net, lowEnd).toLong(), rounded)
        require(size <= Int.MAX_VALUE) { "File too large for the part-count limit" }
        return size.toInt()
    }

    fun chunkCount(fileSize: Long, chunkSize: Int): Int =
        if (fileSize == 0L) 0 else ((fileSize + chunkSize - 1) / chunkSize).toInt()

    fun chunkLength(fileSize: Long, chunkSize: Int, idx: Int): Int =
        minOf(chunkSize.toLong(), fileSize - idx.toLong() * chunkSize).toInt()
}
