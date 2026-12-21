package com.dailysatori.ui.feature.settings.taskcenter

import com.dailysatori.data.repository.ArticleAiActivity
import com.dailysatori.data.repository.ArticleAiFailure
import com.dailysatori.service.asynctask.AsyncTaskListItem
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskType

/** Real phase of the reading queue, derived only from stored job/flag state. */
enum class ArticleQueuePhase { Running, Paused, HistoryPaused, Retrying, Waiting, Queued }

internal fun articleQueuePhase(activity: ArticleAiActivity, nowMs: Long): ArticleQueuePhase = when {
    activity.runningArticleId != null -> ArticleQueuePhase.Running
    activity.blocked.isNotBlank() ->
        if (activity.historyOnly) ArticleQueuePhase.HistoryPaused else ArticleQueuePhase.Paused
    activity.schedulableQueued > 0 -> when {
        activity.retrying > 0 && (activity.nextAtMs ?: 0L) > nowMs -> ArticleQueuePhase.Retrying
        (activity.nextAtMs ?: 0L) > nowMs -> ArticleQueuePhase.Waiting
        else -> ArticleQueuePhase.Queued
    }
    // Nothing can be scheduled: either history work is parked by its switch, or normal work waits
    // on inputs the worker will retire rather than run.
    activity.historyOnly -> ArticleQueuePhase.HistoryPaused
    else -> ArticleQueuePhase.Queued
}

/** A paused or waiting queue matches no explicit task status; selecting 执行中 must hide it. */
internal fun ArticleQueuePhase.matchesStatusFilter(statuses: Set<String>): Boolean = when {
    statuses.isEmpty() -> true
    this == ArticleQueuePhase.Running -> AsyncTaskStatus.running.name in statuses
    this == ArticleQueuePhase.Retrying -> AsyncTaskStatus.retrying.name in statuses
    this == ArticleQueuePhase.Queued || this == ArticleQueuePhase.Waiting -> AsyncTaskStatus.queued.name in statuses
    else -> false
}

data class ArticleQueueItem(val activity: ArticleAiActivity, val phase: ArticleQueuePhase)

/**
 * The queue is one user-visible item. It appears only with real queued/running work, passes the same
 * type/status/time filters as task rows, and leaves the screen when the queue is idle.
 */
internal fun articleQueueItem(
    activity: ArticleAiActivity?,
    types: Set<String>,
    userStatuses: Set<String>,
    updatedSince: Long?,
    nowMs: Long,
): ArticleQueueItem? {
    if (activity == null || !activity.hasWork) return null
    if (types.isNotEmpty() && AsyncTaskType.article_ai.name !in types) return null
    if (!articleQueuePhase(activity, nowMs).matchesStatusFilter(userStatuses)) return null
    if (updatedSince != null && (activity.latestAtMs ?: 0L) < updatedSince) return null
    return ArticleQueueItem(activity, articleQueuePhase(activity, nowMs))
}

data class ArticleAiFailureUi(
    val jobId: Long,
    val articleId: Long,
    val articleTitle: String?,
    val code: String,
    val attemptedAtMs: Long?,
)

internal fun ArticleAiFailure.toUi() = ArticleAiFailureUi(
    jobId = jobId,
    articleId = articleId,
    articleTitle = articleTitle?.takeIf { it.isNotBlank() },
    code = code,
    attemptedAtMs = attemptedAtMs,
)

sealed interface TaskCenterPendingItem {
    val sortAt: Long
    val key: String

    data class Task(val item: AsyncTaskListItem, val occurrences: Int = 1) : TaskCenterPendingItem {
        override val sortAt: Long get() = item.updatedAt
        override val key: String get() = "task-${item.id}"
    }

    data class ArticleFailure(val item: ArticleAiFailureUi, val occurrences: Int = 1) : TaskCenterPendingItem {
        override val sortAt: Long get() = item.attemptedAtMs ?: 0L
        override val key: String get() = "article-ai-failure-${item.jobId}"
    }
}

internal data class TaskCenterPendingPage(
    val items: List<TaskCenterPendingItem>,
    val total: Int,
)

/**
 * Pending rows come from the same two real sources as the badge: unresolved per-article failures and
 * task failures needing attention. Type/status/time filters apply before the page boundary, so an empty
 * intersection really renders nothing, and a succeeded wake can never hide a per-article failure.
 */
