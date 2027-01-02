package com.dailysatori.core.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import com.dailysatori.core.startup.StartupWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.await
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dailysatori.DailySatoriApplication
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.data.repository.AsyncTaskCancellationSnapshot
import com.dailysatori.data.repository.AsyncTaskCancellationTarget
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.REDUNDANT_ARTICLE_AI_WAKEUP
import com.dailysatori.data.repository.ReminderAiBatchRepository
import com.dailysatori.core.task.ReminderAiParseTaskHandler
import com.dailysatori.core.task.reminderAiParseTaskPayloadJson
import com.dailysatori.core.task.retireSupersededNewsWork
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.asynctask.isSerialAsyncTaskType
import com.dailysatori.service.asynctask.NoopAsyncTaskLogger
import com.dailysatori.service.diary.isCloudSpeechTaskPayload
import com.dailysatori.shared.db.Async_task
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import com.dailysatori.service.unifiednews.dueUnifiedNewsWindows
import com.dailysatori.service.unifiednews.tickDueAtMs
import org.koin.core.context.GlobalContext
import java.util.concurrent.TimeUnit

class AsyncTaskScheduler(private val context: Context) {
    internal fun wakeCommittedReminder(taskId: Long) {
        val app = context.applicationContext as DailySatoriApplication
        app.applicationScope.launchCommittedReminderWakeup(taskId) { id ->
            enqueuePending(id)?.await()
        }
    }

    fun enqueue(taskId: Long) {
        enqueuePending(taskId)
    }

    private fun enqueuePending(taskId: Long): Operation? {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val task = repo.getById(taskId) ?: return null
        val now = Clock.System.now().toEpochMilliseconds()
        if (!task.isPending()) return null
        val runAfter = task.run_after_ms
        val delayed = if (runAfter != null && runAfter > now) enqueueRetry(taskId, runAfter) else null
        val newsDeadline = enqueueNewsSyncDeadline(repo, task, now)
        // Enqueue is also a queue kick: a superseded head may have left another target up next.
        val next = if (isSerialAsyncTaskType(task.type)) repo.serialHeads(task.type, now)
            .let { heads -> heads.firstOrNull { it.id == taskId } ?: heads.firstOrNull() } else task
        return if (next != null && repo.canScheduleNow(next, now)) {
            enqueueWork(asyncTaskWorkName(next.id), next)
        } else delayed ?: newsDeadline
    }

    fun notifyTerminal(ownerTaskId: Long, recoverOthers: Boolean = false) {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val owner = repo.getById(ownerTaskId) ?: return
        if (owner.status in repo.activeStatusNames()) return
        val now = Clock.System.now().toEpochMilliseconds()
        val ownerIdentity = ownerTaskId.toString() + "-" + (owner.finished_at ?: 0L)
        val favoriteOwner = owner.type == AsyncTaskType.external_favorite_sync.name
        val targets = repo.successorIdsOf(ownerTaskId).toMutableSet()
        // Compaction already leaves a wake for the queue. Replayed legacy WorkSpecs never owned it.
        if (!favoriteOwner && owner.last_error_code != REDUNDANT_ARTICLE_AI_WAKEUP) {
            repo.serialHeads(owner.type, now).mapTo(targets) { it.id }
        }
        // The dedicated favourite worker drains its own lane; only explicit cross-type dependencies escape it.
        val woken = targets.mapNotNull(repo::getById)
            .filter { (!favoriteOwner || it.type != owner.type) && repo.canScheduleNow(it, now) }
        woken.forEach { enqueueWork(asyncTaskWakeUpWorkName(it.id, ownerIdentity), it) }
        // Some handlers insert follow-up tasks without scheduling them. Don't re-enqueue this release's targets.
        if (recoverOthers) AsyncTaskHealthScheduler(context).request()
    }

