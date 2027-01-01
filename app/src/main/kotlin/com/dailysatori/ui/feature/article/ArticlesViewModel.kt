package com.dailysatori.ui.feature.article

import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticTrace
import com.dailysatori.service.diagnostics.PerformancePoint
import com.dailysatori.service.diagnostics.PerformanceSpan
import com.dailysatori.service.diagnostics.PerformanceResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.core.task.ArticlePostProcessingScheduler
import com.dailysatori.countNewLeadingArticles
import com.dailysatori.core.diagnostics.SafeAndroidLog
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ArticleScopeHit
import com.dailysatori.shouldShowNewArticlesIndicator
import com.dailysatori.shared.db.Article
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ArticlesState(
    val articles: List<Article> = emptyList(),
    val isLoading: Boolean = false,
    val dataTrace: DiagnosticTrace? = null,
    val searchQuery: String = "",
    val selectedTagId: Long? = null,
    val showFavoritesOnly: Boolean = false,
    val externalFavoriteSourceId: Long? = null,
    val isSearchVisible: Boolean = false,
    val addUrl: String? = null,
    val addError: String? = null,
    val isAddingArticle: Boolean = false,
    val isRefreshing: Boolean = false,
    val scrollToTopRequest: Long = 0,
    val addedArticleId: Long? = null,
    val newArticlesAboveCount: Int = 0,
    val loadError: String? = null,
    val visibleLimit: Int = 50,
    val hasMore: Boolean = false,
    /** Matches outside the active filter scope; surfaced without widening the list itself. */
    val otherSourceHits: List<ArticleScopeHit> = emptyList(),
    val otherSourceHitsMore: Boolean = false,
)