internal fun taskCenterPendingPage(
    attention: List<AsyncTaskListItem>,
    failures: List<ArticleAiFailureUi>,
    types: Set<String>,
    effectiveStatuses: Set<String>,
    updatedSince: Long?,
    limit: Int,
): TaskCenterPendingPage {
    val typeAllowed = { type: String -> types.isEmpty() || type in types }
    val statusAllowed = { status: String -> effectiveStatuses.isEmpty() || status in effectiveStatuses }
    val timeAllowed = { at: Long? -> updatedSince == null || (at ?: 0L) >= updatedSince }

    val visibleTasks = attention.filter {
        typeAllowed(it.type) && statusAllowed(it.status) && timeAllowed(it.updatedAt) &&
            !taskCenterHistoryOnlyFailure(it.lastErrorCode)
    }
    val visibleFailures = failures.filter {
        typeAllowed(AsyncTaskType.article_ai.name) &&
            statusAllowed(AsyncTaskStatus.failed.name) &&
            timeAllowed(it.attemptedAtMs)
    }
    val merged = buildList {
        visibleFailures.groupBy { Triple(it.articleId, it.code, if (it.code.isBlank()) it.jobId else null) }
            .values.forEach { group ->
                add(TaskCenterPendingItem.ArticleFailure(group.maxBy { it.attemptedAtMs ?: 0L }, group.size))
            }
        visibleTasks.groupBy { taskCenterIssueKey(it) ?: it.id }.values.forEach { group ->
            add(TaskCenterPendingItem.Task(group.maxWith(compareBy({ it.updatedAt }, { it.id })), group.size))
        }
    }.sortedByDescending { it.sortAt }
    return TaskCenterPendingPage(
        items = merged.take(limit.coerceAtLeast(1)),
        total = merged.size,
    )
}

internal fun taskCenterHistoryOnlyFailure(code: String): Boolean =
    code in setOf("superseded_window", "redundant_article_ai_wakeup", "source_disabled", "missing_source", "remote_news_no_material")

internal data class TaskCenterIssueKey(val type: String, val source: String, val code: String, val message: String)

internal fun taskCenterIssueKey(task: AsyncTaskListItem): TaskCenterIssueKey? {
    if (task.lastErrorCode.isBlank()) return null
    val identity = taskCenterFeedSourceId(task.payloadJson)?.takeIf { it > 0 }?.let { "source:$it" }
        ?: taskCenterArticleId(task.payloadJson)?.let { "article:$it" }
        ?: return null
    return TaskCenterIssueKey(task.type, identity, task.lastErrorCode, task.lastErrorMessage)
}

sealed interface TaskCenterHistoryItem {
    val sortAt: Long
    val key: String

    data class Task(val item: AsyncTaskListItem) : TaskCenterHistoryItem {
        override val sortAt: Long get() = item.updatedAt
        override val key: String get() = "task-${item.id}"
    }

    data class Article(val item: com.dailysatori.data.repository.ArticleAiHistoryRecord) : TaskCenterHistoryItem {
        override val sortAt: Long get() = item.atMs ?: 0L
        override val key: String get() = "article-ai-history-${item.jobId}"
    }
}

/** Merge real task and article records by time and apply the page boundary once. */
internal fun taskCenterHistoryPage(
    tasks: List<AsyncTaskListItem>,
    articles: List<com.dailysatori.data.repository.ArticleAiHistoryRecord>,
    limit: Int,
): List<TaskCenterHistoryItem> = buildList {
    tasks.forEach { add(TaskCenterHistoryItem.Task(it)) }
    articles.forEach { add(TaskCenterHistoryItem.Article(it)) }
}.sortedByDescending { it.sortAt }.take(limit.coerceAtLeast(1))

/** History status filter mapped to the real article job states; null means every history state. */
internal fun taskCenterArticleHistoryStates(effectiveStatuses: Set<String>): Set<String>? {
    if (effectiveStatuses.isEmpty()) return null
    return buildSet {
        if (AsyncTaskStatus.succeeded.name in effectiveStatuses) add("succeeded")
        if (AsyncTaskStatus.failed.name in effectiveStatuses) add("failed")
        if (AsyncTaskStatus.cancelled.name in effectiveStatuses) add("obsolete")
    }
}

sealed interface TaskCenterCurrentItem {
    val key: String

    data class Queue(val item: ArticleQueueItem) : TaskCenterCurrentItem {
        override val key: String = "article-ai-queue"
    }
    data class Task(val item: AsyncTaskListItem) : TaskCenterCurrentItem {
        override val key: String get() = "task-${item.id}"
    }

}

/** Current rows: the single queue item first, then the real task rows inside the same page limit. */
internal fun taskCenterCurrentItems(
    queue: ArticleQueueItem?,
    tasks: List<AsyncTaskListItem>,
    limit: Int,
): List<TaskCenterCurrentItem> = buildList {
    queue?.let { add(TaskCenterCurrentItem.Queue(it)) }
    tasks.forEach { add(TaskCenterCurrentItem.Task(it)) }
}.take(limit.coerceAtLeast(1))