    fun scheduleDatabaseRetry(taskId: Long) {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val task = repo.getById(taskId)?.takeIf { it.status == AsyncTaskStatus.retrying.name } ?: return
        val deadline = task.run_after_ms ?: return
        enqueueRetry(taskId, deadline)
        val now = Clock.System.now().toEpochMilliseconds()
        if (task.type == AsyncTaskType.remote_article_sync.name) {
            // A failed attempt releases the news prerequisite without releasing ordinary task chains.
            repo.successorIdsOf(taskId).mapNotNull(repo::getById).filter { repo.canScheduleNow(it, now) }
                .forEach { enqueueWork(asyncTaskWakeUpWorkName(it.id, "$taskId-retry-$deadline"), it) }
        }
        for (head in repo.serialHeads(task.type, now)) {
            if (head.id == taskId || !repo.canScheduleNow(head, now)) continue
            enqueueWork(asyncTaskWakeUpWorkName(head.id, "$taskId-retry-$deadline"), head)
        }
    }

    fun enqueueRetry(taskId: Long, runAfterMs: Long): Operation? {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val task = repo.getById(taskId)?.takeIf { it.isPending() } ?: return null
        val now = Clock.System.now().toEpochMilliseconds()
        return enqueueWork(asyncTaskRetryWorkName(taskId, runAfterMs), task, asyncTaskRetryDelayMs(runAfterMs, now))
    }

    private fun enqueueNewsSyncDeadline(repo: AsyncTaskRepository, task: Async_task, now: Long): Operation? {
        val deadline = repo.newsSyncWaitDeadline(task, now) ?: return null
        return enqueueWork("async-task-news-sync-deadline-${task.id}", task, asyncTaskRetryDelayMs(deadline, now))
    }

    // Release wakes use a name independent of an older WorkManager attempt that's still finishing.
    fun enqueueManualOpportunity(taskId: Long) {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val task = repo.getById(taskId) ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        if (task.type == "news_opportunity_analysis" && task.priority >= 10 && repo.canScheduleNow(task, now)) {
            // A previous WorkSpec for the same task can still be finishing or waiting on its old delay.
            enqueueWork(asyncTaskWakeUpWorkName(taskId, "manual-opportunity"), task)
        } else {
            enqueue(taskId)
        }
    }

    private fun enqueueWork(name: String, task: Async_task, delayMs: Long = 0): Operation =
        WorkManager.getInstance(context).enqueueUniqueWork(
            name,
            ExistingWorkPolicy.KEEP,
            buildAsyncTaskWorkRequest(
                task.id, task.type, initialDelayMs = delayMs, payloadJson = task.payload_json,
            ),
        )

    fun enqueueSequential(chainName: String, taskIds: List<Long>) {
        if (taskIds.isEmpty()) return
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        // Durable predecessors govern ordering across restarts and retries.
        // Each task has its own unique work, so KEEP cannot discard a new chain tail.
        repo.linkSequentialTasks(taskIds)
        taskIds.forEach(::enqueue)
    }

    fun cancel(taskId: Long) {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val finishedAt = Clock.System.now().toEpochMilliseconds()
        val cancelled = repo.cancelActive(taskId, finishedAt)
        val type = cancelled?.type
            ?: repo.getById(taskId)?.takeIf { it.status == AsyncTaskStatus.cancelled.name }?.type
            ?: return
        if (type == AsyncTaskType.external_favorite_sync.name) {
            if (cancelled != null) completeCancellation(repo, listOf(cancelled), finishedAt)
            return
        }
        // Some other callers persist a cancellation before asking the scheduler to stop the work.
        stopExecution(taskId)
        notifyTerminal(taskId)
    }

    /**
     * The single cancellation path for a previewed snapshot: persist the real targets, stop their
     * execution and wake successors. Returns what was actually cancelled so callers can tell a no-op
     * from success without writing a second cancellation themselves.
     */
    fun cancelSnapshot(snapshot: AsyncTaskCancellationSnapshot): List<AsyncTaskCancellationTarget> {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val finishedAt = Clock.System.now().toEpochMilliseconds()
        val cancelled = repo.cancelActiveSnapshot(snapshot, finishedAt)
        completeCancellation(repo, cancelled, finishedAt)
        return cancelled
    }

    private fun stopExecution(taskId: Long) {
        ExternalFavoriteTaskCancellationRegistry.cancel(taskId)
        WorkManager.getInstance(context).cancelAllWorkByTag(asyncTaskWorkTag(taskId))
    }

