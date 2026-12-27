package com.dailysatori.ui.feature.article

import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticTrace
import com.dailysatori.service.diagnostics.PerformancePoint
import com.dailysatori.service.diagnostics.PerformanceSpan
import com.dailysatori.service.externalfavorites.ExternalFavoriteAiOrganizer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.core.task.ArticlePostProcessingScheduler
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.TagRepository
import com.dailysatori.service.articleai.manualProcessable
import com.dailysatori.data.repository.hasUsableBody
import com.dailysatori.service.parser.ArticleBodyRefetch
import com.dailysatori.service.parser.ArticleBodyRefetchMode
import com.dailysatori.service.parser.ArticleBodyRefetchResult
import com.dailysatori.service.parser.WebpageParserService
import com.dailysatori.shared.db.Article
import com.dailysatori.shared.db.Tag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import com.dailysatori.service.ai.AiHttpFailure
import com.dailysatori.service.ai.AiQueueWaitTimeout
import com.dailysatori.service.parser.ArticleAiConfigurationMissingException
import com.dailysatori.service.parser.ArticleAiProcessingException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ArticleDetailState(
    val article: Article? = null,
    val tags: List<Tag> = emptyList(),
    val sourceNames: List<String> = emptyList(),
    val isLoading: Boolean = false,
    val initialLoadCompleted: Boolean = false,
    val selectedTabIndex: Int = 0,
    val isRefreshing: Boolean = false,
    val processingStatus: String = "",
    val processingStage: String = "",
    val processingProgress: String = "",
    val refreshError: String? = null,
    val githubFavoriteText: String? = null,
    val retryGitHubBodyOnly: Boolean = false,
    /** Only a link/discussion metadata record: the original page was never fetched (or gave no body). */
    val needsBodyFetch: Boolean = false,
    val isFetchingBody: Boolean = false,
    val bodyFetchMessage: String? = null,
    val bodyFetchError: String? = null,
) {
    val isGitHubFavorite: Boolean get() = githubFavoriteText != null
}

/** A refresh only counts when the page produced a complete body; a preview is reported, not silently reused. */
internal fun refreshedRemoteArticleBody(content: String?): com.dailysatori.service.articleai.ArticleBody {
    val body = com.dailysatori.service.articleai.analyzeArticleBody(content)
    if (body.kind != com.dailysatori.service.articleai.ArticleBodyKind.BODY) {
        throw com.dailysatori.service.parser.ArticleBodyMissingException(
            "重新抓取未取得完整正文（只拿到来源预览或错误页）；已保留现有内容，可用「AI 处理」处理已保存的正文或预览",
        )
    }
    return body
}

