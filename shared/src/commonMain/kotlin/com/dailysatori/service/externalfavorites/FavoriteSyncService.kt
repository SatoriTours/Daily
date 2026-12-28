package com.dailysatori.service.externalfavorites

import com.dailysatori.service.diagnostics.*

import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.remotenews.REMOTE_FEED_AUTOMATIC_PAGE_BUDGET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.dailysatori.service.contentsource.ContentSourceOwnershipGate
import com.dailysatori.service.contentsource.SyncOwnership
import com.dailysatori.service.contentsource.pullSignature
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.CancellationException

/** Safety stop for one user-triggered walk of a very long declared chain. */
private const val RSS_WALK_DOCUMENT_CAP = 200

class FavoriteSyncService(
    private val sourceRepo: ExternalFavoriteSourceRepository,
    private val itemRepo: ExternalFavoriteItemRepository,
    private val registry: FavoriteConnectorRegistry,
    private val importer: ExternalFavoriteImporter? = null,
    private val organizer: ExternalFavoriteAiOrganizer? = null,
    private val importPending: (Long) -> Int = { limit -> importer?.importPending(limit) ?: 0 },
    private val organizePending: suspend (Long) -> Int = { limit -> organizer?.organizePending(limit) ?: 0 },
    private val organizePendingForSource: suspend (Long, Long) -> Int = { scopedSourceId, limit ->
        organizer?.organizePendingForSource(scopedSourceId, limit) ?: organizePending(limit)
    },
    private val importPendingForSource: (Long, Long) -> Int = { scopedSourceId, limit ->
        importer?.importPendingForSource(scopedSourceId, limit) ?: importPending(limit)
    },
    private val repairImportedArticleCovers: (Long) -> Int = { limit ->
        importer?.repairImportedArticleCovers(limit) ?: 0
    },
    private val repairImportedPlaceholderArticles: (Long) -> Int = { limit ->
        importer?.repairImportedPlaceholderArticles(limit) ?: 0
    },
    private val repairImportedXLongArticlePendingArticles: (Long) -> Int = { limit ->
        importer?.repairImportedXLongArticlePendingArticles(limit) ?: 0
    },
    private val httpLogger: FavoriteSyncHttpLogger = NoopFavoriteSyncHttpLogger,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val sourceLocks: FavoriteSourceLocks = FavoriteSourceLocks(),
    /** A logical source linked to one news subscription must not pull from both sides. */
    private val linkService: com.dailysatori.service.contentsource.ContentSourceLinkService? = null,
) {
    /** Same database, one boundary: pull-owned writes re-check the owner inside their transaction. */
    private val ownership = ContentSourceOwnershipGate(sourceRepo.db)

    fun hasPendingOrganization(sourceId: Long): Boolean = itemRepo.pendingAiBySource(sourceId, 1).isNotEmpty()

    suspend fun syncSource(
        sourceId: Long,
        mode: FavoriteSyncMode,
        taskId: Long? = null,
        automatic: Boolean = false,
        historyBatch: Boolean = false,
        deferOrganization: Boolean = false,
        onProgress: suspend (FavoriteSyncProgress) -> Unit = {},
    ) {
        DiagnosticLog.diagnostics.operation(DiagnosticSource.TASK, taskId) {
            sourceLocks.withLock(sourceId) {
                val source = sourceRepo.getById(sourceId)
                val run: suspend () -> Unit = { syncSourceGuarded(sourceId, mode, taskId, automatic, historyBatch, deferOrganization, onProgress) }
                if (source?.provider == ExternalFavoriteProvider.X.id && source.usesXRssTransport().not()) {
                    withXContentFetchSession(xOfficialContentRequestLimit(source.config_json), httpLogger, taskId, run)
                } else run()
            }
        }
    }

    private suspend fun syncSourceGuarded(
        sourceId: Long,
        mode: FavoriteSyncMode,
        taskId: Long?,
        automatic: Boolean,
        historyBatch: Boolean,
        deferOrganization: Boolean,
        onProgress: suspend (FavoriteSyncProgress) -> Unit,
    ) {
        val source = sourceRepo.getById(sourceId) ?: error("External favorite source $sourceId was not found")
        if (source.enabled == 0L) {
            sourceRepo.markPaused(sourceId)
            return
        }
        // One run is the only owner of this configuration. Every write below re-checks it inside the same
        // transaction, so a removal or switch that commits first makes the write lose.
        val owner = ownership.externalOwnerOf(source) ?: return
        // The other persisted subscription of this logical source owns the pull right now.
        if (linkService?.suppressesExternalSync(sourceId) == true) return
        val xRss = source.usesXRssTransport()
        val rssWindow = xRss || source.usesGitHubRssTransport()
        if (automatic && source.sync_interval_minutes <= 0L) return
        val connector = registry.get(source.provider)
            ?: error("No external favorite connector registered for provider ${source.provider}")
        // Only a source that never recorded a transport choice is still treated as legacy.
        val legacyOfficialX = connector.requiresRssMigration && !xRss && xFavoriteTransport(source.config_json) == null
        if (legacyOfficialX) {
            // Legacy official X sources must migrate to private RSS before any auth/probe/import work.
            val message = "该 X 收藏来源待配置私有 RSS，已停止官方收藏同步"
            sourceRepo.markSyncFailed(
                id = sourceId,
                code = "rss_required",
                message = message,
                status = ExternalSourceStatus.rss_required.name,
            )
            throw FavoriteRssRequiredException(message)
        }
        if (automatic && mode != FavoriteSyncMode.history && !xRss && source.provider == ExternalFavoriteProvider.X.id &&
            automaticXSyncUtcDay(source.config_json) == currentUtcDay()
        ) return
        // RSS has no numeric since-id and no old paging cursor; the feed document is the whole window.
        val basePolicy = syncPolicy(mode, connector.capabilities, source.config_json).let { policy ->
            if (rssWindow) policy.copy(useSinceExternalId = false) else policy
        }
        val policy = if (historyBatch && mode == FavoriteSyncMode.history) {
            basePolicy.copy(maxPages = minOf(2, basePolicy.maxPages), maxItems = minOf(200, basePolicy.maxItems))
        } else if (!xRss && connector.provider == ExternalFavoriteProvider.X.id && mode in setOf(FavoriteSyncMode.sync, FavoriteSyncMode.recent)) {
            basePolicy.copy(maxPages = minOf(3, basePolicy.maxPages), maxItems = minOf(60, basePolicy.maxItems))
        } else basePolicy
        var result = SyncRunResult(itemsSeen = 0, pagesSeen = 0, changedItems = 0, historyComplete = false)

        val updatesSyncState = !xRss || policy.shouldFetch
        if (updatesSyncState) sourceRepo.markSyncStarted(sourceId, mode.name)
        try {
            if (policy.shouldFetch && !xRss) {
                refreshSourceAuth(sourceId, connector)
            }

            if (policy.shouldFetch) {
                val isXLatest = !xRss && connector.provider == ExternalFavoriteProvider.X.id &&
                    mode in setOf(FavoriteSyncMode.sync, FavoriteSyncMode.recent)
                val isAutomaticX = automatic && isXLatest
                if (isAutomaticX) markAutomaticXSyncDay(sourceId)
                val knownProbeItems = if (isAutomaticX && !source.config_json.contains("\"x_latest_cursor\"")) {
                    automaticXKnownProbeItemCount(sourceId, connector, taskId, onProgress)
                } else null
                if (xRss) {
                    // The private subscription is read by its own document walk; the API cursor rules below
                    // never apply to it, and the API paths stay exactly as they are.
                    result = runPrivateRssWalk(sourceId, connector, automatic, taskId, onProgress, owner)
                } else if (knownProbeItems != null) {
                    result = SyncRunResult(knownProbeItems, 1, 0, readSyncProgress(source.config_json).historyComplete, existingItems = knownProbeItems, latestComplete = true)
                } else if (isXLatest) {
                    val latest = XLatestBookmarkSync(sourceRepo, itemRepo, connector, httpLogger, ::shouldFetchRemoteDetail, isAutomaticX)
                        .run(sourceId, taskId, minOf(3, policy.maxPages), policy.maxItems, onProgress, owner) 
                    result = SyncRunResult(latest.seen, latest.pages, latest.changed, latest.historyComplete, latest.added, latest.seen - latest.added, latest.latestComplete)
                } else {
                    result = fetchAndUpsert(
                        sourceId,
                        connector,
                        policy,
                        taskId,
                        onProgress,
                        owner = owner,
                        stopAtKnownItem = isAutomaticX,
                        preserveExistingBody = rssWindow,
                    )
                }
                if (!automatic && !xRss && connector.provider == ExternalFavoriteProvider.X.id) {
                    markAutomaticXSyncDay(sourceId)
                }
            }

            if (!ownership.isCurrent(owner)) return
            runLocalWork(sourceId, policy, result, taskId, deferOrganization, onProgress, xRss)
            if (updatesSyncState) ownership.write(owner, "favorites.finish") {
                persistLastResult(sourceId, result, mode)
                sourceRepo.markSyncSucceeded(
                    id = sourceId,
                    itemsSeen = result.itemsSeen.toLong(),
                    pagesSeen = result.pagesSeen.toLong(),
                )
            }
        } catch (error: SyncOwnership.Lost) {
            // The configured source is no longer the one this run started with: stop without touching it.
            return
        } catch (error: CancellationException) {
            // Cancellation always propagates. Only the expected loss of ownership is swallowed; a real
            // storage failure is not hidden. A cancelled run never writes a status for a new source.
            try {
                if (updatesSyncState) ownership.write(owner, "favorites.cancel") { sourceRepo.markSyncCancelled(sourceId) }
            } catch (_: SyncOwnership.Lost) {
                // The source changed; the cancellation still belongs to the caller's coroutine.
            }
            throw error
        } catch (error: Exception) {
            if (!updatesSyncState) throw error
            // A 401/429 of an old configuration neither writes the new source's health nor reaches the
            // task layer as this source's failure: the run ends with the ownership loss instead.
            try {
                ownership.write(owner, "favorites.failure") {
                    val status = error.syncFailureStatus()
                    sourceRepo.markSyncFailed(
                        id = sourceId,
                        code = error.syncFailureCode(),
                        message = error.message.orEmpty().ifBlank { "External favorite sync failed." },
                        status = status.name,
                        rateLimitResetAt = error.syncFailureRateLimitResetAt(),
                    )
                }
            } catch (lost: SyncOwnership.Lost) {
                throw lost
            }
            throw error
        }
    }

    private fun repairHistoricalXArticlesForSource(sourceId: Long): Int {
        val source = sourceRepo.getById(sourceId) ?: return 0
        if (source.provider != ExternalFavoriteProvider.X.id || source.usesXRssTransport() || importer == null) return 0
        val root = favoriteMetadata(source.config_json)
        val cursor = root.textValue("x_article_repair_cursor")?.toLongOrNull()?.coerceAtLeast(0) ?: 0
        val repaired = importer.repairIncompleteXArticles(sourceId, cursor, IMPORT_RETRY_LIMIT)
        sourceRepo.updateConfigJson(sourceId, buildJsonObject {
            root.forEach { (key, value) -> put(key, value) }
            put("x_article_repair_cursor", repaired.nextCursor)
        }.toString())
        return repaired.queued
    }

    private suspend fun automaticXKnownProbeItemCount(
        sourceId: Long,
        connector: FavoriteConnector,
        taskId: Long?,
        onProgress: suspend (FavoriteSyncProgress) -> Unit,
    ): Int? {
        val source = sourceRepo.getById(sourceId) ?: return null
        val page = connector.probePage(source, X_AUTOMATIC_PROBE_SIZE, httpLogger, taskId)
        onProgress(FavoriteSyncProgress("latest", 1, 1, page.items.size, false))
        val allKnown = page.items.all { itemRepo.getBySourceExternalId(sourceId, it.externalId) != null }
        return page.items.size.takeIf { allKnown }
    }

    private fun persistLastResult(sourceId: Long, result: SyncRunResult, mode: FavoriteSyncMode) {
        val config = sourceRepo.getById(sourceId)?.config_json.orEmpty()
        val root = runCatching { Json.parseToJsonElement(config).jsonObject }.getOrNull()
        sourceRepo.updateConfigJson(sourceId, buildJsonObject {
            root?.forEach { (key, value) -> put(key, value) }
            put("last_added_items", result.addedItems)
            put("last_existing_items", result.existingItems)
            if (mode in setOf(FavoriteSyncMode.sync, FavoriteSyncMode.recent)) {
                put("latest_check_complete", result.latestComplete)
                put("last_latest_added_items", result.addedItems)
            }
        }.toString())
    }

    private suspend fun runLocalWork(
        sourceId: Long,
        policy: SyncPolicy,
        result: SyncRunResult,
        taskId: Long?,
        deferOrganization: Boolean,
        onProgress: suspend (FavoriteSyncProgress) -> Unit,
        xRss: Boolean,
    ) {
        suspend fun reportLocalProgress(phase: String) {
            onProgress(
                FavoriteSyncProgress(
                    phase = phase,
                    pagesSeen = result.pagesSeen,
                    maxPages = policy.maxPages.coerceAtLeast(1),
                    itemsSeen = result.itemsSeen,
                    historyComplete = result.historyComplete,
                    addedItems = result.addedItems,
                    existingItems = result.existingItems,
                    latestComplete = result.latestComplete,
                ),
            )
        }
        var localWorkItems = result.changedItems.toLong()
        runLocalWorkStep {
            val importLimit = policy.importLimit(result.changedItems)
            if (importLimit > 0) {
                reportLocalProgress("import")
                localWorkItems += importPendingForSource(sourceId, importLimit)
            }
        }
        runLocalWorkStep { localWorkItems += repairHistoricalXArticlesForSource(sourceId) }
        if (deferOrganization) {
            if (policy.includeFailedAi) itemRepo.requeueFailedAiBySource(sourceId)
            reportLocalProgress("complete")
            return
        }
        runLocalWorkStep {
            reportLocalProgress("repair")
            localWorkItems += repairImportedPlaceholderArticles(IMPORT_RETRY_LIMIT)
        }
        if (!xRss) runLocalWorkStep {
            reportLocalProgress("repair")
            localWorkItems += repairImportedXLongArticlePendingArticles(IMPORT_RETRY_LIMIT)
        }
        runLocalWorkStep {
            reportLocalProgress("repair")
            localWorkItems += repairImportedArticleCovers(IMPORT_RETRY_LIMIT)
        }
        runLocalWorkStep {
            val aiBudget = if (localWorkItems > 0) {
                policy.aiBudget(localWorkItems)
            } else if (policy.includeFailedAi) {
                policy.aiBudget(localWorkItems)
            } else {
                itemRepo.pendingAiBySource(sourceId, PENDING_AI_RESUME_LIMIT).size.toLong()
            }
            if (aiBudget <= 0) return@runLocalWorkStep
            if (organizer != null) {
                reportLocalProgress("organize")
                organizer.organizePendingForSource(
                    sourceId = sourceId,
                    limit = aiBudget,
                    includeFailed = policy.includeFailedAi,
                    httpLogger = httpLogger,
                    taskId = taskId,
                )
            } else {
                reportLocalProgress("organize")
                organizePendingForSource(sourceId, aiBudget)
            }
        }
        onProgress(
            FavoriteSyncProgress(
                phase = "complete",
                pagesSeen = result.pagesSeen,
                maxPages = policy.maxPages.coerceAtLeast(1),
                itemsSeen = result.itemsSeen,
                historyComplete = result.historyComplete,
                addedItems = result.addedItems,
                existingItems = result.existingItems,
                latestComplete = result.latestComplete,
            ),
        )
    }

    private suspend fun runLocalWorkStep(block: suspend () -> Unit) = block()

    private suspend fun refreshSourceAuth(sourceId: Long, connector: FavoriteConnector) {
        val current = sourceRepo.getById(sourceId) ?: error("External favorite source $sourceId was not found")
        val refreshed = connector.refreshAuth(current)
        if (refreshed.auth_json != current.auth_json) {
            sourceRepo.updateAuthJson(sourceId, refreshed.auth_json)
        }
    }

    private suspend fun fetchAndUpsert(
        sourceId: Long,
        connector: FavoriteConnector,
        policy: SyncPolicy,
        taskId: Long?,
        onProgress: suspend (FavoriteSyncProgress) -> Unit,
        /** The configuration this run owns; every write below is fenced by it. */
        owner: SyncOwnership,
        stopAtKnownItem: Boolean = false,
        preserveExistingBody: Boolean = false,
    ): SyncRunResult {
        val capabilities = connector.capabilities
        val initialSource = sourceRepo.getById(sourceId) ?: error("External favorite source $sourceId was not found")
        val initialOrderState = itemRepo.favoriteOrderStateBySource(sourceId)
        val repairsXRemoteOrder = connector is XBookmarksConnector &&
            initialOrderState.hasMissingFavoriteTime
        var progress = readSyncProgress(initialSource.config_json)
        if (policy.resetHistory && progress.historyComplete) {
            progress = ExternalFavoriteSyncProgress(
                historyCursor = null,
                historyComplete = false,
                historyCompleteAnchorCursor = null,
            )
        }
        var pagesSeen = 0
        var itemsSeen = 0
        var changedItems = 0
        var addedItems = 0
        var historyCursor = progress.historyCursor
        var historyComplete = progress.historyComplete
        var historyCompleteAnchorCursor = progress.historyCompleteAnchorCursor
        var latestPageAnchorCursor: String? = null
        val latestOrder = RemoteFavoriteOrderAllocator(
            nextValue = maxOf(
                Clock.System.now().toEpochMilliseconds(),
                initialOrderState.newest ?: Long.MIN_VALUE,
            ) + policy.maxItems + 1L,
            direction = -1L,
        )
        var historyOrder: RemoteFavoriteOrderAllocator? = null
        val sinceExternalId = if (policy.useSinceExternalId) {
            itemRepo.latestNumericExternalIdBySource(sourceId)
        } else {
            null
        }

        fun hasBudget(): Boolean = pagesSeen < policy.maxPages && itemsSeen < policy.maxItems

        fun verifiedHistoryComplete(): Boolean =
            historyComplete && historyCompleteAnchorCursor == latestPageAnchorCursor

        suspend fun reportProgress(phase: String) {
            onProgress(
                FavoriteSyncProgress(
                    phase = phase,
                    pagesSeen = pagesSeen,
                    maxPages = policy.maxPages,
                    itemsSeen = itemsSeen,
                    historyComplete = verifiedHistoryComplete(),
                    addedItems = addedItems,
                    existingItems = itemsSeen - addedItems,
                ),
            )
        }

        fun persistProgress() {
            ownership.write(owner, "favorites.cursor") {
                val latestConfig = sourceRepo.getById(sourceId)?.config_json.orEmpty()
                sourceRepo.updateConfigJson(
                    sourceId,
                    renderSyncProgressConfig(
                        configJson = latestConfig,
                        progress = ExternalFavoriteSyncProgress(
                            historyCursor = historyCursor,
                            historyComplete = historyComplete,
                            historyCompleteAnchorCursor = historyCompleteAnchorCursor,
                        ),
                    ),
                )
            }
        }

        suspend fun fetchOne(cursor: String?, placement: RemoteFavoriteOrderPlacement): FavoriteFetchPageResult {
            // No further request is sent once the source was removed, disabled or reconfigured.
            if (!ownership.isCurrent(owner)) throw SyncOwnership.Lost("favorites.request")
            val remaining = policy.maxItems - itemsSeen
            val page = connector.fetchPage(
                source = sourceRepo.getById(sourceId) ?: error("External favorite source $sourceId was not found"),
                cursor = cursor,
                pageSize = policy.pageSize.coerceAtMost(capabilities.maxPageSize).coerceAtMost(remaining).coerceAtLeast(1),
                httpLogger = httpLogger,
                taskId = taskId,
                shouldFetchDetail = { draft -> shouldFetchRemoteDetail(sourceId, draft) },
                sinceExternalId = sinceExternalId,
            )
            require(page.nextCursor == null || page.nextCursor != cursor) {
                "分页位置未前进，已保留进度，请稍后重试或使用修复同步"
            }
            pagesSeen += 1

            var changedOnPage = 0
            val pageItems = page.items.take(remaining).map { rawDraft ->
                // One stored article must stay one item even when the transport changed and the new
                // transport identifies it differently (API id vs canonical URL).
                val shared = itemRepo.findByCanonicalUrl(sourceId, rawDraft.canonicalUrl)
                val draft = if (shared != null && shared.external_id != rawDraft.externalId) {
                    rawDraft.copy(externalId = shared.external_id)
                } else {
                    rawDraft
                }
                if (connector !is XBookmarksConnector || draft.favoritedAt != null) return@map draft
                val allocator = when (placement) {
                    RemoteFavoriteOrderPlacement.latest -> latestOrder
                    RemoteFavoriteOrderPlacement.history -> historyOrder ?: RemoteFavoriteOrderAllocator(
                        nextValue = (itemRepo.favoriteOrderStateBySource(sourceId).oldest
                            ?: Clock.System.now().toEpochMilliseconds()) - 1L,
                        direction = -1L,
                    ).also { historyOrder = it }
                }
                draft.copy(favoritedAt = allocator.next())
            }
            val reachedSinceAnchor = sinceExternalId != null && pageItems.any { it.externalId == sinceExternalId }
            val reachedKnownItem = stopAtKnownItem && pageItems.any {
                itemRepo.getBySourceExternalId(sourceId, it.externalId) != null
            }
            // The page items are one write group: the owner is re-read inside the same transaction.
            ownership.write(owner, "favorites.page") {
                pageItems.forEach { draft ->
                    val existing = itemRepo.getBySourceExternalId(sourceId, draft.externalId)
                    if (existing != null && !existing.shouldFetchRemoteDetail()) {
                        itemRepo.markSeen(existing.id, draft.favoritedAt)
                        itemsSeen += 1
                        return@forEach
                    }
                    if (existing == null) addedItems++
                    val (_, changed) = itemRepo.upsertDraft(sourceId, draft, preserveExistingBody)
                    itemsSeen += 1
                    if (changed) {
                        changedItems += 1
                        changedOnPage += 1
                    }
                }
            }
            return FavoriteFetchPageResult(page, changedOnPage, reachedSinceAnchor, reachedKnownItem)
        }

        if (hasBudget()) {
            val resumeHistory = connector.provider == ExternalFavoriteProvider.X.id && policy.scanHistory && historyCursor != null
            val latest = fetchOne(
                cursor = if (resumeHistory) historyCursor else null,
                placement = if (resumeHistory) RemoteFavoriteOrderPlacement.history else RemoteFavoriteOrderPlacement.latest,
            )
            if (resumeHistory) historyCursor = latest.page.nextCursor
            val latestAnchorCursor = latest.page.nextCursor
            latestPageAnchorCursor = latestAnchorCursor
            reportProgress("latest")

            fun markHistoryComplete() {
                historyCursor = null
                historyComplete = true
                historyCompleteAnchorCursor = latestAnchorCursor
            }

            fun markHistoryIncomplete(cursor: String?) {
                historyCursor = cursor
                historyComplete = false
                historyCompleteAnchorCursor = null
            }

            suspend fun backfillHistoryFrom(startCursor: String?) {
                var cursor = startCursor
                while (cursor != null && hasBudget()) {
                    val pageResult = fetchOne(cursor, placement = RemoteFavoriteOrderPlacement.history)
                    cursor = pageResult.page.nextCursor
                    reportProgress("backfill")
                    if (pageResult.page.exhausted) {
                        markHistoryComplete()
                        persistProgress()
                        reportProgress("complete")
                        return
                    }
                    markHistoryIncomplete(cursor)
                    persistProgress()
                }
                if (cursor == null) {
                    markHistoryComplete()
                    persistProgress()
                    reportProgress("complete")
                } else {
                    markHistoryIncomplete(cursor)
                    persistProgress()
                }
            }

            suspend fun fetchIncrementalUntilKnownItems(startCursor: String?) {
                var cursor = startCursor
                while (cursor != null && hasBudget()) {
                    val pageResult = fetchOne(cursor, placement = RemoteFavoriteOrderPlacement.latest)
                    cursor = pageResult.page.nextCursor
                    reportProgress("latest")
                    if (pageResult.page.exhausted ||
                        pageResult.reachedSinceAnchor ||
                        pageResult.reachedKnownItem ||
                        (historyComplete && pageResult.changedItems == 0)
                    ) {
                        markHistoryComplete()
                        persistProgress()
                        reportProgress("complete")
                        return
                    }
                }
                if (cursor != null && pagesSeen >= policy.maxPages && itemsSeen < policy.maxItems) {
                    markHistoryIncomplete(cursor)
                } else {
                    markHistoryComplete()
                }
                persistProgress()
            }

            if (!policy.scanHistory && !repairsXRemoteOrder) {
                when {
                    latest.page.exhausted ||
                        latest.reachedSinceAnchor ||
                        latest.reachedKnownItem ||
                        (verifiedHistoryComplete() && latest.changedItems == 0) -> {
                        markHistoryComplete()
                        persistProgress()
                        reportProgress("complete")
                    }
                    latest.page.nextCursor != null -> {
                        fetchIncrementalUntilKnownItems(latest.page.nextCursor)
                    }
                    else -> {
                        persistProgress()
                    }
                }
            } else when {
                latest.page.exhausted -> {
                    markHistoryComplete()
                    persistProgress()
                    reportProgress("complete")
                }
                else -> {
                    val cursor = historyCursor ?: latest.page.nextCursor
                    if (cursor == null) {
                        markHistoryComplete()
                        persistProgress()
                        reportProgress("complete")
                    } else {
                        markHistoryIncomplete(cursor)
                        persistProgress()
                        backfillHistoryFrom(cursor)
                    }
                }
            }
        }

        persistProgress()

        return SyncRunResult(
            itemsSeen = itemsSeen,
            pagesSeen = pagesSeen,
            changedItems = changedItems,
            historyComplete = verifiedHistoryComplete(),
            addedItems = addedItems,
            existingItems = itemsSeen - addedItems,
        )
    }

    /**
     * Reads a private subscription one declared document at a time. The walk owns the traversal state;
     * the user's per-run item count is its budget, and a background run additionally stops after one
     * RFC 5005 request budget of documents and remembers the pending document for the next run.
     */
    private suspend fun runPrivateRssWalk(
        sourceId: Long,
        connector: FavoriteConnector,
        automatic: Boolean,
        taskId: Long?,
        onProgress: suspend (FavoriteSyncProgress) -> Unit,
        /** The configuration the sync root owns; every write below is fenced by it. */
        owner: SyncOwnership,
    ): SyncRunResult {
        val capabilities = connector.capabilities
        val config = sourceRepo.getById(sourceId)?.config_json.orEmpty()
        val maxItems = configuredMaxItemsPerSync(config)
            ?.coerceIn(1, capabilities.maxItemsPerRun.coerceAtLeast(1))
            ?: capabilities.maxItemsPerRun.coerceAtLeast(1)
        val entryUrl = xFavoritesRssSubscription(sourceRepo.getById(sourceId)?.auth_json.orEmpty())?.url
            ?: throw XFavoritesRssAccessException(entryDocument = true)
        val walk = PrivateRssWalk(
            reader = { document ->
                // No document is requested once this run no longer owns the source.
                if (!ownership.isCurrent(owner)) throw SyncOwnership.Lost("x.rss.request")
                val page = connector.fetchPage(
                    source = sourceRepo.getById(sourceId)
                        ?: error("External favorite source $sourceId was not found"),
                    cursor = document,
                    pageSize = capabilities.maxPageSize.coerceAtLeast(1),
                    httpLogger = httpLogger,
                    taskId = taskId,
                    shouldFetchDetail = { draft -> shouldFetchRemoteDetail(sourceId, draft) },
                    sinceExternalId = null,
                )
                RssDocumentPage(items = page.items, nextDocument = page.nextCursor)
            },
            entryUrl = entryUrl,
            maxItems = maxItems,
            maxDocuments = if (automatic) REMOTE_FEED_AUTOMATIC_PAGE_BUDGET else RSS_WALK_DOCUMENT_CAP,
            checkpoints = object : RssWalkCheckpointStore {
                override fun read(): RssWalkCheckpoint? = readRssWalkCheckpoint(
                    sourceRepo.getById(sourceId)?.config_json.orEmpty(),
                    sha256Hex(entryUrl),
                )

                override fun write(checkpoint: RssWalkCheckpoint) {
                    // Read-modify-write of the checkpoint happens inside the owned transaction.
                    ownership.write(owner, "x.rss.checkpoint") {
                        val latest = sourceRepo.getById(sourceId) ?: return@write
                        sourceRepo.updateConfigJson(
                            sourceId,
                            renderRssWalkCheckpoint(latest.config_json, checkpoint),
                        )
                    }
                }
            },
            store = { document, items, limit ->
                val placement = if (sha256Hex(document) == sha256Hex(entryUrl)) {
                    RemoteFavoriteOrderPlacement.latest
                } else {
                    RemoteFavoriteOrderPlacement.history
                }
                // One document's items and their order sequence commit in one owned transaction.
                ownership.write(owner, "x.rss.page") { storeRssDocument(sourceId, items, placement, limit) }
            },
        )
        val outcome = walk.run { progress ->
            onProgress(
                FavoriteSyncProgress(
                    phase = "latest",
                    pagesSeen = progress.documents,
                    // No fixed total: the feed declares its own further documents.
                    maxPages = 0,
                    itemsSeen = progress.items,
                    historyComplete = progress.complete,
                    addedItems = progress.added,
                    existingItems = progress.items - progress.added,
                    latestComplete = progress.complete,
                ),
            )
        }
        return SyncRunResult(
            itemsSeen = outcome.itemsSeen,
            pagesSeen = outcome.documentsRead,
            changedItems = outcome.itemsChanged,
            historyComplete = outcome.complete,
            addedItems = outcome.itemsAdded,
            existingItems = outcome.itemsSeen - outcome.itemsAdded,
            latestComplete = outcome.complete,
        )
    }

    /**
     * Stores the still-missing items of one document. The order sequence follows the document position:
     * the entry document extends the newest end, an older document continues below the oldest item.
     */
    private fun storeRssDocument(
        sourceId: Long,
        items: List<ExternalFavoriteItemDraft>,
        placement: RemoteFavoriteOrderPlacement,
        limit: Int,
    ): RssStoredItems {
        val state = itemRepo.favoriteOrderStateBySource(sourceId)
        val allocator = RemoteFavoriteOrderAllocator(
            nextValue = when (placement) {
                RemoteFavoriteOrderPlacement.latest ->
                    maxOf(Clock.System.now().toEpochMilliseconds(), state.newest ?: Long.MIN_VALUE) + items.size + 1L
                RemoteFavoriteOrderPlacement.history ->
                    (state.oldest ?: Clock.System.now().toEpochMilliseconds()) - 1L
            },
            direction = -1L,
        )
        var written = 0
        var added = 0
        var changed = 0
        var lastWrittenId: String? = null
        var stoppedAtLimit = false
        items.forEach { rawDraft ->
            // The page is always read from its start; items already stored here cost nothing and are
            // skipped, so the user's item budget only covers items that really had to be written.
            val known = itemRepo.getBySourceExternalId(sourceId, rawDraft.externalId)
            if (known != null && !known.shouldFetchRemoteDetail() && rawDraft.contentHash == known.content_hash) {
                itemRepo.markSeen(known.id, rawDraft.favoritedAt)
                return@forEach
            }
            if (written >= limit) {
                stoppedAtLimit = true
                return@forEach
            }
            // One stored article stays one item even when the transport identifies it differently.
            val shared = itemRepo.findByCanonicalUrl(sourceId, rawDraft.canonicalUrl)
            val draft = if (shared != null && shared.external_id != rawDraft.externalId) {
                rawDraft.copy(externalId = shared.external_id)
            } else {
                rawDraft
            }
            val ordered = if (draft.favoritedAt != null) draft else draft.copy(favoritedAt = allocator.next())
            if (known == null) added++
            val (_, didChange) = itemRepo.upsertDraft(sourceId, ordered, preserveExistingBody = true)
            written++
            if (didChange) changed++
            lastWrittenId = ordered.externalId
        }
        return RssStoredItems(
            written = written,
            added = added,
            changed = changed,
            stoppedAtLimit = stoppedAtLimit,
            lastWrittenId = lastWrittenId,
        )
    }

    private fun shouldFetchRemoteDetail(sourceId: Long, draft: ExternalFavoriteItemDraft): Boolean {
        val existing = itemRepo.getBySourceExternalId(sourceId, draft.externalId) ?: return true
        return existing.shouldFetchRemoteDetail()
    }

    private fun com.dailysatori.shared.db.External_favorite_item.shouldFetchRemoteDetail(): Boolean =
        text.isBlank() ||
            normalized_json.isBlank() ||
            content_hash.isBlank() ||
            ai_input_hash.isBlank() ||
            provider == ExternalFavoriteProvider.GITHUB.id && !hasCurrentGitHubAiProcessingVersion(normalized_json)

    private fun Throwable.syncFailureStatus(): ExternalSourceStatus = when (this) {
        is FavoriteRssRequiredException -> ExternalSourceStatus.rss_required
        is XFavoritesRssAccessException -> if (entryDocument) ExternalSourceStatus.auth_required else ExternalSourceStatus.failed
        is FavoriteAuthException -> ExternalSourceStatus.auth_required
        is FavoriteRateLimitException -> ExternalSourceStatus.rate_limited
        else -> ExternalSourceStatus.failed
    }

    private fun Throwable.syncFailureCode(): String = when (this) {
        is FavoriteRssRequiredException -> "rss_required"
        is XFavoritesRssAccessException -> code
        is FavoriteAuthException -> "auth_failed"
        is FavoriteRateLimitException -> "rate_limited"
        is FavoriteProviderException -> "provider_${statusCode}"
        else -> "sync_failed"
    }

    private fun Throwable.syncFailureRateLimitResetAt(): Long? = when (this) {
        is FavoriteRateLimitException -> rateLimitResetAt
        else -> null
    }

    private fun syncPolicy(
        mode: FavoriteSyncMode,
        capabilities: FavoriteConnectorCapabilities,
        configJson: String,
    ): SyncPolicy {
        val cappedItems = configuredMaxItemsPerSync(configJson)
            ?.coerceIn(1, capabilities.maxItemsPerRun.coerceAtLeast(1))
            ?: capabilities.maxItemsPerRun.coerceAtLeast(1)
        val cappedPages = capabilities.maxPagesPerRun.coerceAtLeast(1)
        fun itemBudgetPagesFor(pageSize: Int): Int =
            ((cappedItems + pageSize - 1) / pageSize).coerceAtLeast(1)
        return when (mode) {
            FavoriteSyncMode.sync,
            FavoriteSyncMode.recent -> SyncPolicy(
                shouldFetch = true,
                pageSize = 20,
                maxPages = itemBudgetPagesFor(20).coerceAtMost(cappedPages),
                maxItems = cappedItems,
                scanHistory = false,
                resetHistory = false,
                useSinceExternalId = true,
                importLimit = { changedItems -> maxOf(changedItems.toLong(), IMPORT_RETRY_LIMIT) },
                aiBudget = ::changedItemAiBudget,
                includeFailedAi = false,
            )
            FavoriteSyncMode.history -> SyncPolicy(
                shouldFetch = true,
                pageSize = capabilities.maxPageSize.coerceAtLeast(1),
                maxPages = cappedPages,
                maxItems = cappedItems,
                scanHistory = true,
                resetHistory = false,
                useSinceExternalId = false,
                importLimit = { changedItems -> maxOf(changedItems.toLong(), IMPORT_RETRY_LIMIT) },
                aiBudget = ::changedItemAiBudget,
                includeFailedAi = false,
            )
            FavoriteSyncMode.full_rescan -> SyncPolicy(
                shouldFetch = true,
                pageSize = capabilities.maxPageSize.coerceAtLeast(1),
                maxPages = cappedPages,
                maxItems = cappedItems,
                scanHistory = true,
                resetHistory = true,
                useSinceExternalId = false,
                importLimit = { changedItems -> maxOf(changedItems.toLong(), IMPORT_RETRY_LIMIT) },
                aiBudget = ::changedItemAiBudget,
                includeFailedAi = false,
            )
            FavoriteSyncMode.retry_failed -> SyncPolicy(
                shouldFetch = false,
                pageSize = 0,
                maxPages = 0,
                maxItems = 0,
                scanHistory = false,
                resetHistory = false,
                useSinceExternalId = false,
                importLimit = { IMPORT_RETRY_LIMIT },
                aiBudget = { DEFAULT_AI_ORGANIZE_LIMIT },
                includeFailedAi = true,
            )
        }
    }

    private fun changedItemAiBudget(localWorkItems: Long): Long =
        localWorkItems.coerceAtMost(MAX_AI_ORGANIZE_PER_SYNC)

    private fun currentUtcDay(): String =
        Instant.fromEpochMilliseconds(nowMs()).toLocalDateTime(TimeZone.UTC).date.toString()

    private fun markAutomaticXSyncDay(sourceId: Long) {
        val source = sourceRepo.getById(sourceId) ?: return
        sourceRepo.updateConfigJson(sourceId, renderAutomaticXSyncDay(source.config_json, currentUtcDay()))
    }

    private data class SyncPolicy(
        val shouldFetch: Boolean,
        val pageSize: Int,
        val maxPages: Int,
        val maxItems: Int,
        val scanHistory: Boolean,
        val resetHistory: Boolean,
        val useSinceExternalId: Boolean,
        val importLimit: (changedItems: Int) -> Long,
        val aiBudget: (localWorkItems: Long) -> Long,
        val includeFailedAi: Boolean,
    )

    private data class SyncRunResult(
        val itemsSeen: Int,
        val pagesSeen: Int,
        val changedItems: Int,
        val historyComplete: Boolean,
        val addedItems: Int = 0,
        val existingItems: Int = 0,
        val latestComplete: Boolean = false,
    )

    private data class FavoriteFetchPageResult(
        val page: FavoriteFetchPage,
        val changedItems: Int,
        val reachedSinceAnchor: Boolean,
        val reachedKnownItem: Boolean,
    )

    private companion object {
        const val IMPORT_RETRY_LIMIT = 50L
        const val DEFAULT_AI_ORGANIZE_LIMIT = 10L
        const val PENDING_AI_RESUME_LIMIT = 50L
        const val MAX_AI_ORGANIZE_PER_SYNC = 20L
    }
}

