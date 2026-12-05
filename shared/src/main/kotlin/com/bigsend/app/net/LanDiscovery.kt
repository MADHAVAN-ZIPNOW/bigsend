package com.bigsend.app.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import kotlin.concurrent.thread

/**
 * Finds the sender on the same network without typing an address. The sender announces ONLY the public 4-character code id
 * and its port (the same two facts Android's NSD broadcast already shows); the secret part of the code never leaves the screen.
 * Multicast works on most home Wi-Fi; guest networks and some routers block it, so a manual address and the QR code stay as fallbacks.
 */
object LanDiscovery {
    const val GROUP = "239.255.77.77"
    const val PORT = 47777
    private val FORMAT = Regex("^BIGSEND1\\|[A-Z0-9]{4}\\|[0-9]{1,5}$")

    fun message(id: String, port: Int) = "BIGSEND1|$id|$port"
    /** Returns (id, port) or null if the datagram is not a well-formed announcement. Datagrams come from anyone on the network: they are untrusted. */
    fun parse(data: ByteArray, len: Int): Pair<String, Int>? {
        if (len !in 10..24) return null
        val s = String(data, 0, len, Charsets.US_ASCII)
        if (!FORMAT.matches(s)) return null
        val p = s.split('|'); val port = p[2].toInt()
        return if (port in 1..65535) p[1] to port else null
    }

    /** Private IPv4 addresses of this computer or phone (Wi-Fi, Ethernet, hotspot). */
    fun localIpv4(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    /** Sends the announcement once a second until closed. [target] is the multicast group by default; tests use a unicast address. */
    class Announcer(id: String, port: Int, private val target: InetSocketAddress = InetSocketAddress(GROUP, PORT)) : Closeable {
        @Volatile private var run = true
        private val bytes = message(id, port).toByteArray(Charsets.US_ASCII)
        private val t = thread(isDaemon = true, name = "bigsend-announce") {
            runCatching {
                MulticastSocket().use { s ->
                    s.timeToLive = 1                                         // never beyond this network
                    val ifs = if (target.address.isMulticastAddress) NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && it.supportsMulticast() && !it.isLoopback } else emptyList()
                    while (run) {
                        if (ifs.isEmpty()) runCatching { s.send(DatagramPacket(bytes, bytes.size, target)) }
                        else for (i in ifs) runCatching { s.networkInterface = i; s.send(DatagramPacket(bytes, bytes.size, target)) }
                        Thread.sleep(1000)
                    }
                }
            }
        }
        override fun close() { run = false; t.interrupt() }
    }

    /** Listens for [id] for up to [timeoutMs]. Returns (sender address, port) or null. */
    suspend fun find(id: String, timeoutMs: Long = 8000, listen: InetSocketAddress = InetSocketAddress(PORT)): Pair<String, Int>? = withContext(Dispatchers.IO) {
        val s = MulticastSocket(null).apply { reuseAddress = true; bind(listen); soTimeout = 500 }
        try {
            if (listen.address.isAnyLocalAddress) runCatching { NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && it.supportsMulticast() && !it.isLoopback }.forEach { i -> s.joinGroup(InetSocketAddress(InetAddress.getByName(GROUP), PORT), i) } }
            withTimeoutOrNull(timeoutMs) {
                val buf = ByteArray(64)
                while (isActive) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: java.net.SocketTimeoutException) { continue }
                    val m = parse(buf, p.length) ?: continue
                    if (m.first == id) return@withTimeoutOrNull p.address.hostAddress!! to m.second
                }
                null
            }
        } finally { runCatching { s.close() } }
    }
}
