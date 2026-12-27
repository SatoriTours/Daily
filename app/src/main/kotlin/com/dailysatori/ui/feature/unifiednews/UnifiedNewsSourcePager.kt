package com.dailysatori.ui.feature.unifiednews

import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

internal fun unifiedNewsSourcePages(state: UnifiedNewsState): List<UnifiedNewsSourceSelection> = buildList {
    add(UnifiedNewsSourceSelection.Summary)
    add(UnifiedNewsSourceSelection.Opportunities)
    add(UnifiedNewsSourceSelection.Hotlists)
    state.remoteSources.forEach { add(UnifiedNewsSourceSelection.RemoteSource(it.id, it.name)) }
    state.externalFavoriteSources.forEach { add(UnifiedNewsSourceSelection.ExternalFavoriteSource(it.id, it.name)) }
    add(UnifiedNewsSourceSelection.LocalArticles)
    add(UnifiedNewsSourceSelection.Favorites)
}

internal fun unifiedNewsSourcePageKey(selection: UnifiedNewsSourceSelection): String = when (selection) {
    UnifiedNewsSourceSelection.Summary -> "news-summary"
    UnifiedNewsSourceSelection.Opportunities -> "news-opportunities"
    UnifiedNewsSourceSelection.Hotlists -> "news-hotlists"
    is UnifiedNewsSourceSelection.RemoteSource -> "news-remote-${selection.id}"
    is UnifiedNewsSourceSelection.ExternalFavoriteSource -> "news-favorite-${selection.id}"
    UnifiedNewsSourceSelection.LocalArticles -> "news-local"
    UnifiedNewsSourceSelection.Favorites -> "news-favorites"
}

internal fun unifiedNewsSourcePageIndex(
    pages: List<UnifiedNewsSourceSelection>,
    selection: UnifiedNewsSourceSelection,
): Int {
    return pages.indexOfFirst { unifiedNewsSourcePageKey(it) == unifiedNewsSourcePageKey(selection) }.coerceAtLeast(0)
}

// Pager may retain this callback while its observed page count has already changed.
internal fun unifiedNewsSourcePagerKey(pages: State<List<UnifiedNewsSourceSelection>>): (Int) -> String = { index ->
    pages.value.getOrNull(index)?.let(::unifiedNewsSourcePageKey) ?: "news-unavailable-$index"
}

@Composable
internal fun rememberUnifiedNewsSourcePager(
    pages: State<List<UnifiedNewsSourceSelection>>,
    selection: UnifiedNewsSourceSelection,
    latestSelection: () -> UnifiedNewsSourceSelection,
    onSelected: (UnifiedNewsSourceSelection) -> Unit,
): PagerState {
    val pagerState = rememberPagerState(initialPage = unifiedNewsSourcePageIndex(pages.value, selection)) { pages.value.size }
    val readSelection by rememberUpdatedState(latestSelection)
    val select by rememberUpdatedState(onSelected)
    val selectionKey = unifiedNewsSourcePageKey(selection)
    val pageKeys = pages.value.map(::unifiedNewsSourcePageKey)
    LaunchedEffect(selectionKey, pageKeys) {
        if (unifiedNewsSourcePageKey(readSelection()) != selectionKey) return@LaunchedEffect
        // Tabs and external navigation select by source id. Only a completed scroll reports back.
        val expected = unifiedNewsSourcePageIndex(pages.value, selection)
        if (pagerState.isScrollInProgress || pagerState.currentPage != expected || pagerState.settledPage != expected) {
            pagerState.requestScrollToPage(expected)
        }
        var scrolling = false
        snapshotFlow { pagerState.settledPage.takeUnless { pagerState.isScrollInProgress } }.collect { index ->
            if (index == null) {
                scrolling = true
                return@collect
            }
            val finished = scrolling
            scrolling = false
            if (!finished || index == expected || unifiedNewsSourcePageKey(readSelection()) != selectionKey) return@collect
            val settled = pages.value.getOrNull(index) ?: return@collect
            if (unifiedNewsSourcePageKey(settled) == pageKeys.getOrNull(index)) select(settled)
        }
    }
    return pagerState
}

internal fun PagerState.selectUnifiedNewsTab(index: Int, isSelected: Boolean, onSelect: () -> Unit, onReselect: () -> Unit) {
    when {
        !isSelected -> onSelect()
        !isScrollInProgress && currentPage == index && settledPage == index -> onReselect()
        else -> requestScrollToPage(index)
    }
}

internal fun UnifiedNewsViewModel.selectNewsPage(selection: UnifiedNewsSourceSelection) {
    when (selection) {
        UnifiedNewsSourceSelection.Summary -> selectSummarySource()
        UnifiedNewsSourceSelection.Opportunities -> selectOpportunitiesSource()
        UnifiedNewsSourceSelection.Hotlists -> selectHotNewsSource()
        is UnifiedNewsSourceSelection.RemoteSource -> selectRemoteSource(UnifiedNewsRemoteSourceOption(selection.id, selection.name))
        is UnifiedNewsSourceSelection.ExternalFavoriteSource -> selectExternalFavoriteSource(UnifiedNewsExternalFavoriteSourceOption(selection.id, selection.name))
        UnifiedNewsSourceSelection.LocalArticles -> selectLocalArticlesSource()
        UnifiedNewsSourceSelection.Favorites -> selectFavoritesSource()
    }
}

internal fun unifiedNewsSourcePageState(
    state: UnifiedNewsState,
    selection: UnifiedNewsSourceSelection,
    scrollRequest: Int,
    refreshRequest: Int,
): UnifiedNewsState {
    val selected = unifiedNewsSourcePageKey(selection) == unifiedNewsSourcePageKey(state.sourceSelection)
    return state.copy(
        searchQuery = state.searchQuery.takeIf { selected }.orEmpty(),
        sourceArticlesError = state.sourceArticlesError.takeIf { selected },
        scrollToTopRequestKey = scrollRequest,
        localArticleRefreshRequestKey = refreshRequest,
        opportunityRefreshRequestKey = state.opportunityRefreshRequestKey.takeIf { selected } ?: 0,
    )
}
