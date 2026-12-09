package com.dailysatori.core.task

import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.contentsource.pullSignature
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.remotenews.RemoteArticleSyncProgress
import com.dailysatori.service.remotenews.RemoteNewsApiSyncService
import com.dailysatori.service.remotenews.activeNewsConfig
import com.dailysatori.service.remotenews.RemoteFeedHistoryPolicy
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.remotenews.RemoteFeedSourceSyncService
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.service.unifiednews.dailyUnifiedNewsWindowFor
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class RemoteArticleSyncTaskPayload(
    val mode: String,
    val sourceId: Long? = null,
)

class RemoteArticleSyncTaskHandler(
    private val sourceRepo: RemoteNewsSourceRepository,
    private val remoteNewsService: RemoteNewsService,
    private val remoteFeedSyncService: RemoteFeedSourceSyncService,
    private val clock: Clock = Clock.System,
    private val coordinator: RemoteArticleSyncCoordinator = RemoteArticleSyncCoordinator(),
    /** Durable task store used to chain one bounded history round after another. */
    private val taskRepo: AsyncTaskRepository? = null,
    private val scheduleTask: ((Long) -> Unit)? = null,
    /** Stored history walk; a command that could not own the source still wakes a pending walk. */
    private val historyRepo: RemoteFeedHistoryRepository? = null,
    /** A news subscription linked to an external account must not pull on both sides. */
    private val linkService: ContentSourceLinkService? = null,
    /** JSON API transport of a news source; null keeps the RSS-only behavior of older hosts. */
    private val apiSyncService: RemoteNewsApiSyncService? = null,
    /** The personal X timeline: its own endpoint and its own credential, never the generic news API. */
    private val xTimelineSyncService: com.dailysatori.service.remotenews.XTimelineSyncService? = null,
) : AsyncTaskHandler {
    override val type: String = TYPE

    override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val payload = runCatching { Json.decodeFromString<RemoteArticleSyncTaskPayload>(payloadJson) }
            .getOrElse {
                return AsyncTaskExecutionResult.PermanentFailure("invalid_payload", "远程文章同步任务参数无效")
            }
        val sources = (payload.sourceId?.let { sourceId ->
            sourceRepo.getById(sourceId)?.takeIf { it.enabled == 1L }?.let(::listOf).orEmpty()
        } ?: sourceRepo.getEnabled()).filter { source ->
            // The linked external account is the current transport of this logical source.
            linkService?.suppressesRemoteSync(source.id) != true
        }
        // A bounded API window has no history walk; a history task must not pretend to import it.
        val runSources = if (payload.mode == MODE_HISTORY) {
            sources.filterNot { RemoteNewsApiSyncService.isApiTransport(it.transport) }
        } else {
            sources
        }
        if (runSources.isEmpty()) return AsyncTaskExecutionResult.Success()

        val sourceDate = dailyUnifiedNewsWindowFor().summaryDate
        val now = clock.now().toEpochMilliseconds()
        var inserted = 0
        var updated = 0
        var skipped = 0
        var successfulSources = 0
        var transientFailures = 0
        var pendingCatchUpSources = 0
        var timelineRetrySources = 0
        val timelineContinuations = mutableListOf<Long>()
        var gapSources = 0
        val failures = mutableListOf<String>()
        // Sources whose first-import history stored pages and can continue in another bounded round.
        val historyContinuations = mutableListOf<Long>()
        var historyPendingSources = 0
        var historyTransientSources = 0
        // Sources whose stored work cannot advance without a user or publisher change.
        var permanentSources = 0

        reporter.report(0, runSources.size.toLong(), "准备同步远程文章", checkpointJson = """{"mode":"${payload.mode}"}""")
        runSources.forEachIndexed { index, source ->
            // One owner per source: a concurrent task for the same source is merged into this run, not
            // fetched twice, while other sources keep running in parallel.
            when (val shared = coordinator.share(
                sourceId = source.id,
                // Only a source that was fetched and synced without failures may be reused or counted.
                isSuccess = { fetched -> fetched.successful > 0 && fetched.failures.isEmpty() },
                // A user command (source sync / history round) owns its own fetch: reusing the previous
                // successful run would silently drop a pause/resume intent or hide walk progress.
                reuseSuccessfulFetch = payload.mode != MODE_HISTORY && payload.mode != MODE_MANUAL_SOURCE,
            ) { fetchSource(source, sourceDate, now, reporter, index, sources.size) }) {
                is NewsSourceFetchShare.Owned -> {
                    successfulSources += shared.value.successful
                    inserted += shared.value.inserted
                    updated += shared.value.updated
                    skipped += shared.value.skipped
                    failures += shared.value.failures
                    if (shared.value.transient) transientFailures += 1
                    if (shared.value.pendingCatchUp) pendingCatchUpSources += 1
                    if (shared.value.timelinePartial) timelineContinuations += source.id
                    if (shared.value.timelineRetry) timelineRetrySources += 1
                    if (shared.value.gap) gapSources += 1
                    if (shared.value.historyPending) {
                        historyPendingSources += 1
                        historyContinuations += source.id
                    }
                    if (shared.value.historyTransient) historyTransientSources += 1
                    if (shared.value.gapBlocked || shared.value.historyOversize) permanentSources += 1
                }
                // Another task already synced this source: the source is in the repository, not refetched.
                // An open history walk still needs its next bounded round, so it is chained explicitly
                // instead of relying on the other owner to finish the whole walk.
                NewsSourceFetchShare.Merged -> {
                    successfulSources += 1
                    if (historyRepo?.find(source.id)?.status?.open == true) historyContinuations += source.id
                }
                is NewsSourceFetchShare.Failed -> {
                    // A failed shared fetch has no classified cause here: keep it retryable.
                    transientFailures += 1
                    failures += source.name + ": 同步失败，稍后重试"
                }
            }
            reporter.report(
                current = (index + 1).toLong(),
                total = sources.size.toLong(),
                message = "已同步 $inserted 篇新文章，更新 $updated 篇",
                checkpointJson = """{"inserted":$inserted,"updated":$updated,"skipped":$skipped}""",
            )
        }

        val resultJson = """{"inserted":$inserted,"updated":$updated,"skipped":$skipped,"failureCount":${failures.size},"pendingCatchUp":${pendingCatchUpSources > 0},"gap":${gapSources > 0},"historyPending":${historyPendingSources > 0}}"""
        val outcome = remoteArticleSyncOutcome(
            successfulSources = successfulSources,
            failures = failures,
            resultJson = resultJson,
            retryable = transientFailures > 0,
            // A readable entry document must not hide a failing history page: the bounded task retry is
            // the recovery path, so it is forced even when every source entry document was stored.
            // A temporary timeline failure must not be hidden by another source's success: the aggregate
            // is a retry as long as this run really had a retryable timeline page.
            forceRetry = historyTransientSources > 0 || timelineRetrySources > 0,
            permanentSources = permanentSources,
        )
        // A single source-scoped task continues itself; a batch enqueues each source that still has a
        // bounded continuation. Neither depends on an RSS history walk being present.
        if (timelineContinuations.isNotEmpty()) {
            // The run identity, not the batch size, decides: a source-directed task continues itself and
            // never enqueues a copy, while a batch run schedules each source that still has a continuation.
            val sourceScoped = payload.sourceId != null && payload.mode == MODE_MANUAL_SOURCE
            if (sourceScoped) return AsyncTaskExecutionResult.Yield(HISTORY_CONTINUATION_DELAY_MS)
            timelineContinuations.forEach(::enqueueTimelineContinuation)
        }
        return when (
            val followUp = remoteArticleSyncFollowUp(
                mode = payload.mode,
                sourceId = payload.sourceId,
                continuations = historyContinuations,
                outcome = outcome,
                delayMillis = HISTORY_CONTINUATION_DELAY_MS,
            )
        ) {
            is RemoteArticleSyncFollowUp.Enqueue -> {
                // Per-source rounds are scheduled before the aggregate result is returned: one blocked or
                // permanently failed source never stops another source's next bounded round.
                followUp.sourceIds.forEach(::enqueueHistoryContinuation)
                outcome
            }
            is RemoteArticleSyncFollowUp.Yield -> AsyncTaskExecutionResult.Yield(followUp.delayMillis)
            RemoteArticleSyncFollowUp.None -> outcome
        }
    }

    /**
     * Chains the next bounded history round for one source. The unique key is scoped to the source with a
     * trailing separator, so source 5 can never absorb source 50 and a repeated trigger reuses the task
     * that is already carrying the same walk instead of duplicating it.
     */
    private fun enqueueTimelineContinuation(sourceId: Long) {
        val repo = taskRepo ?: return
        val schedule = scheduleTask ?: return
        // A timeline continuation is the same source-scoped fetch task: it reuses the stored cursor and
        // cannot create a second parallel pull for the same source.
        val taskId = repo.enqueueUniqueFamily(
            type = TYPE,
            payloadJson = remoteArticleSyncTaskPayloadJson(mode = MODE_MANUAL_SOURCE, sourceId = sourceId),
            uniqueKey = "remote_article_sync:source:" + sourceId,
            uniqueKeyPrefix = "remote_article_sync:source:" + sourceId + ":",
        )
        schedule(taskId)
    }

    private fun enqueueHistoryContinuation(sourceId: Long) {
        val repo = taskRepo ?: return
        val schedule = scheduleTask ?: return
        val walk = historyRepo?.find(sourceId) ?: return
        if (!walk.status.open) return
        // The ownership epoch is part of the task identity: the same walk reuses one task, while a newer
        // user control action always gets its own, so a finishing task can never swallow the next round.
        val taskId = repo.enqueueUniqueFamily(
            type = TYPE,
            payloadJson = remoteArticleSyncTaskPayloadJson(mode = MODE_HISTORY, sourceId = sourceId),
            uniqueKey = remoteArticleSyncHistoryTaskKey(sourceId, walk.controlEpoch),
            uniqueKeyPrefix = remoteArticleSyncHistoryTaskPrefix(sourceId, walk.controlEpoch),
        )
        schedule(taskId)
    }

    private class SourceFetch(
        val successful: Int,
        val inserted: Int,
        val updated: Int,
        val skipped: Int,
        val failures: List<String>,
        /** True only for failures that can heal by waiting (5xx, timeout, rate limit). */
        val transient: Boolean = false,
        /** Older documents are still unread; the next run continues the bounded catch-up. */
        val pendingCatchUp: Boolean = false,
        /** A bounded timeline continuation remains for this source and is scheduled separately. */
        val timelinePartial: Boolean = false,
        /** This source's timeline run failed on something that can heal by waiting. */
        val timelineRetry: Boolean = false,
        /** The paging/archive chain could not be verified, so the stored history has a known hole. */
        val gap: Boolean = false,
        /** The first-import history walk still has unread documents and may continue. */
        val historyPending: Boolean = false,
        /** The history round failed on something that may heal later. */
        val historyTransient: Boolean = false,
        /** The history round failed; the reason is part of [failures]. */
        val historyFailed: Boolean = false,
        /** The incremental gap cannot continue until the publisher or the user changes something. */
        val gapBlocked: Boolean = false,
        /** The first-import walk stopped on a document no later round can read. */
        val historyOversize: Boolean = false,
    )

    /**
     * Stage evidence for one source. The export redactor keeps only allow-listed stage values, and these carry
     * no URL, token or content.
     */
    private fun syncStage(stage: String) {
        DiagnosticLog.diagnostics.emit(
            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
            fields = mapOf("syncStage" to stage),
        )
    }

    private suspend fun fetchSource(
        source: com.dailysatori.shared.db.Remote_news_source,
        sourceDate: String,
        now: Long,
        reporter: AsyncTaskProgressReporter,
        sourceIndex: Int,
        sourceCount: Int,
    ): SourceFetch {
        // The timeline branch must come before the generic news API check: an authorized timeline row
        // stores transport=api, but its endpoint and token are its own.
        if (source.purpose == com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE &&
            RemoteNewsApiSyncService.isApiTransport(source.transport)
        ) {
            return fetchXTimelineSource(source, sourceDate, now, reporter, sourceIndex, sourceCount)
        }
        if (RemoteNewsApiSyncService.isApiTransport(source.transport)) return fetchApiSource(source, sourceDate, now, reporter, sourceIndex, sourceCount)
        return fetchFeedSource(source, sourceDate, now, reporter, sourceIndex, sourceCount)
    }

    /** One bounded JSON API run; it stores through the same article pipeline as the feed transport. */
    /** The authorized user's own following timeline; no generic news API and no bookmark credential. */
    private suspend fun fetchXTimelineSource(
        source: com.dailysatori.shared.db.Remote_news_source,
        sourceDate: String,
        now: Long,
        reporter: AsyncTaskProgressReporter,
        sourceIndex: Int,
        sourceCount: Int,
    ): SourceFetch {
        val timeline = xTimelineSyncService
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 时间轴同步不可用"), transient = false)
        val ownership = sourceRepo.ownership()
        val owner = ownership.remoteOwnerOf(source)
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已删除或停用"), transient = false)
        if (!ownership.isCurrent(owner)) {
            return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已更新，本轮未开始"), transient = false)
        }
        val result = timeline.sync(sourceId = source.id, sourceDate = sourceDate, now = now, owner = owner)
        // The task decides by what the run achieved: a completed window is a success, a bounded
        // continuation is pending catch-up, a failed page is a retry, a lost authorization is final.
        return SourceFetch(
            successful = if (result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.COMPLETED) 1 else 0,
            inserted = result.inserted,
            updated = result.updated,
            skipped = result.skipped,
            pendingCatchUp = result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.PARTIAL,
            // Progress is the stored position, never the article counters: a page of already known posts
            // still moves the continuation token forward.
            timelinePartial = result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.PARTIAL &&
                result.cursorAdvanced,
            failures = result.failures.map { source.name + ": " + it } +
                (result.message?.takeIf {
                    result.failures.isEmpty() && result.status != com.dailysatori.service.remotenews.XTimelineSyncStatus.PARTIAL
                }?.let { listOf(source.name + ": " + it) }.orEmpty()),
            transient = result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.RETRYABLE ||
                (result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.PARTIAL &&
                    !result.cursorAdvanced),
            timelineRetry = result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.RETRYABLE ||
                (result.status == com.dailysatori.service.remotenews.XTimelineSyncStatus.PARTIAL &&
                    !result.cursorAdvanced),
        )
    }

    private suspend fun fetchApiSource(
        source: com.dailysatori.shared.db.Remote_news_source,
        sourceDate: String,
        now: Long,
        reporter: AsyncTaskProgressReporter,
        sourceIndex: Int,
        sourceCount: Int,
    ): SourceFetch {
        val api = apiSyncService
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": API 传输不可用"), transient = false)
        syncStage("api_fetch_start")
        // One owner for the whole run: acquired from the row the task read, never re-acquired per page.
        // One snapshot (this row) decides the address, the credential and the owner. If the row changed
        // since it was read, no request is sent at all.
        val ownership = sourceRepo.ownership()
        val owner = ownership.remoteOwnerOf(source)
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已删除或停用"), transient = false)
        if (!ownership.isCurrent(owner)) {
            return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已更新，本轮未开始"), transient = false)
        }
        val result = api.sync(
            sourceId = source.id,
            baseUrl = source.activeNewsConfig().baseUrl,
            apiToken = source.activeNewsConfig().token,
            sourceDate = sourceDate,
            now = now,
            owner = owner,
            onArticleProgress = { progress: RemoteArticleSyncProgress ->
                reporter.report(
                    current = sourceIndex.toLong(),
                    total = sourceCount.toLong(),
                    message = "已处理 ${progress.processed}/${progress.total} 篇，新增 ${progress.inserted} 篇，跳过 ${progress.skipped} 篇",
                    checkpointJson = """{"inserted":${progress.inserted},"updated":${progress.updated},"skipped":${progress.skipped}}""",
                )
            },
        )
        syncStage("api_sync_done")
        return SourceFetch(
            successful = if (result.entryRead) 1 else 0,
            inserted = result.inserted,
            updated = result.updated,
            skipped = result.skipped,
            failures = result.failures.map { source.name + ": " + it } +
                (result.message?.let { listOf(source.name + ": " + it) }.orEmpty()),
            transient = result.transient,
        )
    }

    private suspend fun fetchFeedSource(
        source: com.dailysatori.shared.db.Remote_news_source,
        sourceDate: String,
        now: Long,
        reporter: AsyncTaskProgressReporter,
        sourceIndex: Int,
        sourceCount: Int,
    ): SourceFetch = when (val config = remoteNewsService.configOrFailure(
        source.activeNewsConfig().baseUrl,
        source.activeNewsConfig().token,
    )) {
        is RemoteNewsResult.Success -> {
            syncStage("fetch_start")
            // The entry page is read first on every run; the bounded RFC 5005 catch-up follows afterwards,
            // and it resumes from the stored position instead of restarting the subscription history.
            // One owner for the whole run: acquired from the row the task read, never re-acquired per page.
            // One snapshot decides address, credential and owner; a changed row sends no request.
            val ownership = sourceRepo.ownership()
            val owner = ownership.remoteOwnerOf(source)
                ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已删除或停用"), transient = false)
            if (!ownership.isCurrent(owner)) {
                return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已更新，本轮未开始"), transient = false)
            }
            val sync = remoteFeedSyncService.sync(
                remoteSourceId = source.id,
                entryUrl = source.activeNewsConfig().baseUrl,
                config = config.value,
                sourceDate = sourceDate,
                now = now,
                owner = owner,
                // A source that was just added imports its chosen range; an existing source keeps its
                // articles until the user explicitly starts a history backfill.
                historyPolicy = RemoteFeedHistoryPolicy.strategyOf(source.history_policy),
                onArticleProgress = { progress: RemoteArticleSyncProgress ->
                    // The source is still incomplete, so current/total stay source-level; the message shows the
                    // real article stage and a failed article is never counted as a processed success.
                    reporter.report(
                        current = sourceIndex.toLong(),
                        total = sourceCount.toLong(),
                        message = "已处理 ${progress.processed}/${progress.total} 篇，新增 ${progress.inserted} 篇，跳过 ${progress.skipped} 篇",
                        checkpointJson = """{"inserted":${progress.inserted},"updated":${progress.updated},"skipped":${progress.skipped}}""",
                    )
                },
            )
            syncStage("sync_done")
            SourceFetch(
                // Only a stored entry document proves the subscription is reachable; a chain failure
                // alone never turns a reachable source into a failing one.
                successful = if (sync.entryRead) 1 else 0,
                inserted = sync.inserted,
                updated = sync.updated,
                skipped = sync.skipped,
                // Article-level failures and a chain failure both keep the source out of the reuse window.
                failures = sync.failures.map { source.name + ": " + it } +
                    (sync.message?.let { listOf(source.name + ": " + it) }.orEmpty()) +
                    // A budget message is progress, not a failure; only a real history failure is reported.
                    (sync.historyMessage?.takeIf { sync.historyFailed }?.let { listOf(source.name + ": " + it) }.orEmpty()),
                // A failing document keeps its retry class even when this run stored no article at all.
                transient = sync.transient,
                pendingCatchUp = sync.pending,
                gap = sync.gap,
                historyPending = sync.historyPending,
                historyTransient = sync.historyTransient,
                historyFailed = sync.historyFailed,
                gapBlocked = sync.blocked,
                historyOversize = sync.historyStatus == RemoteFeedHistoryStatus.OVERSIZE,
            )
        }
        is RemoteNewsResult.Failure -> SourceFetch(
            0, 0, 0, 0, listOf(source.name + ": " + config.message), transient = config.transient,
        )
    }


    companion object {
        const val TYPE = "remote_article_sync"

        /** One source-scoped bounded history round; it continues itself until the walk finishes. */
        const val MODE_HISTORY = "history"

        /** A user-issued single-source sync (settings / source list); it always owns its fetch. */
        const val MODE_MANUAL_SOURCE = "manual_source"

        /** Small pause between bounded rounds keeps a long backfill from hammering the publisher. */
        const val HISTORY_CONTINUATION_DELAY_MS = 2_000L
    }
}

