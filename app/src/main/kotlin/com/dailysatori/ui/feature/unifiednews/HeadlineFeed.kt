package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.data.repository.HomeHeadlineSnapshot
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryStatus
import com.dailysatori.service.unifiednews.citationTokens
import com.dailysatori.shared.db.Unified_news_source
import com.dailysatori.shared.db.Unified_news_summary
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

/** Home reading uses one transactional summary+sources pair; watch notifications are refresh hints only. */
internal suspend fun observeHeadlineFeed(repo: UnifiedNewsSummaryRepository, historyMode: Flow<Boolean>,
    state: MutableStateFlow<UnifiedNewsState>, published: () -> Unit = {}) = coroutineScope {
    launch { observeHeadlineSummaries(repo, historyMode, state, published) }
    // Publish the body independently, then let only the active mode own citations.
    state.first { it.initialSummariesLoaded }
    historyMode.distinctUntilChanged().collectLatest { history ->
        if (history) observeHistorySources(repo, state) else observeHomeHeadlineSnapshots(repo, state)
    }
}

private suspend fun observeHeadlineSummaries(
    repo: UnifiedNewsSummaryRepository,
    historyMode: Flow<Boolean>,
    state: MutableStateFlow<UnifiedNewsState>,
    published: () -> Unit,
) {
    historyMode.distinctUntilChanged().collectLatest { history ->
        val summaries = if (history) repo.getAll() else repo.observeHomeHeadline()
        summaries.collect { rows ->
            val readable = if (history) rows.filter { it.content.isNotBlank() } else rows
            val success = retainedHeadline(repo, readable, state.value.lastSuccessfulSummary)
            state.update { current ->
                current.copy(
                    summaries = readable,
                    lastSuccessfulSummary = success,
                    initialSummariesLoaded = true,
                    historyLoaded = history,
                    historySourcesLoaded = if (history) current.historySourcesLoaded else false,
                    isLoading = current.navigationTarget != null && current.isLoading,
                )
            }
            published()
        }
    }
}

private suspend fun observeHomeHeadlineSnapshots(
    repo: UnifiedNewsSummaryRepository,
    state: MutableStateFlow<UnifiedNewsState>,
) {
    repo.observeHomeHeadlineSignals().conflate().collect {
        val retained = state.value.lastSuccessfulSummary ?: state.value.displayedHeadline
        val result = repo.readHomeHeadlineSnapshot(retained)
        currentCoroutineContext().ensureActive()
        state.update { current ->
            if (result.isFailure) current.copy(citationReadFailed = true)
            else current.withHomeHeadlineSnapshot(result.getOrNull() ?: HomeHeadlineSnapshot(null, null, emptyList()))
        }
    }
}

private suspend fun observeHistorySources(
    repo: UnifiedNewsSummaryRepository,
    state: MutableStateFlow<UnifiedNewsState>,
) {
    repo.observeAllSources().collect { read ->
        state.update { current ->
            val rows = read.getOrNull()
            if (rows == null) {
                current.copy(citationReadFailed = true)
            } else {
                current.copy(
                    sourcesBySummaryId = rows.groupBy { it.summary_id },
                    historySourcesLoaded = true,
                    citationReadFailed = false,
                )
            }
        }
    }
}

private data class HeadlineFingerprint(
    val id: Long,
    val summaryDate: String,
    val windowKey: String,
    val title: String,
    val content: String,
)

private fun headlineFingerprint(summary: Unified_news_summary) = HeadlineFingerprint(
    summary.id, summary.summary_date, summary.window_key, summary.title, summary.content,
)

private fun isSubstantiveHeadline(summary: Unified_news_summary): Boolean =
    summary.status == UnifiedNewsSummaryStatus.SUCCESS.value && summary.content.isNotBlank()

private fun headlineDiffers(left: Unified_news_summary, right: Unified_news_summary): Boolean =
    headlineFingerprint(left) != headlineFingerprint(right)

private fun sourceIdentity(source: Unified_news_source): String = listOf(
    source.id, source.summary_id, source.ref_key, source.source_type, source.source_id,
    source.source_filename, source.source_url, source.title, source.summary, source.source_time,
).joinToString("|")

private fun sourcesIdentity(sources: List<Unified_news_source>): List<String> =
    sources.map(::sourceIdentity)

