package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryStatus
import com.dailysatori.shared.db.Unified_news_summary
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.*

/** Switching the body query must not wait for an in-flight citation read. */
internal suspend fun observeHeadlineFeed(repo: UnifiedNewsSummaryRepository, historyMode: Flow<Boolean>,
    state: MutableStateFlow<UnifiedNewsState>, published: () -> Unit = {}) = coroutineScope {
    var observingCitations = false
    historyMode.distinctUntilChanged().collectLatest { history ->
        val summaries = if (history) repo.getAll() else repo.observeHomeHeadline()
        summaries.collect { rows ->
            val readable = if (history) rows.filter { it.content.isNotBlank() } else rows
            val success = retainedHeadline(repo, readable, state.value.lastSuccessfulSummary)
            state.update { it.copy(summaries = readable, lastSuccessfulSummary = success,
                initialSummariesLoaded = true, historyLoaded = history,
                historySourcesLoaded = history && it.historyLoaded && it.historySourcesLoaded,
                isLoading = it.navigationTarget != null && it.isLoading) }
            published()
            if (!observingCitations) {
                observingCitations = true
                this@coroutineScope.launch { observeCitations(repo, state) }
            }
        }
    }
}

private fun retainedHeadline(repo: UnifiedNewsSummaryRepository, rows: List<Unified_news_summary>,
    previous: Unified_news_summary?): Unified_news_summary? = when {
    rows.firstOrNull()?.status == UnifiedNewsSummaryStatus.SUCCESS.value -> rows.first()
    rows.isNotEmpty() -> previous
    // A pending/failed refresh may temporarily blank the same row. A deletion is a true empty state.
    previous != null && repo.getByWindow(previous.summary_date, previous.window_key)?.id == previous.id -> previous
    else -> null
}

private fun UnifiedNewsState.citationKey() = historyLoaded to
    if (historyLoaded) null else (summaries.firstOrNull() ?: lastSuccessfulSummary)?.id

private suspend fun observeCitations(repo: UnifiedNewsSummaryRepository, state: MutableStateFlow<UnifiedNewsState>) {
    state.map { it.citationKey() }.distinctUntilChanged().collectLatest { key ->
        val (history, id) = key
        val citations = when {
            history -> repo.observeAllSources()
            id != null -> repo.observeSources(id)
            else -> flowOf(Result.success(emptyList()))
        }
        citations.collect { read ->
            val bySummary = read.getOrNull()?.groupBy { it.summary_id }
            state.update { current -> when {
                current.citationKey() != key -> current
                bySummary == null -> current.copy(citationReadFailed = true)
                else -> current.copy(sourcesBySummaryId = bySummary, historySourcesLoaded = history, citationReadFailed = false)
            } }
        }
    }
}

internal suspend fun observeHeadlineTabs(remoteNewsSourceRepo: RemoteNewsSourceRepository,
    externalFavoriteSourceRepo: ExternalFavoriteSourceRepository, state: MutableStateFlow<UnifiedNewsState>): Unit = coroutineScope {
    launch {
        remoteNewsSourceRepo.observeTabLabels().collect { read ->
            val options = read.getOrNull()?.map { UnifiedNewsRemoteSourceOption(it.id, it.name) }
            state.update { current ->
                if (options == null) return@update current.copy(remoteTabsReadFailed = true)
                val selected = current.sourceSelection
                val removed = selected is UnifiedNewsSourceSelection.RemoteSource && options.none { it.id == selected.id }
                val next = if (removed) current.withUnifiedNewsSourceArticleRequestInvalidated() else current
                next.copy(remoteSources = options, remoteTabsReadFailed = false, sourceSelection =
                    if (removed) UnifiedNewsSourceSelection.Summary else selected.withUpdatedRemoteSourceName(options))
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
