package com.bigsend.app.net

import com.bigsend.app.cloud.HelperClient
import com.bigsend.app.cloud.MiniJson
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** Ways two devices that are NOT on the same Wi-Fi can get a byte stream between them, best first. */
enum class RemotePath(val label: String) {
    DIRECT_IPV6("Direct (IPv6)"),
    DIRECT_IPV4("Direct (IPv4, port open or punched)"),
    RELAY("Relay"),
}

/** A [Link] over a plain TCP socket. */
class SocketLink(private val socket: Socket) : Link {
    override val input get() = socket.getInputStream()
    override val output get() = socket.getOutputStream()
    override fun close() = socket.close()
}

class PathAttempt(
    val kind: RemotePath,
    /** Wait this long before starting, so a free direct path gets the first chance and the (capped) relay is only used if needed. */
    val headStartMs: Long = 0,
    val connect: suspend () -> Link,
)

class AttemptReport(val kind: RemotePath, val ok: Boolean, val millis: Long, val error: String?)

class RaceResult(val kind: RemotePath, val link: Link, val reports: List<AttemptReport>)

class NoPathException(val reports: List<AttemptReport>) :
    IOException("Couldn't connect these two devices over the internet. ${explain(reports)}") {
    companion object {
        fun explain(r: List<AttemptReport>): String =
            if (r.isEmpty()) "No connection method is available right now."
            else "Tried: " + r.joinToString("; ") { "${it.kind.label} (${it.error ?: "failed"})" } +
                ". Try a hotspot or the same Wi-Fi, or send through temporary storage instead."
    }
}

/**
 * Tries every path at once (the direct ones first, the relay after a short head start), keeps the first that connects and
 * cancels and closes the rest. The winner is only a byte stream: the same J-PAKE pairing and encryption run on top of it, and
 * resume works across paths because chunk state lives in the resume bitmap, not in the connection.
 */
object PathRacer {
    suspend fun race(attempts: List<PathAttempt>, perAttemptTimeoutMs: Long = 15_000): RaceResult = coroutineScope {
        if (attempts.isEmpty()) throw NoPathException(emptyList())
        class Done(val kind: RemotePath, val link: Link?, val ms: Long, val err: String?)
        val results = Channel<Done>(attempts.size)
        val jobs = attempts.map { a ->
            launch(Dispatchers.IO) {
                val t0 = System.nanoTime()
                try {
                    delay(a.headStartMs)
                    val link = withTimeout(perAttemptTimeoutMs) { a.connect() }
                    if (!isActive) { runCatching { link.close() }; return@launch }      // lost the race while connecting
                    results.send(Done(a.kind, link, (System.nanoTime() - t0) / 1_000_000, null))
                } catch (e: TimeoutCancellationException) { results.send(Done(a.kind, null, (System.nanoTime() - t0) / 1_000_000, "timed out"))   // before CancellationException: it is a subclass
                } catch (e: CancellationException) { throw e
                } catch (e: Throwable) { results.send(Done(a.kind, null, (System.nanoTime() - t0) / 1_000_000, e.message ?: e::class.simpleName)) }
            }
        }
        val reports = ArrayList<AttemptReport>()
        var winner: Done? = null
        var finished = 0
        while (winner == null && finished < attempts.size) {
            val d = results.receive(); finished++
            reports += AttemptReport(d.kind, d.link != null, d.ms, d.err)
            if (d.link != null) winner = d
        }
        if (winner != null) {
            jobs.forEach { it.cancel() }; jobs.joinAll()                       // cancelled attempts send nothing, so do not wait for them
            while (true) results.tryReceive().getOrNull()?.link?.let { runCatching { it.close() } } ?: break   // a slower path that also connected is not needed
        }
        val w = winner ?: throw NoPathException(reports)
        RaceResult(w.kind, w.link!!, reports)
    }

    /** Plain TCP connect, used for the direct paths. */
    fun tcp(kind: RemotePath, host: String, port: Int, headStartMs: Long = 0, connectTimeoutMs: Int = 8_000) = PathAttempt(kind, headStartMs) {
        val s = Socket().also { Tuning.apply(it) }
        try { s.connect(InetSocketAddress(host, port), connectTimeoutMs); SocketLink(s) } catch (e: Throwable) { runCatching { s.close() }; throw e }
    }
}

