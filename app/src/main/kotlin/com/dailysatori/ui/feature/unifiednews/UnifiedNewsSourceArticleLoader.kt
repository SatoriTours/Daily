package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.data.repository.ArticleAiListPreview
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.articleOriginalMarkdown
import com.dailysatori.core.diagnostics.SafeAndroidLog
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.articleai.ArticleLanguage
import com.dailysatori.service.articleai.analyzeArticleBody
import com.dailysatori.service.articleai.cleanNewsExcerpt
import com.dailysatori.shared.db.Article
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One page of a remote subscription exactly as it is stored locally. */
data class UnifiedNewsSourceArticlePage(
    val articles: List<RemoteArticle>,
    val hasMore: Boolean,
    val missingSource: Boolean,
    val previewReadFailed: Boolean = false,
)

/**
 * Observes the visible window of a subscription using only local rows.
 * The initial emission also serves as the result of selecting, refreshing, or paging the source.
 */
class UnifiedNewsSourceArticleLoader(
    private val sourceRepo: RemoteNewsSourceRepository,
    private val syncRepo: RemoteArticleSyncRepository,
    private val articleAi: ArticleAiRepository? = null,
) {
    internal fun readFirstLocalPage(sourceId: Long): UnifiedNewsSourceArticlePage? = try {
        val rows = syncRepo.getArticlesBySource(sourceId, SOURCE_ARTICLE_PAGE_SIZE + 1, offset = 0)
        UnifiedNewsSourceArticlePage(
            articles = rows.take(SOURCE_ARTICLE_PAGE_SIZE.toInt()).map { it.toRemoteArticleForDisplay(null) },
            hasMore = rows.size > SOURCE_ARTICLE_PAGE_SIZE,
            missingSource = false,
        )
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        SafeAndroidLog.w("UnifiedNews", "Remote tab local preload failed", error)
        null
    }

    fun observe(sourceId: Long, limit: Long, cached: List<RemoteArticle> = emptyList()): Flow<UnifiedNewsSourceArticlePage> = flow {
        val source = sourceRepo.getById(sourceId)
        if (source == null || source.removed_at != 0L) {
            emit(UnifiedNewsSourceArticlePage(articles = emptyList(), hasMore = false, missingSource = true))
            return@flow
        }
        emitAll(observeDisplay(sourceId, limit, cached).distinctUntilChanged())
    }

    private data class LocalWindow(val articles: List<Article>, val hasMore: Boolean)
    private data class PreviewRead(val articles: List<Article>, val previews: Map<Long, ArticleAiListPreview>?)
    private data class DisplayedRow(
        val row: Article,
        val preview: ArticleAiListPreview?,
        val resolved: Boolean,
        val display: RemoteArticle,
    )

    private fun observeDisplay(sourceId: Long, limit: Long, cached: List<RemoteArticle>) = channelFlow {
        val window = MutableStateFlow<LocalWindow?>(null)
        launch {
            syncRepo.observeArticlesBySource(sourceId, limit + 1).collect { stored ->
                window.value = LocalWindow(stored.take(limit.toInt()), stored.size > limit)
            }
        }
        val rows = window.filterNotNull()
        val cachedById = cached.associateBy { it.id }
        var displayed = emptyMap<Long, DisplayedRow>()
        combine(rows, observePreviews(rows)) { local, read ->
            val current = read?.takeIf { it.articles == local.articles }
            val previews = current?.previews
            displayed = local.articles.associate { row ->
                currentCoroutineContext().ensureActive()
                val old = displayed[row.id]
                row.id to displayRow(row, previews, old, old?.display ?: cachedById[row.id])
            }
            UnifiedNewsSourceArticlePage(
                displayed.values.map { it.display }, local.hasMore, missingSource = false,
                previewReadFailed = current != null && previews == null,
            )
        }.collect { send(it) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observePreviews(windows: Flow<LocalWindow>): Flow<PreviewRead?> =
        windows.map { it.articles }.distinctUntilChanged().flatMapLatest { articles ->
            (articleAi?.observeListPreviews(articles) ?: flowOf(emptyMap()))
                .map<Map<Long, ArticleAiListPreview>, PreviewRead?> { PreviewRead(articles, it) }
                .catch { failure ->
                    if (failure is CancellationException || failure !is Exception) throw failure
                    emit(PreviewRead(articles, previews = null))
                }
        }.onStart { emit(null) }

    private fun displayRow(
        row: Article,
        previews: Map<Long, ArticleAiListPreview>?,
        previous: DisplayedRow?,
        cached: RemoteArticle?,
    ): DisplayedRow {
        val preview = previews?.get(row.id)
        if (previous?.row == row && (previews == null || previous.resolved && previous.preview == preview)) return previous
        val local = row.toRemoteArticleForDisplay(preview)
        val display = if (previews == null && cached != null &&
            cached.content == local.content && cached.originalListText == local.originalListText
        ) local.copy(title = cached.title, summary = cached.summary) else local
        return DisplayedRow(row, preview, previews != null, display)
    }
}

internal suspend fun observeSelectedRemoteArticles(
    state: MutableStateFlow<UnifiedNewsState>,
    loader: UnifiedNewsSourceArticleLoader,
) = coroutineScope {
    var reading: Job? = null
    state.map { it.remoteSourceArticleRequest() }.distinctUntilChanged().collect { request ->
        reading?.cancel()
        reading = request?.let { launch { readSelectedRemoteArticles(state, loader, it) } }
    }
}

private suspend fun readSelectedRemoteArticles(
    state: MutableStateFlow<UnifiedNewsState>,
    loader: UnifiedNewsSourceArticleLoader,
    request: RemoteSourceArticleRequest,
) {
    val cached = state.value.sourceArticlesBySourceId[request.sourceId].orEmpty()
    loader.observe(request.sourceId, request.limit, cached)
        .catch { failure ->
            if (failure is CancellationException || failure !is Exception) throw failure
            state.update { current ->
                if (current.remoteSourceArticleRequest() == request)
                    current.withUnifiedNewsSourceArticlesFailure("来源文章加载失败，请稍后重试")
                else current
            }
        }.collect { page ->
            state.update { current ->
                when {
                    current.remoteSourceArticleRequest() != request -> current
                    page.missingSource -> current.withUnifiedNewsSourceArticlesFailure("远程新闻源不存在或已删除")
                    else -> current.withUnifiedNewsSourceArticlesLoaded(
                        request.sourceId, page.articles, page.hasMore, page.previewReadFailed,
                    )
                }
            }
        }
}

internal fun Article.toRemoteArticleForDisplay(ai: ArticleAiListPreview?): RemoteArticle {
    val sourceContent = articleOriginalMarkdown(original_markdown_content, ai_markdown_content, source_type == "remote_news")
    val sourceIntro = cleanNewsExcerpt(ai_content?.take(4_000), title)
    val translatedPreview = ai?.translation?.take(4_000)
    val intro = ai?.excerptTranslation ?: ai?.summary ?: sourceIntro?.takeUnless {
        translatedPreview != null && analyzeArticleBody(it).language == ArticleLanguage.FOREIGN
    } ?: translatedPreview
    return RemoteArticle(
        id = id,
        title = ai?.translatedTitle ?: ai_title ?: title,
        url = url,
        summary = intro ?: cleanNewsExcerpt(sourceContent?.take(4_000), title),
        content = sourceContent,
        coverUrl = cover_image_url,
        publishedAt = pub_date?.let { kotlinx.datetime.Instant.fromEpochMilliseconds(it).toString() },
        createdAt = kotlinx.datetime.Instant.fromEpochMilliseconds(created_at).toString(),
        originalListText = listOfNotNull(title, ai_content).joinToString("\n"),
    )
}
