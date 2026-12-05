package com.bigsend.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.bigsend.app.MainActivity
import com.bigsend.app.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** What the notification shows. [total] <= 0 = unknown (spinner). */
data class TransferProgress(val text: String = "Working…", val done: Long = 0, val total: Long = 0)

/**
 * Phase 6: keeps a transfer alive when the app is closed or the screen locks. A foreground service of type "data sync"
 * (honest label: it moves the user's own files), a notification with progress, a partial wake lock and a Wi-Fi lock while
 * work is running. Reference counted: send, receive and a waiting-for-reconnect period each hold it; it stops when the last lets go.
 * No data leaves the phone through this service.
 */
class TransferService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var watcher: Job? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val n = build(this, progress.value)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n)
        if (wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bigsend:transfer").apply { setReferenceCounted(false); acquire(6 * 60 * 60_000L) }
            @Suppress("DEPRECATION")
            wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "bigsend:transfer").apply { setReferenceCounted(false); acquire() }
            watcher = AppScope.launch { progress.collect { p -> (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(ID, build(this@TransferService, p)) } }
        }
        return START_NOT_STICKY       // if Android kills us, the transfer can be resumed from its saved bitmap, not restarted
    }

    /** Android 15 ends "data sync" services after about 6 hours. Let go cleanly; the transfer resumes from its bitmap. */
    override fun onTimeout(startId: Int, fgsType: Int) { holders.set(0); stopSelf() }

    override fun onDestroy() {
        watcher?.cancel(); watcher = null
        runCatching { wake?.takeIf { it.isHeld }?.release() }; wake = null
        runCatching { wifi?.takeIf { it.isHeld }?.release() }; wifi = null
    }

    companion object {
        const val ID = 4711
        const val CHANNEL = "bigsend_transfer"
        val progress = MutableStateFlow(TransferProgress())
        private val holders = AtomicInteger(0)

        fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL) == null)
                    nm.createNotificationChannel(NotificationChannel(CHANNEL, "File transfers", NotificationManager.IMPORTANCE_LOW).apply { description = "Shows progress while BigSend is sending or receiving." })
            }
        }

        fun build(ctx: Context, p: TransferProgress): Notification {
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload).setContentTitle("BigSend").setContentText(p.text)
                .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(if (p.total > 0) 1000 else 0, if (p.total > 0) (p.done * 1000 / p.total).toInt() else 0, p.total <= 0).build()
        }

        /** Call when work starts. Safe to call several times; pair every call with [release]. */
        fun acquire(ctx: Context, text: String? = null) {
            if (text != null) progress.value = TransferProgress(text)
            if (holders.getAndIncrement() == 0) {
                val i = Intent(ctx.applicationContext, TransferService::class.java)
                runCatching { androidx.core.content.ContextCompat.startForegroundService(ctx.applicationContext, i) }
                    .onFailure { holders.set(0) }       // e.g. started from the background on Android 12+: the transfer still runs while the app is open
            }
        }

        fun release(ctx: Context) {
            if (holders.updateAndGet { (it - 1).coerceAtLeast(0) } == 0) ctx.applicationContext.stopService(Intent(ctx.applicationContext, TransferService::class.java))
        }

        fun update(text: String, done: Long = 0, total: Long = 0) { progress.value = TransferProgress(text, done, total) }
        fun heldCount() = holders.get()
    }
}
