package com.dailysatori.core.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dailysatori.core.startup.appStartup
import com.dailysatori.platform.PlatformContext
import com.dailysatori.service.diagnostics.*
import com.dailysatori.service.security.DatabaseRelationAudit
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class DatabaseRelationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = audit(runAttemptCount) {
        if (!applicationContext.appStartup.awaitMaintenanceWindow()) throw IOException("Database not ready")
        DatabaseRelationAudit.healthy(PlatformContext(applicationContext))
    }

    companion object {
        internal const val NAME = "daily-database-relations"

        fun ensureScheduled(context: Context) = WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            NAME, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DatabaseRelationWorker>(1, TimeUnit.DAYS)
                .setInitialDelay(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiresDeviceIdle(true).build()).build(),
        )

        internal suspend fun audit(attempt: Int, read: suspend () -> Boolean): Result {
            val healthy = try { read() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (unreadable: Exception) {
                currentCoroutineContext().ensureActive()
                DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_FAILED, DiagnosticSource.DATABASE,
                    DiagnosticLevel.WARNING, mapOf("relationAudit" to "incomplete", "attempt" to attempt.toString()), unreadable)
                return if (attempt < 2) Result.retry() else Result.failure()
            }
            DiagnosticLog.diagnostics.emit(if (healthy) DiagnosticCode.OPERATION_END else DiagnosticCode.OPERATION_FAILED,
                DiagnosticSource.DATABASE, if (healthy) DiagnosticLevel.INFO else DiagnosticLevel.ERROR,
                mapOf("relationAudit" to if (healthy) "healthy" else "violated"))
            // Periodic failures roll over to the next interval. No repair, no immediate retry.
            return if (healthy) Result.success() else Result.failure()
        }
    }
}
