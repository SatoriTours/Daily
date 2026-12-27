package com.dailysatori.ui.feature.article

import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.core.diagnostics.LocalUiVisit
import com.dailysatori.core.service.ClipboardMonitorService
import com.dailysatori.ui.component.appbar.PageAction

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilterChip
import androidx.compose.ui.Alignment
import com.dailysatori.service.articleai.analyzeArticleBody
import com.dailysatori.service.externalfavorites.githubProjectName
import com.dailysatori.service.externalfavorites.githubOverviewExcerpt
import com.dailysatori.service.externalfavorites.githubProjectFeatures
import com.dailysatori.service.externalfavorites.githubProjectPreviews
import com.dailysatori.service.externalfavorites.githubProjectReadmeUrl
import com.dailysatori.service.externalfavorites.githubProjectReadableOriginal
import com.dailysatori.service.externalfavorites.githubSummaryIsImported
import com.dailysatori.service.externalfavorites.isGitHubImportMarkdown
import com.dailysatori.service.externalfavorites.legacyGitHubFavorite
import com.dailysatori.service.ideatopic.articleIdeaCaptureInput
import com.dailysatori.ui.feature.ideatopic.IdeaTopicCaptureSheet
import com.dailysatori.ui.feature.myspace.MarkNewsReadMenuItem
import com.dailysatori.ui.feature.myspace.markNewsReadAction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.SubcomposeAsyncImage
import com.dailysatori.core.diagnostics.performanceImageModel
import coil3.request.ImageRequest
import com.dailysatori.data.repository.reusableOriginalBody
import com.dailysatori.ui.component.card.articleDisplayTitle
import com.dailysatori.core.util.TimeUtils
import com.dailysatori.shared.db.Article
import com.dailysatori.ui.feature.myspace.toReadNewsArticle
import com.dailysatori.ui.component.dialog.ConfirmDialog
import com.dailysatori.ui.component.indicator.EmptyState
import com.dailysatori.ui.component.indicator.LoadingIndicator
import com.dailysatori.ui.component.news.ArticleReaderBody
import com.dailysatori.ui.component.scaffold.AppScaffold
import com.dailysatori.ui.theme.*
import com.dailysatori.service.parser.articleTranslationMarkdown
import com.dailysatori.service.parser.tidyArticleTranslation
import com.dailysatori.service.i18n.I18nService
import org.koin.compose.koinInject
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import java.io.File