    private fun completeCancellation(
        repo: AsyncTaskRepository,
        cancelled: List<AsyncTaskCancellationTarget>,
        finishedAt: Long,
    ) {
        if (cancelled.isEmpty()) return
        cancelled.forEach { stopExecution(it.id) }
        val now = Clock.System.now().toEpochMilliseconds()
        val targets = linkedMapOf<Long, Pair<Long, Async_task>>()
        // Discover explicit successors once, after the whole snapshot has transitioned.
        repo.dueSuccessorsOf(cancelled.mapTo(hashSetOf()) { it.id }, now).forEach { (ownerId, task) ->
            targets[task.id] = ownerId to task
        }
        cancelled.distinctBy { it.type }.forEach { owner ->
            repo.serialHeads(owner.type, now).forEach { targets.putIfAbsent(it.id, owner.id to it) }
        }
        var wakeFavorites = false
        targets.values.forEach { (ownerId, task) ->
            if (!repo.canScheduleNow(task, now)) return@forEach
            if (task.type == AsyncTaskType.external_favorite_sync.name) wakeFavorites = true
            else enqueueWork(asyncTaskWakeUpWorkName(task.id, "$ownerId-$finishedAt"), task)
        }
        if (wakeFavorites) ExternalFavoriteSyncScheduler(context).wake()
    }

    fun recoverAfterProcessStart() {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        GlobalContext.get().get<ReminderAiBatchRepository>().reconcileScheduleIntents()
        GlobalContext.get().get<ReminderAiBatchRepository>().reconcileOrphanedActiveBatches(
            taskType = ReminderAiParseTaskHandler.TYPE,
            payloadForBatch = ::reminderAiParseTaskPayloadJson,
            uniqueKeyForBatch = { "reminder_ai_parse:$it" },
        )
        val startup = Clock.System.now()
        val timeZone = TimeZone.currentSystemDefault()
        dueUnifiedNewsWindows(startup, timeZone).maxOfOrNull { it.tickDueAtMs(timeZone) }
            ?.let { retireSupersededNewsWork(repo, it, timeZone = timeZone) }
        repo.markRunningForRetryAfterProcessRestart(startup.toEpochMilliseconds())
        repo.reconcileArticleAiWakeups()
        // Repair leases before any UI or worker can start new tasks. Enqueue on IO afterwards.
    }

    fun recoverAndEnqueueRunnable() = recoverAndEnqueueRunnable {}

    internal fun recoverAndEnqueueRunnable(repair: () -> Unit) {
        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val now = Clock.System.now().toEpochMilliseconds()
        repo.markExpiredRunningForRetry(now)
        repair()
        repo.assistantHeads(now).forEach { task ->
            if (repo.canScheduleNow(task, now)) enqueueWork(asyncTaskWorkName(task.id), task)
        }
        val serialTypes = hashSetOf<String>()
        repo.runnableTasks(now, Long.MAX_VALUE).forEach { task ->
            if (task.type == AsyncTaskType.assistant_turn.name) return@forEach
            if (task.type == AsyncTaskType.external_favorite_sync.name) return@forEach
            enqueueNewsSyncDeadline(repo, task, now)
            if (isSerialAsyncTaskType(task.type) && !serialTypes.add(task.type)) return@forEach
            if (repo.canScheduleNow(task, now)) {
                enqueueWork(asyncTaskWorkName(task.id), task)
            }
        }
        repo.futureRetryingTasks(now).forEach { task ->
            if (task.type == AsyncTaskType.external_favorite_sync.name) return@forEach
            task.run_after_ms?.let { enqueueRetry(task.id, it) }
        }
    }

    private fun AsyncTaskRepository.serialHeads(type: String, now: Long): List<Async_task> = when {
        type == AsyncTaskType.assistant_turn.name -> assistantHeads(now)
        isSerialAsyncTaskType(type) -> runnableTasksByType(type, now, 1)
        else -> emptyList()
    }

    private fun AsyncTaskRepository.canScheduleNow(task: Async_task, now: Long): Boolean =
        task.isPending() && (task.run_after_ms ?: Long.MIN_VALUE) <= now &&
            !waitingForPredecessor(task.id, now) &&
            (!isSerialAsyncTaskType(task.type) || serialClaimBlocker(task.id, now) == null)

    private fun Async_task.isPending(): Boolean =
        status == AsyncTaskStatus.queued.name || status == AsyncTaskStatus.retrying.name
}

