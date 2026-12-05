package com.bigsend.app.engine

import java.util.BitSet

/** Which chunks a peer has. This is what the receiver sends back when asked "what do you have?". */
class ChunkBitmap(val count: Int) {
    private val bits = BitSet(count)

    operator fun get(i: Int) = bits[checked(i)]
    fun set(i: Int) = bits.set(checked(i))
    val cardinality get() = bits.cardinality()
    fun missing(): List<Int> = (0 until count).filter { !bits[it] }

    /** ceil(count/8) bytes, bit i = chunk i. */
    fun toBytes(): ByteArray = bits.toByteArray().copyOf((count + 7) / 8)

    private fun checked(i: Int): Int { require(i in 0 until count) { "chunk $i out of range" }; return i }

    companion object {
        /** Rejects wrong-length input and stray bits past [count] (untrusted peer data). */
        fun fromBytes(count: Int, bytes: ByteArray): ChunkBitmap {
            require(bytes.size == (count + 7) / 8) { "bad bitmap length" }
            val bm = ChunkBitmap(count)
            val parsed = BitSet.valueOf(bytes)
            require(parsed.length() <= count) { "bitmap has bits beyond chunk count" }
            bm.bits.or(parsed)
            return bm
        }
    }
}