class ArticlesViewModel(
    private val articleRepo: ArticleRepository,
    private val enqueueArticle: (String) -> Unit,
    private val postProcessingScheduler: ArticlePostProcessingScheduler,
) : ViewModel() {
    private val _state = MutableStateFlow(ArticlesState())
    val state: StateFlow<ArticlesState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var refreshJob: Job? = null
    private var rememberedTopArticleId: Long? = null
    private var rememberedWasAtTop = true

    // Start only when the list is on screen. The header can resolve this VM just to add an article.
    @Synchronized
    fun stopObserving() {
        loadJob?.cancel()
        refreshJob?.cancel()
    }

    @Synchronized
    fun loadArticles() = observe(_state.value, debounce = false)

    private fun observe(request: ArticlesState, debounce: Boolean) {
        stopObserving()
        val timing = PerformanceSpan(PerformancePoint.ARTICLE_LIST_LOAD)
        _state.update { it.copy(isLoading = debounce || it.articles.isEmpty(), isRefreshing = false, loadError = null) }
        loadJob = viewModelScope.launch(Dispatchers.IO + DiagnosticLog.traceContext(timing.trace)) {
            var firstPending = true
            fun first(result: PerformanceResult) {
                if (!firstPending) return
                firstPending = false
                timing.finish(result)
            }
            val owner = coroutineContext.job
            try {
                if (debounce) delay(220)
                articlesFlowFor(request).catch { error ->
                    first(PerformanceResult.FAILED)
                    SafeAndroidLog.w("ArticlesVM", "Article observation failed", error)
                    publish(owner) { it.copy(isLoading = false, isRefreshing = false, loadError = "文章列表读取失败，点击重试") }
                }.collect { articles ->
                    first(if (articles.isEmpty()) PerformanceResult.EMPTY else PerformanceResult.OK)
                    val hits = otherHits(request)
                    publish(owner) { latest ->
                        latest.withResults(articles, hits).copy(dataTrace = timing.trace, loadError = null)
                    }
                }
            } finally {
                first(PerformanceResult.CANCELLED)
            }
        }
    }

    // A synchronous SQLite read may finish after cancellation, even after A → B → A.
    @Synchronized
    private fun publish(owner: Job, transform: (ArticlesState) -> ArticlesState) {
        if (owner.isActive) _state.update(transform)
    }

    private fun ArticlesState.withResults(articles: List<Article>, hits: List<ArticleScopeHit>): ArticlesState =
        otherSourceHitsFor(copy(articles = articles.take(visibleLimit), hasMore = articles.size > visibleLimit,
            isLoading = false, isRefreshing = false), hits)

    private suspend fun otherHits(request: ArticlesState): List<ArticleScopeHit> {
        currentCoroutineContext().ensureActive()
        if (request.searchQuery.isBlank()) return emptyList()
        return try {
            articleRepo.searchArticleMatches(request.searchQuery, OTHER_SOURCE_HITS_FETCH_LIMIT,
                favoritesOnly = request.showFavoritesOnly, tagId = request.cardTagFilter(),
                sourceId = request.externalFavoriteSourceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeAndroidLog.w("ArticlesVM", "Other article sources unavailable", e)
            emptyList()
        }
    }

    @Synchronized
    fun refreshArticles() {
        if (_state.value.loadError != null || loadJob?.isActive != true) {
            loadArticles()
            return
        }
        if (refreshJob?.isActive == true || _state.value.isLoading) return
        _state.update { it.copy(isRefreshing = true) }
        val request = _state.value
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            val owner = coroutineContext.job
            try {
                val articles = articlesSnapshotFor(request)
                val hits = otherHits(request)
                publish(owner) { if (it.isRefreshing) it.withResults(articles, hits) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeAndroidLog.w("ArticlesVM", "Failed to refresh articles", e)
                publish(owner) { it.copy(isRefreshing = false, isLoading = false) }
            }
        }
    }

    private fun articlesFlowFor(current: ArticlesState): Flow<List<Article>> =
        articleRepo.getCards(current.searchQuery, current.cardTagFilter(), current.showFavoritesOnly,
            current.externalFavoriteSourceId, current.visibleLimit + 1L)

    private fun articlesSnapshotFor(current: ArticlesState): List<Article> =
        articleRepo.getCardsSync(current.searchQuery, current.cardTagFilter(), current.showFavoritesOnly,
            current.externalFavoriteSourceId, current.visibleLimit + 1L)

    private fun ArticlesState.cardTagFilter(): Long? = selectedTagId.takeIf { searchQuery.isBlank() }

    @Synchronized
    fun loadMoreArticles() {
        if (!_state.value.hasMore) return
        _state.update { it.copy(visibleLimit = it.visibleLimit + 50, hasMore = false) }
        loadArticles()
    }

    fun search(query: String) = setScope(query = query)

    fun filterByTag(tagId: Long?) = setScope(tagId = tagId)

    fun toggleFavoritesOnly() = setFavoritesOnly(!_state.value.showFavoritesOnly)

    fun setFavoritesOnly(enabled: Boolean) = setScope(favoritesOnly = enabled, sourceId = null)

    @Synchronized
    fun setScope(
        query: String = _state.value.searchQuery,
        favoritesOnly: Boolean = _state.value.showFavoritesOnly,
        sourceId: Long? = _state.value.externalFavoriteSourceId,
        tagId: Long? = _state.value.selectedTagId,
    ) {
        val current = _state.value
        val favorites = favoritesOnly && sourceId == null
        val tag = tagId.takeIf { sourceId == null }
        val changed = current.searchQuery != query || current.showFavoritesOnly != favorites ||
            current.externalFavoriteSourceId != sourceId || current.selectedTagId != tag
        if (!changed) {
            if (loadJob?.isActive != true) loadArticles()
            return
        }
        _state.update { it.copy(searchQuery = query, showFavoritesOnly = favorites, selectedTagId = tag,
            externalFavoriteSourceId = sourceId, visibleLimit = 50, hasMore = false,
            otherSourceHits = emptyList(), otherSourceHitsMore = false) }
        observe(_state.value, debounce = query.isNotBlank() && current.searchQuery != query)
    }

    fun toggleSearch() {
        _state.update { it.copy(isSearchVisible = !_state.value.isSearchVisible) }
    }

    fun toggleFavorite(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            articleRepo.toggleFavorite(id)
            if (articleRepo.getById(id)?.is_favorite == 1L) {
                postProcessingScheduler.enqueueMemoryExtraction(id)
            }
        }
    }

    fun editAddUrl(url: String?) = _state.update {
        if (it.isAddingArticle) it else it.copy(addUrl = url, addError = null)
    }

    fun addArticle(url: String) {
        if (_state.value.isAddingArticle) return
        _state.update { it.copy(isAddingArticle = true, addError = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val normalized = com.dailysatori.normalizeArticleUrl(url)
                require(normalized.isNotBlank())
                enqueueArticle(url)
                // Locating the item is optional after the queue has accepted it.
                val addedId = runCatching { articleRepo.findIntakeArticle(normalized)?.id }.getOrNull()
                _state.update { it.copy(isAddingArticle = false, addUrl = null, addedArticleId = addedId,
                    scrollToTopRequest = it.scrollToTopRequest + 1) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(isAddingArticle = false, addError = "添加文章失败，请重试") }
            }
        }
    }

    fun consumeAddedArticleScroll() {
        _state.update { it.copy(scrollToTopRequest = 0, addedArticleId = null) }
        clearNewArticlesIndicator()
    }

    fun rememberVisibleTopArticle(articleId: Long?, isAtTop: Boolean) {
        rememberedTopArticleId = articleId
        rememberedWasAtTop = isAtTop
    }

    fun checkNewArticlesAbove(firstVisibleArticleId: Long?, isAtTop: Boolean) {
        val referenceArticleId = rememberedTopArticleId
        val newCount = countNewLeadingArticles(_state.value.articles.map { it.id }, referenceArticleId)
        val wasOrIsAtTop = rememberedWasAtTop || isAtTop
        _state.update {
            it.copy(newArticlesAboveCount = if (shouldShowNewArticlesIndicator(newCount, wasOrIsAtTop)) newCount else 0)
        }
    }

    fun clearNewArticlesIndicator() {
        _state.update { it.copy(newArticlesAboveCount = 0) }
        rememberedTopArticleId = _state.value.articles.firstOrNull()?.id
        rememberedWasAtTop = true
    }
}

/**
 * The active scope owns [ArticlesState.articles]; only the remainder is offered as extra hits, so a
 * search never duplicates a row, never invents a count and never widens the list itself.
 */
internal fun otherSourceHitsFor(state: ArticlesState, matches: List<ArticleScopeHit>): ArticlesState {
    val shown = state.articles.mapTo(HashSet()) { it.id }
    val rest = matches.filterNot { it.id in shown }
    val visible = rest.take(OTHER_SOURCE_HITS_LIMIT.toInt())
    return state.copy(otherSourceHits = visible, otherSourceHitsMore = rest.size > visible.size)
}

/** Kept small on purpose: the hint must not turn the article list into a second full result list. */
internal const val OTHER_SOURCE_HITS_LIMIT = 5L

/** Enough matches to fill the hint and prove there are more without scanning the whole library. */
internal const val OTHER_SOURCE_HITS_FETCH_LIMIT = 25L