@Composable
fun ArticleDetailScreen(
    articleId: Long,
    onBack: () -> Unit = {},
    onTopic: ((String) -> Unit)? = null,
    onRecoverArticleAi: ((String) -> Unit)? = null,
) {
    val visit = LocalUiVisit.current
    val viewModel: ArticleDetailViewModel = koinViewModel { parametersOf(articleId, visit?.trace) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    val detailContext = LocalContext.current
    var showOriginalSheet by remember { mutableStateOf(false) }
    var showCaptureSheet by remember { mutableStateOf(false) }
    var showRefreshConfirm by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var coverHeightDp by remember { mutableIntStateOf(articleCoverMaxHeightDp) }
    val isRemote = state.article?.source_type == "remote_news"
    val aiViewModel: ArticleAiReaderViewModel? = if (isRemote) koinViewModel(key = "ai-reader:$articleId") {
        parametersOf(articleId)
    } else null
    val ai = aiViewModel?.view?.collectAsStateWithLifecycle()?.value
    val failureKey = state.refreshError
    val remoteBusy = ai?.jobState in setOf("queued", "running")
    val translation = if (isRemote) ai?.translation else state.article?.let { localReaderTranslation(it, state.isGitHubFavorite) }
    val hasOriginal = state.article?.reusableOriginalBody()?.isNotBlank() == true
    val canProcess = !state.isRefreshing && when {
        isRemote -> ai != null
        state.isGitHubFavorite -> githubProjectName(state.article?.url) != null
        else -> state.article?.let(::canProcessLocalArticle) == true
    }
    val openOriginal = { showOriginalSheet = true }
    val remoteTranslate = remoteTranslationAction(ai, aiViewModel, onRecoverArticleAi)
    val processSavedBody: () -> Unit = {
        if (isRemote) remoteTranslate() else viewModel.processWithExistingBody()
    }
    val remoteRedo = remoteTranslationAction(ai, aiViewModel, onRecoverArticleAi, forceRedo = true)
    val retranslate: (() -> Unit)? = if (isRemote) remoteRedo.takeIf { ai?.hasCompleteTranslationForAction() == true }
    else if (!state.isGitHubFavorite && hasOriginal && translation != null) ({
        viewModel.processWithExistingBody(retranslate = true)
    }) else null

    AppScaffold(
        title = "",
        onBack = onBack,
        pageActions = ArticleDetailActions(state, onRefetchBody = viewModel::refetchBodyFromOriginal,
            onFavoriteClick = viewModel::toggleFavorite, canProcess = canProcess,
            onSmartReadClick = processSavedBody,
            onOriginalClick = openOriginal,
            onRetranslate = retranslate,
            onCaptureIdeaClick = { showCaptureSheet = true },
            busy = state.isRefreshing || remoteBusy || !ai?.blocked.isNullOrEmpty(),
            onRefreshClick = { showRefreshConfirm = true }, onDeleteClick = { showDeleteConfirm = true }),
    ) { modifier ->
        val article = state.article
        Column(modifier = modifier.fillMaxSize()) {
        if (state.needsBodyFetch && article != null &&
            (!state.isGitHubFavorite || (!state.isRefreshing && state.refreshError == null))) {
            ArticleBodyRefetchCard(
                state = state,
                onFetch = viewModel::fetchFullTextFromOriginal,
                onDismissMessage = viewModel::dismissBodyFetchMessage,
                onOpenOriginal = { openArticleUrl(detailContext, article.url) },
            )
        } else if (state.bodyFetchMessage != null || state.bodyFetchError != null) {
            // Feedback for the explicit "re-get body" action must be visible even when a body exists.
            ArticleBodyFetchMessageRow(state, viewModel::dismissBodyFetchMessage)
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
        if (isRemote && article != null) {
            if (ai == null) LoadingIndicator(Modifier.fillMaxSize())
            else ArticleAiReader(
                ai, articleMagazineTitle(article),
                articleDetailPageContent(
                    page = if (ai.kind == com.dailysatori.service.articleai.ArticleBodyKind.SOURCE_SUMMARY) 0 else 1,
                    summary = article.ai_content, original = article.ai_markdown_content,
                    storedOriginal = article.original_markdown_content, isRemoteSnapshot = true,
                    originalImageUrls = listOfNotNull(article.cover_image_url),
                ), Modifier.fillMaxSize().performanceContent(),
                failureKey = failureKey,
                onRetry = if (failureKey != null) {
                    savedReadingRetry(failureKey, processSavedBody.takeIf { canProcess },
                        retranslate.takeIf { !state.isRefreshing && !remoteBusy && ai.blocked.isEmpty() })
                } else processSavedBody.takeIf { !state.isRefreshing && ai.jobState == "failed" },
                onRecover = onRecoverArticleAi,
            )
        } else ArticleDetailContent(
            state = state,
            coverHeightDp = coverHeightDp,
            onCoverHeightChange = { coverHeightDp = it },
            density = density,
            onProcess = processSavedBody.takeIf { canProcess },
            onRetranslate = retranslate.takeIf { !state.isRefreshing },
            onGitHubRefresh = {
                if (state.retryGitHubBodyOnly) viewModel.refetchBodyFromOriginal() else viewModel.refreshArticle()
            },
            onOriginal = openOriginal,
            modifier = Modifier.fillMaxSize().performanceContent(when {
                article != null -> PerformanceResult.OK
                state.initialLoadCompleted && !state.isLoading && !state.isRefreshing -> PerformanceResult.EMPTY
                else -> null
            }),
        )
        }
        }
    }
    ArticleDetailDialogs(
        isRemote = isRemote,
        showRefreshConfirm = showRefreshConfirm,
        showDeleteConfirm = showDeleteConfirm,
        onRefreshDismiss = { showRefreshConfirm = false },
        onDeleteDismiss = { showDeleteConfirm = false },
        onRefreshConfirm = { viewModel.refreshArticle(visit?.trace) },
        onDeleteConfirm = {
            viewModel.deleteArticle()
            onBack()
        },
    )

    if (showOriginalSheet) {
        state.article?.let { article ->
            ArticleOriginalBottomSheet(article, state.sourceNames, ai?.original, if (isRemote) ai?.sheetTranslation() else translation,
                ai?.hasPartialTranslation() == true, state.isGitHubFavorite, onDismiss = { showOriginalSheet = false })
        }
    }
    if (showCaptureSheet) {
        state.article?.let { article ->
            val input = remember(article, ai) {
                articleIdeaCaptureInput(
                    articleId = article.id,
                    title = articleMagazineTitle(article),
                    originalContent = ai?.original ?: article.reusableOriginalBody() ?: article.ai_content.orEmpty(),
                    summary = ai?.summary ?: article.ai_content,
                    url = article.url,
                    createdAt = article.pub_date ?: article.created_at,
                )
            }
            IdeaTopicCaptureSheet(
                source = input.source,
                initialContent = input.content,
                onCaptured = { topicId ->
                    showCaptureSheet = false
                    onTopic?.invoke(topicId)
                },
                onDismiss = { showCaptureSheet = false },
            )
        }
    }
}

@Composable
private fun ArticleDetailDialogs(
    isRemote: Boolean,
    showRefreshConfirm: Boolean,
    showDeleteConfirm: Boolean,
    onRefreshDismiss: () -> Unit,
    onDeleteDismiss: () -> Unit,
    onRefreshConfirm: () -> Unit,
    onDeleteConfirm: () -> Unit,
) {
    if (showRefreshConfirm) {
        ArticleRefreshConfirmDialog(
            isRemote = isRemote,
            onConfirm = {
                onRefreshDismiss()
                onRefreshConfirm()
            },
            onDismiss = onRefreshDismiss,
        )
    }

    if (showDeleteConfirm) {
        ArticleDeleteConfirmDialog(
            onConfirm = {
                onDeleteDismiss()
                onDeleteConfirm()
            },
            onDismiss = onDeleteDismiss,
        )
    }
}

@Composable
private fun ArticleDetailActions(
    state: ArticleDetailState,
    onFavoriteClick: () -> Unit,
    canProcess: Boolean,
    onSmartReadClick: () -> Unit,
    onOriginalClick: () -> Unit,
    onRetranslate: (() -> Unit)?,
    onCaptureIdeaClick: () -> Unit,
    busy: Boolean,
    onRefreshClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onRefetchBody: () -> Unit,
): List<PageAction> {
    val article = state.article ?: return emptyList()
    val i18n = koinInject<I18nService>()
    val reading = if (article.source_type == "remote_news") {
        PageAction(i18n.t("article_ai.translate"), alwaysVisible = true, enabled = canProcess, onClick = onSmartReadClick)
    } else {
        PageAction(i18n.t("article_ai.smart_reading"), SmartReadingIcon, iconSize = IconSize.l,
            alwaysVisible = true, enabled = canProcess, onClick = onSmartReadClick)
    }
    return listOf(reading,
        ArticleDetailOverflow(state, article, onFavoriteClick, onOriginalClick, onRetranslate, onCaptureIdeaClick,
            busy, onRefreshClick, onDeleteClick, onRefetchBody),
    )
}

@Composable
private fun ArticleDetailOverflow(
    state: ArticleDetailState,
    article: Article,
    onFavoriteClick: () -> Unit,
    onOriginalClick: () -> Unit,
    onRetranslate: (() -> Unit)?,
    onCaptureIdeaClick: () -> Unit,
    busy: Boolean,
    onRefreshClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onRefetchBody: () -> Unit,
): PageAction {
    val i18n = koinInject<I18nService>()
    val context = LocalContext.current
    val clipboardMonitor = koinInject<ClipboardMonitorService>()
    val markRead = markNewsReadAction(article.toReadNewsArticle(), reversible = true)
    val isFavorite = article.is_favorite == 1L
    return PageAction(i18n.t("article.more_actions"), MoreActionsIcon,
        alwaysVisible = true, menuContent = { dismiss ->
            ArticleOriginalMenuItem(dismiss, onOriginalClick)
            DropdownMenuItem(
                text = { Text(i18n.t(if (isFavorite) "article.unfavorite" else "article.favorite")) },
                leadingIcon = { Icon(if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null) },
                onClick = { dismiss(); onFavoriteClick() },
            )
            MarkNewsReadMenuItem(markRead, dismiss)
            ArticleCopyLinkMenuItem(article.url) { url ->
                dismiss()
                copyArticleUrl(context, url, i18n, clipboardMonitor)
            }
            DropdownMenuItem(
                text = { Text(i18n.t("article.capture_idea")) },
                leadingIcon = { Icon(Icons.Default.Lightbulb, contentDescription = null) },
                onClick = { dismiss(); onCaptureIdeaClick() },
            )
            if (onRetranslate != null) DropdownMenuItem(
                text = { Text(i18n.t("article.retranslate")) },
                leadingIcon = { Icon(Icons.Default.Translate, null) },
                enabled = !busy,
                onClick = { dismiss(); onRetranslate() },
            )
            DropdownMenuItem(
                text = { Text("重新从原网页获取正文") },
                leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                enabled = !busy && !state.isFetchingBody,
                onClick = { dismiss(); onRefetchBody() },
            )
            ArticleRefreshMenuItem(state) { dismiss(); onRefreshClick() }
            HorizontalDivider(Modifier.padding(horizontal = Spacing.m, vertical = Spacing.xs))
            ArticleDeleteMenuItem { dismiss(); onDeleteClick() }
        }) {}
}

@Composable
private fun ArticleRefreshMenuItem(state: ArticleDetailState, onRefreshClick: () -> Unit) {
    val i18n = koinInject<I18nService>()
    DropdownMenuItem(
        text = { Text(i18n.t("article.refresh_article")) },
        leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
        enabled = canManuallyRefreshArticle(state.isRefreshing, state.article?.status),
        onClick = onRefreshClick,
    )
}

@Composable
private fun ArticleCopyLinkMenuItem(url: String?, onCopyClick: (String) -> Unit) {
    val i18n = koinInject<I18nService>()
    DropdownMenuItem(
        text = { Text(i18n.t("article.copy_link")) },
        leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
        enabled = !url.isNullOrBlank(),
        onClick = { if (!url.isNullOrBlank()) onCopyClick(url) },
    )
}

@Composable
private fun ArticleDeleteMenuItem(onDeleteClick: () -> Unit) {
    val i18n = koinInject<I18nService>()
    DropdownMenuItem(
        text = { Text(i18n.t("article.delete_article"), color = MaterialTheme.colorScheme.error) },
        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        onClick = onDeleteClick,
    )
}

@Composable
private fun ArticleDetailContent(
    state: ArticleDetailState,
    coverHeightDp: Int,
    onCoverHeightChange: (Int) -> Unit,
    density: Density,
    onProcess: (() -> Unit)?,
    onRetranslate: (() -> Unit)?,
    onGitHubRefresh: () -> Unit,
    onOriginal: () -> Unit,
    modifier: Modifier,
) {
    when {
        state.isLoading && state.article == null -> LoadingIndicator(modifier = modifier)
        state.article == null && !state.isRefreshing -> EmptyState(
            modifier = modifier,
            icon = Icons.Default.Favorite,
            title = "文章未找到",
            subtitle = "该文章可能已被删除",
        )
        else -> ArticleDetailLoadedContent(
            state, coverHeightDp, onCoverHeightChange, density, onProcess, onRetranslate, onGitHubRefresh, onOriginal, modifier,
        )
    }
}

@Composable
internal fun ArticleDetailLoadedContent(
    state: ArticleDetailState,
    coverHeightDp: Int,
    onCoverHeightChange: (Int) -> Unit,
    density: Density,
    onProcess: (() -> Unit)?,
    onRetranslate: (() -> Unit)?,
    onGitHubRefresh: () -> Unit,
    onOriginal: () -> Unit,
    modifier: Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        val article = state.article ?: return@Column
        val errorKey = if (state.isGitHubFavorite) state.refreshError else
            articleDetailErrorKey(state.refreshError, article.status, state.isRefreshing,
                canProcessLocalArticle(article), localReaderTranslation(article) != null)
        errorKey?.let {
            val retry = when {
                state.isGitHubFavorite && it == "paused_configuration" -> null
                state.isGitHubFavorite && it != "retranslation_failed" -> onGitHubRefresh
                else -> savedReadingRetry(it, onProcess, onRetranslate)
            }
            ArticleRefreshError(it, retry)
        }
        val coverImage = (article.cover_image ?: article.cover_image_url).takeUnless { state.isGitHubFavorite }
        if (state.isRefreshing) ArticleProcessingStepper(state.processingStage, state.processingProgress)
        ArticleDetailPage(article, coverImage, coverHeightDp, onCoverHeightChange, density, state.githubFavoriteText, onOriginal)
    }
}