class GenericAsyncTaskWorker(
    appContext: Context,
    params: WorkerParameters,
) : StartupWorker(appContext, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo = createAsyncTaskForegroundInfo(
        applicationContext,
        inputData.getLong(KEY_TASK_ID, -1L),
        inputData.getString(KEY_TASK_TYPE).orEmpty(),
    )

    override suspend fun doReadyWork(): Result {
        val taskId = inputData.getLong(KEY_TASK_ID, -1L)
        if (taskId <= 0L) return Result.failure()

        val repo = GlobalContext.get().get<AsyncTaskRepository>()
        val taskType = inputData.getString(KEY_TASK_TYPE) ?: repo.getById(taskId)?.type
        if (taskType == "external_favorite_sync") {
            if (repo.getById(taskId)?.status in setOf(AsyncTaskStatus.queued.name, AsyncTaskStatus.retrying.name)) {
                GlobalContext.get().get<ExternalFavoriteSyncScheduler>().wake()
            }
            return Result.success()
        }
        ForegroundDiagnostics.workerStarted(
            ForegroundDiagnostics.ASYNC_TASK, taskId, taskType, runAttemptCount,
        )
        val scheduler = AsyncTaskScheduler(applicationContext)
        val runner = AsyncTaskRunner(
            repository = repo,
            registry = GlobalContext.get().get<AsyncTaskHandlerRegistry>(),
            logger = runCatching { GlobalContext.get().get<AsyncTaskLogStore>() }.getOrNull() ?: NoopAsyncTaskLogger,
            beforeExecute = {
                if (isLongRunningAsyncTask(taskType)) enterForeground(taskId, taskType.orEmpty())
            },
        )
        val outcome = try {
            runner.run(taskId)
        } catch (error: CancellationException) {
            ForegroundDiagnostics.workerCancelled(ForegroundDiagnostics.ASYNC_TASK, taskId)
            scheduler.scheduleDatabaseRetry(taskId)
            throw error
        }
        val result = when (outcome) {
            AsyncTaskRunOutcome.Succeeded -> {
                scheduler.notifyTerminal(taskId, recoverOthers = true)
                Result.success()
            }
            AsyncTaskRunOutcome.Skipped -> {
                if (repo.getById(taskId)?.status == AsyncTaskStatus.cancelled.name) scheduler.notifyTerminal(taskId)
                Result.success()
            }
            is AsyncTaskRunOutcome.Blocked -> Result.success()
            AsyncTaskRunOutcome.Failed -> {
                scheduler.notifyTerminal(taskId, recoverOthers = true)
                if (inputData.getBoolean(KEY_CONTINUE_CHAIN_ON_FAILURE, false)) Result.success() else Result.failure()
            }
            AsyncTaskRunOutcome.RetryScheduled -> {
                scheduler.scheduleDatabaseRetry(taskId)
                Result.success()
            }
        }
        ForegroundDiagnostics.workerFinished(
            ForegroundDiagnostics.ASYNC_TASK, outcome.foregroundOutcomeName(), taskId, taskType,
        )
        return result
    }

    private suspend fun enterForeground(taskId: Long, taskType: String) {
        val foreground = createAsyncTaskForegroundInfo(applicationContext, taskId, taskType)
        ForegroundDiagnostics.requestStarted(
            ForegroundDiagnostics.ASYNC_TASK, foreground.notificationId, foreground.foregroundServiceType,
            taskId, taskType, runAttemptCount,
        )
        try {
            setForeground(foreground)
            ForegroundDiagnostics.requestSucceeded(
                ForegroundDiagnostics.ASYNC_TASK, foreground.notificationId, taskId, taskType,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ForegroundDiagnostics.requestFailed(
                ForegroundDiagnostics.ASYNC_TASK, foreground.notificationId, taskId, taskType, error,
            )
            throw error
        }
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_TASK_TYPE = "task_type"
        const val KEY_CONTINUE_CHAIN_ON_FAILURE = "continue_chain_on_failure"
    }
}

internal fun asyncTaskWorkName(taskId: Long): String = "async-task-$taskId"
internal fun asyncTaskWorkTag(taskId: Long): String = "async-task-id-$taskId"
internal fun asyncTaskRetryWorkName(taskId: Long, runAfterMs: Long): String = "async-task-retry-$taskId-$runAfterMs"
/** Independent of [asyncTaskWorkName]: a delayed or running attempt of the same task cannot swallow it. */
internal fun asyncTaskWakeUpWorkName(successorTaskId: Long, ownerIdentity: String): String =
    "async-task-wake-" + ownerIdentity + "-" + successorTaskId
internal fun asyncTaskRetryDelayMs(runAfterMs: Long, nowMs: Long): Long = (runAfterMs - nowMs).coerceAtLeast(0L)

internal fun buildAsyncTaskWorkRequest(
    taskId: Long,
    taskType: String? = null,
    continueChainOnFailure: Boolean = false,
    initialDelayMs: Long = 0L,
    payloadJson: String? = null,
): OneTimeWorkRequest {
    val builder = OneTimeWorkRequestBuilder<GenericAsyncTaskWorker>()
        .addTag(asyncTaskWorkTag(taskId))
        .setInputData(
            workDataOf(
                GenericAsyncTaskWorker.KEY_TASK_ID to taskId,
                GenericAsyncTaskWorker.KEY_TASK_TYPE to taskType,
                GenericAsyncTaskWorker.KEY_CONTINUE_CHAIN_ON_FAILURE to continueChainOnFailure,
            ),
        )
    if (isNetworkAsyncTask(taskType, payloadJson)) {
        builder.setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        )
    }
    if (initialDelayMs > 0L) {
        builder.setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
    } else if (taskType == ReminderAiParseTaskHandler.TYPE) {
        builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
    }
    return builder.build()
}