/** An address a device can be reached at. It is public information (it is what a connection would reveal anyway). */
data class Candidate(val kind: RemotePath, val host: String, val port: Int)

/**
 * Uses the helper's introduction service to swap candidate addresses for a one-time code. The service only relays these
 * short messages; it never sees file data or keys, and a lying service can at worst make a connection fail, because the
 * J-PAKE exchange inside the connection still needs the code.
 */
class Introducer(private val helper: HelperClient) {
    fun encode(c: List<Candidate>) = MiniJson.str(mapOf("cands" to c.map { mapOf("k" to it.kind.name, "h" to it.host, "p" to it.port.toLong()) }))

    fun decode(body: String): List<Candidate> {
        val m = runCatching { MiniJson.obj(body) }.getOrNull() ?: return emptyList()
        return (m["cands"] as? List<*>)?.mapNotNull { x ->
            val o = x as? Map<*, *> ?: return@mapNotNull null
            val kind = RemotePath.values().firstOrNull { it.name == o["k"] }?.takeIf { it != RemotePath.RELAY } ?: return@mapNotNull null
            val host = (o["h"] as? String)?.takeIf { it.length in 3..64 && it.all { c -> c.isLetterOrDigit() || c in ".:-%" } } ?: return@mapNotNull null
            val port = (o["p"] as? Number)?.toInt()?.takeIf { it in 1..65535 } ?: return@mapNotNull null
            Candidate(kind, host, port)
        }?.take(8) ?: emptyList()
    }

    /** Host side: opens an introduction for [rid] (the public 4-character part of the code) and publishes where it can be reached. */
    suspend fun host(rid: String, mine: List<Candidate>): String {
        val sid = helper.createSession(rid); helper.post(sid, "host", encode(mine)); return sid
    }

    /** Joiner side: finds the host's introduction for [rid], reads its candidates and (optionally) publishes the joiner's own. */
    suspend fun join(rid: String, mine: List<Candidate> = emptyList(), waitSeconds: Int = 10): Pair<String, List<Candidate>> {
        val sid = helper.findSessions(rid).firstOrNull() ?: throw IOException("Couldn't find that code. Check it and try again.")
        if (mine.isNotEmpty()) helper.post(sid, "join", encode(mine))
        val msgs = helper.poll(sid, "join", -1, waitSeconds)
        return sid to msgs.filter { it.from == "host" }.flatMap { decode(it.body) }
    }
}

/**
 * The visible "relay data used today" counter and the per-device daily cap. The helper cannot see inside a relayed
 * connection, so the app counts what it sends through the relay, shows it, stops using the relay at the cap, and reports the
 * number so the helper's own ceiling protects the free tier even if an app misbehaves.
 */
class RelayMeter(private val dailyLimitBytes: Long, private val warnAt: Double = 0.8) {
    @Volatile var usedToday = 0L; private set
    val remaining get() = (dailyLimitBytes - usedToday).coerceAtLeast(0)
    fun add(n: Long) { require(n >= 0); usedToday += n }
    fun load(usedBytes: Long) { usedToday = usedBytes.coerceAtLeast(0) }
    val atCap get() = usedToday >= dailyLimitBytes
    val nearCap get() = usedToday >= (dailyLimitBytes * warnAt).toLong()

    /** Whether a transfer of [bytes] fits today. The answer is plain language, shown before the relay is used. */
    fun check(bytes: Long): Pair<Boolean, String> = when {
        atCap -> false to "You've used today's free relay data (${human(dailyLimitBytes)}). It resets tomorrow. A nearby connection or temporary storage still works."
        bytes > remaining -> false to "This is bigger than the ${human(remaining)} of free relay data left today. Send it nearby, through temporary storage, or tomorrow; your progress is kept."
        else -> true to "Uses the free relay: ${human(remaining - bytes)} left today after this."
    }

    fun summary() = "Relay data today: ${human(usedToday)} of ${human(dailyLimitBytes)}"

    companion object {
        fun human(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
            b >= 1L shl 20 -> "%.0f MB".format(b / (1L shl 20).toDouble())
            else -> "%d KB".format(b / 1024)
        }
    }
}