private fun generationCredential(summary: Unified_news_summary): Long? =
    summary.generated_at?.takeIf { it > 0L } ?: summary.updated_at.takeIf { it > 0L }

private fun requiredCitationsReady(summary: Unified_news_summary, sources: List<Unified_news_source>): Boolean {
    val tokens = citationTokens(summary.content).distinct()
    if (tokens.isEmpty()) return true
    val refs = sources.map { it.ref_key }.toSet()
    return tokens.all { it in refs }
}

private fun sourcesRefreshed(
    summary: Unified_news_summary,
    sources: List<Unified_news_source>,
    baselineSources: List<Unified_news_source>,
): Boolean = citationTokens(summary.content).isEmpty() ||
    sourcesIdentity(sources) != sourcesIdentity(baselineSources)

private fun headlineCandidateReady(
    candidate: Unified_news_summary,
    sources: List<Unified_news_source>,
    baselineSources: List<Unified_news_source>,
    baselineExists: Boolean,
    pendingSummary: Unified_news_summary?,
    pendingSources: List<Unified_news_source>,
): Boolean {
    if (!requiredCitationsReady(candidate, sources)) return false
    if (citationTokens(candidate.content).isEmpty()) return true
    val newIdentity = sourcesIdentity(sources)
    if (baselineExists && newIdentity == sourcesIdentity(baselineSources)) return false
    if (pendingSummary != null && headlineDiffers(pendingSummary, candidate) &&
        newIdentity == sourcesIdentity(pendingSources)
    ) return false
    return true
}

internal fun UnifiedNewsState.withHomeHeadlineSnapshot(snapshot: HomeHeadlineSnapshot): UnifiedNewsState {
    if (snapshot.sourceUnavailable) {
        return copy(citationReadFailed = true)
    }
    val visible = snapshot.visible
    val base = copy(
        sourcesBySummaryId = if (visible != null) mapOf(visible.id to snapshot.sources) else emptyMap(),
        citationReadFailed = false,
    )
    if (visible == null) {
        return base.copy(
            displayedHeadline = null,
            displayedHeadlineSources = emptyList(),
            pendingHeadline = null,
            pendingHeadlineSources = emptyList(),
        )
    }
    val current = displayedHeadline
    if (!isSubstantiveHeadline(visible)) {
        return if (current == null && visible.content.isNotBlank()) {
            base.copy(displayedHeadline = visible, displayedHeadlineSources = snapshot.sources)
        } else base
    }
    if (current == null) {
        if (!headlineCandidateReady(visible, snapshot.sources, emptyList(), false, null, emptyList())) {
            return base
        }
        return base.copy(
            displayedHeadline = visible,
            displayedHeadlineSources = snapshot.sources,
            pendingHeadline = null,
            pendingHeadlineSources = emptyList(),
        )
    }
    if (!headlineDiffers(current, visible)) {
        val currentVersion = generationCredential(current)
        val visibleVersion = generationCredential(visible)
        val newerVersion = visibleVersion != null && (currentVersion == null || visibleVersion > currentVersion)
        if (!newerVersion) return base
        val ready = requiredCitationsReady(visible, snapshot.sources) &&
            sourcesRefreshed(visible, snapshot.sources, displayedHeadlineSources)
        if (!ready) return base
        return base.copy(
            displayedHeadline = visible,
            displayedHeadlineSources = snapshot.sources,
            pendingHeadline = null,
            pendingHeadlineSources = emptyList(),
        )
    }
    val pending = pendingHeadline
    if (pending != null && !headlineDiffers(pending, visible)) {
        val pendingVersion = generationCredential(pending)
        val visibleVersion = generationCredential(visible)
        val newerVersion = visibleVersion != null &&
            (pendingVersion == null || visibleVersion > pendingVersion)
        if (!newerVersion) return base
        val ready = requiredCitationsReady(visible, snapshot.sources) &&
            sourcesRefreshed(visible, snapshot.sources, pendingHeadlineSources)
        return if (ready) {
            base.copy(pendingHeadline = visible, pendingHeadlineSources = snapshot.sources)
        } else base
    }
    val pendingVersion = pending?.let(::generationCredential)
    val visibleVersion = generationCredential(visible)
    if (pending != null && pendingVersion != null && visibleVersion != null && visibleVersion < pendingVersion) {
        return base
    }
    if (!headlineCandidateReady(visible, snapshot.sources, displayedHeadlineSources, true,
            pendingHeadline, pendingHeadlineSources)) {
        return base
    }
    return if (headlineReadingAwayFromTop) {
        base.copy(pendingHeadline = visible, pendingHeadlineSources = snapshot.sources)
    } else {
        base.copy(
            displayedHeadline = visible,
            displayedHeadlineSources = snapshot.sources,
            pendingHeadline = null,
            pendingHeadlineSources = emptyList(),
        )
    }
}