private enum class RemoteFavoriteOrderPlacement { latest, history }

private class RemoteFavoriteOrderAllocator(
    private var nextValue: Long,
    private val direction: Long,
) {
    fun next(): Long = nextValue.also { nextValue += direction }
}

private const val CONFIG_HISTORY_CURSOR = "history_cursor"
private const val CONFIG_HISTORY_COMPLETE = "history_complete"
private const val CONFIG_HISTORY_COMPLETE_ANCHOR_CURSOR = "history_complete_anchor_cursor"
private const val CONFIG_MAX_ITEMS_PER_SYNC = "max_items_per_sync"
private const val CONFIG_X_AUTO_SYNC_UTC_DAY = "x_auto_sync_utc_day"

private fun automaticXSyncUtcDay(configJson: String): String? = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[CONFIG_X_AUTO_SYNC_UTC_DAY]
        ?.jsonPrimitive
        ?.contentOrNull
        ?.takeIf { it.isNotBlank() }
}.getOrNull()

private fun renderAutomaticXSyncDay(configJson: String, utcDay: String): String {
    val existing = runCatching { Json.parseToJsonElement(configJson).jsonObject }.getOrNull()
    return buildJsonObject {
        existing?.forEach { (key, value) -> put(key, value) }
        put(CONFIG_X_AUTO_SYNC_UTC_DAY, utcDay)
    }.toString()
}

