package com.bigsend.app.compress

/** One record as it goes on the wire (before encryption). [data] may be longer than [len]. */
class Encoded(val mode: Int, val data: ByteArray, val len: Int)

/**
 * Per-transfer compression state on the sender. Each record (<= recordSize bytes) of an original chunk is
 * compressed on its own, so a compressed record always maps back to exactly one slice of one original chunk.
 * Switches the whole file to STORE if recent records stop compressing; never expands a record.
 * Thread-safe: several chunk tasks call [encode] at once. The CPU-heavy compression runs outside the lock.
 */
class CompressionSession(private val baseLevel: Int, private val policy: CompressionPolicy = CompressionPolicy()) {
    @Volatile var stored = false; private set
    @Volatile var switchedAtRecord = -1; private set
    @Volatile private var level = baseLevel
    @Volatile private var paused = false
    private val lock = Any()
    private var rawIn0 = 0L; private var compOut0 = 0L
    private var winRaw = 0L; private var winComp = 0L; private var seen = 0
    private var cpuNanos0 = 0L
    val rawIn get() = synchronized(lock) { rawIn0 }
    val compOut get() = synchronized(lock) { compOut0 }
    /** Time spent inside zstd, summed over threads (what the CPU-time rule compares with the time saved). */
    val cpuNanos get() = synchronized(lock) { cpuNanos0 }

    /** Call before each chunk: picks the level for the phone's current heat and battery (or pauses compression). */
    fun beginChunk() {
        val t = policy.throttle(baseLevel)
        paused = t == null
        level = t ?: baseLevel
    }

    fun encode(buf: ByteArray, n: Int): Encoded {
        if (stored || paused) { synchronized(lock) { rawIn0 += n; compOut0 += n }; return Encoded(CMode.STORE.id, buf, n) }
        val t0 = System.nanoTime()
        val c = ZstdCodec.compress(buf, 0, n, level)
        val dt = System.nanoTime() - t0
        val useful = c.size < n - 64
        synchronized(lock) {
            rawIn0 += n; cpuNanos0 += dt
            seen++; winRaw += n
            winComp += if (useful) c.size else n
            if (seen % WINDOW == 0) {
                if (winComp > winRaw * (1 - Limits.MIN_SAVING)) { stored = true; switchedAtRecord = seen }
                winRaw = 0; winComp = 0
            }
            compOut0 += if (useful) c.size else n
        }
        return if (useful) Encoded(CMode.ZSTD.id, c, c.size) else Encoded(CMode.STORE.id, buf, n)
    }

    companion object {
        const val WINDOW = 16
        fun store(buf: ByteArray, n: Int) = Encoded(CMode.STORE.id, buf, n)
    }
}