/** What one finished sync run must do next; continuation belongs to each source, not to the batch. */
internal sealed interface RemoteArticleSyncFollowUp {
    data class Enqueue(val sourceIds: List<Long>) : RemoteArticleSyncFollowUp
    data class Yield(val delayMillis: Long) : RemoteArticleSyncFollowUp
    data object None : RemoteArticleSyncFollowUp
}

/**
 * A source-scoped history round yields itself while it can still progress; a batch run enqueues every
 * source that still has unread documents, even when the batch result is a permanent failure for another
 * source. A blocked walk is simply absent from [continuations], so it is never yielded again.
 */
internal fun remoteArticleSyncFollowUp(
    mode: String,
    sourceId: Long?,
    continuations: List<Long>,
    outcome: AsyncTaskExecutionResult,
    delayMillis: Long,
): RemoteArticleSyncFollowUp = when {
    mode == RemoteArticleSyncTaskHandler.MODE_HISTORY && sourceId != null ->
        if (sourceId in continuations && outcome is AsyncTaskExecutionResult.Success) {
            RemoteArticleSyncFollowUp.Yield(delayMillis)
        } else {
            RemoteArticleSyncFollowUp.None
        }
    continuations.isEmpty() -> RemoteArticleSyncFollowUp.None
    else -> RemoteArticleSyncFollowUp.Enqueue(continuations)
}