/**
 * The reason shown above the reader. A persisted configuration pause is a stable reason that survives a
 * restart, so it must not depend on the last refresh attempt.
 */
internal fun articleDetailErrorKey(
    refreshError: String?,
    status: String?,
    isRefreshing: Boolean,
    canProcessBody: Boolean,
    hasTranslation: Boolean,
): String? = refreshError ?: if (isRefreshing) null else when (status) {
    com.dailysatori.service.parser.ARTICLE_STATUS_PAUSED_CONFIGURATION ->
        com.dailysatori.service.parser.ARTICLE_STATUS_PAUSED_CONFIGURATION
    "error" -> when {
        canProcessBody -> "retry_saved_reading"
        hasTranslation -> "retranslation_failed"
        else -> "reading_failed"
    }
    else -> null
}

@Composable
internal fun ArticleRefreshError(key: String, onRetry: (() -> Unit)? = null, actionLabel: String = "retry") {
    val i18n = koinInject<I18nService>()
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.l, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Text(i18n.t("article_ai.$key"), modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (onRetry != null) TextButton(onClick = onRetry, modifier = Modifier.sizeIn(Height.touchTarget, Height.touchTarget)) {
            Text(i18n.t("article_ai.$actionLabel"))
        }
    }
}


@Composable
private fun ArticleDetailPage(
    article: Article,
    coverImage: String?,
    coverHeightDp: Int,
    onCoverHeightChange: (Int) -> Unit,
    density: Density,
    githubFavoriteText: String?,
    onOriginal: () -> Unit,
) {
    val hasCover = !coverImage.isNullOrBlank()
    val listState = rememberLazyListState()
    val nestedScrollConnection = rememberArticleCoverNestedScrollConnection(
        hasCover, coverHeightDp, onCoverHeightChange, listState, density,
    )
    Column(modifier = Modifier.fillMaxSize()) {
        if (hasCover && coverHeightDp > 0) {
            ArticleCoverImage(imagePath = coverImage.orEmpty(), modifier = Modifier.fillMaxWidth().height(coverHeightDp.dp))
        }
        val title = if (githubFavoriteText != null) githubProjectName(article.url) else null
        ArticleReadingTitle(title ?: articleMagazineTitle(article))
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().nestedScroll(nestedScrollConnection)) {
            item(key = "summary-content") {
                if (githubFavoriteText != null) GitHubProjectReading(article, githubFavoriteText, onOriginal)
                else ArticleDetailBody(article)
            }
        }
    }
}

