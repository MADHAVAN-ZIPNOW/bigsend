package com.bigsend.app.net

import com.bigsend.app.compress.CompressionSession
import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.ResumeEngine
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

enum class SlotStatus { WAITING, SENDING, DELIVERED, DONE, FAILED }

/** What the per-receiver status UI shows for one receiver. */
data class SlotState(
    val label: String, val status: SlotStatus, val bytesDone: Long, val total: Long, val message: String? = null,
    val wireBytes: Long = 0, val seconds: Double = 0.0,
)

class TooManyReceiversException(val max: Int) : IllegalArgumentException("You can send to at most $max phones at once.")

/**
 * Phase 6: one file to several receivers. Every receiver is its own slot with its OWN pairing (session key), its OWN
 * transfer id (so its own resume bitmap and progress), its own socket, bounded sender pipeline and watchdog.
 *
 * Fairness: because every slot owns a separate socket and a bounded pipeline (window <= 8 chunks, queue of a few records),
 * a slow receiver can only fill ITS OWN queue and then waits; it never holds the file reader, a lock, or another receiver's
 * queue. All slots start together and read the same file independently, so they progress at their own link speed
 * (round-robin by construction, enforced by the OS scheduler and TCP, not by a global lock that could itself block).
 * A failed receiver does not fail the others and can be retried alone; its bitmap keeps its progress.
 */
class MultiSender(val maxReceivers: Int = 5) {
    class Slot(
        val label: String, val session: PairedSession,
        /** Offer and the sender-side chunk bookkeeping for THIS receiver (its own transfer id). */
        val prepare: suspend () -> Pair<com.bigsend.app.net.FileOffer, ResumeEngine>,
        val stallMs: Long = 120_000,
    )

    class Outcome(val label: String, val ok: Boolean, val error: Throwable?, val stats: SendStats?)

    private val states = ConcurrentHashMap<String, SlotState>()
    fun snapshot(): List<SlotState> = states.values.sortedBy { it.label }

    suspend fun run(
        slots: List<Slot>, source: () -> RangeReader, compression: () -> CompressionSession? = { null },
        onState: (SlotState) -> Unit = {},
    ): List<Outcome> = coroutineScope {
        if (slots.size > maxReceivers) throw TooManyReceiversException(maxReceivers)
        require(slots.map { it.label }.toSet().size == slots.size) { "receiver labels must be unique" }
        fun set(s: SlotState) { states[s.label] = s; onState(s) }
        slots.forEach { set(SlotState(it.label, SlotStatus.WAITING, 0, 0)) }
        slots.map { slot ->
            async(Dispatchers.IO) {
                var total = 0L
                try {
                    val (offer, engine) = slot.prepare()
                    total = offer.size
                    val sender = TransferSender(SecureChannel(slot.session.io, slot.session.keys.key, Role.SENDER), engine, slot.stallMs)
                    set(SlotState(slot.label, SlotStatus.SENDING, 0, total))
                    sender.send(offer, source(), compression(), null, onPhase = { _, _ ->
                        set(SlotState(slot.label, SlotStatus.DELIVERED, total, total, "All data delivered, the receiver is verifying")) },
                        onProgress = { d -> set(SlotState(slot.label, SlotStatus.SENDING, d, total)) })
                    runCatching { sender.bye() }
                    val st = sender.lastStats
                    set(SlotState(slot.label, SlotStatus.DONE, total, total, wireBytes = st?.wireBytes ?: 0, seconds = st?.seconds ?: 0.0))
                    Outcome(slot.label, true, null, st)
                } catch (e: CancellationException) { throw e
                } catch (e: Throwable) {
                    set(SlotState(slot.label, SlotStatus.FAILED, states[slot.label]?.bytesDone ?: 0, total,
                        "This phone didn't finish. Tap retry for just this phone; its progress is kept."))
                    Outcome(slot.label, false, e, null)
                }
            }
        }.awaitAll()
    }
}
