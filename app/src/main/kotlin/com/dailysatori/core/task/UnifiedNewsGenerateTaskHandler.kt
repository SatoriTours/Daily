package com.dailysatori.core.task

import com.dailysatori.core.worker.shouldRetryUnifiedNews
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import com.dailysatori.service.remotenews.RemoteNewsApiSyncService
import com.dailysatori.service.remotenews.XTimelineSyncService
import com.dailysatori.service.remotenews.activeNewsConfig
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryStatus
import com.dailysatori.service.unifiednews.UnifiedNewsGenerationExit
import com.dailysatori.service.unifiednews.UnifiedNewsGenerationResult
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryService
import com.dailysatori.service.unifiednews.UnifiedNewsTickDecision
import com.dailysatori.service.unifiednews.dueUnifiedNewsWindows
import com.dailysatori.service.unifiednews.tickDueAtMs
import com.dailysatori.service.unifiednews.unifiedNewsTickDecision
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

@Serializable
data class UnifiedNewsGenerateTaskPayload(
    val force: Boolean,
    val ignoreSourceTimeFilter: Boolean,
    val mode: String,
    /** Tick identity of the scheduled window; null for manual refresh and legacy tasks. */
    val tickDueAtMs: Long? = null,
)

class UnifiedNewsGenerateTaskHandler(
    private val summaryService: UnifiedNewsSummaryService? = null,
    articleQueue: UnifiedNewsArticleQueue? = null,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val latestSuccessfulAt: () -> Long? = { summaryService?.latestSuccessfulGeneratedAt() },
    /** Execution-identity check: only the run that still owns the task lease may write its result. */
    private val leaseIsHeld: (Long, String) -> Boolean = { _, _ -> true },
    private val taskRepo: AsyncTaskRepository? = null,
    private val syncContinuations: UnifiedNewsSyncContinuations? = null,
    private val generateDaily: (suspend (
        force: Boolean,
        ignoreSourceTimeFilter: Boolean,
        persistGuard: (() -> Boolean)?,
        onStage: (suspend (String) -> Unit)?,
    ) -> UnifiedNewsGenerationResult)? = null,
) : AsyncTaskHandler {
    private val articleQueue = articleQueue
    override val type: String = TYPE

    override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val payload = decodeTaskPayload<UnifiedNewsGenerateTaskPayload>(
            payloadJson,
            Json { ignoreUnknownKeys = true },
        ) ?: return AsyncTaskExecutionResult.PermanentFailure("invalid_payload", "远程新闻任务参数无效")
        val duplicate = duplicateTickDecision(payload)
        if (duplicate != null) {
            // Final guard: a tick that a newer tick replaced, or that already produced a summary,
            // must not spend another AI call.
            reporter.report(2, 2, "本次窗口已覆盖，跳过重复生成",
                checkpointJson = """{"stage":"skipped","tickDecision":"${duplicate.name}"}""")
            summaryStage(if (duplicate == UnifiedNewsTickDecision.SKIP_STALE) "skipped_superseded" else "already_present")
            return AsyncTaskExecutionResult.Success()
        }
        reporter.report(0, 2, "正在收集远程新闻", checkpointJson = """{"stage":"collecting"}""")
        val lease = reporter.executionLease
        val persistGuard: () -> Boolean = {
            (lease == null || leaseIsHeld(lease.taskId, lease.owner)) && duplicateTickDecision(payload) == null
        }
        // Every stage below is a real boundary the service reports; collection completing is the first one,
        // and the AI stages are only claimed once the service actually reached them.
        val beganNanos = System.nanoTime()
        var persisted = false
        val result = try {
            val onStage: suspend (String) -> Unit = { stage ->
                if (stage == "persisted") persisted = true
                // Reported as it happens, with a monotonic elapsed so the export shows start/end and duration.
                val elapsedMs = (System.nanoTime() - beganNanos) / 1_000_000
                reporter.report(1, 2, unifiedNewsStageMessage(stage),
                    checkpointJson = "{\"stage\":\"" + stage + "\",\"runElapsedMs\":" + elapsedMs + "}")
            }
            val retryIfSyncUnavailable = syncFallback(taskId)
            val (force, ignoreSourceTimeFilter) = payload
            generateDaily?.invoke(force, ignoreSourceTimeFilter, persistGuard, onStage)
                ?: requireNotNull(summaryService).generateDaily(
                    force = force, ignoreSourceTimeFilter = ignoreSourceTimeFilter,
                    persistGuard = persistGuard, onStage = onStage, retryIfSyncUnavailable = retryIfSyncUnavailable,
                    now = Instant.fromEpochMilliseconds(nowMs()),
                    keepSuccessfulOnNoMaterial = payload.mode == MODE_DUE,
                    generationTaskId = taskId,
                )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A raw exception message must never reach the task log/export: classify it into safe constants.
            summaryStage("failed")
            return safeGenerationFailure(error)
        }
        if (result.exit == UnifiedNewsGenerationExit.SUPERSEDED) {
            summaryStage("skipped_superseded")
            reporter.report(2, 2, result.message.orEmpty(), checkpointJson = """{"stage":"skipped"}""")
            return AsyncTaskExecutionResult.Success()
        }
        if (result.deferred) {
            // Congestion deferred the whole generation: keep the message visible, retry soon, spend no attempt.
            reporter.report(1, 2, result.message ?: "AI 服务繁忙，稍后自动继续",
                checkpointJson = """{"stage":"deferred"}""")
            return AsyncTaskExecutionResult.Yield(delayMs = QUEUE_DEFERRED_RESUME_MS)
        }
        summaryStage(when {
            result.success && result.status == UnifiedNewsSummaryStatus.SUCCESS -> if (persisted) "persisted" else "already_present"
            result.success && result.status == UnifiedNewsSummaryStatus.EMPTY -> "empty"
            else -> "failed"
        })
        reporter.report(1, 2, result.message ?: "正在生成新闻汇总", checkpointJson = """{"stage":"generated"}""")

        if (result.success) {
            articleQueue?.enqueueLatest()
            reporter.report(2, 2, result.message ?: "远程新闻已更新", checkpointJson = """{"stage":"completed"}""")
            val resultJson = if (result.status == UnifiedNewsSummaryStatus.EMPTY) NEWS_EMPTY_RECEIPT else ""
            return AsyncTaskExecutionResult.Success(resultJson)
        }

        val message = result.message ?: "远程新闻获取失败"
        val code = if (result.exit == UnifiedNewsGenerationExit.NO_MATERIAL) NEWS_NO_MATERIAL_CODE else "remote_news_fetch_failed"
        return if (shouldRetryUnifiedNews(result)) {
            AsyncTaskExecutionResult.RetryableFailure(code, message)
        } else {
            AsyncTaskExecutionResult.PermanentFailure(code, message)
        }
    }

    private fun syncFallback(taskId: Long): Boolean? {
        val repo = taskRepo ?: return null
        val predecessorId = repo.predecessorIdOf(taskId) ?: return null
        val predecessor = repo.getById(predecessorId)
        // Retention can delete a terminal prerequisite while its successor is still queued.
        // Missing is not evidence of a clean, authoritative sync.
        if (predecessor == null) {
            syncStage(taskId, predecessorId, "news_sync_missing")
            return false
        }
        if (predecessor.type != RemoteArticleSyncTaskHandler.TYPE) return null
        val active = predecessor.status in repo.activeStatusNames()
        val result = runCatching { Json.parseToJsonElement(predecessor.result_json).jsonObject }.getOrNull()
        val incomplete = listOf("failureCount", "busySources").any {
            ((result?.get(it) as? JsonPrimitive)?.intOrNull ?: 0) > 0
        }
        // The batch records scope, not the current state of a separately advancing continuation.
        // An older successful batch has no scope field: limit it to its source (if scoped) or sources
        // that already existed at its start. A blank old result means there were no eligible sources.
        val continuing = !active && result != null && syncContinuations?.hasPending(
            sourceIds = syncSourceIds(result, predecessor.payload_json),
            startedAt = predecessor.started_at ?: predecessor.created_at,
        ) == true
        val fallback = active || predecessor.status != "succeeded" || incomplete || continuing
        syncStage(taskId, predecessorId, if (fallback) "news_sync_fallback" else "news_sync_ready")
        return (active || continuing).takeIf { fallback }
    }

    private fun syncSourceIds(result: JsonObject, payload: String): Set<Long>? {
        val ids = result["sourceIds"] as? JsonArray
        if (ids != null) return ids.mapNotNull { (it as? JsonPrimitive)?.longOrNull }.toSet()
        val scoped = runCatching {
            Json { ignoreUnknownKeys = true }.decodeFromString<RemoteArticleSyncTaskPayload>(payload).sourceId
        }.getOrNull()
        return scoped?.let(::setOf)
    }

    private fun syncStage(taskId: Long, predecessorId: Long, stage: String) {
        DiagnosticLog.diagnostics.emit(
            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
            fields = mapOf(
                "taskId" to taskId.toString(), "taskType" to TYPE,
                "predecessorTaskId" to predecessorId.toString(), "taskStage" to stage,
            ),
        )
    }

    private fun summaryStage(stage: String) {
        DiagnosticLog.diagnostics.emit(
            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.APP,
            fields = mapOf("newsSummaryStage" to stage),
        )
    }

    private fun duplicateTickDecision(payload: UnifiedNewsGenerateTaskPayload): UnifiedNewsTickDecision? {
        val tick = payload.tickDueAtMs ?: return null
        val timeZone = TimeZone.currentSystemDefault()
        val latestDue = dueUnifiedNewsWindows(Instant.fromEpochMilliseconds(nowMs()), timeZone)
            .maxOfOrNull { it.tickDueAtMs(timeZone) } ?: tick
        val decision = unifiedNewsTickDecision(
            tickDueAtMs = tick,
            latestDueAtMs = latestDue,
            latestSuccessfulAtMs = latestSuccessfulAt(),
            manual = payload.mode == MODE_MANUAL,
            timeZone = timeZone,
        )
        return decision.takeIf { it != UnifiedNewsTickDecision.GENERATE }
    }

    /** Safe classification: stable code plus a fixed message, never the raw exception text. */
    private fun safeGenerationFailure(error: Throwable): AsyncTaskExecutionResult = when (error) {
        is com.dailysatori.service.ai.AiQueueWaitTimeout ->
            AsyncTaskExecutionResult.RetryableFailure("ai_queue_timeout", "AI 服务繁忙，未发送，稍后自动继续")
        is kotlinx.coroutines.TimeoutCancellationException ->
            AsyncTaskExecutionResult.RetryableFailure("ai_timeout", "AI 生成超时，请稍后重试")
        is com.dailysatori.service.ai.AiHttpFailure ->
            AsyncTaskExecutionResult.RetryableFailure("ai_http_" + error.status, "AI 服务返回错误，请稍后重试")
        is android.database.SQLException ->
            AsyncTaskExecutionResult.RetryableFailure("db_error", "本地数据库繁忙，稍后自动继续")
        else -> AsyncTaskExecutionResult.RetryableFailure("generation_error", "新闻汇总生成失败，请稍后重试")
    }

    companion object {
        const val TYPE = "remote_news_fetch"
        /** A deferred generation resumes on a slow cadence: no fast loop and no attempt budget spent. */
        private const val QUEUE_DEFERRED_RESUME_MS = 5 * 60_000L
        const val MODE_DUE = "due"
        const val MODE_BACKFILL = "backfill"
        const val MODE_MANUAL = "manual"
    }
}

