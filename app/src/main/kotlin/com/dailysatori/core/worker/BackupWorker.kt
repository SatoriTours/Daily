package com.dailysatori.core.worker

import android.content.Context
import androidx.work.Constraints
import com.dailysatori.core.startup.StartupWorker
import com.dailysatori.core.startup.appStartup
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dailysatori.service.backup.BackupOutcome
import com.dailysatori.service.backup.BackupService
import org.koin.core.context.GlobalContext
import java.util.concurrent.TimeUnit

class BackupScheduler(private val context: Context) {
    fun ensureScheduled() {
        val request = PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .setRequiresStorageNotLow(true)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WorkName,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    private companion object {
        const val WorkName = "daily-backup"
    }
}

class BackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : StartupWorker(appContext, params) {
    override suspend fun doReadyWork(): Result {
        if (!applicationContext.appStartup.awaitMaintenanceWindow()) return Result.retry()
        return runBackupWork { GlobalContext.get().get<BackupService>().backupIfConfigured() }
    }
}

internal suspend fun runBackupWork(attempt: suspend () -> BackupOutcome): androidx.work.ListenableWorker.Result = try {
    when (attempt()) {
        BackupOutcome.COMPLETED -> androidx.work.ListenableWorker.Result.success(workDataOf("backupOutcome" to "completed"))
        BackupOutcome.NOT_CONFIGURED -> androidx.work.ListenableWorker.Result.success(workDataOf("backupOutcome" to "skipped"))
        BackupOutcome.FAILED -> androidx.work.ListenableWorker.Result.retry()
    }
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (_: Exception) {
    androidx.work.ListenableWorker.Result.retry()
}