internal fun remoteArticleSyncHistoryTaskKey(sourceId: Long, controlEpoch: Long): String =
    remoteArticleSyncHistoryTaskPrefix(sourceId, controlEpoch) + "continue"

/**
 * Trailing separator keeps source 5 apart from source 50, and the control epoch keeps one user intent
 * apart from the next while the older task is still finishing.
 */
internal fun remoteArticleSyncHistoryTaskPrefix(sourceId: Long, controlEpoch: Long): String =
    "remote_article_sync:history:" + sourceId + ":epoch:" + controlEpoch + ":"

/**
 * Outcome of one sync run. A failure that cannot heal by waiting (404, unsupported body, broken
 * configuration) ends the task instead of retrying in the background, so it leaves the running list and
 * its successors are no longer blocked; only genuinely transient failures keep the bounded retry.
 */
internal fun remoteArticleSyncOutcome(
    successfulSources: Int,
    failures: List<String>,
    resultJson: String,
    retryable: Boolean,
    /** A failure that must use the bounded retry even when another part of the same run succeeded. */
    forceRetry: Boolean = false,
    /**
     * Sources left in a state no later run can advance (a blocked incremental gap, a document above the
     * single-page ceiling). They end the task as a failure with their reason instead of a silent success.
     */
    permanentSources: Int = 0,
): AsyncTaskExecutionResult = when {
    forceRetry -> AsyncTaskExecutionResult.RetryableFailure(
        "remote_article_sync_failed",
        failures.joinToString("\n"),
    )
    // Some sources finished while others cannot continue: never report that as a clean success.
    permanentSources > 0 -> AsyncTaskExecutionResult.PermanentFailure(
        "remote_article_sync_partial",
        failures.joinToString("\n") + "\n这些来源已停止自动继续，需要先处理上面的原因",
    )
    successfulSources > 0 || failures.isEmpty() -> AsyncTaskExecutionResult.Success(resultJson)
    retryable -> AsyncTaskExecutionResult.RetryableFailure("remote_article_sync_failed", failures.joinToString("\n"))
    else -> AsyncTaskExecutionResult.PermanentFailure(
        "remote_article_sync_failed",
        failures.joinToString("\n") + "\n这些来源无法自动恢复，已停止重试；修正远程新闻设置后可手动重试",
    )
}

fun remoteArticleSyncTaskPayloadJson(mode: String, sourceId: Long? = null): String =
    Json.encodeToString(RemoteArticleSyncTaskPayload(mode = mode, sourceId = sourceId))
