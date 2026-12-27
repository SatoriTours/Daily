package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.service.remotenews.RemoteArticle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedNewsSourceArticleStateTest {
    @Test
    fun widerWindowUsesCurrentOrderAndReplacesStaleRows() {
        val first = RemoteArticle(id = 1L, title = "第一条")
        val second = RemoteArticle(id = 2L, title = "旧正文")
        val updatedSecond = second.copy(title = "同步后的正文")
        val third = RemoteArticle(id = 3L, title = "第三条")
        val state = UnifiedNewsState(sourceArticlesBySourceId = mapOf(7L to listOf(first, second)))

        val loaded = state.withUnifiedNewsSourceArticlesLoaded(7L, listOf(updatedSecond, third, third), hasMore = true)

        assertEquals(listOf(updatedSecond, third), loaded.sourceArticlesBySourceId[7L])
        assertTrue(7L in loaded.sourceArticlesHasMoreSourceIds)
    }

    @Test
    fun initialSourceLoadDeduplicatesArticlesReturnedByMultipleMappings() {
        val old = RemoteArticle(id = 1L, title = "旧记录")
        val updated = old.copy(title = "新记录")

        val loaded = UnifiedNewsState().withUnifiedNewsSourceArticlesLoaded(7L, listOf(old, updated), hasMore = false)

        assertEquals(listOf(updated), loaded.sourceArticlesBySourceId[7L])
    }

    @Test
    fun removedRemoteSourceResetsSelectionToSummary() {
        val selection = UnifiedNewsSourceSelection.RemoteSource(id = 7L, name = "旧来源")
        val sources = listOf(UnifiedNewsRemoteSourceOption(id = 8L, name = "新来源"))

        assertTrue(shouldResetUnifiedNewsSourceSelection(selection, sources))
        assertEquals(UnifiedNewsSourceSelection.Summary, resolvedUnifiedNewsSourceSelection(selection, sources))
    }

    @Test
    fun existingRemoteSourceKeepsSelection() {
        val selection = UnifiedNewsSourceSelection.RemoteSource(id = 7L, name = "来源")
        val sources = listOf(UnifiedNewsRemoteSourceOption(id = 7L, name = "来源"))

        assertFalse(shouldResetUnifiedNewsSourceSelection(selection, sources))
        assertEquals(selection, resolvedUnifiedNewsSourceSelection(selection, sources))
    }

    @Test
    fun summaryAndLocalSelectionsNeverResetForRemoteSourceList() {
        val sources = emptyList<UnifiedNewsRemoteSourceOption>()

        assertFalse(shouldResetUnifiedNewsSourceSelection(UnifiedNewsSourceSelection.Summary, sources))
        assertFalse(shouldResetUnifiedNewsSourceSelection(UnifiedNewsSourceSelection.LocalArticles, sources))
    }

    @Test
    fun removedExternalFavoriteSourceResetsSelectionToSummary() {
        val selection = UnifiedNewsSourceSelection.ExternalFavoriteSource(id = 9L, name = "X 收藏")
        val remoteSources = emptyList<UnifiedNewsRemoteSourceOption>()
        val externalSources = listOf(UnifiedNewsExternalFavoriteSourceOption(id = 10L, name = "另一个收藏源"))

        assertTrue(shouldResetUnifiedNewsSourceSelection(selection, remoteSources, externalSources))
        assertEquals(UnifiedNewsSourceSelection.Summary, resolvedUnifiedNewsSourceSelection(selection, remoteSources, externalSources))
    }

    @Test
    fun existingExternalFavoriteSourceKeepsSelection() {
        val selection = UnifiedNewsSourceSelection.ExternalFavoriteSource(id = 9L, name = "X 收藏")
        val remoteSources = emptyList<UnifiedNewsRemoteSourceOption>()
        val externalSources = listOf(UnifiedNewsExternalFavoriteSourceOption(id = 9L, name = "X 收藏"))

        assertFalse(shouldResetUnifiedNewsSourceSelection(selection, remoteSources, externalSources))
        assertEquals(selection, resolvedUnifiedNewsSourceSelection(selection, remoteSources, externalSources))
    }

    @Test
    fun cacheChecksUseSourceIdAndSummaryDate() {
        val cachedArticle = RemoteArticle(id = 1L, title = "已缓存")
        val state = UnifiedNewsState(
            sourceArticlesByCacheKey = mapOf(sourceArticleCacheKey(7L, "2026-05-31") to listOf(cachedArticle)),
            sourceArticlesBySourceId = mapOf(7L to listOf(cachedArticle)),
        )

        assertTrue(hasUnifiedNewsSourceArticlesCache(state, sourceId = 7L, summaryDate = "2026-05-31"))
        assertFalse(hasUnifiedNewsSourceArticlesCache(state, sourceId = 7L, summaryDate = "2026-06-01"))
        assertEquals(listOf(cachedArticle), cachedUnifiedNewsSourceArticles(state, sourceId = 7L, summaryDate = "2026-05-31"))
        assertEquals(emptyList(), cachedUnifiedNewsSourceArticles(state, sourceId = 8L, summaryDate = "2026-05-31"))
        assertEquals(listOf(cachedArticle), state.sourceArticlesBySourceId[7L])
    }

    @Test
    fun sourceArticleLoadingStateTransitionsPreserveCachedArticles() {
        val cachedArticle = RemoteArticle(id = 1L, title = "已缓存")
        val state = UnifiedNewsState(
            sourceArticlesByCacheKey = mapOf(sourceArticleCacheKey(7L, "2026-05-31") to listOf(cachedArticle)),
            sourceArticlesBySourceId = mapOf(7L to listOf(cachedArticle)),
            sourceArticlesError = "旧错误",
        )

        val loading = state.withUnifiedNewsSourceArticlesLoading(sourceId = 7L)
        assertEquals(7L, loading.sourceArticlesLoadingSourceId)
        assertNull(loading.sourceArticlesLoadingMoreSourceId)
        assertNull(loading.sourceArticlesError)
        assertEquals(state.sourceArticlesByCacheKey, loading.sourceArticlesByCacheKey)
        assertEquals(state.sourceArticlesBySourceId, loading.sourceArticlesBySourceId)

        val failed = loading.withUnifiedNewsSourceArticlesFailure("新错误")
        assertNull(failed.sourceArticlesLoadingSourceId)
        assertNull(failed.sourceArticlesLoadingMoreSourceId)
        assertEquals("新错误", failed.sourceArticlesError)
        assertEquals(state.sourceArticlesByCacheKey, failed.sourceArticlesByCacheKey)
        assertEquals(state.sourceArticlesBySourceId, failed.sourceArticlesBySourceId)
    }

    @Test
    fun sourceArticleAppendStateTracksPagination() {
        val first = RemoteArticle(id = 1L, title = "第一篇")
        val second = RemoteArticle(id = 2L, title = "第二篇")
        val state = UnifiedNewsState(
            sourceSelection = UnifiedNewsSourceSelection.RemoteSource(7L, "来源"),
            sourceArticlesBySourceId = mapOf(7L to listOf(first)),
            sourceArticlesHasMoreSourceIds = setOf(7L),
        )

        val loadingMore = state.requestSourceArticles(sourceId = 7L, append = true)
        assertEquals(7L, loadingMore.sourceArticlesLoadingMoreSourceId)
        assertNull(loadingMore.sourceArticlesLoadingSourceId)
        assertEquals(31L, loadingMore.remoteSourceArticleRequest()?.limit)
        assertEquals(loadingMore, loadingMore.requestSourceArticles(sourceId = 7L, append = true))
        assertEquals(loadingMore, loadingMore.requestSourceArticles(sourceId = 7L))

        val loaded = loadingMore.withUnifiedNewsSourceArticlesLoaded(
            sourceId = 7L,
            articles = listOf(first, second),
            hasMore = false,
        )

        assertEquals(listOf(first, second), loaded.sourceArticlesBySourceId[7L])
        assertFalse(7L in loaded.sourceArticlesHasMoreSourceIds)
        assertEquals(loaded, loaded.requestSourceArticles(sourceId = 7L, append = true))
        assertEquals(30L, loaded.requestSourceArticles(sourceId = 7L).remoteSourceArticleRequest()?.limit)
    }

    @Test
    fun switchingBackAndRefreshingRetainTheLoadedWindow() {
        val articles = (1L..65L).map { RemoteArticle(id = it, title = "第${it}篇") }
        val state = UnifiedNewsState(sourceArticlesBySourceId = mapOf(7L to articles, 8L to emptyList()))
        val revisited = state.withRemoteSourceSelected(UnifiedNewsRemoteSourceOption(7L, "旧来源"))
        assertEquals(65L, revisited.remoteSourceArticleRequest()?.limit)
        assertNull(revisited.sourceArticlesLoadingSourceId)
        assertEquals(articles, revisited.sourceArticlesBySourceId[7L])
        val refreshed = revisited.requestSourceArticles(sourceId = 7L)
        assertEquals(65L, refreshed.remoteSourceArticleRequest()?.limit)
        assertEquals(articles, refreshed.sourceArticlesBySourceId[7L])
        val emptySource = refreshed.withRemoteSourceSelected(UnifiedNewsRemoteSourceOption(8L, "空来源"))
        assertNull(emptySource.sourceArticlesLoadingSourceId)
        assertEquals(emptyList(), emptySource.sourceArticlesBySourceId[8L])
    }
}
