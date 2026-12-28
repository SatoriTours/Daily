package com.dailysatori.core.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import com.dailysatori.core.startup.StartupWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import androidx.lifecycle.Observer
import com.dailysatori.core.task.externalFavoriteSyncTaskPayloadJson
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.AsyncTaskFamilyEnqueueResult
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.shared.db.External_favorite_source
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.FavoriteSyncProgress
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.FavoriteSyncService
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.externalfavorites.FavoriteAuthException
import com.dailysatori.service.externalfavorites.effectiveFavoriteSyncStatus
import com.dailysatori.service.externalfavorites.FavoriteRateLimitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.context.GlobalContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

internal object ExternalFavoriteTaskCancellationRegistry {
    private val runningJobs = ConcurrentHashMap<Long, Job>()

    fun register(taskId: Long, job: Job) {
        runningJobs[taskId] = job
    }

    fun unregister(taskId: Long, job: Job) {
        runningJobs.remove(taskId, job)
    }

    fun cancel(taskId: Long): Boolean = runningJobs[taskId]?.let { job ->
        job.cancel(CancellationException("外部收藏同步已取消"))
        true
    } ?: false
}

class ExternalFavoriteSyncScheduler(
    private val context: Context,
    private val asyncTaskRepo: AsyncTaskRepository? = null,
    private val asyncTaskScheduler: AsyncTaskScheduler? = null,
    private val sourceRepo: ExternalFavoriteSourceRepository? = null,
) {
    fun enqueueOrganization(sourceId: Long, afterTaskId: Long? = null): Long? {
        val repo = asyncTaskRepo ?: return null
        val prefix = "external_favorite_organize:$sourceId:"
        val dependency = afterTaskId?.let { ",\"_afterTaskId\":$it" }.orEmpty()
        val payload = """{"sourceId":$sourceId$dependency}"""
        val submission = if (afterTaskId == null) {
            repo.enqueueUniqueFamilyWithResult("external_favorite_organize", payload, "${prefix}latest", prefix)
        } else {
            repo.enqueueWithResult("external_favorite_organize", payload, "${prefix}after:$afterTaskId")
        }
        val id = submission.taskId
        // A running batch may already have taken its final pending-items snapshot.
        // Keep one successor so newly imported items cannot miss that handoff.
        if (afterTaskId == null && repo.getById(id)?.status !in setOf("queued", "retrying")) {
            return enqueueOrganization(sourceId, afterTaskId = id)
        }
        if (submission.wake) asyncTaskScheduler?.enqueue(id)
        return id
    }

    fun enqueueHistoryBatch(sourceId: Long, automatic: Boolean) {
        val repo = asyncTaskRepo ?: return
        val submission = repo.enqueueWithResult(
            type = AsyncTaskType.external_favorite_sync.name,
            payloadJson = """{"sourceId":$sourceId,"mode":"history","automatic":$automatic,"historyBatch":true}""",
            uniqueKey = externalFavoriteSyncUniqueKey(sourceId, FavoriteSyncMode.history.name, automatic),
        )
        if (submission.wake) wake()
    }

    fun enqueue(
        sourceId: Long,
        mode: String = FavoriteSyncMode.sync.name,
        automatic: Boolean = false,
    ): Long? {
        if (asyncTaskRepo != null && asyncTaskScheduler != null) {
            return enqueuePersisted(asyncTaskRepo, sourceId, mode, automatic).taskId
        }
        val request = buildExternalFavoriteSyncWorkRequest(sourceId, mode)
        WorkManager.getInstance(context).enqueueUniqueWork(
            externalFavoriteSyncWorkName(sourceId, mode),
            ExistingWorkPolicy.KEEP,
            request,
        )
        return null
    }

    internal suspend fun deliverLegacyWork(workId: UUID, sourceId: Long, mode: String, automatic: Boolean) {
        val repo = asyncTaskRepo ?: return
        legacyIngress.withLock {
            val source = sourceRepo?.getById(sourceId)
            if (source != null && externalFavoriteSourceRequiresRss(source)) return
            val work = WorkManager.getInstance(context).getWorkInfoByIdFlow(workId).first() ?: return
            if (work.state.isFinished) return
            // Older periodic requests carried exactly the same input as one-time work.
            val periodic = work.periodicityInfo != null
            if (periodic && source != null) {
                val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
                if (!canDeliverLatest(repo, source, now)) return
            }
            enqueuePersisted(repo, sourceId, mode, automatic || periodic, workId.takeUnless { periodic }?.toString())
        }
    }

    private fun enqueuePersisted(
        repo: AsyncTaskRepository,
        sourceId: Long,
        mode: String,
        automatic: Boolean,
        deliveryId: String? = null,
        kick: Boolean = true,
    ): AsyncTaskFamilyEnqueueResult {
        val key = externalFavoriteSyncUniqueKey(sourceId, mode, automatic)
        val submission = repo.enqueueUniqueFamilyWithResult(
            type = AsyncTaskType.external_favorite_sync.name,
            payloadJson = externalFavoriteSyncTaskPayloadJson(sourceId, mode, automatic),
            uniqueKey = key,
            uniqueKeyPrefix = key,
            deliveryId = deliveryId,
        )
        if (kick && submission.wake) wake()
        return submission
    }

    fun wake() {
        val request = buildExternalFavoriteQueueWorkRequest()
        WorkManager.getInstance(context).enqueueUniqueWork(
            EXTERNAL_FAVORITE_QUEUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }

    fun wakeAfter(delayMs: Long) {
        WorkManager.getInstance(context).enqueue(buildExternalFavoriteQueueDelayWorkRequest(delayMs))
    }

    fun recover() {
        val repository = asyncTaskRepo ?: return
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val (due, next) = repository.recoveryWakeups(AsyncTaskType.external_favorite_sync.name, now)
        val work = WorkManager.getInstance(context)
        if (due) work.enqueueUniqueWork(EXTERNAL_FAVORITE_QUEUE_WORK_NAME, ExistingWorkPolicy.KEEP, buildExternalFavoriteQueueWorkRequest())
        next?.let { deadline ->
            work.enqueueUniqueWork("$EXTERNAL_FAVORITE_QUEUE_WORK_NAME-recovery-$deadline", ExistingWorkPolicy.KEEP,
                buildExternalFavoriteQueueDelayWorkRequest((deadline - now).coerceAtLeast(1L)))
        }
    }

    suspend fun recoverMissedLatest() = legacyIngress.withLock {
        val repo = asyncTaskRepo ?: return@withLock
        val sources = sourceRepo ?: return@withLock
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val work = WorkManager.getInstance(context)
        var recovered = 0
        for (source in sources.getEnabled().sortedBy { it.last_sync_started_at ?: it.created_at }) {
            if (!canDeliverLatest(repo, source, now) ||
                !work.canRecoverMissedPlan(externalFavoriteSyncWorkName(source.id, "periodic"), now)) continue
            val submission = enqueuePersisted(repo, source.id, FavoriteSyncMode.recent.name, automatic = true, kick = false)
            if (submission.created && ++recovered == 4) break
        }
    }

    private fun canDeliverLatest(repo: AsyncTaskRepository, source: External_favorite_source, now: Long): Boolean =
        externalFavoriteLatestDue(source, now) && !recentAutomaticStop(repo, source, now) &&
            listOf(false, true).none { automatic ->
                repo.activeFamily(AsyncTaskType.external_favorite_sync.name,
                    externalFavoriteSyncUniqueKeyPrefix(source.id, automatic)) != null
            }

    private fun recentAutomaticStop(repo: AsyncTaskRepository, source: External_favorite_source, now: Long): Boolean {
        val interval = TimeUnit.MINUTES.toMillis(externalFavoriteAutomaticIntervalMinutes(source.provider, source.sync_interval_minutes))
        return listOf(FavoriteSyncMode.sync, FavoriteSyncMode.recent).any { mode ->
            val task = repo.getLatestByUniqueKey(externalFavoriteSyncUniqueKey(source.id, mode.name, automatic = true))
            task?.status in setOf("cancelled", "failed") &&
                task?.finished_at?.let { now - it in 0 until interval } == true
        }
    }

    suspend fun cancelSync(source: External_favorite_source) = legacyIngress.withLock {
        val sourceId = source.id
        FavoriteSyncMode.entries.forEach { mode ->
            // Finish cancelling old wrappers before dropping the fence. An in-flight delivery either
            // already has a durable row below, or will see its WorkSpec is cancelled.
            WorkManager.getInstance(context).cancelUniqueWork(externalFavoriteSyncWorkName(sourceId, mode.name)).await()
            listOf(false, true).forEach { automatic ->
                val key = externalFavoriteSyncUniqueKey(sourceId, mode.name, automatic)
                asyncTaskRepo?.getLatestByUniqueKey(key)?.id?.let { taskId ->
                    asyncTaskScheduler?.cancel(taskId)
                }
            }
        }
        cancelPeriodic(sourceId).await()
        enqueuePeriodic(source)
    }

    fun observeSync(sourceId: Long): Flow<WorkInfo?> = callbackFlow {
        val liveData = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(externalFavoriteSyncWorkName(sourceId, FavoriteSyncMode.sync.name))
        val observer = Observer<List<WorkInfo>> { infos ->
            trySend(infos.firstOrNull())
        }
        runOnMainThread {
            liveData.observeForever(observer)
        }
        awaitClose {
            runOnMainThread {
                liveData.removeObserver(observer)
            }
        }
    }

    fun enqueuePeriodic(sourceId: Long, intervalMinutes: Long) {
        val request = buildExternalFavoritePeriodicSyncWorkRequest(sourceId, intervalMinutes)
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            externalFavoriteSyncWorkName(sourceId, "periodic"),
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun enqueuePeriodic(source: External_favorite_source) {
        if (externalFavoriteSourceRequiresRss(source)) return
        if (externalFavoriteShouldSchedulePeriodic(source.enabled, source.sync_interval_minutes)) {
            val interval = externalFavoriteAutomaticIntervalMinutes(source.provider, source.sync_interval_minutes)
            enqueuePeriodic(source.id, interval)
        }
    }

    fun enqueuePeriodic(sources: List<External_favorite_source>) {
        sources.forEach(::enqueuePeriodic)
    }

    fun cancelPeriodic(sourceId: Long) =
        WorkManager.getInstance(context).cancelUniqueWork(externalFavoriteSyncWorkName(sourceId, "periodic"))

    private companion object {
        val legacyIngress = Mutex()
    }
}

private fun runOnMainThread(block: () -> Unit) {
    val mainLooper = Looper.getMainLooper()
    if (Looper.myLooper() == mainLooper) {
        block()
    } else {
        Handler(mainLooper).post(block)
    }
}

class ExternalFavoriteSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : StartupWorker(appContext, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        createExternalFavoriteForegroundInfo(applicationContext)

    override suspend fun doReadyWork(): Result {
        val sourceId = inputData.getLong(KEY_SOURCE_ID, -1L)
        val mode = externalFavoriteSyncMode(inputData.getString(KEY_MODE)) ?: return Result.failure()
        if (sourceId <= 0L) return Result.failure()

        setProgress(externalFavoriteSyncProgressData("queued", 0, DEFAULT_X_BOOKMARK_SYNC_MAX_PAGES, 0, false))
        val automatic = inputData.getBoolean(KEY_AUTOMATIC, false)
        GlobalContext.get().get<ExternalFavoriteSyncScheduler>().deliverLegacyWork(id, sourceId, mode.name, automatic)
        return Result.success()
    }

    companion object {
        const val KEY_SOURCE_ID = "source_id"
        const val KEY_MODE = "mode"
        const val KEY_AUTOMATIC = "automatic"
        const val PROGRESS_PHASE = "phase"
        const val PROGRESS_PAGES_SEEN = "pages_seen"
        const val PROGRESS_MAX_PAGES = "max_pages"
        const val PROGRESS_ITEMS_SEEN = "items_seen"
        const val PROGRESS_HISTORY_COMPLETE = "history_complete"
    }
}

/**
 * Delayed re-wake decision for a favourite sync task. Contention (blocked serial owner or a busy lease)
 * backs off by [SERIAL_CLAIM_RETRY_DELAY_MS]; anything else falls through to the immediate wake.
 */
internal fun favoriteClaimWasBusy(
    outcome: AsyncTaskRunOutcome,
    status: String?,
    runAfterMs: Long?,
    nowMs: Long,
): Boolean = when (outcome) {
    is AsyncTaskRunOutcome.Blocked -> true
    AsyncTaskRunOutcome.RetryScheduled ->
        status in setOf("queued", "retrying") && (runAfterMs == null || runAfterMs <= nowMs)
    else -> false
}

class ExternalFavoriteQueueWorker(
    appContext: Context,
    params: WorkerParameters,
) : StartupWorker(appContext, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo =
        createExternalFavoriteForegroundInfo(applicationContext)

    override suspend fun doReadyWork(): Result {
        val koin = GlobalContext.get()
        val repository = koin.get<AsyncTaskRepository>()
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        repository.markExpiredRunningForRetry(now)
        val task = repository.runnableTasksByType(AsyncTaskType.external_favorite_sync.name, now, 1).firstOrNull()
        if (task == null) {
            scheduleNextRetry(repository, now)
            ForegroundDiagnostics.workerFinished(
                ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, "skipped", null, null,
            )
            return Result.success()
        }

        ForegroundDiagnostics.workerStarted(
            ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, task.id, task.type, runAttemptCount,
        )
        run {
            val foreground = getForegroundInfo()
            ForegroundDiagnostics.requestStarted(
                ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, foreground.notificationId,
                foreground.foregroundServiceType, task.id, task.type, runAttemptCount,
            )
            try {
                setForeground(foreground)
                ForegroundDiagnostics.requestSucceeded(
                    ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, foreground.notificationId, task.id, task.type,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ForegroundDiagnostics.requestFailed(
                    ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, foreground.notificationId, task.id, task.type, error,
                )
                throw error
            }
        }
        val runner = AsyncTaskRunner(
            repository = repository,
            registry = koin.get<AsyncTaskHandlerRegistry>(),
            logger = runCatching { koin.get<AsyncTaskLogStore>() }.getOrNull()
                ?: com.dailysatori.service.asynctask.NoopAsyncTaskLogger,
            // Same terminal release as every other task type: favourite tasks can have successors too.
            wakeUp = object : com.dailysatori.service.asynctask.AsyncTaskWakeUp {
                override fun onTaskTerminal(taskId: Long) {
                    AsyncTaskScheduler(applicationContext).notifyTerminal(taskId)
                }
            },
        )
        val outcome = try {
            coroutineScope {
                val taskJob = async { runner.run(task.id) }
                ExternalFavoriteTaskCancellationRegistry.register(task.id, taskJob)
                try {
                    taskJob.await()
                } catch (error: CancellationException) {
                    if (repository.getById(task.id)?.status == AsyncTaskStatus.cancelled.name) {
                        AsyncTaskRunOutcome.Skipped
                    } else {
                        throw error
                    }
                } finally {
                    ExternalFavoriteTaskCancellationRegistry.unregister(task.id, taskJob)
                }
            }
        } catch (error: CancellationException) {
            ForegroundDiagnostics.workerCancelled(ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, task.id)
            scheduleNextRetry(repository, kotlinx.datetime.Clock.System.now().toEpochMilliseconds())
            throw error
        }
        val afterRun = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val scheduler = koin.get<ExternalFavoriteSyncScheduler>()
        val current = repository.getById(task.id)
        val cancelled = current?.status == AsyncTaskStatus.cancelled.name
        val currentRunAfter = current?.run_after_ms
        // A blocked serial claim is busy contention, not a failure: keep the original delayed re-wake so
        // the worker cannot spin, and never re-run the owner that is still holding the serial slot.
        val claimWasBusy = favoriteClaimWasBusy(outcome, current?.status, currentRunAfter, afterRun)
        // The scheduler that persists cancellation owns the lane handoff and cross-type wake-up.
        if (!cancelled && claimWasBusy) {
            scheduler.wakeAfter(SERIAL_CLAIM_RETRY_DELAY_MS)
        } else if (!cancelled &&
            repository.runnableTasksByType(AsyncTaskType.external_favorite_sync.name, afterRun, 1).isNotEmpty()
        ) {
            scheduler.wake()
        }
        scheduleNextRetry(repository, afterRun)
        // 真实终态：Blocked/RetryScheduled/Skipped/用户取消都不得冒充 completed。
        val outcomeName = if (cancelled) {
            "cancelled"
        } else {
            outcome.foregroundOutcomeName()
        }
        ForegroundDiagnostics.workerFinished(
            ForegroundDiagnostics.EXTERNAL_FAVORITE_QUEUE, outcomeName, task.id, task.type,
        )
        return Result.success()
    }

    private fun scheduleNextRetry(repository: AsyncTaskRepository, now: Long) {
        val next = repository.nextRunAfterByType(AsyncTaskType.external_favorite_sync.name, now) ?: return
        GlobalContext.get().get<ExternalFavoriteSyncScheduler>().wakeAfter((next - now).coerceAtLeast(1L))
    }
}

class ExternalFavoriteQueueDelayWorker(
    appContext: Context,
    params: WorkerParameters,
) : StartupWorker(appContext, params) {
    override suspend fun doReadyWork(): Result {
        GlobalContext.get().get<ExternalFavoriteSyncScheduler>().wake()
        return Result.success()
    }
}

internal fun externalFavoriteSyncProgressData(progress: FavoriteSyncProgress) =
    externalFavoriteSyncProgressData(
        phase = progress.phase,
        pagesSeen = progress.pagesSeen,
        maxPages = progress.maxPages,
        itemsSeen = progress.itemsSeen,
        historyComplete = progress.historyComplete,
    )

internal fun externalFavoriteSyncProgressData(
    phase: String,
    pagesSeen: Int,
    maxPages: Int,
    itemsSeen: Int,
    historyComplete: Boolean,
) = workDataOf(
    ExternalFavoriteSyncWorker.PROGRESS_PHASE to phase,
    ExternalFavoriteSyncWorker.PROGRESS_PAGES_SEEN to pagesSeen,
    ExternalFavoriteSyncWorker.PROGRESS_MAX_PAGES to maxPages,
    ExternalFavoriteSyncWorker.PROGRESS_ITEMS_SEEN to itemsSeen,
    ExternalFavoriteSyncWorker.PROGRESS_HISTORY_COMPLETE to historyComplete,
)

internal fun externalFavoriteSyncWorkName(sourceId: Long, mode: String): String =
    "external-favorite-sync-$sourceId-$mode"

internal fun externalFavoriteSyncUniqueKey(sourceId: Long, mode: String, automatic: Boolean = false): String =
    if (automatic) "external_favorite_auto_sync:$sourceId:$mode" else "external_favorite_sync:$sourceId:$mode"

internal fun externalFavoriteSyncUniqueKeyPrefix(sourceId: Long, automatic: Boolean = false): String =
    if (automatic) "external_favorite_auto_sync:$sourceId:" else "external_favorite_sync:$sourceId:"

internal fun buildExternalFavoriteQueueWorkRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<ExternalFavoriteQueueWorker>()
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        )
        .build()

internal fun buildExternalFavoriteQueueDelayWorkRequest(delayMs: Long): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<ExternalFavoriteQueueDelayWorker>()
        .setInitialDelay(delayMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        .build()

internal fun buildExternalFavoriteSyncWorkRequest(
    sourceId: Long,
    mode: String = FavoriteSyncMode.sync.name,
): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<ExternalFavoriteSyncWorker>()
        .setInputData(
            workDataOf(
                ExternalFavoriteSyncWorker.KEY_SOURCE_ID to sourceId,
                ExternalFavoriteSyncWorker.KEY_MODE to mode,
            ),
        )
        .build()

internal fun buildExternalFavoritePeriodicSyncWorkRequest(
    sourceId: Long,
    intervalMinutes: Long,
): PeriodicWorkRequest {
    val constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()
    return PeriodicWorkRequestBuilder<ExternalFavoriteSyncWorker>(intervalMinutes, TimeUnit.MINUTES)
        .setInputData(
            workDataOf(
                ExternalFavoriteSyncWorker.KEY_SOURCE_ID to sourceId,
                ExternalFavoriteSyncWorker.KEY_MODE to FavoriteSyncMode.sync.name,
                ExternalFavoriteSyncWorker.KEY_AUTOMATIC to true,
            ),
        )
        .setConstraints(constraints)
        .setInitialDelay(intervalMinutes, TimeUnit.MINUTES)
        .build()
}

internal fun externalFavoriteSyncMode(value: String?): FavoriteSyncMode? =
    FavoriteSyncMode.entries.firstOrNull { it.name == value }

internal fun externalFavoriteShouldSchedulePeriodic(enabled: Long, intervalMinutes: Long): Boolean =
    enabled == 1L && intervalMinutes > 0L

internal fun externalFavoriteLatestDue(source: External_favorite_source, now: Long): Boolean {
    val status = source.effectiveFavoriteSyncStatus()
    if (!externalFavoriteShouldSchedulePeriodic(source.enabled, source.sync_interval_minutes) ||
        source.removed_at != 0L || externalFavoriteSourceRequiresRss(source) ||
        status in setOf("paused", "auth_required", "auth_check_required", "rss_required")
    ) return false
    val reset = source.rate_limit_reset_at
    if (reset != null && reset > now || status == "rate_limited" && reset == null) return false
    val interval = TimeUnit.MINUTES.toMillis(externalFavoriteAutomaticIntervalMinutes(source.provider, source.sync_interval_minutes))
    val anchor = maxOf(source.last_success_at ?: source.created_at,
        source.last_sync_started_at ?: 0L, source.last_sync_completed_at ?: 0L)
    return now >= anchor && now - anchor >= interval
}

internal fun externalFavoriteSourceRequiresRss(source: External_favorite_source): Boolean =
    source.provider == ExternalFavoriteProvider.X.id && !source.usesXRssTransport()

internal fun externalFavoriteAutomaticIntervalMinutes(provider: String, configuredMinutes: Long): Long =
    if (provider == com.dailysatori.service.externalfavorites.ExternalFavoriteProvider.X.id) {
        configuredMinutes.coerceAtLeast(X_AUTOMATIC_SYNC_INTERVAL_MINUTES)
    } else {
        configuredMinutes
    }

internal const val X_AUTOMATIC_SYNC_INTERVAL_MINUTES = 24L * 60L

internal const val DEFAULT_X_BOOKMARK_SYNC_MAX_PAGES = 250

private fun createExternalFavoriteForegroundInfo(context: Context): ForegroundInfo {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                EXTERNAL_FAVORITE_CHANNEL_ID,
                "外部收藏同步",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }
    val notification = NotificationCompat.Builder(context, EXTERNAL_FAVORITE_CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Daily Satori")
        .setContentText("正在同步外部收藏…")
        .setOngoing(true)
        .setSilent(true)
        .build()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ForegroundInfo(
            EXTERNAL_FAVORITE_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    } else {
        ForegroundInfo(EXTERNAL_FAVORITE_NOTIFICATION_ID, notification)
    }
}

private const val EXTERNAL_FAVORITE_CHANNEL_ID = "external_favorite_sync"
private const val EXTERNAL_FAVORITE_NOTIFICATION_ID = 3101
private const val EXTERNAL_FAVORITE_QUEUE_WORK_NAME = "external-favorite-sync-queue"
private const val SERIAL_CLAIM_RETRY_DELAY_MS = 5_000L

internal fun externalFavoriteSyncFailureResult(error: Exception): ListenableWorker.Result = when (error) {
    is FavoriteAuthException -> ListenableWorker.Result.failure()
    is FavoriteRateLimitException -> ListenableWorker.Result.failure()
    else -> ListenableWorker.Result.retry()
}
