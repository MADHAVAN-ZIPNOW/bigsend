package com.bigsend.app.net

import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.*
import com.bigsend.app.testkit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.ConcurrentHashMap

class MultiSendTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(180)

    private class Rx(val label: String, val host: KitHost, val job: Deferred<Result<Unit>>, val sender: PairedSession, val receiver: PairedSession, val slot: MultiSender.Slot)

    private fun CoroutineScope.rig(label: String, p: Prepared, data: ByteArray, via: ((Int) -> Int)? = null): Rx {
        val (s, r) = pairUp(via)                                        // each receiver pairs separately: own key
        val host = KitHost(tmp.newFolder())
        val rcv = TransferReceiver(channel(r, Role.RECEIVER), FakeChunkDao(), host)
        val job = async(Dispatchers.IO) { runCatching { rcv.run() } }
        // own transfer id and own chunk rows per receiver
        val id = java.util.UUID.randomUUID().toString()
        val dao = FakeChunkDao(); val engine = ResumeEngine(dao)
        val slot = MultiSender.Slot(label, s, prepare = {
            val h = engine.prepare(id, data.inputStream(), 1 shl 20)
            FileOffer(id, "movie.bin", data.size.toLong(), 1 shl 20, h.hex, dao.all(id).map { it.sha256!! }) to engine })
        return Rx(label, host, job, s, r, slot)
    }

    private fun data(mb: Int) = ByteArray(mb * MB).also { Random(5).nextBytes(it) }

    @Test fun fiveReceiversEachGetTheirOwnVerifiedCopy() = runBlocking<Unit> {
        val d = data(6); val f = File(tmp.root, "src.bin").also { it.writeBytes(d) }; val p = prepare(tmp.newFolder(), d, MB)
        val rxs = (1..5).map { rig("phone-$it", p, d) }
        val keys = rxs.map { it.sender.keys.key.joinToString("") { b -> "%02x".format(b) } }.toSet()
        assertEquals("every receiver has its own session key", 5, keys.size)
        val ms = MultiSender(); val seen = mutableListOf<SlotState>()
        val out = ms.run(rxs.map { it.slot }, source = { reader(f) }, onState = { synchronized(seen) { seen += it } })
        rxs.forEach { it.job.await().getOrThrow() }
        assertTrue(out.all { it.ok })
        rxs.forEach { assertEquals(sha(d), sha(it.host.done!!.readBytes())) }
        assertEquals(5, ms.snapshot().count { it.status == SlotStatus.DONE })
        assertTrue("per-receiver progress was reported", seen.any { it.status == SlotStatus.SENDING && it.bytesDone > 0 } && seen.any { it.status == SlotStatus.DELIVERED })
        rxs.forEach { it.sender.close(); it.receiver.close() }
    }

    @Test fun moreThanFiveIsRefusedClearly() = runBlocking<Unit> {
        val d = data(1); val p = prepare(tmp.newFolder(), d, MB)
        val rxs = (1..6).map { rig("p$it", p, d) }
        val e = runCatching { MultiSender().run(rxs.map { it.slot }, source = { reader(p.file) }) }.exceptionOrNull()
        assertTrue(e is TooManyReceiversException); assertEquals(5, (e as TooManyReceiversException).max)
        rxs.forEach { it.sender.close(); it.receiver.close(); it.job.cancel() }
    }

    @Test fun aSlowReceiverDoesNotHoldBackTheFastOnes() = runBlocking<Unit> {
        val d = data(24); val f = File(tmp.root, "src2.bin").also { it.writeBytes(d) }; val p = prepare(tmp.newFolder(), d, MB)
        val proxies = mutableListOf<ShapedProxy>()
        val slow = rig("slow", p, d) { port -> ShapedProxy(port, 5, 3e6).also { proxies += it }.port }       // ~3 MB/s link
        val fast = (1..3).map { rig("fast-$it", p, d) }
        val finishedAt = ConcurrentHashMap<String, Long>(); val t0 = System.nanoTime()
        val ms = MultiSender()
        ms.run((listOf(slow) + fast).map { it.slot }, source = { reader(f) }, onState = { if (it.status == SlotStatus.DONE) finishedAt[it.label] = System.nanoTime() - t0 })
        val fastMax = fast.maxOf { finishedAt.getValue(it.label) } / 1e9; val slowT = finishedAt.getValue("slow") / 1e9
        println("MULTI slow=%.1fs fastest-three-all-done=%.1fs".format(slowT, fastMax))
        assertTrue("fast receivers finished long before the slow one ($fastMax vs $slowT)", fastMax < slowT * 0.6)
        (listOf(slow) + fast).forEach { assertEquals(sha(d), sha(it.host.done!!.readBytes())); it.sender.close(); it.receiver.close() }
        proxies.forEach { it.close() }
    }

    @Test fun oneReceiverDroppingDoesNotFailTheOthersAndCanBeRetriedAlone() = runBlocking<Unit> {
        val d = data(10); val f = File(tmp.root, "src3.bin").also { it.writeBytes(d) }; val p = prepare(tmp.newFolder(), d, MB)
        val a = rig("a", p, d); val b = rig("b", p, d); val c = rig("c", p, d)
        lateinit var victim: PairedSession
        val killer = launch(Dispatchers.IO) { while (b.host.progress < 3L * MB) delay(5); victim = b.receiver; victim.close() }
        val out = MultiSender().run(listOf(a, b, c).map { it.slot }, source = { reader(f) }).associateBy { it.label }
        killer.join()
        assertTrue(out.getValue("a").ok); assertTrue(out.getValue("c").ok); assertFalse(out.getValue("b").ok)
        assertEquals(sha(d), sha(a.host.done!!.readBytes())); assertEquals(sha(d), sha(c.host.done!!.readBytes()))
        listOf(a, b, c).forEach { runCatching { it.sender.close() }; runCatching { it.receiver.close() }; it.job.cancel() }
    }
}
