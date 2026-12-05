package com.bigsend.app.nearby

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import com.bigsend.app.net.DeviceCaps
import com.bigsend.app.net.NetState
import com.bigsend.app.net.Transport

/** Reads what THIS phone can do and what network it is on. Checked at run time, never assumed from the model name. */
object AndroidCaps {
    @Suppress("DEPRECATION")
    fun probe(ctx: Context, name: String = "this phone"): DeviceCaps {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val ssid = if (onWifi) runCatching { wm.connectionInfo?.bssid }.getOrNull() else null
        return DeviceCaps(
            name = name,
            canHostHotspot = Build.VERSION.SDK_INT >= 26,
            staApConcurrency = Build.VERSION.SDK_INT >= 30 && runCatching { wm.isStaApConcurrencySupported }.getOrDefault(false),
            canJoinLocalOnly = Build.VERSION.SDK_INT >= 29,
            wifiDirect = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
            onWifi = onWifi, wifiId = ssid?.takeIf { it != "02:00:00:00:00:00" })
    }

    /** Metered / roaming / Data Saver for the current network. [localDirect] = a phone-to-phone link that never uses mobile data. */
    fun netState(ctx: Context, localDirect: Boolean = false): NetState {
        if (localDirect) return NetState(Transport.LOCAL_DIRECT, metered = false)
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val transport = when {
            caps == null -> Transport.UNKNOWN
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.MOBILE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
            else -> Transport.UNKNOWN
        }
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        val roaming = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) == false
        val saver = cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        return NetState(transport, metered, roaming, saver)
    }
}
