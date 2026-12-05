package com.bigsend.app.net

import com.bigsend.app.crypto.Role
import com.bigsend.app.engine.FakeChunkDao
import com.bigsend.app.testkit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random

/** Phase 6: who hosts the network (TCP server) is independent of who sends the file. */
class RoleNeutralTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun theHostCanBeTheReceiverAndTheJoinerTheSender() = runBlocking<Unit> {
        val data = ByteArray(3 * MB + 17).also { Random(2).nextBytes(it) }
        val p = prepare(tmp.newFolder(), data, MB)
        val (host, joiner) = pairUp()                       // host = accepted the TCP connection, joiner = connected to it
        val kit = KitHost(tmp.newFolder())
        val rcv = TransferReceiver(channel(host, Role.RECEIVER), FakeChunkDao(), kit)     // the HOTSPOT HOST receives
        val job = async(Dispatchers.IO) { runCatching { rcv.run() } }
        val snd = TransferSender(channel(joiner, Role.SENDER), p.engine)                  // the JOINER sends
        withTimeout(60_000) { snd.send(p.offer, reader(p.file)); snd.bye(); job.await().getOrThrow() }
        assertEquals(sha(data), sha(kit.done!!.readBytes())); host.close(); joiner.close()
    }

    @Test fun roleSwapMidSessionBothDirectionsWork() = runBlocking<Unit> {
        // after the first file, the other phone sends one back over a NEW session (resume ticket keys), proving roles are per transfer
        val d1 = ByteArray(2 * MB).also { Random(3).nextBytes(it) }; val d2 = ByteArray(2 * MB).also { Random(4).nextBytes(it) }
        for ((i, d) in listOf(d1, d2).withIndex()) {
            val p = prepare(tmp.newFolder(), d, MB); val (a, b) = pairUp()
            val (sender, receiver) = if (i == 0) a to b else b to a
            val kit = KitHost(tmp.newFolder()); val rcv = TransferReceiver(channel(receiver, Role.RECEIVER), FakeChunkDao(), kit)
            val job = async(Dispatchers.IO) { runCatching { rcv.run() } }
            val snd = TransferSender(channel(sender, Role.SENDER), p.engine)
            withTimeout(60_000) { snd.send(p.offer, reader(p.file)); snd.bye(); job.await().getOrThrow() }
            assertEquals(sha(d), sha(kit.done!!.readBytes())); a.close(); b.close()
        }
    }
}