@Composable
private fun ArticleDetailBody(article: Article) {
    val original = articleDetailPageContent(1, article.ai_content, article.ai_markdown_content,
        article.original_markdown_content, listOfNotNull(article.cover_image_url))
    val stored = article.reusableOriginalBody()
    val summary = article.ai_content.takeUnless { !stored.isNullOrBlank() && analyzeArticleBody(stored).isShort }
    val translation = remember(article) { localReaderTranslation(article)?.let { tidyArticleTranslation(it, articleMagazineTitle(article)) } }
    ArticleReadingContent(summary, translation ?: original, translated = translation != null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GitHubProjectReading(article: Article, importedText: String, onOriginal: () -> Unit) {
    val context = LocalContext.current
    val name = githubProjectName(article.url)
    val original = article.original_markdown_content
    val readmeUrl = remember(original, name) { githubProjectReadmeUrl(original, name) }
    val features = remember(original, importedText, article.ai_markdown_content) {
        githubProjectFeatures(original, importedText, article.ai_markdown_content)
    }
    val overview = remember(article, importedText, features) {
        article.ai_content?.takeUnless { githubSummaryIsImported(it, importedText, article.ai_markdown_content) }
            ?: githubOverviewExcerpt(importedText.ifBlank { legacyGitHubFavorite(article.ai_markdown_content)?.description.orEmpty() },
                original, name, shortIntro = features.isNotEmpty())
    }
    val translation = remember(article) {
        localReaderTranslation(article, isGitHubFavorite = true)?.let { tidyArticleTranslation(it, name ?: articleMagazineTitle(article)) }
    }
    val screenshots = remember(original) { githubProjectPreviews(original) }
    Column(Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        if (overview != null) ArticleReaderBody(overview, typography = MarkdownStyles.readingTypography(),
            padding = MarkdownStyles.summaryPadding())
        if (features.isNotEmpty()) GitHubFeatureLines(features)
        if (screenshots.isNotEmpty()) GitHubScreenshots(screenshots)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            TextButton(onClick = onOriginal) { Text("阅读原文") }
            if (name != null) TextButton(onClick = {
                openArticleUrl(context, readmeUrl ?: article.url)
            }) { Text(if (readmeUrl != null) "查看 README" else "GitHub 仓库") }
        }
        if (translation != null && translation.trim() != overview?.trim())
            ArticleReaderBody(translation, typography = MarkdownStyles.readingTypography(), padding = MarkdownStyles.translationPadding())
    }
}

@Composable
private fun GitHubFeatureLines(features: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        features.forEach { feature ->
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text("•", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                Text(feature, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun GitHubScreenshots(screenshots: List<String>) {
    val i18n = koinInject<I18nService>()
    var selected by remember(screenshots) { mutableIntStateOf(0) }
    SubcomposeAsyncImage(
        model = screenshots[selected],
        contentDescription = i18n.t("article.github_screenshot"),
        modifier = Modifier.fillMaxWidth().heightIn(max = articleCoverMaxHeightDp.dp),
        contentScale = ContentScale.Fit,
        loading = {},
        error = {},
    )
    if (screenshots.size > 1) {
        TextButton(onClick = { selected = (selected + 1) % screenshots.size }) {
            Text("${i18n.t("article.github_next_screenshot")} · ${selected + 1}/${screenshots.size}")
        }
    }
}

internal fun localReaderTranslation(article: Article, isGitHubFavorite: Boolean = false): String? =
    articleTranslationMarkdown(article.original_markdown_content, article.ai_markdown_content)
        ?.takeUnless {
            it == article.ai_content?.trim() || (isGitHubFavorite && isGitHubImportMarkdown(it))
        }

internal fun originalSheetText(article: Article, readerOriginal: String?, isGitHubFavorite: Boolean = false): String {
    if (readerOriginal != null) return readerOriginal
    if (article.source_type == "remote_news") {
        return storedRemoteOriginalText(article.original_markdown_content, article.title).orEmpty()
    }
    val original = articleDetailPageContent(page = 1, summary = article.ai_content,
        original = article.ai_markdown_content, storedOriginal = article.original_markdown_content,
        originalImageUrls = listOfNotNull(article.cover_image_url))
    if (!isGitHubFavorite) return original
    val legacy = legacyGitHubFavorite(article.ai_markdown_content)
    val source = article.original_markdown_content?.takeIf(String::isNotBlank) ?: legacy?.original ?: original
    return listOfNotNull(githubProjectReadableOriginal(source), legacy?.organized?.let { "## 旧整理\n\n$it" })
        .joinToString("\n\n")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArticleOriginalBottomSheet(
    article: Article,
    sourceNames: List<String>,
    readerOriginal: String?,
    translation: String?,
    partialTranslation: Boolean,
    isGitHubFavorite: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val i18n = koinInject<I18nService>()
    val clipboardMonitor = koinInject<ClipboardMonitorService>()
    val original = originalSheetText(article, readerOriginal, isGitHubFavorite)
    var showTranslation by remember(article.id) { mutableStateOf(false) }
    val readableTranslation = remember(translation, article) { translation?.let { tidyArticleTranslation(it, articleMagazineTitle(article)) } }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface, shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl)) {
        LazyColumn(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Spacing.l, vertical = Spacing.s)) {
            item {
                Text(
                    i18n.t(if (showTranslation && translation != null) "article_ai.translation_title" else "article_ai.original_title"),
                    style = MaterialTheme.typography.titleLarge.editorial(),
                )
                ArticleOriginalMetadata(sourceNames.joinToString(" · "), article.url,
                    articleMagazineMetaChips(article, i18n.t("article.published_on"), i18n.t("article.saved_on")))
                article.url?.takeIf { it.isNotBlank() }?.let { url ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                        TextButton(onClick = { copyArticleUrl(context, url, i18n, clipboardMonitor) }, modifier = Modifier.weight(1f)) {
                            Text(i18n.t("article.copy_link"))
                        }
                        TextButton(onClick = { openArticleUrl(context, url) }, modifier = Modifier.weight(1f)) {
                            Text(i18n.t("article.open_in_browser"))
                        }
                    }
                }
                if (translation != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                        FilterChip(selected = !showTranslation, onClick = { showTranslation = false },
                            label = { Text(i18n.t("article_ai.original_title")) })
                        FilterChip(selected = showTranslation, onClick = { showTranslation = true },
                            label = { Text(i18n.t("article_ai.translation_title")) })
                    }
                }
            }
            item {
                if (showTranslation && partialTranslation) ReadingNote("translate_excerpt_note")
                ArticleReaderBody(
                    content = if (showTranslation && readableTranslation != null) readableTranslation else original,
                    typography = MarkdownStyles.readingTypography(),
                    padding = if (showTranslation) MarkdownStyles.translationPadding() else MarkdownStyles.readingPadding(),
                )
            }
        }
    }
}

@Composable
internal fun ArticleOriginalMenuItem(dismiss: () -> Unit, onOriginalClick: () -> Unit) {
    val i18n = koinInject<I18nService>()
    DropdownMenuItem(
        text = { Text(i18n.t("article_ai.original")) },
        leadingIcon = { Icon(Icons.AutoMirrored.Filled.Article, contentDescription = null) },
        onClick = { dismiss(); onOriginalClick() },
    )
}

@Composable
private fun ArticleRefreshConfirmDialog(isRemote: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val i18n = koinInject<I18nService>()
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        iconContentColor = MaterialTheme.colorScheme.primary,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = { Text(i18n.t("article.refresh_title")) },
        text = { Text(i18n.t(if (isRemote) "article_ai.refresh_note" else "article.refresh_note")) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(i18n.t("article.refresh_article")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(i18n.t("article_ai.cancel")) } },
    )
}