private fun createAsyncTaskForegroundInfo(context: Context, taskId: Long, taskType: String): ForegroundInfo {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(ASYNC_TASK_CHANNEL_ID, "后台任务", NotificationManager.IMPORTANCE_LOW),
        )
    }
    val notification = NotificationCompat.Builder(context, ASYNC_TASK_CHANNEL_ID)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle("Daily Satori")
        .setContentText(asyncTaskNotificationText(taskType))
        .setOngoing(true)
        .setSilent(true)
        .build()
    val notificationId = ASYNC_TASK_NOTIFICATION_BASE + (taskId % 1000).toInt()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
        ForegroundInfo(notificationId, notification)
    }
}

private fun asyncTaskNotificationText(taskType: String): String = when (taskType) {
    "assistant_turn" -> "个人助手正在处理，可切换到其他应用…"
    ReminderAiParseTaskHandler.TYPE -> "正在解析提醒…"
    "external_favorite_sync" -> "正在同步外部收藏…"
    "save_article" -> "正在保存并整理文章…"
    "remote_article_reprocess" -> "正在整理收藏文章…"
    "diary_thread_summarize" -> "正在整理日记续写…"
    else -> "正在执行后台任务…"
}

internal fun isNetworkAsyncTask(type: String?, payloadJson: String? = null): Boolean = when {
    type == "diary_attachment_transcribe" -> isCloudSpeechTaskPayload(payloadJson)
    else -> type in NETWORK_TASK_TYPES
}

private val NETWORK_TASK_TYPES = setOf(
    "article_ai",
    "news_opportunity_analysis",
    "assistant_turn",
    "article_cover_download",
    "sms_reminder_parse",
    "external_favorite_organize",
    "save_article",
    "remote_article_sync",
    "remote_news_fetch",
    "external_favorite_sync",
    "article_memory_extract",
    "remote_article_reprocess",
    "book_viewpoint_generate",
    "diary_attachment_transcribe",
    "diary_knowledge_extract",
    "diary_thread_summarize",
    "reminder_ai_parse",
)

private val LONG_RUNNING_TASK_TYPES = setOf(
    "assistant_turn",
    "sms_reminder_parse",
    "external_favorite_organize",
    "save_article",
    "external_favorite_sync",
    "remote_article_reprocess",
)

internal fun isLongRunningAsyncTask(type: String?): Boolean = type in LONG_RUNNING_TASK_TYPES

private const val ASYNC_TASK_CHANNEL_ID = "async_tasks"
private const val ASYNC_TASK_NOTIFICATION_BASE = 2000
