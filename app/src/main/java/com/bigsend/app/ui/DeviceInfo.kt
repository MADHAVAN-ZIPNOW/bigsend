package com.bigsend.app.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.bigsend.app.compress.DeviceState
import com.bigsend.app.data.Route
import com.bigsend.app.net.LinkInfo
import com.bigsend.app.net.LinkType

/** Battery, heat and "is this a weak phone" for the compression policy. Nothing leaves the phone. */
class AndroidDeviceState(private val ctx: Context, private val lowEndSetting: () -> Boolean = { false }) : DeviceState {
    private fun battery(): Intent? = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    override fun batteryPercent(): Int {
        val b = battery() ?: return 100
        val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level < 0) 100 else level * 100 / scale
    }
    override fun charging(): Boolean {
        val st = battery()?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: return false
        return st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
    }
    override fun thermal(): Int =
        if (Build.VERSION.SDK_INT >= 29) (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus.coerceIn(0, 3) else 0
    override fun lowEnd(): Boolean = lowEndSetting() || (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice

    /** Battery temperature in degrees C (for the benchmark report), or null. */
    fun batteryTempC(): Double? = battery()?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }?.let { it / 10.0 }
}

/** Works out what kind of connection the bytes will use, and whether the phone considers it metered. */
object LinkDetector {
    fun detect(ctx: Context, route: Route? = null): LinkInfo {
        // Phone-to-phone local links never touch mobile data, whatever the "active network" is.
        when (route) {
            Route.WIFI_DIRECT -> return LinkInfo(LinkType.WIFI_DIRECT, metered = false)
            Route.HOTSPOT -> return LinkInfo(LinkType.HOTSPOT, metered = false)
            else -> {}
        }
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        return when {
            caps == null -> LinkInfo(LinkType.UNKNOWN, metered)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> wifi(ctx, metered)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkInfo(LinkType.MOBILE, true)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkInfo(LinkType.ETHERNET, metered)
            else -> LinkInfo(LinkType.UNKNOWN, metered)
        }
    }

    @Suppress("DEPRECATION")
    private fun wifi(ctx: Context, metered: Boolean): LinkInfo {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = runCatching { wm.connectionInfo }.getOrNull()
        val mhz = info?.frequency ?: 0
        val speed = info?.linkSpeed ?: 0
        val gw = runCatching { wm.dhcpInfo?.gateway ?: 0 }.getOrDefault(0)
        val gwIp = "${gw and 0xFF}.${gw shr 8 and 0xFF}.${gw shr 16 and 0xFF}.${gw shr 24 and 0xFF}"
        // Default gateways of phone hotspots: Android 192.168.43.1 / 192.168.x.1 variants, iPhone 172.20.10.1.
        val hotspot = gwIp == "192.168.43.1" || gwIp == "172.20.10.1" || gwIp == "192.168.137.1" || gwIp.startsWith("10.") && gwIp.endsWith(".1") && metered
        val type = when {
            hotspot -> LinkType.HOTSPOT
            mhz >= 4900 -> LinkType.WIFI_5GHZ
            mhz in 2400..2500 -> LinkType.WIFI_24GHZ
            else -> LinkType.UNKNOWN
        }
        return LinkInfo(type, metered, mhz, speed)
    }
}