@Composable
private fun ArticleDeleteConfirmDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val i18n = koinInject<I18nService>()
    ConfirmDialog(
        title = i18n.t("article.delete_article"),
        message = i18n.t("article.delete_article_note"),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

private fun canProcessLocalArticle(article: Article): Boolean {
    val body = analyzeArticleBody(article.reusableOriginalBody())
    val hasSummary = !article.ai_content.isNullOrBlank() &&
        !com.dailysatori.service.parser.articleNeedsTranslation(article.ai_content.orEmpty())
    val mode = body.automatic(hasSummary)
    // A translated article that still shows the foreign source title is repairable from this button too.
    val translation = localReaderTranslation(article)
    val titleMissing = translation != null &&
        com.dailysatori.service.articleai.articleDisplayTitleNeedsTranslation(article.title, article.ai_title)
    return mode?.summary == true || titleMissing ||
        (mode?.translation == true && translation == null)
}

internal fun copyArticleUrl(context: Context, url: String, i18n: I18nService, monitor: ClipboardMonitorService) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    monitor.markProcessed(url)
    clipboard.setPrimaryClip(ClipData.newPlainText(i18n.t("article.web_link"), url))
    Toast.makeText(context, i18n.t("article.link_copied"), Toast.LENGTH_SHORT).show()
}

