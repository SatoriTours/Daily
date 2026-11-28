package com.dailysatori.ui.feature.unifiednews

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.diagnostics.*
import com.dailysatori.service.parser.WebpageParserService
import com.dailysatori.core.task.ArticlePostProcessingScheduler
import com.dailysatori.core.task.NewsSourceFetchShare
import com.dailysatori.core.task.UnifiedNewsArticleQueue
import com.dailysatori.core.task.RemoteArticleSyncTaskHandler
import com.dailysatori.core.task.remoteArticleSyncTaskPayloadJson
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteArticleFavoriteService
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.service.remotenews.RemoteDigest
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryStatus
import com.dailysatori.service.unifiednews.dailyUnifiedNewsWindowFor
import com.dailysatori.service.unifiednews.remoteNewsSourceRouteKey
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.Remote_news_source
import com.dailysatori.shared.db.Unified_news_source
import com.dailysatori.shared.db.Unified_news_summary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

enum class UnifiedNewsPage {
    SUMMARY,
    LOCAL_ARTICLES,
    LOCAL_FAVORITES,
    SETTINGS,
}

sealed class UnifiedNewsSourceSelection {
    data object Summary : UnifiedNewsSourceSelection()
    data object Opportunities : UnifiedNewsSourceSelection()
    data object Hotlists : UnifiedNewsSourceSelection()
    data class RemoteSource(val id: Long, val name: String) : UnifiedNewsSourceSelection()
    data class ExternalFavoriteSource(val id: Long, val name: String) : UnifiedNewsSourceSelection()
    data object LocalArticles : UnifiedNewsSourceSelection()
    data object Favorites : UnifiedNewsSourceSelection()
}

data class UnifiedNewsRemoteSourceOption(val id: Long, val name: String)
data class UnifiedNewsExternalFavoriteSourceOption(val id: Long, val name: String)

data class SourceArticleCacheKey(val sourceId: Long, val summaryDate: String)

fun sourceArticleCacheKey(sourceId: Long, summaryDate: String): SourceArticleCacheKey =
    SourceArticleCacheKey(sourceId, summaryDate)

sealed class UnifiedNewsNavigationTarget {
    data class HotNews(val identity: String) : UnifiedNewsNavigationTarget()
    data class RemoteDigest(val id: Long) : UnifiedNewsNavigationTarget()
    data class RemoteArticle(val id: Long, val remoteSourceId: Long?) : UnifiedNewsNavigationTarget()
    data class LocalArticle(val id: Long) : UnifiedNewsNavigationTarget()
}

data class UnifiedNewsState(
    val page: UnifiedNewsPage = UnifiedNewsPage.SUMMARY,
    val sourceSelection: UnifiedNewsSourceSelection = UnifiedNewsSourceSelection.Summary,
    val isSearchVisible: Boolean = false,
    val searchQuery: String = "",
    val hotNewsBoards: List<HotNewsBoard> = emptyList(),
    val selectedHotNewsPlatform: HotNewsPlatform? = null,
    val selectedHotNews: HotNewsItem? = null,
    val selectedHotNewsArticle: Article? = null,
    val hotNewsDetailLoading: Boolean = false,
    val hotNewsDetailFailed: Boolean = false,
    val scrollToTopRequestKey: Int = 0,
    val remoteSources: List<UnifiedNewsRemoteSourceOption> = emptyList(),
    val externalFavoriteSources: List<UnifiedNewsExternalFavoriteSourceOption> = emptyList(),
    val sourceArticlesByCacheKey: Map<SourceArticleCacheKey, List<RemoteArticle>> = emptyMap(),
    val sourceArticlesBySourceId: Map<Long, List<RemoteArticle>> = emptyMap(),
    val sourceArticlesHasMoreSourceIds: Set<Long> = emptySet(),
    val sourceArticlesLoadingSourceId: Long? = null,
    val sourceArticlesLoadingMoreSourceId: Long? = null,
    val sourceArticlesError: String? = null,
    val initialSummariesLoaded: Boolean = false,
    val summaries: List<Unified_news_summary> = emptyList(),
    val selectedSummary: Unified_news_summary? = null,
    val lastSuccessfulSummary: Unified_news_summary? = null,
    val lastSuccessfulSources: List<Unified_news_source> = emptyList(),
    val sources: List<Unified_news_source> = emptyList(),
    val sourcesBySummaryId: Map<Long, List<Unified_news_source>> = emptyMap(),
    val articleIdsByNewsSource: Map<Long, Long> = emptyMap(),
    val articleSummariesById: Map<Long, String> = emptyMap(),
    val favoriteArticleIdentities: Map<Long, String?> = emptyMap(),
    val navigationTarget: UnifiedNewsNavigationTarget? = null,
    val selectedRemoteDigest: RemoteDigest? = null,
    val selectedRemoteArticle: RemoteArticle? = null,
    val selectedRemoteArticleLocalId: Long? = null,
    val selectedRemoteArticleIsFavorite: Boolean = false,
    val isLoading: Boolean = false,
    val isRegenerating: Boolean = false,
    val regeneratingSummaryDate: String? = null,
    val summaryRefreshCompletedToken: Int = 0,
    val localArticleRefreshRequestKey: Int = 0,
    val opportunityRefreshRequestKey: Int = 0,
    val manualRefreshMessage: String? = null,
    val manualRefreshNotice: NewsManualRefreshNotice? = null,
    val error: String? = null,
)

