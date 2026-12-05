package com.bigsend.app.nearby

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import kotlin.coroutines.resume

data class HostInfo(val kind: Kind, val ssid: String?, val pass: String?, val ips: List<String>)

/** Private IPv4 addresses of this phone (hotspot / Wi-Fi Direct / Wi-Fi interfaces). */
fun localIpv4(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.mapNotNull { it.hostAddress }
}.getOrDefault(emptyList())

/**
 * Starts the sender's network. Fallback order, as specified: Wi-Fi Direct (5 GHz first) -> local-only
 * hotspot -> same-Wi-Fi LAN. The Wi-Fi password is random and has nothing to do with the pairing code.
 * Needs NEARBY_WIFI_DEVICES (Android 13+) or ACCESS_FINE_LOCATION (12 and older); the UI gates this.
 */
@SuppressLint("MissingPermission")
class NearbyHost(private val ctx: Context) {
    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private val main = Handler(Looper.getMainLooper())

    /** [onStep] reports plain-language progress, e.g. "Trying Wi-Fi Direct...". */
    suspend fun start(onStep: (String) -> Unit): HostInfo {
        onStep("Trying Wi-Fi Direct…")
        tryWifiDirect()?.let { return it }
        onStep("Wi-Fi Direct unavailable. Trying hotspot…")
        tryHotspot()?.let { return it }
        onStep("Hotspot unavailable. Looking for your Wi-Fi network…")
        val ips = localIpv4()
        if (ips.isNotEmpty()) return HostInfo(Kind.LAN, null, null, ips)
        error("Couldn't start any connection. Turn on Wi-Fi (and turn off your own hotspot), then try again.")
    }

    fun stop() {
        runCatching { reservation?.close() }; reservation = null
        val m = p2p; val c = channel
        if (m != null && c != null) runCatching { m.removeGroup(c, null) }
        if (Build.VERSION.SDK_INT >= 27) runCatching { channel?.close() }
        p2p = null; channel = null
    }

    // ---- Wi-Fi Direct ----
    private suspend fun tryWifiDirect(): HostInfo? = runCatching {
        val m = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: return null
        val ch = m.initialize(ctx, Looper.getMainLooper(), null) ?: return null
        p2p = m; channel = ch
        suspendCancellableCoroutine<Unit> { c -> m.removeGroup(ch, SimpleListener { _ -> c.resume(Unit) }) } // clear stale group

        val rnd = SecureRandom()
        val ssid = "DIRECT-bs-" + randomString(rnd, 4)
        val pass = randomString(rnd, 16)
        val bands = if (Build.VERSION.SDK_INT >= 29)
            listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO) else listOf(0)
        for (band in bands) {
            val ok = withTimeoutOrNull(8_000) {
                suspendCancellableCoroutine<Boolean> { c ->
                    val l = SimpleListener { c.resume(it) }
                    if (Build.VERSION.SDK_INT >= 29) {
                        val cfg = WifiP2pConfig.Builder().setNetworkName(ssid).setPassphrase(pass)
                            .setGroupOperatingBand(band).enablePersistentMode(false).build()
                        m.createGroup(ch, cfg, l)
                    } else m.createGroup(ch, l)
                }
            } ?: false
            if (!ok) { suspendCancellableCoroutine<Unit> { c -> m.removeGroup(ch, SimpleListener { _ -> c.resume(Unit) }) }; continue }

            // Read back the real group credentials (older Android picks its own).
            var name: String? = null; var pw: String? = null
            repeat(10) {
                if (name == null) {
                    suspendCancellableCoroutine<Unit> { c ->
                        m.requestGroupInfo(ch) { g -> if (g != null) { name = g.networkName; pw = g.passphrase }; c.resume(Unit) }
                    }
                    if (name == null) delay(300)
                }
            }
            val n = name ?: continue
            val ips = (listOf("192.168.49.1") + localIpv4()).distinct()   // 192.168.49.1 is the usual group-owner address
            return HostInfo(Kind.WIFI_DIRECT, n, pw ?: pass, ips)
        }
        null
    }.getOrNull()

    // ---- Local-only hotspot ----
    private suspend fun tryHotspot(): HostInfo? = runCatching {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = withTimeoutOrNull(12_000) {
            suspendCancellableCoroutine<Pair<String, String>?> { c ->
                wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                        reservation = r
                        val creds = if (Build.VERSION.SDK_INT >= 30) {
                            r.softApConfiguration.let { (it.ssid ?: "") to (it.passphrase ?: "") }
                        } else @Suppress("DEPRECATION") r.wifiConfiguration?.let { (it.SSID ?: "") to (it.preSharedKey ?: "") }
                        if (c.isActive) c.resume(creds)
                    }
                    override fun onFailed(reason: Int) { if (c.isActive) c.resume(null) }
                    override fun onStopped() {}
                }, main)
            }
        } ?: return null
        if (info.first.isEmpty() || info.second.length < 8) return null
        delay(500) // let the AP interface get its address
        HostInfo(Kind.HOTSPOT, info.first.trim('"'), info.second.trim('"'), localIpv4())
    }.getOrNull()

    private fun randomString(rnd: SecureRandom, n: Int): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        return String(CharArray(n) { chars[rnd.nextInt(chars.length)] })
    }
}

/** Adapts WifiP2pManager.ActionListener to a lambda. */
class SimpleListener(private val done: (Boolean) -> Unit) : WifiP2pManager.ActionListener {
    override fun onSuccess() = done(true)
    override fun onFailure(reason: Int) = done(false)
}
