package com.bigsend.app.nearby

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiNetworkSpecifier
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import javax.net.SocketFactory
import kotlin.coroutines.resume

/** Where to connect once the phone is on the sender's network. */
class JoinTarget(val hosts: List<String>, val port: Int, val factory: SocketFactory)

/** Joins the sender's network from a scanned QR. Android 10+ does this automatically; older phones join by hand. */
@SuppressLint("MissingPermission")
class NearbyJoin(private val ctx: Context) {
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null

    suspend fun join(p: QrPayload, onStep: (String) -> Unit): JoinTarget = when (p.kind) {
        Kind.LAN -> JoinTarget(p.ips, p.port, SocketFactory.getDefault())
        Kind.HOTSPOT -> {
            if (Build.VERSION.SDK_INT < 29)
                error("On Android 9 or older, join the Wi-Fi \"${p.ssid}\" yourself (password: ${p.pass}), then use the code.")
            onStep("Joining Wi-Fi \"${p.ssid}\"…")
            val net = requestWifi(p.ssid!!, p.pass!!) ?: error("Couldn't join the sender's Wi-Fi. Move closer and try again.")
            JoinTarget(p.ips, p.port, net.socketFactory)
        }
        Kind.WIFI_DIRECT -> {
            if (Build.VERSION.SDK_INT < 29)
                error("On Android 9 or older, join the Wi-Fi \"${p.ssid}\" yourself (password: ${p.pass}), then use the code.")
            onStep("Joining Wi-Fi Direct group…")
            val owner = joinDirect(p.ssid!!, p.pass!!) ?: error("Couldn't join the Wi-Fi Direct group. Try again, or use the hotspot option.")
            JoinTarget((listOf(owner) + p.ips).distinct(), p.port, SocketFactory.getDefault())
        }
    }

    fun leave() {
        netCallback?.let { runCatching { (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } }
        netCallback = null
        val m = p2p; val c = channel
        if (m != null && c != null) runCatching { m.removeGroup(c, null) }
        p2p = null; channel = null
    }

    private suspend fun requestWifi(ssid: String, pass: String): Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build()
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
        return withTimeoutOrNull(30_000) {
            suspendCancellableCoroutine { c ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { if (c.isActive) c.resume(network) }
                    override fun onUnavailable() { if (c.isActive) c.resume(null) }
                }
                netCallback = cb
                cm.requestNetwork(req, cb)
            }
        }
    }

    private suspend fun joinDirect(ssid: String, pass: String): String? {
        val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return null
        val ch = m.initialize(ctx, Looper.getMainLooper(), null) ?: return null
        p2p = m; channel = ch
        val cfg = WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(pass).enablePersistentMode(false).build()
        val started = suspendCancellableCoroutine<Boolean> { c -> m.connect(ch, cfg, SimpleListener { c.resume(it) }) }
        if (!started) return null
        repeat(40) {
            val addr = suspendCancellableCoroutine<String?> { c ->
                m.requestConnectionInfo(ch) { i -> c.resume(if (i != null && i.groupFormed) i.groupOwnerAddress?.hostAddress else null) }
            }
            if (addr != null) return addr
            delay(500)
        }
        return null
    }
}

/**
 * Local-network discovery by the code's public 4-character id, so a receiver who only types the code
 * can find the sender on the same Wi-Fi / hotspot. Only the public id is broadcast, never the secret part.
 */
class Nsd(private val ctx: Context) {
    private val nsd get() = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private var reg: NsdManager.RegistrationListener? = null

    fun advertise(id: String, port: Int) {
        val info = NsdServiceInfo().apply { serviceName = "bigsend-$id"; serviceType = "_bigsend._tcp."; setPort(port) }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        reg = l; nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun stopAdvertising() { reg?.let { runCatching { nsd.unregisterService(it) } }; reg = null }

    /** Returns (host, port) of the sender advertising [id], or null after [timeoutMs]. */
    @Suppress("DEPRECATION")
    suspend fun find(id: String, timeoutMs: Long = 10_000): Pair<String, Int>? {
        var listener: NsdManager.DiscoveryListener? = null
        try {
            return withTimeoutOrNull(timeoutMs) { discover(id) { listener = it } }
        } finally { listener?.let { runCatching { nsd.stopServiceDiscovery(it) } } }
    }

    @Suppress("DEPRECATION")
    private suspend fun discover(id: String, register: (NsdManager.DiscoveryListener) -> Unit): Pair<String, Int>? =
        suspendCancellableCoroutine { c ->
            val l = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(s: NsdServiceInfo) {
                    if (!s.serviceName.startsWith("bigsend-$id")) return
                    nsd.resolveService(s, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(i: NsdServiceInfo, e: Int) {}
                        override fun onServiceResolved(i: NsdServiceInfo) {
                            val host = i.host?.hostAddress ?: return
                            if (c.isActive) c.resume(host to i.port)
                        }
                    })
                }
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onServiceLost(s: NsdServiceInfo) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) { if (c.isActive) c.resume(null) }
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
            }
            register(l)
            nsd.discoverServices("_bigsend._tcp.", NsdManager.PROTOCOL_DNS_SD, l)
        }
}
