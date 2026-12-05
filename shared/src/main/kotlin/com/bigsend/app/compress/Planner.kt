package com.bigsend.app.compress

import com.bigsend.app.net.RangeReader

/** The decision for one file, made before sending so the screen can show the estimate. */
data class Plan(
    val mode: CMode, val level: Int, val estWire: Long, val note: String,
    /** True for a JPEG: the caller should try the whole-file JPEG XL path and fall back to STORE if it can't. */
    val tryJxl: Boolean = false,
)

object Limits {
    const val MIN_SAVING = 0.02          // zstd: below 2% saving the file is sent as-is
    const val PROBE_BYTES = 512 * 1024   // sample size taken from the start and from the middle
    const val TINY = 4096L
}

/** Per-file decision: classify by magic bytes, probe a start sample and a middle sample, check it's worth the CPU. */
class CompressionPlanner(private val policy: CompressionPolicy = CompressionPolicy()) {

    fun plan(size: Long, name: String, reader: RangeReader, enabled: Boolean, linkMBps: Double): Plan {
        if (!enabled) return Plan(CMode.STORE, 0, size, "Compression is off")
        if (size < Limits.TINY) return Plan(CMode.STORE, 0, size, "Tiny file: not worth compressing")

        val headLen = minOf(4096L, size).toInt()
        val head = ByteArray(headLen).also { reader.readFully(0, it, headLen) }
        val cls = Classifier.classify(head, headLen, name)
        when (cls.kind) {
            Kind.JPEG -> return Plan(CMode.STORE, 0, size, "JPEG photo", tryJxl = true)
            Kind.ALREADY_COMPRESSED -> return Plan(CMode.STORE, 0, size, "Already compressed (${cls.label}): sent as-is")
            else -> {}
        }

        val sample = minOf(Limits.PROBE_BYTES.toLong(), size).toInt()
        val level = policy.probeLevel()
        val first = probe(reader, 0, sample, level)
        if (first.saving < Limits.MIN_SAVING)
            return Plan(CMode.STORE, 0, size, "No savings in the first part (${pct(first.saving)}): sent as-is")
        var raw = first.raw; var comp = first.comp; var nanos = first.nanos
        if (size > 2L * sample) {          // second look in the middle: a compressible header with a random body must not fool us
            val mid = probe(reader, size / 2 - sample / 2, sample, level)
            if (mid.saving < Limits.MIN_SAVING)
                return Plan(CMode.STORE, 0, size, "Only the start compresses, the rest doesn't (${pct(mid.saving)}): sent as-is")
            raw += mid.raw; comp += mid.comp; nanos += mid.nanos
        }
        val ratio = comp.toDouble() / raw
        val speed = raw / 1e6 / (nanos / 1e9)                       // MB/s at the probe level
        if (!policy.worthIt(size, speed, ratio, linkMBps))
            return Plan(CMode.STORE, 0, size, "Compressing would take longer than it saves: sent as-is")
        val lvl = policy.levelFor(if (level == 3) speed else speed / 1.5, ratio, linkMBps)
        return Plan(CMode.ZSTD, lvl, (size * ratio).toLong(), "${cls.label}: about ${pct(1 - ratio)} smaller (zstd level $lvl)")
    }

    private class Probe(val raw: Int, val comp: Int, val nanos: Long) { val saving get() = 1.0 - comp.toDouble() / raw }

    private fun probe(reader: RangeReader, offset: Long, len: Int, level: Int): Probe {
        val buf = ByteArray(len).also { reader.readFully(offset, it, len) }
        ZstdCodec.compress(buf, 0, minOf(len, 4096), level)        // warm-up: loads the native library so its start-up time isn't counted as "slow compression"
        val t0 = System.nanoTime()
        val c = ZstdCodec.compress(buf, 0, len, level)
        return Probe(len, c.size, maxOf(1L, System.nanoTime() - t0))
    }

    private fun pct(x: Double) = "%.0f%%".format(x * 100)
}
