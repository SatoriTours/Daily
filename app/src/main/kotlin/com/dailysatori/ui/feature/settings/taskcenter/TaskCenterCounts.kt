package com.dailysatori.ui.feature.settings.taskcenter

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dailysatori.R
import com.dailysatori.service.asynctask.AsyncTaskStatus

/** User-visible current-task groups. Queued and paused work is never counted as running. */
internal enum class TaskCountCategory { Pending, Running, Queued, Paused }

internal data class TaskCountBreakdown(
    val pending: Long = 0,
    val running: Long = 0,
    val queued: Long = 0,
    val paused: Long = 0,
) {
    val currentTotal: Long get() = running + queued + paused
    val hasCurrent: Boolean get() = currentTotal > 0
    val hasAny: Boolean get() = hasCurrent || pending > 0

    fun count(category: TaskCountCategory): Long = when (category) {
        TaskCountCategory.Pending -> pending
        TaskCountCategory.Running -> running
        TaskCountCategory.Queued -> queued
        TaskCountCategory.Paused -> paused
    }

    fun nonZeroCategories(includePending: Boolean = true): List<TaskCountCategory> = buildList {
        if (includePending && pending > 0) add(TaskCountCategory.Pending)
        if (running > 0) add(TaskCountCategory.Running)
        if (queued > 0) add(TaskCountCategory.Queued)
        if (paused > 0) add(TaskCountCategory.Paused)
    }
}

internal fun taskCountCategoryForCurrentStatus(status: String): TaskCountCategory? = when (status) {
    AsyncTaskStatus.running.name -> TaskCountCategory.Running
    AsyncTaskStatus.queued.name, AsyncTaskStatus.retrying.name -> TaskCountCategory.Queued
    else -> null
}

internal fun taskCountCategoryForQueuePhase(phase: ArticleQueuePhase?): TaskCountCategory? = when (phase) {
    null -> null
    ArticleQueuePhase.Running -> TaskCountCategory.Running
    ArticleQueuePhase.Paused, ArticleQueuePhase.HistoryPaused -> TaskCountCategory.Paused
    ArticleQueuePhase.Retrying, ArticleQueuePhase.Waiting, ArticleQueuePhase.Queued -> TaskCountCategory.Queued
}

/**
 * Split the visible current rows into running, queued and paused. The reading queue is one row;
 * wake tasks are already excluded from both database counts.
 */
internal fun taskCenterCurrentBreakdown(
    dbRunning: Long,
    dbCurrentTotal: Long,
    queuePhase: ArticleQueuePhase?,
): TaskCountBreakdown {
    val queueCategory = taskCountCategoryForQueuePhase(queuePhase)
    val total = dbCurrentTotal + if (queuePhase != null) 1L else 0L
    val running = dbRunning + if (queueCategory == TaskCountCategory.Running) 1L else 0L
    val paused = if (queueCategory == TaskCountCategory.Paused) 1L else 0L
    val queued = (total - running - paused).coerceAtLeast(0L)
    return TaskCountBreakdown(running = running, queued = queued, paused = paused)
}

internal fun taskCountSummary(
    counts: TaskCountBreakdown,
    format: (TaskCountCategory, Long) -> String,
    separator: String = " · ",
    includePending: Boolean = true,
    empty: String = "",
): String {
    val parts = counts.nonZeroCategories(includePending).map { format(it, counts.count(it)) }
    return if (parts.isEmpty()) empty else parts.joinToString(separator)
}

@Composable
internal fun taskCountSummaryText(
    counts: TaskCountBreakdown,
    includePending: Boolean,
    separator: String = " · ",
    empty: String = "",
): String {
    val pending = stringResource(R.string.task_count_pending_compact, counts.pending)
    val running = stringResource(R.string.task_count_running_compact, counts.running)
    val queued = stringResource(R.string.task_count_queued_compact, counts.queued)
    val paused = stringResource(R.string.task_count_paused_compact, counts.paused)
    return taskCountSummary(
        counts = counts,
        format = { category, _ ->
            when (category) {
                TaskCountCategory.Pending -> pending
                TaskCountCategory.Running -> running
                TaskCountCategory.Queued -> queued
                TaskCountCategory.Paused -> paused
            }
        },
        separator = separator,
        includePending = includePending,
        empty = empty,
    )
}
