package com.dailysatori.core.task

import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.FavoriteRssRequiredException
import com.dailysatori.service.externalfavorites.FavoriteSyncService
import com.dailysatori.service.externalfavorites.XFavoriteAuthException
import com.dailysatori.service.externalfavorites.XFavoriteRateLimitException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.service.externalfavorites.FavoriteSyncProgress

@Serializable
data class ExternalFavoriteSyncTaskPayload(
    val sourceId: Long,
    val mode: String,
    val automatic: Boolean = false,
    val historyBatch: Boolean = false,
)

class ExternalFavoriteSyncTaskHandler(
    private val syncService: FavoriteSyncService,
    private val articleProcessingScheduler: ArticleProcessingScheduler,
    private val syncScheduler: ExternalFavoriteSyncScheduler,
) : AsyncTaskHandler {
    override val type: String = TYPE

    override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val payload = runCatching { Json.decodeFromString<ExternalFavoriteSyncTaskPayload>(payloadJson) }
            .getOrElse {
                return AsyncTaskExecutionResult.PermanentFailure("invalid_payload", "外部收藏同步任务参数无效")
            }
        val mode = FavoriteSyncMode.entries.firstOrNull { it.name == payload.mode }
            ?: return AsyncTaskExecutionResult.PermanentFailure("invalid_mode", "外部收藏同步模式无效")
        if (payload.sourceId <= 0L) {
            return AsyncTaskExecutionResult.PermanentFailure("invalid_source", "外部收藏来源无效")
        }

        return try {
            var finalProgress: FavoriteSyncProgress? = null
            // A placeholder total until the run reports its own derived budget: this number is not a limit.
            reporter.report(
                0,
                com.dailysatori.core.worker.DEFAULT_X_BOOKMARK_SYNC_MAX_PAGES.toLong(),
                "准备同步外部收藏",
                checkpointJson = """{"phase":"queued"}""",
            )
            syncService.syncSource(payload.sourceId, mode, taskId = taskId, automatic = payload.automatic, historyBatch = payload.historyBatch, deferOrganization = true) { progress ->
                finalProgress = progress
                reporter.report(
                    current = progress.pagesSeen.toLong(),
                    total = progress.maxPages.toLong().coerceAtLeast(1),
                    message = if (progress.phase == "complete") externalFavoriteCompletionMessage(progress) else externalFavoriteTaskProgressMessage(progress.phase, progress.itemsSeen),
                    checkpointJson = externalFavoriteSyncCheckpointJson(progress),
                )
            }
            val progress = finalProgress
            if (progress == null || progress.phase != "complete") {
                return AsyncTaskExecutionResult.Success(EXTERNAL_FAVORITE_SKIPPED_RECEIPT)
            }
            articleProcessingScheduler.enqueueResume()
            if (syncService.hasPendingOrganization(payload.sourceId)) {
                syncScheduler.enqueueOrganization(payload.sourceId)
            }
            if (mode == FavoriteSyncMode.sync && progress.latestComplete && !progress.historyComplete) {
                syncScheduler.enqueueHistoryBatch(payload.sourceId, payload.automatic)
            }
            AsyncTaskExecutionResult.Success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: com.dailysatori.service.contentsource.SyncOwnership.Lost) {
            // The source changed under this run: its old 401/429 belongs to no current task, so it is
            // neither reported as a failure nor scheduled for retry. The run simply ends.
            AsyncTaskExecutionResult.Success(EXTERNAL_FAVORITE_SKIPPED_RECEIPT)
        } catch (error: Exception) {
            externalFavoriteSyncFailureResult(error)
                ?: AsyncTaskExecutionResult.RetryableFailure(
                    "sync_failed", error.message.orEmpty().ifBlank { "外部收藏同步失败" },
                )
        }
    }

    companion object {
        const val TYPE = "external_favorite_sync"
    }
}

internal const val EXTERNAL_FAVORITE_SKIPPED_RECEIPT = """{"outcome":"skipped"}"""

/**
 * Classification of one failed content-source sync, by the provider-neutral base types: the private RSS
 * transport and the native API share these, so a valid RSS 401 is a permanent auth failure and a 429 is
 * retryable exactly like the API's. A plain network/provider failure returns null and stays the generic
 * retryable failure. Ownership loss and cancellation are handled before this function and never reach it.
 */
internal fun externalFavoriteSyncFailureResult(error: Throwable): AsyncTaskExecutionResult? = when (error) {
    is com.dailysatori.service.externalfavorites.FavoriteRssRequiredException ->
        AsyncTaskExecutionResult.PermanentFailure("rss_required", error.message.orEmpty().ifBlank { "待配置收藏 RSS" })
    is com.dailysatori.service.externalfavorites.FavoriteAuthException ->
        AsyncTaskExecutionResult.PermanentFailure("auth_failed", error.message.orEmpty().ifBlank { "收藏来源授权失败" })
    is com.dailysatori.service.externalfavorites.FavoriteRateLimitException ->
        AsyncTaskExecutionResult.RetryableFailure(
            code = "rate_limited",
            message = error.message.orEmpty().ifBlank { "收藏来源请求达到限流" },
            retryAfterMs = error.rateLimitResetAt?.let { it + 60_000L },
        )
    is IllegalArgumentException ->
        AsyncTaskExecutionResult.PermanentFailure("invalid_source", error.message.orEmpty().ifBlank { "外部收藏来源无效" })
    else -> null
}

internal fun externalFavoriteCompletionMessage(progress: FavoriteSyncProgress): String {
    val result = if (progress.addedItems == 0) "没有新增收藏" else "新增 ${progress.addedItems} 条"
    val state = if (progress.latestComplete) "最新收藏已检查" else if (progress.historyComplete) "历史补全完成" else "本批次完成，进度已保存"
    return "$state · $result · 已存在 ${progress.existingItems} 条"
}

/**
 * The checkpoint this handler writes on every progress report. It is the single definition of that shape,
 * so readers and tests can rely on the very fields the producer emits.
 */
internal fun externalFavoriteSyncCheckpointJson(progress: FavoriteSyncProgress): String =
    """{"phase":"${progress.phase}","pagesSeen":${progress.pagesSeen},"itemsSeen":${progress.itemsSeen},"historyComplete":${progress.historyComplete},"addedItems":${progress.addedItems},"existingItems":${progress.existingItems},"latestComplete":${progress.latestComplete},"unbounded":${progress.maxPages <= 0}}"""

fun externalFavoriteSyncTaskPayloadJson(sourceId: Long, mode: String, automatic: Boolean = false): String =
    Json.encodeToString(ExternalFavoriteSyncTaskPayload(sourceId, mode, automatic))

private fun externalFavoriteTaskProgressMessage(phase: String, itemsSeen: Int): String = when (phase) {
    "latest" -> "正在读取最新收藏，已看到 $itemsSeen 条"
    "backfill" -> "正在补全历史收藏，已看到 $itemsSeen 条"
    "import" -> "正在导入收藏文章，已读取 $itemsSeen 条"
    "repair" -> "正在修复收藏文章状态"
    "organize" -> "正在整理收藏内容"
    "complete" -> "外部收藏读取完成"
    else -> "正在同步外部收藏"
}
