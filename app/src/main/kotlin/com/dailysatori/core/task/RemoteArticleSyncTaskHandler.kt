package com.dailysatori.core.task

import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.AsyncTaskFamilyEnqueueResult
import com.dailysatori.data.repository.RemoteBatchSourceAdmission
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskExecutionLease
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.SyncOwnership
import com.dailysatori.service.remotenews.RemoteArticleSyncProgress
import com.dailysatori.service.remotenews.RemoteNewsApiSyncService
import com.dailysatori.service.remotenews.activeNewsConfig
import com.dailysatori.service.remotenews.RemoteFeedHistoryPolicy
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.remotenews.RemoteFeedSourceSyncService
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.service.unifiednews.dailyUnifiedNewsWindowFor
import com.dailysatori.shared.db.Remote_news_source
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class RemoteArticleSyncTaskPayload(
    val mode: String,
    val sourceId: Long? = null,
    val controlEpoch: Long? = null,
)

internal class RemoteArticleSyncTaskHandler(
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
    private val onRssSuccess: ((Remote_news_source, Long) -> Unit)? = null,
) : JsonAsyncTaskHandler<RemoteArticleSyncTaskPayload>({ decodeTaskPayload(it) }) {
    override val type: String = TYPE

    override fun invalidPayload() =
        AsyncTaskExecutionResult.PermanentFailure("invalid_payload", "远程文章同步任务参数无效")

    override suspend fun executeDecoded(
        taskId: Long,
        payload: RemoteArticleSyncTaskPayload,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val historyEpoch = payload.controlEpoch
        if (payload.mode == MODE_HISTORY && historyEpoch != null &&
            payload.sourceId?.let { historyRepo?.find(it)?.controlEpoch } != historyEpoch
        ) return AsyncTaskExecutionResult.Success("""{"outcome":"skipped","sourceIds":[]}""")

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
        if (runSources.isEmpty()) return AsyncTaskExecutionResult.Success("""{"sourceIds":[]}""")

        val sourceDate = dailyUnifiedNewsWindowFor().summaryDate
        val now = clock.now().toEpochMilliseconds()
        var inserted = 0
        var updated = 0
        var skipped = 0
        var successfulSources = 0
        val busySources = mutableListOf<Long>()
        val completedSourceIds = mutableListOf<Long>()
        var transientFailures = 0
        var pendingCatchUpSources = 0
        var timelineRetrySources = 0
        val timelineContinuations = mutableListOf<Long>()
        var gapSources = 0
        val failures = mutableListOf<String>()
        val historyContinuations = mutableListOf<Long>()
        var historyPendingSources = 0
        var historyTransientSources = 0
        var permanentSources = 0

        val total = runSources.size.toLong()
        val progressLock = Mutex()
        val scheduledBatch = payload.sourceId == null &&
            payload.mode in setOf(UnifiedNewsGenerateTaskHandler.MODE_DUE, UnifiedNewsGenerateTaskHandler.MODE_BACKFILL)
        var completed = 0L
        reporter.report(0, total, "准备同步远程文章", checkpointJson = """{"mode":"${payload.mode}"}""")
        suspend fun syncOne(source: Remote_news_source) {
            val lease = reporter.executionLease
            val batchOwner = lease?.owner?.takeIf { payload.sourceId == null && payload.mode != MODE_HISTORY && taskRepo != null }
            val admission = if (batchOwner != null) {
                taskRepo?.admitRemoteBatchSource(taskId, batchOwner, source.id)
            } else if (payload.sourceId != null && payload.mode != MODE_HISTORY && lease != null) {
                taskRepo?.remoteSourceOwnerForRun(source.id, taskId)?.takeIf { it.id != taskId }
                    ?.let { RemoteBatchSourceAdmission.Busy } ?: RemoteBatchSourceAdmission.Owned
            } else RemoteBatchSourceAdmission.Owned
            syncStage("source_wait", source.id)
            var completedFetch = false
            var retryFetch = true
            val shared = when (admission) {
                null, RemoteBatchSourceAdmission.Busy -> NewsSourceFetchShare.Busy
                RemoteBatchSourceAdmission.Completed -> NewsSourceFetchShare.Merged
                RemoteBatchSourceAdmission.Owned -> try {
                    coordinator.share(
                        sourceId = source.id,
                        isSuccess = { it.isComplete() },
                        reuseSuccessfulFetch = payload.mode != MODE_HISTORY && payload.mode != MODE_MANUAL_SOURCE,
                        skipBusy = payload.mode != MODE_HISTORY,
                    ) {
                        fetchWithProgress(source, sourceDate, now, lease, payload.mode) { progress ->
                            progressLock.withLock { reportArticleProgress(reporter, source.id, completed, total, progress) }
                        }
                    }.also { result ->
                        val value = (result as? NewsSourceFetchShare.Owned)?.value
                        completedFetch = result == NewsSourceFetchShare.Merged || value?.isComplete() == true
                        retryFetch = !completedFetch && (result is NewsSourceFetchShare.Failed ||
                            value?.let { it.transient || it.timelineRetry || it.historyTransient } == true)
                    }
                } finally {
                    if (batchOwner != null) {
                        taskRepo?.releaseRemoteBatchSource(taskId, batchOwner, source.id, completedFetch, retryFetch)
                    }
                }
            }
            val value = (shared as? NewsSourceFetchShare.Owned)?.value
            val continueTimeline = value?.timelinePartial == true
            val continueHistory = value?.historyPending == true ||
                (shared == NewsSourceFetchShare.Merged && historyRepo?.find(source.id)?.status?.open == true)
            progressLock.withLock {
                if (completedFetch || shared == NewsSourceFetchShare.Merged) completedSourceIds += source.id
                when (shared) {
                    is NewsSourceFetchShare.Owned -> {
                        val fetched = shared.value
                        successfulSources += fetched.successful
                        inserted += fetched.inserted
                        updated += fetched.updated
                        skipped += fetched.skipped
                        failures += fetched.failures
                        if (fetched.failures.isNotEmpty()) syncStage("source_partial", source.id)
                        if (fetched.transient) transientFailures++
                        if (fetched.pendingCatchUp) pendingCatchUpSources++
                        if (fetched.timelineRetry) timelineRetrySources++
                        if (fetched.gap) gapSources++
                        if (fetched.historyTransient) historyTransientSources++
                        if (fetched.gapBlocked || fetched.historyOversize) permanentSources++
                    }
                    NewsSourceFetchShare.Merged -> {
                        syncStage("source_reused", source.id)
                        successfulSources++
                    }
                    NewsSourceFetchShare.Busy -> {
                        syncStage("source_busy", source.id)
                        busySources += source.id
                    }
                    is NewsSourceFetchShare.Failed -> {
                        syncStage("source_failed", source.id)
                        transientFailures++
                        failures += source.name + ": 同步失败，稍后重试"
                    }
                }
                if (continueHistory) historyPendingSources++
                if (!scheduledBatch) {
                    if (continueTimeline) timelineContinuations += source.id
                    if (continueHistory) historyContinuations += source.id
                }
                completed++
                reporter.report(
                    current = completed,
                    total = total,
                    message = if (busySources.isEmpty()) "已同步 $inserted 篇新文章，更新 $updated 篇"
                    else "已同步 $inserted 篇新文章，更新 $updated 篇，${busySources.size} 个来源已有任务",
                    checkpointJson = """{"inserted":$inserted,"updated":$updated,"skipped":$skipped}""",
                )
            }
            if (scheduledBatch) {
                // A completed source's durable continuation must not wait for the whole batch to finish.
                if (continueTimeline) enqueueTimelineContinuation(source.id, reporter.executionLease)
                if (continueHistory) enqueueHistoryContinuation(source.id, reporter.executionLease)
            }
        }
        if (scheduledBatch) coroutineScope {
            val slots = Semaphore(SCHEDULED_SOURCE_SLOTS)
            runSources.map { source -> async { slots.withPermit { syncOne(source) } } }.awaitAll()
        } else {
            runSources.forEach { syncOne(it) }
        }

        val resultJson = buildJsonObject {
            put("inserted", inserted)
            put("updated", updated)
            put("skipped", skipped)
            put("successfulSources", successfulSources)
            put("failureCount", failures.size)
            put("busySources", busySources.size)
            put("busySourceIds", JsonArray(busySources.sorted().map(::JsonPrimitive)))
            put("pendingCatchUp", pendingCatchUpSources > 0)
            put("gap", gapSources > 0)
            put("historyPending", historyPendingSources > 0)
            put("sourceIds", JsonArray(runSources.map { it.id }.filterNot { it in busySources }.map(::JsonPrimitive)))
            put("completedSourceIds", JsonArray(completedSourceIds.sorted().map(::JsonPrimitive)))
            if (busySources.isNotEmpty() && successfulSources == 0 && failures.isEmpty()) put("outcome", "skipped")
        }.toString()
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
            val sourceScoped = payload.sourceId != null && payload.mode != MODE_HISTORY
            if (sourceScoped) return AsyncTaskExecutionResult.Yield(HISTORY_CONTINUATION_DELAY_MS)
            timelineContinuations.forEach { enqueueTimelineContinuation(it, reporter.executionLease) }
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
                followUp.sourceIds.forEach { enqueueHistoryContinuation(it, reporter.executionLease) }
                outcome
            }
            is RemoteArticleSyncFollowUp.Yield -> AsyncTaskExecutionResult.Yield(followUp.delayMillis)
            RemoteArticleSyncFollowUp.None -> outcome
        }
    }

    private fun SourceFetch.isComplete(): Boolean =
        successful > 0 && failures.isEmpty() && !pendingCatchUp && !timelinePartial && !historyPending

    private suspend fun fetchWithProgress(
        source: Remote_news_source,
        sourceDate: String,
        now: Long,
        lease: AsyncTaskExecutionLease?,
        mode: String,
        report: suspend (RemoteArticleSyncProgress) -> Unit,
    ): SourceFetch {
        var priorBatches = RemoteArticleSyncProgress(0, 0, 0, 0, 0)
        var cumulative = priorBatches
        val fetched = fetchSource(source, sourceDate, now, lease, mode != MODE_AUTO_REFRESH) { progress ->
            // Gap promotion passes one article at a time. Count across the entire source.
            if (progress.processed == 1) priorBatches = cumulative
            cumulative = RemoteArticleSyncProgress(
                processed = priorBatches.processed + progress.processed,
                total = priorBatches.processed + progress.total,
                inserted = priorBatches.inserted + progress.inserted,
                updated = priorBatches.updated + progress.updated,
                skipped = priorBatches.skipped + progress.skipped,
            )
            if (cumulative.processed == 1 || cumulative.processed % ARTICLE_PROGRESS_STEP == 0) report(cumulative)
        }
        if (cumulative.processed > 1 && cumulative.processed % ARTICLE_PROGRESS_STEP != 0) report(cumulative)
        if (source.transport == com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS &&
            fetched.successful > 0 && fetched.failures.isEmpty() && mode != MODE_HISTORY
        ) {
            val completedAt = clock.now().toEpochMilliseconds()
            onRssSuccess?.let { record ->
                if (lease == null) record(source, completedAt)
                else taskRepo?.withRunningLease(lease.taskId, lease.owner) { record(source, completedAt) }
            }
        }
        return fetched
    }

    /**
     * Chains the next bounded history round for one source. The unique key is scoped to the source with a
     * trailing separator, so source 5 can never absorb source 50 and a repeated trigger reuses the task
     * that is already carrying the same walk instead of duplicating it.
     */
    private fun enqueueTimelineContinuation(sourceId: Long, lease: AsyncTaskExecutionLease?) {
        // A timeline continuation is the same source-scoped fetch task: it reuses the stored cursor and
        // cannot create a second parallel pull for the same source.
        enqueueContinuation(lease) {
            enqueueWithResult(
                type = TYPE,
                payloadJson = remoteArticleSyncTaskPayloadJson(mode = MODE_MANUAL_SOURCE, sourceId = sourceId),
                uniqueKey = "remote_article_sync:source:" + sourceId,
            )
        }
    }

    private fun enqueueHistoryContinuation(sourceId: Long, lease: AsyncTaskExecutionLease?) {
        val walk = historyRepo?.find(sourceId) ?: return
        if (!walk.status.open) return
        // The ownership epoch is part of the task identity: the same walk reuses one task, while a newer
        // user control action always gets its own, so a finishing task can never swallow the next round.
        enqueueContinuation(lease) {
            enqueueUniqueFamilyWithResult(
                type = TYPE,
                payloadJson = remoteArticleSyncTaskPayloadJson(mode = MODE_HISTORY, sourceId = sourceId, controlEpoch = walk.controlEpoch),
                uniqueKey = remoteArticleSyncHistoryTaskKey(sourceId, walk.controlEpoch),
                uniqueKeyPrefix = remoteArticleSyncHistoryTaskPrefix(sourceId, walk.controlEpoch),
            )
        }
    }

    private fun enqueueContinuation(
        lease: AsyncTaskExecutionLease?,
        enqueue: AsyncTaskRepository.() -> AsyncTaskFamilyEnqueueResult,
    ) {
        val repo = taskRepo ?: return
        val schedule = scheduleTask ?: return
        val result = if (lease == null) enqueue(repo)
        else repo.withRunningLease(lease.taskId, lease.owner) { enqueue(repo) } ?: return
        // Once durably created, the child owns a separate lease; a later batch cancellation cannot stop it.
        if (result.wake) schedule(result.taskId)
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
    private fun syncStage(stage: String, sourceId: Long) {
        DiagnosticLog.diagnostics.emit(
            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
            fields = mapOf("syncStage" to stage, "syncSourceId" to sourceId.toString()),
        )
    }

    private suspend fun reportArticleProgress(
        reporter: AsyncTaskProgressReporter,
        sourceId: Long,
        completedSources: Long,
        totalSources: Long,
        progress: RemoteArticleSyncProgress,
    ) {
        val start = System.nanoTime()
        reporter.report(
            current = completedSources,
            total = totalSources,
            message = "已处理 ${progress.processed}/${progress.total} 篇，新增 ${progress.inserted} 篇，跳过 ${progress.skipped} 篇",
            checkpointJson = """{"inserted":${progress.inserted},"updated":${progress.updated},"skipped":${progress.skipped}}""",
        )
        DiagnosticLog.diagnostics.emit(
            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
            fields = mapOf(
                "syncStage" to "article_progress", "syncSourceId" to sourceId.toString(),
                "processedCount" to progress.processed.toString(), "totalCount" to progress.total.toString(),
                "insertedCount" to progress.inserted.toString(), "updatedCount" to progress.updated.toString(),
                "skippedCount" to progress.skipped.toString(), "durationMs" to ((System.nanoTime() - start) / 1_000_000).toString(),
            ),
        )
    }

    private suspend fun fetchSource(
        source: Remote_news_source,
        sourceDate: String,
        now: Long,
        lease: AsyncTaskExecutionLease?,
        allowHistory: Boolean,
        onArticleProgress: suspend (RemoteArticleSyncProgress) -> Unit,
    ): SourceFetch {
        // Every transport keeps the configuration and task lease from this run, never a newer claimant.
        val ownership = sourceRepo.ownership()
        val owner = ownership.remoteOwnerOf(source)?.copy(executionLease = lease)
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已删除或停用"))
        if (!ownership.isCurrent(owner)) {
            return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 来源已更新，本轮未开始"))
        }
        // The timeline branch must come before the generic news API check: an authorized timeline row
        // stores transport=api, but its endpoint and token are its own.
        if (source.purpose == com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE &&
            RemoteNewsApiSyncService.isApiTransport(source.transport)
        ) {
            return fetchXTimelineSource(source, sourceDate, now, owner)
        }
        if (RemoteNewsApiSyncService.isApiTransport(source.transport)) return fetchApiSource(source, sourceDate, now, owner, onArticleProgress)
        return fetchFeedSource(source, sourceDate, now, owner, allowHistory, onArticleProgress)
    }

    /** The authorized user's own following timeline; no generic news API and no bookmark credential. */
    private suspend fun fetchXTimelineSource(
        source: Remote_news_source,
        sourceDate: String,
        now: Long,
        owner: SyncOwnership,
    ): SourceFetch {
        val timeline = xTimelineSyncService
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": 时间轴同步不可用"), transient = false)
        syncStage("timeline_fetch_start", source.id)
        val result = timeline.sync(sourceId = source.id, sourceDate = sourceDate, now = now, owner = owner)
        syncStage("timeline_sync_done", source.id)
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
        source: Remote_news_source,
        sourceDate: String,
        now: Long,
        owner: SyncOwnership,
        onArticleProgress: suspend (RemoteArticleSyncProgress) -> Unit,
    ): SourceFetch {
        val api = apiSyncService
            ?: return SourceFetch(0, 0, 0, 0, listOf(source.name + ": API 传输不可用"), transient = false)
        syncStage("api_fetch_start", source.id)
        val result = api.sync(
            sourceId = source.id,
            baseUrl = source.activeNewsConfig().baseUrl,
            apiToken = source.activeNewsConfig().token,
            sourceDate = sourceDate,
            now = now,
            owner = owner,
            onArticleProgress = onArticleProgress,
        )
        syncStage("api_sync_done", source.id)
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
        source: Remote_news_source,
        sourceDate: String,
        now: Long,
        owner: SyncOwnership,
        allowHistory: Boolean,
        onArticleProgress: suspend (RemoteArticleSyncProgress) -> Unit,
    ): SourceFetch = when (val config = remoteNewsService.configOrFailure(
        source.activeNewsConfig().baseUrl,
        source.activeNewsConfig().token,
    )) {
        is RemoteNewsResult.Success -> {
            syncStage("fetch_start", source.id)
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
                allowHistory = allowHistory,
                onArticleProgress = onArticleProgress,
            )
            syncStage("sync_done", source.id)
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
        private const val ARTICLE_PROGRESS_STEP = 16
        private const val SCHEDULED_SOURCE_SLOTS = 3
        const val TYPE = "remote_article_sync"
        const val MODE_AUTO_REFRESH = "auto_refresh"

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

fun remoteArticleSyncTaskPayloadJson(mode: String, sourceId: Long? = null, controlEpoch: Long? = null): String =
    Json.encodeToString(RemoteArticleSyncTaskPayload(mode, sourceId, controlEpoch))
