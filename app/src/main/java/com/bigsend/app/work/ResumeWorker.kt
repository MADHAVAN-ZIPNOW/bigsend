package com.bigsend.app.work

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.bigsend.app.service.TransferService
import java.util.concurrent.TimeUnit

/** One link drop waiting to be resumed. Memory only: it holds a few-minute ticket, never anything written to disk. */
class PendingResume(val code: String, val deadlineMs: Long)

/**
 * Phase 6: automatic pause and resume. When a link drops, the ViewModel registers [onTry] and schedules this worker with
 * exponential backoff (WorkManager's own policy) and a network constraint. Each attempt either reconnects with the resume
 * ticket, asks to retry, or - when the ticket window ran out or the app process was restarted - posts one notification asking
 * the user to open BigSend (the transfer's progress is kept either way, nothing restarts from zero).
 */
object ResumeCoordinator {
    @Volatile var pending: PendingResume? = null
    /** Returns true when the link is back. Set by the screen's ViewModel; null if the app process was restarted. */
    @Volatile var onTry: (suspend () -> Boolean)? = null

    private const val NAME = "bigsend-resume"

    fun schedule(ctx: Context, wifiOnly: Boolean) {
        val req = OneTimeWorkRequestBuilder<ResumeWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, req)
    }
    fun cancel(ctx: Context) { pending = null; WorkManager.getInstance(ctx).cancelUniqueWork(NAME) }
}

class ResumeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val p = ResumeCoordinator.pending ?: return Result.success()          // nothing waiting
        if (System.currentTimeMillis() > p.deadlineMs) { tell("The connection was lost. Open BigSend and pair again; your progress is kept."); ResumeCoordinator.pending = null; return Result.success() }
        val tryIt = ResumeCoordinator.onTry
        if (tryIt == null) { tell("The connection was lost. Open BigSend to continue; your progress is kept."); ResumeCoordinator.pending = null; return Result.success() }
        return if (runCatching { tryIt() }.getOrDefault(false)) { ResumeCoordinator.pending = null; Result.success() } else Result.retry()
    }

    private fun tell(text: String) {
        TransferService.ensureChannel(applicationContext)
        val n = NotificationCompat.Builder(applicationContext, TransferService.CHANNEL).setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("BigSend").setContentText(text).setAutoCancel(true).build()
        runCatching { (applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(4712, n) }
    }
}