internal fun UnifiedNewsState.applyPendingHeadline(): UnifiedNewsState {
    val pending = pendingHeadline ?: return this
    val sources = pendingHeadlineSources
    return copy(
        displayedHeadline = pending,
        displayedHeadlineSources = sources,
        pendingHeadline = null,
        pendingHeadlineSources = emptyList(),
    )
}

internal fun UnifiedNewsState.withHeadlineReadingAwayFromTop(away: Boolean): UnifiedNewsState {
    val updated = copy(headlineReadingAwayFromTop = away)
    return if (!away && updated.searchQuery.isBlank()) updated.applyPendingHeadline() else updated
}

private fun retainedHeadline(repo: UnifiedNewsSummaryRepository, rows: List<Unified_news_summary>,
    previous: Unified_news_summary?): Unified_news_summary? = when {
    rows.firstOrNull()?.status == UnifiedNewsSummaryStatus.SUCCESS.value -> rows.first()
    rows.isNotEmpty() -> previous
    // A pending/failed refresh may temporarily blank the same row. A deletion is a true empty state.
    previous != null && repo.getByWindow(previous.summary_date, previous.window_key)?.id == previous.id -> previous
    else -> null
}

internal suspend fun observeHeadlineTabs(remoteNewsSourceRepo: RemoteNewsSourceRepository,
    externalFavoriteSourceRepo: ExternalFavoriteSourceRepository, state: MutableStateFlow<UnifiedNewsState>,
    sourceArticleLoader: UnifiedNewsSourceArticleLoader,
): Unit = coroutineScope {
    launch {
        remoteNewsSourceRepo.observeTabLabels().collect { read ->
            val options = read.getOrNull()?.map { UnifiedNewsRemoteSourceOption(it.id, it.name) }
            if (options == null) {
                state.update { it.copy(remoteTabsReadFailed = true) }
                return@collect
            }
            val cached = state.value.sourceArticlesBySourceId
            // Publish new tabs with their local first page so the pager can render the first frame.
            val preloaded = options.mapNotNull { source ->
                currentCoroutineContext().ensureActive()
                if (source.id in cached) null else sourceArticleLoader.readFirstLocalPage(source.id)?.let { source.id to it }
            }
            val ids = options.map { it.id }.toSet()
            state.update { current ->
                val selected = current.sourceSelection
                val removed = selected is UnifiedNewsSourceSelection.RemoteSource && selected.id !in ids
                val next = if (removed) current.withUnifiedNewsSourceArticleRequestInvalidated() else current
                next.copy(remoteSources = options, remoteTabsReadFailed = false, sourceSelection =
                    if (removed) UnifiedNewsSourceSelection.Summary else selected.withUpdatedRemoteSourceName(options),
                    sourceArticlesBySourceId = next.sourceArticlesBySourceId.filterKeys { it in ids },
                    sourceArticlesHasMoreSourceIds = next.sourceArticlesHasMoreSourceIds.intersect(ids),
                ).let { updated ->
                    preloaded.fold(updated) { result, (id, page) ->
                        if (id in result.sourceArticlesBySourceId) result
                        else result.withCachedSourceArticlePage(id, page.articles, page.hasMore)
                    }
                }
            }
        }
    }
    launch {
        externalFavoriteSourceRepo.observeTabLabels().collect { read ->
            val options = read.getOrNull()?.map { UnifiedNewsExternalFavoriteSourceOption(it.id, it.display_name) }
            state.update { current ->
                if (options == null) return@update current.copy(externalTabsReadFailed = true)
                val selected = current.sourceSelection
                val next = if (selected is UnifiedNewsSourceSelection.ExternalFavoriteSource)
                    options.find { it.id == selected.id }?.let { selected.copy(name = it.name) } ?: UnifiedNewsSourceSelection.Summary
                else selected
                current.copy(externalFavoriteSources = options, externalTabsReadFailed = false, sourceSelection = next)
            }
        }
    }
}