class UnifiedNewsViewModel(
    private val summaryRepo: UnifiedNewsSummaryRepository,
    private val settingRepo: SettingRepository,
    private val asyncTaskRepo: AsyncTaskRepository,
    private val asyncTaskScheduler: AsyncTaskScheduler,
    private val remoteNewsService: RemoteNewsService,
    private val remoteNewsSourceRepo: RemoteNewsSourceRepository,
    private val externalFavoriteSourceRepo: ExternalFavoriteSourceRepository,
    private val articleRepo: ArticleRepository,
    private val remoteArticleSyncRepo: RemoteArticleSyncRepository,
    private val remoteArticleSyncService: RemoteArticleSyncService,
    private val remoteArticleFavoriteService: RemoteArticleFavoriteService,
    private val postProcessingScheduler: ArticlePostProcessingScheduler,
    private val hotNews: HotNewsService,
    private val webpageParser: WebpageParserService,
    private val newsArticleQueue: UnifiedNewsArticleQueue,
    private val isDebugBuild: Boolean = false,
) : ViewModel() {
    private val sourceArticleLoader = UnifiedNewsSourceArticleLoader(remoteNewsSourceRepo, remoteArticleSyncRepo)
    private val _state = MutableStateFlow(UnifiedNewsState())
    val state: StateFlow<UnifiedNewsState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var summaryRefreshJob: Job? = null
    private var detailLoadJob: Job? = null
    private var detailRequestToken: Long = 0L
    private val sourceArticleRequestToken = AtomicLong(0L)
    private val sourceArticleRequestLock = Any()
    private var hotNewsRefreshJob: Job? = null
    private val hotNewsRetryJobs = mutableMapOf<HotNewsPlatform, Job>()
    private var hotNewsObservation: Job? = null
    private var startupContentReported = false
    private var startupArticlesReported = false

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeArticleSummaries() {
        viewModelScope.launch(Dispatchers.IO) {
            state.map { it.articleIdsByNewsSource.values.distinct().sorted() }.distinctUntilChanged()
                .flatMapLatest(articleRepo::observeNewsSummaries)
                .collect { summaries -> _state.update { it.copy(articleSummariesById = summaries) } }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeSelectedRemoteArticles() {
        viewModelScope.launch(Dispatchers.IO) {
            state.map { current ->
                val id = (current.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource)?.id
                id to maxOf(SOURCE_ARTICLE_PAGE_SIZE, current.sourceArticlesBySourceId[id]?.size?.toLong() ?: 0L)
            }.distinctUntilChanged().flatMapLatest { (id, limit) ->
                if (id == null) kotlinx.coroutines.flow.flowOf(Triple(null, limit, emptyList<Article>()))
                else remoteArticleSyncRepo.observeArticlesBySource(id, limit + 1).map { Triple(id, limit, it) }
                    .catch { _state.update { current ->
                        if ((current.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource)?.id == id)
                            current.withUnifiedNewsSourceArticlesFailure("本地新闻读取失败，请稍后重试") else current
                    } }
            }.collect { (id, limit, articles) ->
                if (id != null) _state.update { current ->
                    if ((current.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource)?.id != id) current
                    else current.copy(
                        sourceArticlesBySourceId = current.sourceArticlesBySourceId + (id to articles.take(limit.toInt()).map { it.toRemoteArticleForDisplay() }),
                        sourceArticlesHasMoreSourceIds = if (articles.size > limit) current.sourceArticlesHasMoreSourceIds + id
                            else current.sourceArticlesHasMoreSourceIds - id,
                    )
                }
            }
        }
    }

    init {
        observeArticleSummaries()
        observeSelectedRemoteArticles()
        observeRemoteSourceOptions()
        viewModelScope.launch(Dispatchers.IO) {
            articleRepo.observeFavoriteIdentities().catch {
                _state.update { it.copy(error = "收藏状态读取失败，请稍后重试") }
            }.collect { favorites ->
                _state.update { it.copy(favoriteArticleIdentities = favorites) }
            }
        }
    }

    /**
     * The hot list is a single tab of this screen; observing its boards and preferences on startup
     * only adds work to the first frame of the default tab.
     */
    private fun observeHotNews() {
        if (hotNewsObservation != null) return
        hotNewsObservation = viewModelScope.launch(Dispatchers.IO) {
            combine(hotNews.boards, hotNews.preferences) { boards, prefs ->
                boards.filter { prefs.source(it.platform).enabled }
            }.collect { boards ->
                _state.update { current ->
                    val selectedPlatform = current.selectedHotNewsPlatform?.takeIf { selected ->
                        boards.any { it.platform == selected }
                    }
                    current.copy(hotNewsBoards = boards, selectedHotNewsPlatform = selectedPlatform)
                }
            }
        }
    }

    /**
     * Home tabs are keyed by source id, so a rename only refreshes the label: the selected tab and
     * its loaded articles stay in place, and a removed source still falls back to the summary.
     */
    private fun observeRemoteSourceOptions() {
        viewModelScope.launch(Dispatchers.IO) {
            remoteNewsSourceRepo.observeAll()
                .map { sources -> sources.filter { it.enabled == 1L }.map { UnifiedNewsRemoteSourceOption(it.id, it.name) } }
                .distinctUntilChanged()
                .collect { options ->
                    val current = _state.value
                    if (options == current.remoteSources) return@collect
                    val removed = shouldResetUnifiedNewsSourceSelection(
                        current.sourceSelection, options, current.externalFavoriteSources,
                    )
                    if (removed) invalidateSourceArticleRequest()
                    _state.update { state ->
                        state.copy(
                            remoteSources = options,
                            sourceSelection = if (removed) {
                                UnifiedNewsSourceSelection.Summary
                            } else {
                                state.sourceSelection.withUpdatedRemoteSourceName(options)
                            },
                        )
                    }
                }
        }
    }

    fun clearOpportunityRefreshRequest() {
        _state.update { it.copy(opportunityRefreshRequestKey = 0) }
    }

    fun selectOpportunitiesSource() {
        invalidateSourceArticleRequest()
        _state.update { it.copy(sourceSelection = UnifiedNewsSourceSelection.Opportunities, searchQuery = "") }
    }

    fun selectHotNewsSource() {
        invalidateSourceArticleRequest()
        observeHotNews()
        _state.update { it.copy(sourceSelection = UnifiedNewsSourceSelection.Hotlists, searchQuery = "") }
        refreshHotNews()
    }

    fun selectHotNewsPlatform(platform: HotNewsPlatform?) {
        _state.update { current ->
            val resolved = platform?.takeIf { target -> current.hotNewsBoards.any { it.platform == target } }
            current.copy(selectedHotNewsPlatform = resolved)
        }
    }

    fun refreshHotNews(force: Boolean = false, platform: HotNewsPlatform? = null) {
        observeHotNews()
        if (hotNewsRefreshJob?.isActive == true) return
        hotNewsRefreshJob = viewModelScope.launch(Dispatchers.IO) { hotNews.refresh(platform, force = force) }
    }

    fun retryHotNews(board: HotNewsBoard) {
        val busy = hotNewsRetryJobs[board.platform]?.isActive == true
        val trace = DiagnosticTrace(DiagnosticLog.newId())
        DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.APP,
            fields = mapOf("operation" to "hot_news_retry", "hotNewsPlatform" to board.platform.key,
                "retryState" to if (busy) "ignored_running" else "accepted"), trace = trace)
        if (busy) return
        hotNewsRetryJobs[board.platform] = viewModelScope.launch(Dispatchers.IO + DiagnosticLog.traceContext(trace)) {
            if (board.error in setOf(HotNewsError.TRANSLATION_FAILED, HotNewsError.TRANSLATION_NETWORK_FAILED,
                    HotNewsError.AI_NOT_CONFIGURED)) {
                hotNews.retryTranslations(board.platform)
            } else hotNews.refresh(board.platform, force = true)
        }
    }

    fun openHotNews(item: HotNewsItem, owner: DiagnosticTrace? = null) {
        val token = beginDetailRequest(UnifiedNewsNavigationTarget.HotNews(item.identity))
        _state.update { it.copy(selectedHotNews = item, hotNewsDetailLoading = true, hotNewsDetailFailed = false) }
        detailLoadJob = viewModelScope.launch(owner?.let { Dispatchers.IO + DiagnosticLog.traceContext(it) } ?: Dispatchers.IO) {
            try {
                val loader = HotNewsArticleLoader(articleRepo, hotNews, webpageParser::reprocessArticle)
                val article = loader.load(item) { snapshot ->
                    ifLatestDetailRequest(token) { it.copy(selectedHotNewsArticle = snapshot) }
                }
                if (token == detailRequestToken) _state.update {
                    it.copy(selectedHotNewsArticle = article, hotNewsDetailLoading = false, hotNewsDetailFailed = false)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                ifLatestDetailRequest(token) { it.copy(hotNewsDetailLoading = false, hotNewsDetailFailed = true) }
            }
        }
    }

    fun toggleHotNewsFavorite() {
        val article = _state.value.selectedHotNewsArticle ?: return
        viewModelScope.launch(Dispatchers.IO) {
            articleRepo.toggleFavorite(article.id)
            _state.update { current -> if (current.selectedHotNewsArticle?.id == article.id) {
                current.copy(selectedHotNewsArticle = articleRepo.getById(article.id))
            } else current }
        }
    }

    private fun openHotNewsSource(source: Unified_news_source) {
        val identity = source.source_filename.orEmpty()
        val platform = HotNewsPlatform.entries.firstOrNull { identity.startsWith(it.key + ":") } ?: return
        val item = hotNews.find(identity) ?: HotNewsItem(identity.substringAfter(':'), platform, 0,
            source.title, source.source_url ?: return, chineseTitle = source.title,
            chineseSummary = source.summary)
        openHotNews(item)
    }

    suspend fun prepareBriefingArticles(sources: List<Unified_news_source>) {
        if (sources.isEmpty()) return
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val ids = newsArticleQueue.enqueue(sources)
                _state.update { it.copy(articleIdsByNewsSource = it.articleIdsByNewsSource + ids) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(error = "新闻中文摘要加载失败，请点击阅读新闻重试") }
            }
        }
    }

    fun loadInitial() {
        if (loadJob != null) return
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isLoading = true, error = null) }
            try {
                val today = dailyUnifiedNewsWindowFor()
                summaryRepo.getAll().collect { summaries ->
                    val todaySummary = summaries.firstOrNull { it.summary_date == today.summaryDate && it.window_key == today.key.value }
                    val latestSuccessfulFallback = summaryRepo.getLatestSuccessful()
                    val displaySummaries = summaries.withDisplayFallback(latestSuccessfulFallback)
                    val allSourcesBySummaryId = summaryRepo.getSourcesBySummary()
                    val sourcesBySummaryId = displaySummaries.associate { summary ->
                        summary.id to allSourcesBySummaryId[summary.id].orEmpty()
                    }
                    val remoteSources = remoteNewsSourceRepo.getEnabled().map { source -> UnifiedNewsRemoteSourceOption(source.id, source.name) }
                    val externalFavoriteSources = externalFavoriteSourceRepo.getAll().map { source ->
                        UnifiedNewsExternalFavoriteSourceOption(source.id, source.display_name)
                    }
                    val currentState = _state.value
                    val currentSelection = currentState.sourceSelection
                    if (shouldResetUnifiedNewsSourceSelection(currentSelection, remoteSources, externalFavoriteSources)) {
                        invalidateSourceArticleRequest()
                    }
                    val nextSelection = resolvedUnifiedNewsSourceSelection(currentSelection, remoteSources, externalFavoriteSources)
                    val lastSuccessful = if (todaySummary.isSuccessfulDisplaySummary) todaySummary else latestSuccessfulFallback ?: currentState.lastSuccessfulSummary
                    val lastSources = lastSuccessful?.let { summary -> allSourcesBySummaryId[summary.id] }.orEmpty()
                    _state.update {
                        it.copy(
                            sourceSelection = nextSelection,
                            remoteSources = remoteSources,
                            externalFavoriteSources = externalFavoriteSources,
                            summaries = displaySummaries,
                            initialSummariesLoaded = true,
                            selectedSummary = displaySummaries.firstOrNull(),
                            lastSuccessfulSummary = lastSuccessful,
                            lastSuccessfulSources = lastSources,
                            sources = displaySummaries.firstOrNull()?.let { summary -> sourcesBySummaryId[summary.id] }.orEmpty(),
                            sourcesBySummaryId = sourcesBySummaryId,
                            isLoading = it.navigationTarget != null && it.isLoading,
                        )
                    }
                    if (!startupContentReported && displaySummaries.any { it.content.isNotBlank() }) {
                        startupContentReported = true
                        DiagnosticLog.diagnostics.emit(
                            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.APP,
                            fields = mapOf("startupStage" to "news_headlines_ready", "count" to displaySummaries.size.toString()),
                        )
                    }
                    // Article summaries only decorate the rendered list: queue them after the body is readable.
                    val articleIds = newsArticleQueue.enqueue(
                        displaySummaries.firstOrNull()?.let { sourcesBySummaryId[it.id] }.orEmpty(),
                    )
                    if (articleIds.isNotEmpty()) {
                        _state.update { it.copy(articleIdsByNewsSource = it.articleIdsByNewsSource + articleIds) }
                    }
                    if (!startupArticlesReported) {
                        startupArticlesReported = true
                        DiagnosticLog.diagnostics.emit(
                            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.APP,
                            fields = mapOf("startupStage" to "news_articles_ready", "count" to articleIds.size.toString()),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadJob = null
                _state.update { it.copy(isLoading = false, error = "新闻汇总加载失败，请稍后重试") }
            }
        }
    }

    fun openCitation(source: Unified_news_source) {
        _state.value.articleIdsByNewsSource[source.id]?.let { articleId ->
            beginDetailRequest(UnifiedNewsNavigationTarget.LocalArticle(articleId))
            return
        }
        if (source.source_type == "hot_news") { openHotNewsSource(source); return }
        val target = navigationTargetFor(source.source_type, source.source_id, source.source_filename) ?: return
        val token = beginDetailRequest(target)
        when (target) {
            is UnifiedNewsNavigationTarget.HotNews -> Unit
            is UnifiedNewsNavigationTarget.RemoteDigest -> openRemoteDigest(target.id, token)
            is UnifiedNewsNavigationTarget.RemoteArticle -> openRemoteArticle(source, token)
            is UnifiedNewsNavigationTarget.LocalArticle -> Unit
        }
    }

    fun openCitationSource(sourceType: String, sourceId: Long?, filename: String?) {
        if (sourceType == "hot_news") { hotNews.find(filename.orEmpty())?.let(::openHotNews); return }
        val target = navigationTargetFor(sourceType, sourceId, filename) ?: return
        val token = beginDetailRequest(target)
        when (target) {
            is UnifiedNewsNavigationTarget.HotNews -> Unit
            is UnifiedNewsNavigationTarget.RemoteDigest -> openRemoteDigest(target.id, token)
            is UnifiedNewsNavigationTarget.RemoteArticle -> openRemoteArticle(target.id, target.remoteSourceId, token)
            is UnifiedNewsNavigationTarget.LocalArticle -> Unit
        }
    }

    fun closeSourceDetail() {
        detailLoadJob?.cancel()
        detailRequestToken += 1
        _state.update { it.withUnifiedNewsSourceDetailClosed() }
    }

    fun switchPage(page: UnifiedNewsPage) {
        _state.update {
            it.copy(
                page = page,
                sourceSelection = if (page == UnifiedNewsPage.SUMMARY) UnifiedNewsSourceSelection.Summary else it.sourceSelection,
                isSearchVisible = if (page == UnifiedNewsPage.SUMMARY) it.isSearchVisible else false,
                searchQuery = if (page == UnifiedNewsPage.SUMMARY) it.searchQuery else "",
            )
        }
    }

    fun selectSummarySource() {
        invalidateSourceArticleRequest()
        _state.update { it.copy(sourceSelection = UnifiedNewsSourceSelection.Summary, searchQuery = "") }
    }

    fun selectRemoteSource(source: UnifiedNewsRemoteSourceOption) {
        invalidateSourceArticleRequest()
        _state.update {
            it.copy(
                sourceSelection = UnifiedNewsSourceSelection.RemoteSource(source.id, source.name),
                sourceArticlesError = null,
                searchQuery = "",
            )
        }
        loadSourceArticles(source.id)
    }

    fun selectExternalFavoriteSource(source: UnifiedNewsExternalFavoriteSourceOption) {
        invalidateSourceArticleRequest()
        _state.update {
            it.copy(sourceSelection = UnifiedNewsSourceSelection.ExternalFavoriteSource(source.id, source.name), searchQuery = "")
        }
    }

    fun selectLocalArticlesSource() {
        invalidateSourceArticleRequest()
        _state.update {
            it.copy(sourceSelection = UnifiedNewsSourceSelection.LocalArticles, searchQuery = "")
        }
    }

    fun selectFavoritesSource() {
        invalidateSourceArticleRequest()
        _state.update { it.copy(sourceSelection = UnifiedNewsSourceSelection.Favorites, searchQuery = "") }
    }

    fun toggleSearch() {
        _state.update {
            if (it.isSearchVisible) it.copy(isSearchVisible = false, searchQuery = "") else it.copy(isSearchVisible = true)
        }
    }

    fun closeSearch() {
        _state.update { it.copy(isSearchVisible = false, searchQuery = "") }
    }

    fun search(query: String) {
        _state.update { it.copy(searchQuery = query) }
    }

    fun requestScrollToTop() {
        _state.update { it.copy(scrollToTopRequestKey = it.scrollToTopRequestKey + 1) }
    }

    fun refreshSelectedSource() {
        when (_state.value.sourceSelection) {
            UnifiedNewsSourceSelection.Hotlists -> refreshHotNews(force = true, platform = _state.value.selectedHotNewsPlatform)
            UnifiedNewsSourceSelection.Summary -> regenerateCurrentWindow()
            UnifiedNewsSourceSelection.Opportunities -> _state.update {
                it.copy(opportunityRefreshRequestKey = it.opportunityRefreshRequestKey + 1)
            }
            is UnifiedNewsSourceSelection.RemoteSource -> refreshSelectedRemoteSource()
            is UnifiedNewsSourceSelection.ExternalFavoriteSource -> incrementLocalArticleRefreshRequest()
            UnifiedNewsSourceSelection.LocalArticles -> incrementLocalArticleRefreshRequest()
            UnifiedNewsSourceSelection.Favorites -> incrementLocalArticleRefreshRequest()
        }
    }

    private fun incrementLocalArticleRefreshRequest() {
        _state.update { it.copy(localArticleRefreshRequestKey = it.localArticleRefreshRequestKey + 1) }
    }

    /**
     * Pull-to-refresh only re-reads what the local database already has; new entries arrive through the
     * background sync task, so a gesture never starts a remote download of its own.
     */
    /**
     * Pull-to-refresh only re-reads what the local database already has; new entries arrive through the
     * background sync task, so the gesture never starts a remote download.
     */
    fun refreshSelectedRemoteSource() {
        val selection = _state.value.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource ?: return
        loadSourceArticles(selection.id)
    }

    fun loadMoreSelectedRemoteSource() {
        val selection = _state.value.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource ?: return
        loadSourceArticles(selection.id, append = true)
    }

    fun syncRemoteSource(sourceId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val taskId = asyncTaskRepo.enqueue(
                    type = AsyncTaskType.remote_article_sync.name,
                    payloadJson = remoteArticleSyncTaskPayloadJson(
                        mode = RemoteArticleSyncTaskHandler.MODE_MANUAL_SOURCE,
                        sourceId = sourceId,
                    ),
                    uniqueKey = "remote_article_sync:source:$sourceId",
                )
                asyncTaskScheduler.enqueue(taskId)
                _state.update { it.copy(manualRefreshMessage = null, error = null,
                    manualRefreshNotice = NewsManualRefreshNotice.STARTED) }
            } catch (_: Exception) {
                _state.update { it.copy(error = "远程新闻源同步任务创建失败") }
            }
        }
    }

    fun openLocalArticle(id: Long) {
        beginDetailRequest(UnifiedNewsNavigationTarget.LocalArticle(id))
    }

    fun openSourceArticle(article: RemoteArticle) {
        val token = beginDetailRequest(UnifiedNewsNavigationTarget.RemoteArticle(article.id, null))
        detailLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val local = remoteArticleSyncService.readLocalArticle(null, article.id,
                    dailyUnifiedNewsWindowFor().summaryDate, article.url) { article }
                ifLatestDetailRequest(token) {
                    it.copy(navigationTarget = UnifiedNewsNavigationTarget.LocalArticle(local.id), isLoading = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ifLatestDetailRequest(token) { it.copy(error = "文章保存失败，请稍后重试", isLoading = false) }
            }
        }
    }

    fun toggleSelectedRemoteArticleFavorite() {
        val current = _state.value
        val article = current.selectedRemoteArticle ?: return
        val localId = current.selectedRemoteArticleLocalId
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = remoteArticleFavoriteService.toggleFavorite(article, localId)
                if (result.isFavorite) {
                    result.localArticle?.id?.let { articleId ->
                        postProcessingScheduler.enqueueRemoteArticlePostProcessing(
                            articleId,
                            result.needsReprocessing,
                        )
                    }
                }
                _state.update { state ->
                    if (state.selectedRemoteArticle?.id == article.id) {
                        state.copy(
                            selectedRemoteArticleLocalId = result.localArticle?.id,
                            selectedRemoteArticleIsFavorite = result.isFavorite,
                        )
                    } else {
                        state
                    }
                }
            } catch (_: Exception) {
                _state.update { state ->
                    if (state.selectedRemoteArticle?.id == article.id) state.copy(error = "收藏文章失败，请稍后重试") else state
                }
            }
        }
    }

    fun regenerateCurrentWindow() {
        if (summaryRefreshJob?.isActive == true) {
            _state.update { it.copy(manualRefreshNotice = NewsManualRefreshNotice.ALREADY_RUNNING) }
            return
        }
        summaryRefreshJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val submission = enqueueManualNewsRefresh(asyncTaskRepo, isDebugBuild, asyncTaskScheduler::enqueue)
                _state.update { it.copy(manualRefreshNotice = submission.notice) }
                val taskId = submission.taskId ?: return@launch
                val today = dailyUnifiedNewsWindowFor()
                _state.update {
                    it.copy(
                        isRegenerating = true,
                        regeneratingSummaryDate = today.summaryDate,
                        manualRefreshMessage = null,
                        error = null,
                        page = UnifiedNewsPage.SUMMARY,
                    )
                }
                // Only observation belongs to this page; the durable worker owns execution.
                val completed = asyncTaskRepo.observeTaskById(taskId).filterNotNull()
                    .first { !hasActiveNewsRefreshTask(listOf(it.status)) }
                val completedWindow = dailyUnifiedNewsWindowFor()
                val summary = summaryRepo.getByWindow(completedWindow.summaryDate, completedWindow.key.value)
                _state.update { it.withManualNewsRefreshFinished(completed, summary) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(isRegenerating = false, regeneratingSummaryDate = null, error = "新闻汇总重新生成失败，请稍后重试") }
            }
        }
    }

    fun clearManualRefreshNotice() {
        _state.update { it.copy(manualRefreshNotice = null) }
    }

    private val Unified_news_summary?.isSuccessfulDisplaySummary: Boolean
        get() = this != null && status == UnifiedNewsSummaryStatus.SUCCESS.value && content.isNotBlank()

    private val Unified_news_summary?.hasDisplayContent: Boolean
        get() = this != null && content.isNotBlank()

    private fun List<Unified_news_summary>.withDisplayFallback(latestSuccessfulFallback: Unified_news_summary?): List<Unified_news_summary> {
        val displaySummaries = filter { it.hasDisplayContent }
        if (displaySummaries.isNotEmpty()) return displaySummaries
        return listOfNotNull(latestSuccessfulFallback?.takeIf { it.hasDisplayContent })
    }

    private fun navigationTargetFor(sourceType: String, sourceId: Long?, filename: String?): UnifiedNewsNavigationTarget? = when (sourceType) {
        "remote_digest" -> sourceId?.let { UnifiedNewsNavigationTarget.RemoteDigest(it) }
        "remote_article" -> sourceId?.let { UnifiedNewsNavigationTarget.RemoteArticle(it, parseRemoteNewsSourceRouteKey(filename)) }
        "crayfish_general" -> null
        "crayfish_dji" -> null
        "local_favorite" -> sourceId?.let { UnifiedNewsNavigationTarget.LocalArticle(it) }
        else -> null
    }

    private fun openRemoteDigest(id: Long, token: Long) {
        detailLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                ifLatestDetailRequest(token) { it.copy(isLoading = true) }
                val config = remoteConfigOrSetError(token) ?: return@launch
                when (val result = remoteNewsService.fetchDigest(config, id)) {
                    is RemoteNewsResult.Success -> ifLatestDetailRequest(token) { it.copy(selectedRemoteDigest = result.value.digest, isLoading = false) }
                    is RemoteNewsResult.Failure -> ifLatestDetailRequest(token) { it.copy(error = result.message, isLoading = false) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ifLatestDetailRequest(token) { it.copy(error = "引用详情加载失败，请稍后重试", isLoading = false) }
            }
        }
    }

    private fun openRemoteArticle(id: Long, remoteSourceId: Long?, token: Long, url: String? = null) {
        detailLoadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                ifLatestDetailRequest(token) { it.copy(isLoading = true) }
                // Local first: a synced article never needs the network to be read.
                val local = remoteArticleSyncService.readLocalArticle(remoteSourceId, id,
                    dailyUnifiedNewsWindowFor().summaryDate, url) {
                    recoverRemoteArticleFromFeed(id, remoteSourceId, url)
                }
                ifLatestDetailRequest(token) {
                    it.copy(navigationTarget = UnifiedNewsNavigationTarget.LocalArticle(local.id), isLoading = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RemoteArticleContentUnavailable) {
                ifLatestDetailRequest(token) { it.copy(error = e.message ?: "文章内容不可用", isLoading = false) }
            } catch (_: Exception) {
                ifLatestDetailRequest(token) { it.copy(error = "文章内容不可用，请刷新新闻汇总或远程来源", isLoading = false) }
            }
        }
    }

    /**
     * RSS sources have no JSON article endpoint, so a citation that was never stored locally is looked up
     * in the configured feed (stable id first, then link) and persisted through the existing sync chain.
     * When the entry is gone or the source is missing, the reader says so instead of inventing content.
     */
    private suspend fun recoverRemoteArticleFromFeed(id: Long, remoteSourceId: Long?, url: String?): RemoteArticle {
        val sourceId = remoteSourceId ?: throw RemoteArticleContentUnavailable(REMOTE_ARTICLE_LOCAL_MISSING)
        val source = remoteNewsSourceRepo.getById(sourceId)
            ?: throw RemoteArticleContentUnavailable(REMOTE_ARTICLE_SOURCE_UNAVAILABLE)
        val config = remoteNewsService.configOrFailure(source.base_url, source.api_token)
            as? RemoteNewsResult.Success<com.dailysatori.service.remotenews.RemoteNewsConfigValues>
            ?: throw RemoteArticleContentUnavailable(REMOTE_ARTICLE_SOURCE_UNAVAILABLE)
        return when (val result = remoteNewsService.fetchSourceArticles(config.value, limit = REMOTE_ARTICLE_RECOVERY_LIMIT)) {
            is RemoteNewsResult.Success -> remoteArticleFromFeed(result.value.articles, id, url)
                ?: throw RemoteArticleContentUnavailable(REMOTE_ARTICLE_NOT_FOUND)
            is RemoteNewsResult.Failure -> throw RemoteArticleContentUnavailable(result.message)
        }
    }

    private fun openRemoteArticle(source: Unified_news_source, token: Long) {
        val id = source.source_id
        if (id == null) {
            ifLatestDetailRequest(token) { it.copy(error = "文章内容不可用，请刷新新闻汇总或远程来源", isLoading = false) }
            return
        }
        openRemoteArticle(id, parseRemoteNewsSourceRouteKey(source.source_filename), token, source.source_url)
    }

    /**
     * Loads one page of the selected subscription from the local database. Local storage is the only
     * source of this list: an empty local page keeps the existing empty state and is filled by the
     * background sync task, never by the gesture itself.
     */
    private fun loadSourceArticles(sourceId: Long, append: Boolean = false) {
        val current = _state.value
        if (current.sourceArticlesLoadingSourceId == sourceId || current.sourceArticlesLoadingMoreSourceId == sourceId) return
        if (append && sourceId !in current.sourceArticlesHasMoreSourceIds) return
        val token = beginSourceArticleRequest(sourceId, append)
        val offset = if (append) current.sourceArticlesBySourceId[sourceId].orEmpty().size.toLong() else 0L
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val page = sourceArticleLoader.load(sourceId, offset = offset, pageSize = SOURCE_ARTICLE_PAGE_SIZE)
                ifLatestSourceArticleRequest(token) { state ->
                    if (page.missingSource) {
                        state.withUnifiedNewsSourceArticlesFailure("远程新闻源不存在或已删除")
                    } else {
                        state.withUnifiedNewsSourceArticlesLoaded(
                            sourceId = sourceId,
                            articles = page.articles,
                            append = append,
                            hasMore = page.hasMore,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ifLatestSourceArticleRequest(token) { state ->
                    state.withUnifiedNewsSourceArticlesFailure("来源文章加载失败，请稍后重试")
                }
            }
        }
    }

    private fun parseRemoteNewsSourceRouteKey(value: String?): Long? =
        value?.removePrefix("remote_news_source:")?.takeIf { it != value }?.toLongOrNull()

    private fun beginDetailRequest(target: UnifiedNewsNavigationTarget): Long {
        detailLoadJob?.cancel()
        val token = detailRequestToken + 1
        detailRequestToken = token
        _state.update { it.withUnifiedNewsDetailRequestStarted(target) }
        return token
    }

    private fun ifLatestDetailRequest(token: Long, transform: (UnifiedNewsState) -> UnifiedNewsState) {
        if (token == detailRequestToken) _state.update(transform)
    }

    private fun ifLatestSourceArticleRequest(token: Long, transform: (UnifiedNewsState) -> UnifiedNewsState) {
        synchronized(sourceArticleRequestLock) {
            if (token == sourceArticleRequestToken.get()) _state.update(transform)
        }
    }

    private fun invalidateSourceArticleRequest() {
        synchronized(sourceArticleRequestLock) {
            sourceArticleRequestToken.incrementAndGet()
            _state.update { it.withUnifiedNewsSourceArticleRequestInvalidated() }
        }
    }

    private fun beginSourceArticleRequest(sourceId: Long, append: Boolean = false): Long {
        synchronized(sourceArticleRequestLock) {
            val token = sourceArticleRequestToken.incrementAndGet()
            _state.update { it.withUnifiedNewsSourceArticlesLoading(sourceId, append) }
            return token
        }
    }

    private fun remoteConfigOrSetError(token: Long, remoteSourceId: Long? = null): com.dailysatori.service.remotenews.RemoteNewsConfigValues? {
        val source = remoteSourceId?.let { remoteNewsSourceRepo.getById(remoteSourceId) }
        if (remoteSourceId != null && source == null) {
            ifLatestDetailRequest(token) { it.copy(error = "远程新闻源不存在或已删除", isLoading = false) }
            return null
        }
        val baseUrl = source?.base_url ?: settingRepo.get(SettingKeys.remoteNewsBaseUrl)
        val apiToken = source?.api_token ?: settingRepo.get(SettingKeys.remoteNewsApiToken)
        return when (val config = remoteNewsService.configOrFailure(baseUrl, apiToken)) {
        is RemoteNewsResult.Success -> config.value
        is RemoteNewsResult.Failure -> {
            ifLatestDetailRequest(token) { it.copy(error = config.message, isLoading = false) }
            null
        }
    }
    }

    private companion object {
        const val SOURCE_ARTICLE_PAGE_SIZE = 30L
        const val REMOTE_ARTICLE_RECOVERY_LIMIT = 50
    }

}

/** The cited article cannot be read: no local copy, gone from the feed, or its source is unusable. */
internal class RemoteArticleContentUnavailable(message: String) : Exception(message)

internal const val REMOTE_ARTICLE_LOCAL_MISSING = "本地未保存该文章，且已无法确定它的订阅来源，暂不能打开。"
internal const val REMOTE_ARTICLE_NOT_FOUND = "本地未保存该文章，当前订阅中也没有找到，请刷新远程来源后重试。"
internal const val REMOTE_ARTICLE_SOURCE_UNAVAILABLE = "远程新闻源不可用，请检查远程新闻设置。"

/** RSS ids are hashed and change across protocols, so the article link is the fallback identity. */
internal fun remoteArticleFromFeed(articles: List<RemoteArticle>, id: Long, url: String?): RemoteArticle? =
    articles.firstOrNull { it.id == id }
        ?: url?.trim()?.takeIf { it.isNotBlank() }?.let { link -> articles.firstOrNull { it.url == link } }
