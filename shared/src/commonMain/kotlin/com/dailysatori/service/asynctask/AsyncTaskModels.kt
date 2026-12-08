package com.dailysatori.service.asynctask

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.Clock

enum class AsyncTaskStatus {
    queued,
    running,
    retrying,
    succeeded,
    failed,
    cancelled,
}

val AsyncTaskStatus.visibleByDefault: Boolean
    get() = this == AsyncTaskStatus.queued ||
        this == AsyncTaskStatus.running ||
        this == AsyncTaskStatus.retrying

enum class AsyncTaskType(val displayName: String) {
    assistant_turn("助手对话"),
    assistant_index("助手来源索引"),
    assistant_history_backfill("助手历史整理"),
    assistant_summary("助手历史归纳"),
    save_article("保存文章"),
    article_cover_download("文章封面下载"),
    remote_article_sync("同步远程文章"),
    remote_news_fetch("获取远程新闻"),
    external_favorite_sync("外部收藏同步"),
    external_favorite_organize("收藏 AI 整理"),
    article_memory_extract("文章记忆提取"),
    remote_article_reprocess("远程文章整理"),
    article_ai("文章 AI 阅读"),
    book_viewpoint_generate("书籍观点生成"),
    diary_attachment_transcribe("日记附件转写"),
    diary_knowledge_extract("日记知识提取"),
    diary_tag_generate("日记自动标签"),
    diary_thread_summarize("日记续写汇总"),
    reminder_ai_parse("提醒智能解析"),
    reminder_schedule("提醒调度"),
    sms_reminder_parse("短信生成待办"),
    news_opportunity_analysis("新闻机会点分析"),
}

data class AsyncTaskFilter(
    val types: Set<String> = emptySet(),
    val statuses: Set<String> = emptySet(),
    val showTerminal: Boolean = true,
    val updatedSince: Long? = null,
)

const val RECENT_TASK_FAILURE_WINDOW_MS = 24 * 60 * 60 * 1000L

fun recentTaskFailureCutoffs(): Flow<Long> = flow {
    while (true) {
        emit(Clock.System.now().toEpochMilliseconds() - RECENT_TASK_FAILURE_WINDOW_MS)
        delay(60_000)
    }
}

fun recentFailedTaskFilter(nowMs: Long): AsyncTaskFilter = AsyncTaskFilter(
    statuses = setOf(AsyncTaskStatus.failed.name),
    updatedSince = nowMs - RECENT_TASK_FAILURE_WINDOW_MS,
)

data class AsyncTaskOverview(
    val activeCount: Long,
    val failedCount: Long,
    val progressCurrent: Long,
    val progressTotal: Long,
)

data class AsyncTaskListItem(
    val id: Long,
    val type: String,
    val status: String,
    val progressCurrent: Long,
    val progressTotal: Long,
    val progressMessage: String,
    val checkpointJson: String,
    val createdAt: Long,
    val startedAt: Long?,
    val finishedAt: Long?,
    val updatedAt: Long,
    val lastErrorMessage: String,
    val runAfterMs: Long? = null,
    val attemptCount: Long = 0,
    val payloadJson: String = "",
    /** Empty for a normal yield between rounds; only a real failure carries a code. */
    val lastErrorCode: String = "",
)

data class AsyncTaskBatchProgress(
    val finishedCount: Int,
    val totalCount: Int,
    val fraction: Float?,
    val complete: Boolean,
)

fun filterAsyncTasks(tasks: List<AsyncTaskListItem>, filter: AsyncTaskFilter): List<AsyncTaskListItem> =
    tasks.filter { task ->
        val status = asyncTaskStatus(task.status)
        val defaultVisible = filter.showTerminal || filter.statuses.isNotEmpty() || status?.visibleByDefault == true
        defaultVisible &&
            (filter.types.isEmpty() || task.type in filter.types) &&
            (filter.statuses.isEmpty() || task.status in filter.statuses) &&
            (filter.updatedSince == null || task.updatedAt >= filter.updatedSince)
    }

fun asyncTaskStatus(value: String): AsyncTaskStatus? =
    AsyncTaskStatus.entries.firstOrNull { it.name == value }

fun asyncTaskTypeDisplayName(value: String): String =
    AsyncTaskType.entries.firstOrNull { it.name == value }?.displayName ?: value