private fun articleMagazineTitle(article: Article): String = articleDisplayTitle(article)

internal fun articleMagazineMetaChips(article: Article, publishedLabel: String, savedLabel: String): List<String> =
    listOfNotNull(article.pub_date?.let { "$publishedLabel ${TimeUtils.formatDate(it)}" }
        ?: article.created_at.takeIf { article.is_favorite == 1L }?.let { "$savedLabel ${TimeUtils.formatDate(it)}" })

@Composable
private fun ArticleCoverImage(
    imagePath: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isLocal = !imagePath.startsWith("http://") && !imagePath.startsWith("https://")
    val resolvedPath = if (isLocal && !imagePath.startsWith("/")) {
        File(context.filesDir, "DailySatori/$imagePath").absolutePath
    } else {
        imagePath
    }
    val imageRequest = remember(context, resolvedPath) {
        ImageRequest.Builder(context)
            .data(resolvedPath)
            .build()
    }
    AsyncImage(
        model = performanceImageModel(imageRequest),
        placeholder = painterResource(android.R.drawable.ic_menu_gallery),
        error = painterResource(android.R.drawable.ic_menu_report_image),
        contentDescription = null,
        modifier = modifier,
        contentScale = ContentScale.Crop,
    )
}


/**
 * Shown only when the record still has no readable body (link/discussion metadata or a bare URL).
 * One explicit action fetches the article's own page locally; failures keep the old content.
 */
@Composable
private fun ArticleBodyRefetchCard(
    state: ArticleDetailState,
    onFetch: () -> Unit,
    onDismissMessage: () -> Unit,
    onOpenOriginal: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.s),
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Text(
                text = "这篇目前只有链接或讨论信息，还没有可读正文。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            state.bodyFetchMessage?.takeIf { !state.isFetchingBody }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            state.bodyFetchError?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                androidx.compose.material3.FilledTonalButton(onClick = onFetch, enabled = !state.isFetchingBody) {
                    Text(if (state.isFetchingBody) "正在补抓全文…" else "从原网页补抓全文")
                }
                TextButton(onClick = onOpenOriginal) { Text("打开原网页") }
            }
        }
    }
}

/** Visible outcome of an explicit re-fetch when the article already has a body. */
@Composable
private fun ArticleBodyFetchMessageRow(state: ArticleDetailState, onDismiss: () -> Unit) {
    val text = state.bodyFetchError ?: state.bodyFetchMessage ?: return
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.s),
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        onClick = onDismiss,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (state.bodyFetchError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
        )
    }
}
