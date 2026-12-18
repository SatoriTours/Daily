package com.dailysatori.core.task

import com.dailysatori.data.repository.AsyncTaskEnqueueRequest
import com.dailysatori.data.repository.AsyncTaskFamilyEnqueueResult
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import com.dailysatori.service.unifiednews.UNIFIED_NEWS_EMPTY_MESSAGE
import com.dailysatori.service.unifiednews.UNIFIED_NEWS_SYNC_NO_MATERIAL_MESSAGE
import com.dailysatori.service.unifiednews.UnifiedNewsTickIdentity
import com.dailysatori.service.unifiednews.unifiedNewsTickIdentity
import com.dailysatori.shared.db.Async_task
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json

/**
 * Task identity is one tick of one mode. The family prefix always ends with ':' right after the
 * identity, so an older and a newer tick can never absorb each other, and a manual refresh never
 * merges with a scheduled one. De-duplication stays inside the repository's atomic family
 * transaction; only a task of the same identity may be reused.
 */
internal const val NEWS_NO_MATERIAL_CODE = "remote_news_no_material"
internal const val NEWS_EMPTY_RECEIPT = """{"outcome":"empty"}"""
private const val NEWS_RECOVERY_COOLDOWN_MS = 30 * 60_000L

internal fun unifiedNewsRefreshUniqueKey(mode: String, tickDueAtMs: Long?, recovery: Boolean = false): String {
    val suffix = if (recovery) "recovery" else "news"
    return "${unifiedNewsRefreshFamilyPrefix(mode, tickDueAtMs)}$suffix"
}

internal fun unifiedNewsRefreshFamilyPrefix(mode: String, tickDueAtMs: Long?): String =
    "remote_news_fetch:${unifiedNewsRefreshIdentity(mode, tickDueAtMs)}:"

internal enum class UnifiedNewsDueAttempt(val startNew: Boolean, val recovery: Boolean) {
    INITIAL(true, false), EXISTING(false, false), RECOVER(true, true), RECOVERED(false, true),
}

internal fun unifiedNewsDueAttempt(
    tasks: AsyncTaskRepository,
    tickDueAtMs: Long,
    nowMs: Long,
    timeZone: TimeZone,
): UnifiedNewsDueAttempt {
    val tick = unifiedNewsTickIdentity(tickDueAtMs, timeZone)
    val aliases = listOfNotNull(tick.dueAtMs, tick.legacyFinalEndMs)
    fun receipt(dueAt: Long, recovery: Boolean) =
        tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey(UnifiedNewsGenerateTaskHandler.MODE_DUE, dueAt, recovery))

    if (aliases.any { receipt(it, recovery = true) != null }) return UnifiedNewsDueAttempt.RECOVERED
    val originals = aliases.mapNotNull { receipt(it, recovery = false) }
    return when {
        originals.isEmpty() -> UnifiedNewsDueAttempt.INITIAL
        originals.all { it.finishedWithoutMaterial() && it.finished_at?.let { end -> nowMs - end >= NEWS_RECOVERY_COOLDOWN_MS } == true } ->
            UnifiedNewsDueAttempt.RECOVER
        else -> UnifiedNewsDueAttempt.EXISTING
    }
}

private fun Async_task.finishedWithoutMaterial(): Boolean = when (status) {
    AsyncTaskStatus.failed.name -> last_error_code == NEWS_NO_MATERIAL_CODE ||
        (last_error_code == "remote_news_fetch_failed" && last_error_message == UNIFIED_NEWS_SYNC_NO_MATERIAL_MESSAGE)
    AsyncTaskStatus.succeeded.name -> result_json == NEWS_EMPTY_RECEIPT ||
        (result_json.isBlank() && progress_message == UNIFIED_NEWS_EMPTY_MESSAGE)
    else -> false
}

private fun unifiedNewsRefreshIdentity(mode: String, tickDueAtMs: Long?): String = when {
    mode == UnifiedNewsGenerateTaskHandler.MODE_DUE && tickDueAtMs != null -> "$mode:$tickDueAtMs"
    // Legacy or unticked scheduling keeps its own isolated family instead of absorbing newer ticks.
    mode == UnifiedNewsGenerateTaskHandler.MODE_DUE -> "$mode:unticked"
    else -> mode
}

/** Pending generation identity decoded from its durable payload, never from execution time. */
private data class PendingNewsWindow(val manual: Boolean, val tickDueAtMs: Long?, val decoded: Boolean)

private fun decodePendingNewsWindow(task: Async_task): PendingNewsWindow {
    val payload = runCatching {
        Json { ignoreUnknownKeys = true }.decodeFromString<UnifiedNewsGenerateTaskPayload>(task.payload_json)
    }.getOrNull() ?: return PendingNewsWindow(manual = false, tickDueAtMs = null, decoded = false)
    return PendingNewsWindow(
        manual = payload.mode == UnifiedNewsGenerateTaskHandler.MODE_MANUAL ||
            task.unique_key == unifiedNewsRefreshUniqueKey(UnifiedNewsGenerateTaskHandler.MODE_MANUAL, null),
        tickDueAtMs = payload.tickDueAtMs,
        decoded = true,
    )
}

private fun supersededNewsWindowPredicate(currentTickDueAtMs: Long, timeZone: TimeZone): (Async_task) -> Boolean = { task ->
    val pending = decodePendingNewsWindow(task)
    when {
        // An unknown identity is never guessed at, so a newer window cannot be retired by mistake.
        !pending.decoded -> false
        pending.manual -> false
        // Legacy or unticked scheduling predates any ticked window.
        pending.tickDueAtMs == null -> true
        else -> unifiedNewsTickIdentity(pending.tickDueAtMs, timeZone).dueAtMs < currentTickDueAtMs
    }
}

