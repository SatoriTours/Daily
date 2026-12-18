package com.dailysatori.core.worker

import android.content.Context
import androidx.work.Constraints
import com.dailysatori.core.startup.StartupWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.flow.first
import com.dailysatori.service.weekly.latestDueWeeklySummaryRange
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.dailysatori.service.weekly.WeeklySummaryService
import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.koin.core.context.GlobalContext
import java.util.concurrent.TimeUnit

class WeeklySummaryScheduler(private val context: Context) {
    fun ensureScheduled() {
        val request = PeriodicWorkRequestBuilder<WeeklySummaryWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(nextWeeklySummaryDelayMs(), TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    internal suspend fun recoverMissed(service: WeeklySummaryService) {
        val now = Clock.System.now()
        val range = latestDueWeeklySummaryRange(now)
        if (!service.shouldRunScheduled(range)) return
        val work = WorkManager.getInstance(context)
        if (!work.canRecoverMissedPlan(WORK_NAME, now.toEpochMilliseconds())) return
        val catchUpName = "$WORK_NAME-missed-${range.first}"
        if (work.getWorkInfosForUniqueWorkFlow(catchUpName).first().isNotEmpty()) return
        work.enqueueUniqueWork(catchUpName, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<WeeklySummaryWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true).build())
                .setInputData(workDataOf(CATCHUP_WEEK_START to range.first))
                .build())
    }

    private companion object {
        const val WORK_NAME = "weekly-summary"
    }
}

class WeeklySummaryWorker(
    appContext: Context,
    params: WorkerParameters,
) : StartupWorker(appContext, params) {
    override suspend fun doReadyWork(): Result {
        val service = GlobalContext.get().get<WeeklySummaryService>()
        if (GlobalContext.get().get<com.dailysatori.data.repository.SettingRepository>()
                .get("transfer.background_hold") == "true") return Result.success()
        val range = latestDueWeeklySummaryRange()
        val intended = inputData.getLong(CATCHUP_WEEK_START, -1)
        if (intended >= 0 && intended != range.first) return Result.success()
        // An attempted weekly AI call has no per-request checkpoint; never silently replay it.
        return if (service.checkAndGenerate(range)) Result.success() else Result.failure()
    }
}

private const val CATCHUP_WEEK_START = "catchup_week_start"

internal fun nextWeeklySummaryDelayMs(
    now: kotlinx.datetime.Instant = Clock.System.now(),
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): Long {
    val localNow = now.toLocalDateTime(timeZone)
    val daysUntilMonday = (8 - localNow.date.dayOfWeek.value) % 7
    var dueDate = localNow.date.plus(daysUntilMonday, DateTimeUnit.DAY)
    val dueTime = LocalTime(3, 0)
    if (daysUntilMonday == 0 && localNow.time >= dueTime) {
        dueDate = dueDate.plus(7, DateTimeUnit.DAY)
    }
    val due = LocalDateTime(dueDate, dueTime).toInstant(timeZone)
    return (due.toEpochMilliseconds() - now.toEpochMilliseconds()).coerceAtLeast(0L)
}