class ArticleDetailViewModel(
    private val articleId: Long,
    private val articleRepo: ArticleRepository,
    private val tagRepo: TagRepository,
    private val postProcessingScheduler: ArticlePostProcessingScheduler,
    private val webpageParserService: WebpageParserService,
    private val articleAi: com.dailysatori.data.repository.ArticleAiRepository,
    private val articleAiQueue: com.dailysatori.service.articleai.ArticleAiQueue,
    private val externalFavoriteOrganizer: ExternalFavoriteAiOrganizer,
    initialTrace: DiagnosticTrace? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(ArticleDetailState())
    val state: StateFlow<ArticleDetailState> = _state.asStateFlow()

    init {
        loadArticle(initialTrace, loadMissingReadme = true)
        viewModelScope.launch(Dispatchers.IO) {
            tagRepo.getByArticle(articleId).collect { tags ->
                _state.update { it.copy(tags = tags) }
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            var contentRevision = 0L
            webpageParserService.processingStates.map { it[articleId] }.distinctUntilChanged().collect { state ->
                state?.let { processing ->
                    val statusText = articleProcessingMessage(processing.status, processing.progress).orEmpty()
                    _state.update {
                        it.copy(
                            isRefreshing = isArticleProcessing(processing.status),
                            processingStatus = statusText,
                            processingStage = processing.status,
                            processingProgress = processing.progress,
                        )
                    }
                    if (shouldReloadArticleAfterProcessingState(processing.status, processing.progress) ||
                        contentRevision != processing.contentRevision) {
                        contentRevision = processing.contentRevision
                        loadArticle()
                    }
                }
            }
        }
    }

    private fun loadArticle(trace: DiagnosticTrace? = null, loadMissingReadme: Boolean = false) {
        val timing = PerformanceSpan(PerformancePoint.ARTICLE_DETAIL_LOAD, trace = trace ?: DiagnosticTrace(DiagnosticLog.newId()))
        viewModelScope.launch(Dispatchers.IO + DiagnosticLog.traceContext(timing.trace)) {
            _state.update { it.copy(isLoading = true) }
            val (article, sourceNames) = timing.measure {
                articleRepo.getById(articleId) to articleRepo.getSourceNames(articleId)
            }
            val processing = webpageParserService.processingStates.value[articleId]
            val stage = processing?.status ?: article?.status.orEmpty()
            val progress = processing?.progress.orEmpty()
            val githubFavoriteText = article?.let { externalFavoriteOrganizer.gitHubFavoriteText(articleId) }
            _state.update {
                it.copy(
                    article = article,
                    sourceNames = sourceNames,
                    isLoading = false,
                    initialLoadCompleted = true,
                    isRefreshing = isArticleProcessing(stage),
                    processingStatus = articleProcessingMessage(stage, progress).orEmpty(),
                    processingStage = stage,
                    processingProgress = progress,
                    githubFavoriteText = githubFavoriteText,
                    needsBodyFetch = article?.needsBodyFetch() == true,
                )
            }
            if (loadMissingReadme && githubFavoriteText != null &&
                externalFavoriteOrganizer.loadMissingGitHubReadme(articleId)) {
                val updated = articleRepo.getById(articleId)
                _state.update {
                    if (it.article == article && !it.isRefreshing) {
                        it.copy(article = updated, needsBodyFetch = updated?.needsBodyFetch() == true)
                    } else it
                }
            }
        }
    }

    /**
     * Explicit local "fetch the full text from the original page" for a record that only has a link or
     * discussion metadata. Local save only: no AI/cloud work, no title/status rewrite, and a failure
     * keeps the existing content.
     */
    fun fetchFullTextFromOriginal() = refetchBody(ArticleBodyRefetchMode.FillMissing)

    /** Explicit recovery when a body may only contain the opening of the page. */
    fun refetchBodyFromOriginal() = refetchBody(ArticleBodyRefetchMode.RefreshExisting)

    private fun refetchBody(mode: ArticleBodyRefetchMode) {
        if (manualProcessing?.isActive == true || _state.value.isFetchingBody || _state.value.isRefreshing) return
        if (state.value.isGitHubFavorite) {
            manualProcessing = refreshArticleWithMessage("正在获取项目资料", failureKey = "fetch_failed", githubBodyOnly = true) {
                refreshGitHubArticle(includeAi = false)
            }
            return
        }
        _state.update {
            it.copy(
                isFetchingBody = true, bodyFetchError = null,
                bodyFetchMessage = if (mode == ArticleBodyRefetchMode.FillMissing) "正在从原网页补抓正文…"
                else "正在从原网页重新获取正文…",
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = try {
                withTimeout(BODY_REFETCH_TIMEOUT_MS) {
                    ArticleBodyRefetch(articleRepo).fetch(articleId, mode) { url ->
                        // One existing extraction only; the static section pass reuses its HTML locally.
                        val extracted = webpageParserService.extractContent(url)
                        com.dailysatori.service.parser.pageBodyCandidates(extracted, url) { html, base ->
                            com.dailysatori.service.parser.staticArticleBodyCandidate(html, base)
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                ArticleBodyRefetchResult.Failed("获取正文超时；已保留原有内容，可用「打开原网页」查看")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ArticleBodyRefetchResult.Failed(
                    "获取正文失败：" + (error.message?.take(120) ?: "网络或渲染受限") + "；已保留原有内容",
                )
            }
            _state.update {
                it.copy(
                    isFetchingBody = false,
                    bodyFetchMessage = when (result) {
                        is ArticleBodyRefetchResult.Fetched -> "已保存网页提取到的正文"
                        ArticleBodyRefetchResult.AlreadyHasBody -> "这篇文章已有可用正文"
                        is ArticleBodyRefetchResult.KeptExisting -> result.reason
                        is ArticleBodyRefetchResult.Failed -> null
                    },
                    bodyFetchError = (result as? ArticleBodyRefetchResult.Failed)?.reason,
                )
            }
            // Every outcome may have changed the row (another writer) or its readability.
            loadArticle()
        }
    }

    fun dismissBodyFetchMessage() {
        _state.update { it.copy(bodyFetchMessage = null, bodyFetchError = null) }
    }

    /** Same persisted-field decision the refetch service uses; display fallbacks are not evidence. */
    private fun Article.needsBodyFetch(): Boolean =
        !hasUsableBody() && url?.trim()?.startsWith("http") == true

    fun selectTab(index: Int) {
        _state.update { it.copy(selectedTabIndex = index) }
    }

    fun toggleFavorite() {
        viewModelScope.launch(Dispatchers.IO) {
            articleRepo.toggleFavorite(articleId)
            loadArticle()
            val article = articleRepo.getById(articleId)
            if (article != null && article.is_favorite == 1L) {
                postProcessingScheduler.enqueueMemoryExtraction(articleId)
            }
        }
    }

    fun deleteArticle() {
        viewModelScope.launch(Dispatchers.IO) {
            articleRepo.delete(articleId)
        }
    }

    fun refreshArticle(owner: DiagnosticTrace? = null) {
        if (manualProcessing?.isActive == true || state.value.isRefreshing || state.value.isFetchingBody) return
        manualProcessing = refreshArticleWithMessage("正在打开网页...", owner, failureKey = "fetch_failed") {
            val article = articleRepo.getById(articleId)
            when {
                article?.source_type == "remote_news" -> refreshRemoteOriginal(article)
                externalFavoriteOrganizer.gitHubFavoriteText(articleId) != null -> refreshGitHubArticle()
                else -> webpageParserService.refreshArticle(articleId)
            }
        }
    }

    private suspend fun refreshGitHubArticle(includeAi: Boolean = true) {
        _state.update { it.copy(processingProgress = "Fetching GitHub README", bodyFetchMessage = null, bodyFetchError = null) }
        check(externalFavoriteOrganizer.refreshGitHubArticle(articleId, includeAi) {
            val article = articleRepo.getById(articleId)
            _state.update { it.copy(article = article, processingStage = "aiProcessing",
                processingProgress = "Generating GitHub overview") }
        }) { "GitHub 收藏关联已移除" }
    }

    private suspend fun refreshRemoteOriginal(article: Article) {
        val url = article.url ?: error("文章没有来源链接")
        val fetched = webpageParserService.extractContent(url)
        val body = refreshedRemoteArticleBody(fetched.content)
        val updated = articleAi.transaction {
            val current = articleRepo.getById(articleId) ?: return@transaction null
            if (articleAi.originalVersion(current) != articleAi.originalVersion(article)) return@transaction null
            articleRepo.updateOriginalMarkdownContent(articleId, "## 原文\n\n${body.markdown}")
            articleRepo.getById(articleId)?.also {
                articleAi.record(it, com.dailysatori.service.remotenews.RemoteArticle(articleId, content = body.markdown))
            }
        } ?: throw IllegalStateException("处理期间原文已更新，请重新刷新")
        if (!articleAi.input(updated).manualProcessable())
            throw com.dailysatori.service.parser.ArticleBodyMissingException("重新抓取未取得可用正文；已保留现有内容")
        // The source was fetched again, so rerun AI even when the body text matches the last version.
        articleAiQueue.manual(articleId, redo = true)
    }

    private var manualProcessing: Job? = null

    fun processWithExistingBody(retranslate: Boolean = false) {
        if (manualProcessing?.isActive == true || state.value.isRefreshing) return
        manualProcessing = refreshArticleWithMessage("正在用已保存的正文进行 AI 处理...",
            failureKey = if (retranslate) "retranslation_failed" else "retry_saved_reading") {
            val article = articleRepo.getById(articleId) ?: error("文章已删除")
            when {
                article.source_type == "remote_news" -> processStoredBody("文章没有可处理的正文或来源预览")
                externalFavoriteOrganizer.gitHubFavoriteText(articleId) != null -> {
                    if (!retranslate) refreshGitHubArticle()
                }
                else -> webpageParserService.reprocessArticle(articleId, retranslate)
            }
        }
    }

    private suspend fun processStoredBody(noTextMessage: String) {
        val article = articleRepo.getById(articleId) ?: error("文章已删除")
        if (!articleAi.input(article).manualProcessable())
            throw com.dailysatori.service.parser.ArticleBodyMissingException(noTextMessage)
        articleAiQueue.manual(articleId)
    }

    private fun refreshArticleWithMessage(
        initialStatus: String,
        owner: DiagnosticTrace? = null,
        failureKey: String,
        githubBodyOnly: Boolean = false,
        refresh: suspend () -> Unit,
    ): Job = viewModelScope.launch(owner?.let { Dispatchers.IO + DiagnosticLog.traceContext(it) } ?: Dispatchers.IO) {
        _state.update {
            it.copy(
                isRefreshing = true,
                processingStatus = initialStatus,
                processingStage = "pending",
                processingProgress = "",
                refreshError = null,
                retryGitHubBodyOnly = githubBodyOnly,
            )
        }
        var errorKey: String? = null
        try {
            refresh()
        } catch (error: Exception) {
            if (error is CancellationException && error !is TimeoutCancellationException) throw error
            val fallback = if (_state.value.processingProgress == "Generating GitHub overview")
                "retry_saved_reading" else failureKey
            errorKey = articleDetailFailureKey(error, fallback)
        }
        val article = articleRepo.getById(articleId)
        _state.update {
            val githubFetched = it.isGitHubFavorite && it.processingProgress in
                setOf("Fetching GitHub README", "Generating GitHub overview")
            it.copy(isRefreshing = false, article = article,
                needsBodyFetch = if (githubFetched) article?.needsBodyFetch() == true else it.needsBodyFetch,
                refreshError = errorKey ?: failureKey.takeIf { article?.status == "error" && !githubFetched })
        }
    }
}

internal fun articleDetailFailureKey(error: Exception, fallback: String): String = when (error) {
    is ArticleAiConfigurationMissingException -> "paused_configuration"
    is AiQueueWaitTimeout -> "reading_busy"
    is AiHttpFailure -> when (error.status) {
        401, 403 -> "paused_auth"
        402 -> "paused_billing"
        429 -> "paused_rate"
        else -> if (fallback == "fetch_failed") "retry_saved_reading" else fallback
    }
    is ArticleAiProcessingException -> when {
        fallback == "retranslation_failed" -> fallback
        error.summaryFailed && !error.translationFailed -> "retry_saved_summary"
        error.translationFailed && !error.summaryFailed -> "retry_saved_translation"
        else -> "retry_saved_reading"
    }
    else -> fallback
}

/** Bounded like other page fetches; cancellation stops the WebView load. */
private const val BODY_REFETCH_TIMEOUT_MS = 180_000L