internal fun enqueueUnifiedNewsRefresh(
    tasks: AsyncTaskRepository,
    force: Boolean,
    ignoreSourceTimeFilter: Boolean,
    mode: String,
    tickDueAtMs: Long? = null,
    cancelWork: (Long) -> Unit = {},
    recovery: Boolean = false,
    schedule: (Long) -> Unit,
): AsyncTaskFamilyEnqueueResult {
    val timeZone = TimeZone.currentSystemDefault()
    val tick = tickDueAtMs?.takeIf { mode == UnifiedNewsGenerateTaskHandler.MODE_DUE }
        ?.let { unifiedNewsTickIdentity(it, timeZone) }
    if (tick != null) {
        retireSupersededNewsWork(tasks, tick.dueAtMs, cancelWork, timeZone)
    }
    require(!recovery || tick != null)
    val canonicalTick = tick?.dueAtMs ?: tickDueAtMs
    val syncSuffix = if (recovery) "recovery" else "sync"
    val predecessor = if (mode == UnifiedNewsGenerateTaskHandler.MODE_MANUAL) null else AsyncTaskEnqueueRequest(
        type = AsyncTaskType.remote_article_sync.name,
        payloadJson = remoteArticleSyncTaskPayloadJson(mode = mode),
        uniqueKey = "remote_article_sync:${unifiedNewsRefreshIdentity(mode, canonicalTick)}:$syncSuffix",
    )
    val result = tasks.enqueueUniqueFamilyChain(
        request = AsyncTaskEnqueueRequest(
            type = AsyncTaskType.remote_news_fetch.name,
            payloadJson = unifiedNewsGenerateTaskPayloadJson(force, ignoreSourceTimeFilter, mode, canonicalTick),
            uniqueKey = unifiedNewsRefreshUniqueKey(mode, canonicalTick, recovery),
            priority = if (mode == UnifiedNewsGenerateTaskHandler.MODE_MANUAL) 10 else 0,
        ),
        uniqueKeyPrefix = unifiedNewsRefreshFamilyPrefix(mode, canonicalTick),
        predecessor = predecessor,
        legacyUniqueKeyPrefix = tick?.legacyFinalEndMs?.let { unifiedNewsRefreshFamilyPrefix(mode, it) },
        reuseTerminal = tick != null,
    )
    DiagnosticLog.diagnostics.emit(
        DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
        fields = buildMap {
            put("taskId", result.taskId.toString())
            put("taskType", AsyncTaskType.remote_news_fetch.name)
            put("taskStage", if (result.created) "news_enqueued" else "news_reused")
            result.predecessorId?.let { put("predecessorTaskId", it.toString()) }
        },
    )
    // A catch-up wakeup may reuse a terminal receipt, but must not kick its predecessor again.
    if (tick == null || result.created || tasks.getById(result.taskId)?.status in tasks.activeStatusNames()) {
        result.predecessorId?.let(schedule)
        schedule(result.taskId)
    }
    return result
}

/** Only the exact keys created by the daily queue qualify, never manual/source/history pulls. */
private val tickSyncKey = Regex("remote_article_sync:due:(\\d+):(?:sync|recovery)")

internal fun retireSupersededNewsWork(
    tasks: AsyncTaskRepository,
    currentTickDueAtMs: Long,
    cancelWork: (Long) -> Unit = {},
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
) {
    val current = unifiedNewsTickIdentity(currentTickDueAtMs, timeZone)
    val duplicate = duplicateMidnightWork(tasks, current)
    fun retire(type: AsyncTaskType, older: (Async_task) -> Boolean) {
        val code = "superseded_window"
        val message = "已由同一窗口的另一任务或更新窗口取代"
        tasks.failSupersededPendingTasks(type.name, code, message, older)
        tasks.cancelSupersededRunningTasks(type.name, code, message, older).forEach(cancelWork)
    }
    val isOlder = supersededNewsWindowPredicate(current.dueAtMs, timeZone)
    retire(AsyncTaskType.remote_news_fetch) { it.id == duplicate?.first || isOlder(it) }
    retire(AsyncTaskType.remote_article_sync) { task ->
        val key = task.unique_key.orEmpty()
        val scheduledTick = tickSyncKey.matchEntire(key)?.groupValues?.get(1)?.toLongOrNull()
        key == "remote_article_sync:due:unticked:sync" || key == "remote_article_sync:backfill:sync" ||
            scheduledTick?.let {
                unifiedNewsTickIdentity(it, timeZone).dueAtMs < current.dueAtMs || task.id == duplicate?.second
            } == true
    }
}

/** An older build may already have queued both aliases. Keep the running (or first queued) pair. */
private fun duplicateMidnightWork(tasks: AsyncTaskRepository, tick: UnifiedNewsTickIdentity): Pair<Long, Long?>? {
    val legacy = tick.legacyFinalEndMs ?: return null
    fun active(dueAtMs: Long) = tasks.getLatestByUniqueKey(
        unifiedNewsRefreshUniqueKey(UnifiedNewsGenerateTaskHandler.MODE_DUE, dueAtMs),
    )?.takeIf { it.status in tasks.activeStatusNames() }
    val one = active(legacy) ?: return null
    val other = active(tick.dueAtMs) ?: return null
    val (keep, retire) = listOf(one, other).sortedWith(compareBy({ it.status != AsyncTaskStatus.running.name }, { it.id }))
    val redundantSync = tasks.predecessorIdOf(retire.id)?.takeUnless { it == tasks.predecessorIdOf(keep.id) }
    return retire.id to redundantSync
}