/** The durable continuation of an eligible source, not a cached flag on the finished batch. */
class UnifiedNewsSyncContinuations(
    private val sources: RemoteNewsSourceRepository,
    private val history: RemoteFeedHistoryRepository,
    private val gaps: RemoteFeedSyncStateRepository,
    private val linkService: ContentSourceLinkService? = null,
    private val timeline: XTimelineSyncService? = null,
) {
    fun hasPending(sourceIds: Set<Long>?, startedAt: Long): Boolean = sources.getEnabled().any { source ->
        val inScope = sourceIds?.contains(source.id) ?: (source.created_at <= startedAt)
        if (!inScope || linkService?.suppressesRemoteSync(source.id) == true) return@any false
        if (RemoteNewsApiSyncService.isApiTransport(source.transport)) {
            return@any source.purpose == REMOTE_SOURCE_PURPOSE_X_TIMELINE &&
                timeline?.hasPendingContinuation(source.id) == true
        }
        val entryUrl = source.activeNewsConfig().baseUrl.trim()
        history.find(source.id)?.let { walk ->
            if (walk.status.open && (walk.entryUrl.isBlank() || walk.entryUrl == entryUrl)) return@any true
        }
        gaps.find(source.id)?.let { it.gapOpen && !it.blocked && it.entryUrl == entryUrl } == true
    }
}

private fun unifiedNewsStageMessage(stage: String): String = when (stage) {
    "collected" -> "已收集来源"
    "ai_waiting" -> "准备调用 AI 生成新闻汇总"
    "ai_queued" -> "等待 AI 发送许可（排队中）"
    "ai_permit" -> "已获得 AI 发送许可"
    "ai_requesting" -> "AI 请求进行中"
    "ai_received" -> "AI 已返回，正在校验"
    "validated" -> "校验通过，正在保存"
    "persisted" -> "新闻汇总已保存"
    else -> "正在生成新闻汇总"
}

fun unifiedNewsGenerateTaskPayloadJson(
    force: Boolean,
    ignoreSourceTimeFilter: Boolean,
    mode: String,
    tickDueAtMs: Long? = null,
): String = Json.encodeToString(
    UnifiedNewsGenerateTaskPayload(
        force = force,
        ignoreSourceTimeFilter = ignoreSourceTimeFilter,
        mode = mode,
        tickDueAtMs = tickDueAtMs,
    ),
)
