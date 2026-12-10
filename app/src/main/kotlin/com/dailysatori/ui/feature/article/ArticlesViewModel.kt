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
import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ArticleScopeHit
import com.dailysatori.data.repository.TagRepository
import com.dailysatori.shouldShowNewArticlesIndicator
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.Tag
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
    val tags: List<Tag> = emptyList(),
    val dailyCounts: Map<Long, Long> = emptyMap(),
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
    private val tagRepo: TagRepository,
    private val enqueueArticle: (String) -> Unit,
    private val postProcessingScheduler: ArticlePostProcessingScheduler,
) : ViewModel() {
    private val _state = MutableStateFlow(ArticlesState())
    val state: StateFlow<ArticlesState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var otherHitsJob: Job? = null
    @Volatile private var searchMatches: List<ArticleScopeHit> = emptyList()
    private var rememberedTopArticleId: Long? = null
    private var rememberedWasAtTop = true

    init {
        com.dailysatori.core.diagnostics.SafeAndroidLog.d("ArticlesVM", "ViewModel initializing, loading articles...")
        loadArticles()
        viewModelScope.launch(Dispatchers.IO) {
            tagRepo.getAll().collect { tags ->
                _state.update { it.copy(tags = tags) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            articleRepo.getDailyCounts().collect { counts ->
                _state.update { it.copy(dailyCounts = counts) }
            }
        }
    }

    fun loadArticles() {
        loadJob?.cancel()
        val timing = PerformanceSpan(PerformancePoint.ARTICLE_LIST_LOAD)
        loadJob = viewModelScope.launch(Dispatchers.IO + DiagnosticLog.traceContext(timing.trace)) {
            var firstPending = true
            fun first(result: PerformanceResult) {
                if (!firstPending) return
                firstPending = false
                timing.finish(result)
            }
            val current = _state.value
            _state.update { it.copy(isLoading = it.articles.isEmpty(), loadError = null) }
            com.dailysatori.core.diagnostics.SafeAndroidLog.d("ArticlesVM", "Loading articles with flow")
            try {
                articlesFlowFor(current).catch { error ->
                    first(PerformanceResult.FAILED)
                    com.dailysatori.core.diagnostics.SafeAndroidLog.w("ArticlesVM", "Article observation failed", error)
                    _state.update { it.copy(isLoading = false, isRefreshing = false, loadError = "文章列表读取失败，点击重试") }
                }.collect { articles ->
                    first(if (articles.isEmpty()) PerformanceResult.EMPTY else PerformanceResult.OK)
                    com.dailysatori.core.diagnostics.SafeAndroidLog.d("ArticlesVM", "Got ${articles.size} articles")
                    _state.update { latest ->
                        withOtherHits(latest.copy(articles = articles.take(latest.visibleLimit),
                            hasMore = articles.size > latest.visibleLimit,
                            isLoading = false, dataTrace = timing.trace, loadError = null))
                    }
                }
            } finally {
                first(PerformanceResult.CANCELLED)
            }
        }
    }

    fun refreshArticles() {
        if (_state.value.loadError != null || loadJob?.isActive != true) {
            loadArticles()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isRefreshing = true) }
            try {
                val articles = articlesSnapshotFor(_state.value)
                _state.update { latest ->
                    withOtherHits(latest.copy(articles = articles.take(latest.visibleLimit),
                        hasMore = articles.size > latest.visibleLimit, isRefreshing = false, isLoading = false))
                }
            } catch (e: Exception) {
                com.dailysatori.core.diagnostics.SafeAndroidLog.w("ArticlesVM", "Failed to refresh articles", e)
                _state.update { it.copy(isRefreshing = false, isLoading = false) }
            }
        }
    }

    private fun articlesFlowFor(current: ArticlesState): Flow<List<Article>> =
        articleRepo.getCards(current.searchQuery, current.cardTagFilter(), current.cardFavoriteFilter(), current.cardSourceFilter(), current.visibleLimit + 1L)

    private fun articlesSnapshotFor(current: ArticlesState): List<Article> =
        articleRepo.getCardsSync(current.searchQuery, current.cardTagFilter(), current.cardFavoriteFilter(), current.cardSourceFilter(), current.visibleLimit + 1L)

    private fun ArticlesState.cardTagFilter(): Long? = selectedTagId.takeIf { searchQuery.isBlank() }

    private fun ArticlesState.cardSourceFilter(): Long? = externalFavoriteSourceId

    private fun ArticlesState.cardFavoriteFilter(): Boolean = showFavoritesOnly

    fun loadMoreArticles() {
        if (!_state.value.hasMore) return
        _state.update { it.copy(visibleLimit = it.visibleLimit + 50, hasMore = false) }
        loadArticles()
    }

    fun search(query: String) {
        if (_state.value.searchQuery == query) return
        _state.update { it.copy(searchQuery = query, visibleLimit = 50) }
        loadOtherSourceHits(query)
        loadArticles()
    }

    private fun loadOtherSourceHits(query: String) {
        otherHitsJob?.cancel()
        if (query.isBlank()) {
            searchMatches = emptyList()
            _state.update { it.copy(otherSourceHits = emptyList(), otherSourceHitsMore = false) }
            return
        }
        otherHitsJob = viewModelScope.launch(Dispatchers.IO) {
            val scope = _state.value
            val matches = runCatching {
                articleRepo.searchArticleMatches(query, OTHER_SOURCE_HITS_FETCH_LIMIT,
                    favoritesOnly = scope.cardFavoriteFilter(), tagId = scope.cardTagFilter(),
                    sourceId = scope.cardSourceFilter())
            }.getOrDefault(emptyList())
            searchMatches = matches
            _state.update { withOtherHits(it) }
        }
    }

    private fun withOtherHits(state: ArticlesState): ArticlesState =
        otherSourceHitsFor(state, searchMatches)

    fun filterByTag(tagId: Long?) {
        _state.update { it.copy(selectedTagId = tagId, visibleLimit = 50) }
        loadArticles()
    }

    fun toggleFavoritesOnly() {
        _state.update { it.copy(showFavoritesOnly = !it.showFavoritesOnly, visibleLimit = 50) }
        loadArticles()
    }

    fun setFavoritesOnly(enabled: Boolean) {
        if (_state.value.showFavoritesOnly == enabled) return
        _state.update { it.copy(showFavoritesOnly = enabled, externalFavoriteSourceId = null, visibleLimit = 50) }
        loadArticles()
    }

    fun setExternalFavoriteSource(sourceId: Long?) {
        if (_state.value.externalFavoriteSourceId == sourceId) return
        _state.update {
            it.copy(
                externalFavoriteSourceId = sourceId,
                visibleLimit = 50,
                showFavoritesOnly = if (sourceId != null) false else it.showFavoritesOnly,
                searchQuery = if (sourceId != null) "" else it.searchQuery,
                selectedTagId = if (sourceId != null) null else it.selectedTagId,
            )
        }
        loadArticles()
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