private data class ExternalFavoriteSyncProgress(
    val historyCursor: String?,
    val historyComplete: Boolean,
    val historyCompleteAnchorCursor: String?,
)

private fun readSyncProgress(configJson: String): ExternalFavoriteSyncProgress {
    val root = runCatching { Json.parseToJsonElement(configJson).jsonObject }.getOrNull()
    return ExternalFavoriteSyncProgress(
        historyCursor = root
            ?.get(CONFIG_HISTORY_CURSOR)
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() },
        historyComplete = root
            ?.get(CONFIG_HISTORY_COMPLETE)
            ?.jsonPrimitive
            ?.booleanOrNull ?: false,
        historyCompleteAnchorCursor = root
            ?.get(CONFIG_HISTORY_COMPLETE_ANCHOR_CURSOR)
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() },
    )
}

private fun renderSyncProgressConfig(
    configJson: String,
    progress: ExternalFavoriteSyncProgress,
): String {
    val existing = runCatching { Json.parseToJsonElement(configJson).jsonObject }.getOrNull()
    return buildJsonObject {
        existing?.forEach { (key, value) ->
            if (key != CONFIG_HISTORY_CURSOR &&
                key != CONFIG_HISTORY_COMPLETE &&
                key != CONFIG_HISTORY_COMPLETE_ANCHOR_CURSOR
            ) {
                put(key, value)
            }
        }
        progress.historyCursor?.takeIf { it.isNotBlank() }?.let { put(CONFIG_HISTORY_CURSOR, it) }
        put(CONFIG_HISTORY_COMPLETE, progress.historyComplete)
        progress.historyCompleteAnchorCursor
            ?.takeIf { progress.historyComplete && it.isNotBlank() }
            ?.let { put(CONFIG_HISTORY_COMPLETE_ANCHOR_CURSOR, it) }
    }.toString()
}

private fun configuredMaxItemsPerSync(configJson: String): Int? =
    runCatching {
        Json.parseToJsonElement(configJson)
            .jsonObject[CONFIG_MAX_ITEMS_PER_SYNC]
            ?.jsonPrimitive
            ?.contentOrNull
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
    }.getOrNull()
