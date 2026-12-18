package com.dailysatori.core.worker

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkInfo
import kotlinx.coroutines.flow.first
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dailysatori.core.startup.StartupWorker
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.articleai.ArticleAiQueue
import com.dailysatori.service.backup.BackupService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import org.koin.core.context.GlobalContext
import java.util.concurrent.TimeUnit

internal class AsyncTaskHealthScheduler(private val context: Context) {
    fun request(foreground: Boolean? = null): androidx.work.Operation {
        // Queue repair and content fetching have different owners. A completion-triggered KEEP
        // must not swallow a foreground/network freshness signal already due.
        foreground?.let { enqueueContentFreshness(context, if (it) 30 else 60) }
        return WorkManager.getInstance(context).enqueueUniqueWork(
            HEALTH_CHECK_WORK,
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<AsyncTaskHealthWorker>().setInitialDelay(2, TimeUnit.SECONDS).build(),
        )
    }

    fun ensurePeriodic() = WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        "$HEALTH_CHECK_WORK-periodic",
        ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<AsyncTaskHealthWorker>(60, TimeUnit.MINUTES)
            .setInitialDelay(60, TimeUnit.MINUTES).setInputData(workDataOf(CONTENT_CHECK_MINUTES to 60)).build(),
    )

    companion object {
        const val HEALTH_CHECK_WORK = "async-task-health"
        const val CONTENT_CHECK_MINUTES = "content_check_minutes"
    }
}

class AsyncTaskHealthWorker(context: Context, params: WorkerParameters) : StartupWorker(context, params) {
    override suspend fun doReadyWork(): Result {
        // Both periodic and immediate WorkSpecs use the same in-process writer.
        if (!owner.tryLock()) return Result.success()
        try {
            val koin = GlobalContext.get()
            if (koin.get<SettingRepository>().get("transfer.background_hold") == "true") return Result.success()
            koin.get<AsyncTaskScheduler>().recoverAndEnqueueRunnable {
                val reading = koin.get<ArticleAiQueue>()
                reading.repairUnavailableWake()
                reading.ensureEligibleHistoryWake()
            }
            val favorites = koin.get<ExternalFavoriteSyncScheduler>()
            favorites.recoverMissedLatest()
            favorites.recover()
            WeeklySummaryScheduler(applicationContext).recoverMissed(koin.get())
            BackupScheduler(applicationContext).recoverMissed(koin.get<BackupService>()::isScheduledBackupDue)
            inputData.getInt(AsyncTaskHealthScheduler.CONTENT_CHECK_MINUTES, 0).takeIf { it > 0 }?.let {
                enqueueContentFreshness(applicationContext, it)
            }
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            com.dailysatori.core.diagnostics.SafeAndroidLog.w("AsyncTaskHealth", "Task maintenance deferred", failure)
            return if (runAttemptCount < 2) Result.retry() else Result.failure()
        } finally {
            owner.unlock()
        }
    }

    private companion object {
        val owner = Mutex()
    }
}

/** Business due checks are separate: an armed plan can be future-dated or overdue without delivering. */
internal suspend fun WorkManager.canRecoverMissedPlan(name: String, now: Long): Boolean {
    val active = getWorkInfosForUniqueWorkFlow(name).first()
        .filter { it.periodicityInfo != null && !it.state.isFinished }
    return active.isNotEmpty() && active.all { plan ->
        val deadline = plan.nextScheduleTimeMillis
        plan.state == WorkInfo.State.ENQUEUED && plan.runAttemptCount == 0 &&
            deadline != Long.MAX_VALUE && now - deadline !in 0..MISSED_PLAN_GRACE_MS
    }
}

private val MISSED_PLAN_GRACE_MS = TimeUnit.MINUTES.toMillis(15)

internal fun allowsBackgroundHistory(context: Context): Boolean {
    val battery = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        ?: return false
    val level = battery.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
    val scale = battery.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 0)
    val plugged = battery.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0)
    if (plugged == 0 || scale <= 0 || level * 100 < scale * 20) return false
    val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
    val network = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
    return network.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
        network.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
        network.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}
