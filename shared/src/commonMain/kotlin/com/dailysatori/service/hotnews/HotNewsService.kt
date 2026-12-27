package com.dailysatori.service.hotnews

import com.dailysatori.service.externalfavorites.isXArticleUrl
import com.dailysatori.service.parser.isTwitterStatusUrl
import com.dailysatori.service.retryTransientFailure
import com.dailysatori.service.diagnostics.*
import com.dailysatori.service.unifiednews.UnifiedNewsSourceItem
import com.dailysatori.service.unifiednews.UnifiedNewsSourceType
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock

class HotNewsService(
    private val client: HotNewsClient,
    private val store: HotNewsStore,
    private val translate: suspend (List<HotNewsItem>) -> List<HotNewsItem>,
    private val loadContent: suspend (String) -> String = { "" },
) {
    private val mutableBoards = MutableStateFlow(HotNewsPlatform.entries.map { store.load(it) ?: HotNewsBoard(it) })
    val boards = mutableBoards.asStateFlow()
    private val refreshMutexes = HotNewsPlatform.entries.associateWith { Mutex() }
    private val refreshIntents = MutableStateFlow(emptySet<Pair<HotNewsPlatform, Long>>())
    private val contentMutex = Mutex()
    private val configMutex = Mutex()
    private val translationSlots = Semaphore(2)
    val preferences get() = store.preferences

    suspend fun configure(
        platform: HotNewsPlatform,
        enabled: Boolean,
        feedUrl: String,
        name: String = "",
        mode: String = HOT_NEWS_MODE_RSS,
    ) = configMutex.withLock {
        store.configure(platform, enabled, feedUrl, name, mode)
        // Switching how a platform is read keeps what was already read: the board is not emptied, and
        // the next refresh decides by itself whether the cached items are still fresh.
        update(platform) { it.copy(refreshing = false, error = null, fetchedAt = 0) }
        store.save(board(platform))
    }

    /**
     * Applies an enable/disable change only when the platform still exists with exactly the captured
     * configuration. Callers perform any network validation outside this lock; the check and write
     * are atomic under the same config lock as editor saves and removals, so a late answer can never
     * revive a removed platform or overwrite a newer configuration.
     */
    suspend fun configureIfUnchanged(
        platform: HotNewsPlatform,
        expected: HotNewsSourceConfig,
        enabled: Boolean,
        feedUrl: String,
        name: String = "",
        mode: String = HOT_NEWS_MODE_RSS,
    ): Boolean = configMutex.withLock {
        val current = preferences.value
        if (!current.isAdded(platform) || current.source(platform) != expected) return@withLock false
        store.configure(platform, enabled, feedUrl, name, mode)
        update(platform) { it.copy(refreshing = false, error = null, fetchedAt = 0) }
        store.save(board(platform))
        true
    }

    /**
     * Removes the platform from the content list and stops its sync. The cached board and everything
     * already derived from it stay stored; removal is never reversed by an upgrade or a refresh.
     */
    suspend fun remove(platform: HotNewsPlatform) = configMutex.withLock {
        store.remove(platform)
    }

    suspend fun refresh(platform: HotNewsPlatform? = null, force: Boolean = false) =
        refreshConfigured(platform, force, freshForMs = null)

    /** Maintenance only warms the reading cache; it never starts paid translations or official X calls. */
    suspend fun refreshStale(freshForMs: Long) = refreshConfigured(null, false, freshForMs)

    private suspend fun refreshConfigured(platform: HotNewsPlatform?, force: Boolean, freshForMs: Long?) {
        // Only added platforms that the user left enabled are fetched; a platform that was never
        // added has no configuration entry at all and is therefore skipped by construction.
        val platforms = (platform?.let(::listOf) ?: preferences.value.addedPlatforms(HotNewsPlatform.entries))
            .filter { preferences.value.source(it).enabled }
        coroutineScope {
            platforms.map { source -> async {
                val version = preferences.value.source(source).version
                if (!reserveRefresh(source to version)) return@async
                try {
                    refreshMutexes.getValue(source).withLock {
                        if (preferences.value.source(source).version != version) return@withLock
                        DiagnosticLog.diagnostics.operation(DiagnosticSource.AI,
                            fields = mapOf("operation" to "hot_news_refresh", "hotNewsPlatform" to source.key,
                                "aiPurpose" to "external_content"),
                            isFailure = { _: Unit -> board(source).error != null }) {
                            refreshBoard(source, force, freshForMs = freshForMs)
                        }
                    }
                } finally {
                    refreshIntents.update { it - (source to version) }
                }
            } }.awaitAll()
        }
    }

    private fun reserveRefresh(intent: Pair<HotNewsPlatform, Long>): Boolean {
        while (true) {
            val active = refreshIntents.value
            if (intent in active) return false
            if (refreshIntents.compareAndSet(active, active + intent)) return true
        }
    }

    suspend fun retryTranslations(platform: HotNewsPlatform) = DiagnosticLog.diagnostics.operation(
        DiagnosticSource.AI,
        fields = mapOf("operation" to "hot_news_retry", "hotNewsPlatform" to platform.key, "aiPurpose" to "external_content"),
        isFailure = { _: Unit -> board(platform).error != null },
    ) {
        logHotNewsProgress(platform, "retry_queued")
        refreshMutexes.getValue(platform).withLock {
            logHotNewsProgress(platform, "retry_running")
            refreshBoard(platform, force = false, translationsOnly = true)
        }
    }

    private suspend fun refreshBoard(
        platform: HotNewsPlatform, force: Boolean, translationsOnly: Boolean = false, freshForMs: Long? = null,
    ) {
        val config = preferences.value.source(platform)
        if (!config.enabled) return
        val official = config.usesOfficialRanking(platform)
        if (freshForMs != null && official && platform == HotNewsPlatform.X) return
        if (!translationsOnly && !official && config.feedUrl.isBlank()) {
            // Missing configuration is a fact, not a cache hit. Keep items/fetchedAt untouched and do
            // not let a fresh/translated legacy cache hide FEED_NOT_CONFIGURED. A translation-only
            // retry never fetches and may still operate on the existing cached items.
            commit(platform, config) {
                update(platform) { it.copy(error = HotNewsError.FEED_NOT_CONFIGURED, refreshing = false) }
            }
            return
        }
        val previous = board(platform)
        val ttl = freshForMs ?: if (platform == HotNewsPlatform.GITHUB) 60 * 60_000L else 30 * 60_000L
        val fresh = previous.fetchedAt > 0 && now() - previous.fetchedAt in 0 until ttl
        if (freshForMs != null && (fresh || !store.reserveMaintenanceFetch(platform, config.version, now()))) return
        val xFetchFailed = platform == HotNewsPlatform.X && previous.error in setOf(HotNewsError.FETCH_FAILED,
            HotNewsError.X_AUTH_REQUIRED, HotNewsError.X_ACCESS_DENIED, HotNewsError.X_QUOTA_EXCEEDED, HotNewsError.X_RATE_LIMITED)
        if (!translationsOnly && !force && fresh && xFetchFailed) return
        if (!translationsOnly && !force && fresh && previous.error == null && previous.items.none(::needsTranslation)) {
            logHotNewsProgress(platform, "cache", mapOf("cacheUsed" to "true", "count" to previous.items.size.toString(), "pendingCount" to "0"))
            return
        }
        commit(platform, config) { update(platform) { it.copy(refreshing = true, error = null) } }
        try {
            val useCache = translationsOnly || (!force && fresh)
            val raw = when {
                useCache -> previous.items
                official -> client.fetchOfficial(platform)
                else -> client.fetch(platform, config.feedUrl)
            }
            val cached = board(platform).items.associateBy { it.id }
            val merged = raw.map { item ->
                cached[item.id]?.takeIf { it.fingerprint == item.fingerprint }?.let {
                    item.copy(
                        chineseTitle = it.chineseTitle,
                        chineseSummary = it.chineseSummary,
                        // Only an RSS-derived saved body may be reused. A legacy official body must not
                        // be relabelled as the payload of a newly fetched RSS item.
                        originalContent = if (it.fromFeed) it.originalContent else item.originalContent,
                    )
                } ?: item
            }
            val fetchedAt = if (useCache) previous.fetchedAt else now()
            commit(platform, config) { update(platform) { it.copy(items = merged, fetchedAt = fetchedAt) } }
            logHotNewsProgress(platform, "cache", mapOf("cacheUsed" to useCache.toString(),
                "count" to merged.size.toString(), "pendingCount" to merged.count(::needsTranslation).toString()))
            if (freshForMs == null) translateBoard(platform, config)
            commit(platform, config) { store.save(board(platform)) }
        } catch (e: CancellationException) { throw e }
        catch (error: Exception) {
            val failure = when (error) {
                is XHotNewsException -> error.error
                is NewsFeedNotConfigured -> HotNewsError.FEED_NOT_CONFIGURED
                else -> HotNewsError.FETCH_FAILED
            }
            commit(platform, config) { update(platform) { it.copy(error = failure) } }
        } finally { commit(platform, config) { update(platform) { it.copy(refreshing = false) } } }
    }

    private suspend fun translateBoard(platform: HotNewsPlatform, config: HotNewsSourceConfig) {
        if (preferences.value.source(platform) != config) return
        val pending = board(platform).items.filter(::needsTranslation)
        for (batch in pending.chunked(5)) {
            if (preferences.value.source(platform) != config) return
            try {
                val remaining = try { translateBatch(platform, config, batch) }
                    catch (_: HotNewsTranslationFormatException) { batch }
                if (batch.size > 1) for (item in remaining) {
                    try { translateBatch(platform, config, listOf(item)) }
                    catch (_: HotNewsTranslationFormatException) { /* Keep other successful entries. */ }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: HotNewsAiNotConfigured) {
                commit(platform, config) { update(platform) { it.copy(error = HotNewsError.AI_NOT_CONFIGURED) } }; return
            }
            catch (error: Exception) {
                if (isHotNewsNetworkFailure(error)) {
                    commit(platform, config) { update(platform) { it.copy(error = HotNewsError.TRANSLATION_NETWORK_FAILED) } }
                    return // Do not fan a broken connection out into every item or remaining batch.
                }
            }
        }
        commit(platform, config) {
            if (board(platform).items.any(::needsTranslation)) {
                update(platform) { it.copy(error = HotNewsError.TRANSLATION_FAILED) }
            }
        }
    }

    private fun needsTranslation(item: HotNewsItem): Boolean =
        item.chineseTitle == null && (item.displayTitle == null ||
            (item.description.isNotBlank() && !isChineseHotNewsText(item.description)))

    private suspend fun translateBatch(platform: HotNewsPlatform, config: HotNewsSourceConfig,
        batch: List<HotNewsItem>): List<HotNewsItem> {
        if (preferences.value.source(platform) != config) return emptyList()
        var attempt = 0
        logHotNewsProgress(platform, "translation_batch", mapOf("count" to batch.size.toString()))
        val translated = retryTransientFailure(maxAttempts = 3, initialDelayMs = 1_000,
            shouldRetry = ::isHotNewsNetworkFailure) {
            requestTranslation(platform, config, batch, ++attempt)
        }.filter { it.platform == platform && !it.chineseTitle.isNullOrBlank() }.associateBy { it.id }
        commit(platform, config) {
            update(platform) { current -> current.copy(items = current.items.map { item ->
                translated[item.id]?.takeIf { it.fingerprint == item.fingerprint }?.let {
                    item.copy(chineseTitle = item.chineseTitle ?: it.chineseTitle,
                        chineseSummary = item.chineseSummary ?: it.chineseSummary)
                } ?: item
            }) }
            store.save(board(platform))
        }
        val remaining = batch.filter { translated[it.id]?.fingerprint != it.fingerprint }
        logHotNewsProgress(platform, "translation_result", mapOf("translatedCount" to (batch.size - remaining.size).toString(),
            "pendingCount" to remaining.size.toString()))
        return remaining
    }

    private suspend fun requestTranslation(platform: HotNewsPlatform, config: HotNewsSourceConfig,
        batch: List<HotNewsItem>, attempt: Int): List<HotNewsItem> = translationSlots.withPermit {
        if (preferences.value.source(platform) != config) return@withPermit emptyList()
        logHotNewsProgress(platform, "translation_request", mapOf("attempt" to attempt.toString(), "count" to batch.size.toString()))
        try { translate(batch) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            logHotNewsProgress(platform, "translation_failure",
                mapOf("attempt" to attempt.toString(), "hotNewsFailure" to hotNewsFailureKind(error)), error)
            throw error
        }
    }

    fun find(identity: String): HotNewsItem? = boards.value.asSequence().flatMap { it.items.asSequence() }.firstOrNull { it.identity == identity }

    suspend fun updateArticleState(item: HotNewsItem, processing: Boolean, title: String? = null, summary: String? = null) =
        configMutex.withLock {
            if (!preferences.value.source(item.platform).enabled) return@withLock
            val current = board(item.platform)
            if (current.items.none { it.id == item.id && it.url == item.url && it.fingerprint == item.fingerprint }) return@withLock
            update(item.platform) { board ->
                val items = board.items.map { existing ->
                    if (existing.id != item.id || existing.url != item.url || existing.fingerprint != item.fingerprint) existing
                    else existing.copy(articleProcessing = processing,
                        chineseTitle = title?.takeIf(::isChineseHotNewsText) ?: existing.chineseTitle,
                        chineseSummary = summary?.takeIf(::isChineseHotNewsText) ?: existing.chineseSummary)
                }
                val recovered = board.error in setOf(HotNewsError.TRANSLATION_FAILED,
                    HotNewsError.TRANSLATION_NETWORK_FAILED, HotNewsError.AI_NOT_CONFIGURED) && items.none(::needsTranslation)
                board.copy(items = items, error = if (recovered) null else board.error)
            }
            store.save(board(item.platform))
        }

    suspend fun ensureContent(item: HotNewsItem): HotNewsItem = contentMutex.withLock {
        val current = find(item.identity) ?: item
        if (current.originalContent.length >= 40) return@withLock current
        // Hot-news X content must come from its RSS payload. The generic article loader can resolve an
        // enabled X favorite source and reach the official API, so it is never called for this path.
        if (isXHotNewsTarget(current.url)) {
            throw IllegalStateException("暂未获取可阅读正文")
        }
        val content = withTimeoutOrNull(20_000) { loadContent(current.url) }?.trim()?.take(12_000).orEmpty()
        require(content.length >= 40) { "暂未获取可阅读正文" }
        val enriched = current.copy(originalContent = content)
        update(item.platform) { existing -> existing.copy(items = existing.items.map {
            if (it.id == enriched.id && it.url == enriched.url && it.fingerprint == enriched.fingerprint) it.copy(originalContent = content) else it
        }) }
        store.save(board(item.platform))
        enriched
    }

    suspend fun summarySources(): List<UnifiedNewsSourceItem> {
        refresh()
        val configs = preferences.value
        val recent = now() - 24 * 60 * 60_000L
        val candidates = boards.value.filter { it.fetchedAt >= recent && preferences.value.source(it.platform).enabled }.flatMap { b ->
            b.items.filter { it.displayTitle != null }.take(2)
        }
        return candidates.mapNotNull { item ->
            val config = configs.source(item.platform)
            if (!config.enabled || preferences.value.source(item.platform) != config) return@mapNotNull null
            try {
                val article = ensureContent(item)
                if (preferences.value.source(item.platform) != config) return@mapNotNull null
                UnifiedNewsSourceItem("", UnifiedNewsSourceType.HOT_NEWS, sourceFilename = article.identity,
                    sourceUrl = article.url, title = article.displayTitle ?: return@mapNotNull null,
                    summary = article.displaySummary.ifBlank { article.originalContent.take(1000) },
                    sourceTime = board(item.platform).fetchedAt,
                    content = "内容来源：${item.platform.displayName}，${if (item.fromFeed) "订阅顺序" else "排名"} ${item.rank}。\n以下为来源正文：\n${article.originalContent}")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }

    private fun board(platform: HotNewsPlatform): HotNewsBoard = boards.value.first { it.platform == platform }
    private suspend fun commit(platform: HotNewsPlatform, config: HotNewsSourceConfig, action: () -> Unit) = configMutex.withLock {
        if (preferences.value.source(platform) == config) action()
    }
    private fun update(platform: HotNewsPlatform, transform: (HotNewsBoard) -> HotNewsBoard) {
        mutableBoards.update { list -> list.map { if (it.platform == platform) transform(it) else it } }
    }
    private fun now(): Long = Clock.System.now().toEpochMilliseconds()
}

private fun isXHotNewsTarget(url: String): Boolean =
    isTwitterStatusUrl(url) || isXArticleUrl(url)

private fun isHotNewsNetworkFailure(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any { it is IOException || it is HttpRequestTimeoutException }

private fun hotNewsFailureKind(error: Throwable): String = when {
    generateSequence(error) { it.cause }.take(8).any { it is HttpRequestTimeoutException } -> "timeout"
    isHotNewsNetworkFailure(error) -> "network"
    error is HotNewsTranslationFormatException -> "format"
    error is HotNewsAiNotConfigured -> "configuration"
    else -> "other"
}

private fun logHotNewsProgress(platform: HotNewsPlatform, stage: String, fields: Map<String, String> = emptyMap(), error: Throwable? = null) {
    DiagnosticLog.diagnostics.emit(
        if (error == null) DiagnosticCode.OPERATION_PROGRESS else DiagnosticCode.OPERATION_FAILED,
        DiagnosticSource.AI, if (error == null) DiagnosticLevel.INFO else DiagnosticLevel.WARNING,
        fields = mapOf("hotNewsPlatform" to platform.key, "hotNewsStage" to stage, "aiPurpose" to "external_content") + fields,
        error = error,
    )
}