fun asyncTaskStatusDisplayName(value: String): String = when (asyncTaskStatus(value)) {
    AsyncTaskStatus.queued -> "等待中"
    AsyncTaskStatus.running -> "执行中"
    AsyncTaskStatus.retrying -> "等待重试"
    AsyncTaskStatus.succeeded -> "已完成"
    AsyncTaskStatus.failed -> "已失败"
    AsyncTaskStatus.cancelled -> "已取消"
    null -> value
}

fun asyncTaskProgressFraction(current: Long, total: Long): Float? {
    if (total <= 0L) return null
    return (current.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

fun asyncTaskBatchProgress(tasks: List<AsyncTaskListItem>, totalCount: Int): AsyncTaskBatchProgress {
    val finished = tasks.count { asyncTaskStatus(it.status)?.terminal == true }
    val total = totalCount.coerceAtLeast(tasks.size)
    return AsyncTaskBatchProgress(
        finishedCount = finished,
        totalCount = total,
        fraction = asyncTaskProgressFraction(finished.toLong(), total.toLong()),
        complete = total > 0 && finished >= total,
    )
}

fun asyncTaskNextRetryDelayMs(attemptCount: Long): Long = when (attemptCount) {
    0L -> 30_000L
    1L -> 2 * 60_000L
    2L -> 10 * 60_000L
    3L -> 30 * 60_000L
    else -> 2 * 60 * 60_000L
}

internal fun asyncTaskMaxAttempts(type: String, configured: Long): Long =
    if (type in setOf("remote_article_reprocess", "save_article", "external_favorite_organize", "assistant_turn"))
        minOf(configured, 3L) else configured

sealed interface AsyncTaskExecutionResult {
    /** Productive bounded work continues without consuming the failure/retry budget. */
    data class Yield(val delayMs: Long = 0) : AsyncTaskExecutionResult
    data class Success(val resultJson: String = "") : AsyncTaskExecutionResult
    data class RetryableFailure(
        val code: String,
        val message: String,
        val retryAfterMs: Long? = null,
    ) : AsyncTaskExecutionResult
    data class PermanentFailure(val code: String, val message: String) : AsyncTaskExecutionResult
}

data class ReminderAiRetryDecision(
    val code: String,
    val message: String,
    val retryDelayMs: Long? = null,
    val permanent: Boolean,
)

fun reminderAiRetryDecision(error: Throwable, attempt: Long): ReminderAiRetryDecision {
    val message = error.message.orEmpty().ifBlank { "提醒 AI 解析失败" }
    val lower = message.lowercase()
    val permanent = error is com.dailysatori.service.reminder.ReminderAiBatchResponseException ||
        lower.contains("not configured") || lower.contains("unauthorized") || lower.contains("forbidden") ||
        lower.contains("invalid token") || lower.contains("authentication") || lower.contains("401") || lower.contains("403") ||
        lower.contains("reminder text is empty") || attempt >= 3
    val retryAfter = when (attempt) {
        1L -> 30_000L
        2L -> 120_000L
        else -> null
    }
    return ReminderAiRetryDecision(
        code = if (permanent) "reminder_ai_parse_permanent" else "reminder_ai_parse_transient",
        message = message,
        retryDelayMs = retryAfter,
        permanent = permanent,
    )
}

/** Identity captured by the runner's successful claim, never adopted from mutable task state. */
data class AsyncTaskExecutionLease(val taskId: Long, val owner: String)

interface AsyncTaskProgressReporter {
    val executionLease: AsyncTaskExecutionLease? get() = null

    suspend fun report(
        current: Long,
        total: Long,
        message: String = "",
        checkpointJson: String = "",
    )
}

interface AsyncTaskHandler {
    val type: String

    suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult

    suspend fun onExecutionTimeout(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult? = null
}

class AsyncTaskHandlerRegistry(handlers: List<AsyncTaskHandler>) {
    private val byType = handlers.associateBy { it.type }

    fun get(type: String): AsyncTaskHandler? = byType[type]
}

private val AsyncTaskStatus.terminal: Boolean
    get() = this == AsyncTaskStatus.succeeded ||
        this == AsyncTaskStatus.failed ||
        this == AsyncTaskStatus.cancelled
