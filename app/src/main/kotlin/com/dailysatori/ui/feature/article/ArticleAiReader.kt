package com.dailysatori.ui.feature.article

import com.dailysatori.core.diagnostics.performanceTab
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.service.diagnostics.PerformanceScreen
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ArticleAiView
import com.dailysatori.service.parser.articleReaderSummary
import com.dailysatori.service.parser.tidyArticleTranslation
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.service.articleai.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.news.ArticleReaderBody
import com.dailysatori.ui.component.news.articleReaderMetadata
import com.dailysatori.ui.component.card.articleDisplayDomain
import androidx.compose.ui.text.font.FontWeight
import com.dailysatori.ui.theme.*
import com.mikepenz.markdown.m3.Markdown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.intellij.markdown.MarkdownElementTypes.LINK_DEFINITION
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.koin.compose.koinInject

class ArticleAiReaderViewModel(
    private val id: Long,
    articles: ArticleRepository,
    repo: ArticleAiRepository,
    private val queue: ArticleAiQueue,
) : ViewModel() {
    val view = repo.observe(id) { articles.getById(id) }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    init {
        viewModelScope.launch(Dispatchers.IO) { queue.onReading(id) }
    }

    fun request(mode: ArticleAiMode? = null, redo: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) { queue.manual(id, mode, redo) }
    }

    fun retry() {
        viewModelScope.launch(Dispatchers.IO) { queue.retry(id) }
    }
}

internal enum class ArticleReadMode { ORIGINAL, SUMMARY, TRANSLATION }

internal fun ArticleReadMode.performanceScreen(): PerformanceScreen = when (this) {
    ArticleReadMode.ORIGINAL -> PerformanceScreen.ARTICLE_READ_BODY
    ArticleReadMode.SUMMARY -> PerformanceScreen.ARTICLE_READ_SUMMARY
    ArticleReadMode.TRANSLATION -> PerformanceScreen.ARTICLE_READ_TRANSLATION
}

internal fun initialArticleReadMode(view: ArticleAiView) =
    if (view.summary != null) ArticleReadMode.SUMMARY else ArticleReadMode.ORIGINAL

internal fun ArticleAiView.hasPartialTranslation(): Boolean =
    translationPartial || kind != ArticleBodyKind.BODY

internal fun ArticleAiView.sheetTranslation(): String? = translation
    ?: excerptTranslation.takeIf { kind == ArticleBodyKind.MISSING || kind == ArticleBodyKind.SOURCE_SUMMARY }

internal fun ArticleAiView.hasCompleteTranslationForAction(): Boolean =
    canTranslate && !titleMissing && !translationPartial && !translationPending &&
        (translation != null || translatedTitle != null || excerptTranslation != null)

internal fun ArticleAiView.canRequestReading(): Boolean {
    if (kind !in setOf(ArticleBodyKind.BODY, ArticleBodyKind.PREVIEW, ArticleBodyKind.SOURCE_SUMMARY,
            ArticleBodyKind.UNVERIFIED)) return false
    // A complete body translation with a still-missing title is repairable from the same button.
    if (titleMissing) return true
    return (language == ArticleLanguage.FOREIGN && (translation == null || translationPartial)) ||
        (!shortBody && (summary == null || summaryPartial) && language != ArticleLanguage.UNCERTAIN)
}

internal fun savedReadingRetry(key: String, process: (() -> Unit)?, retranslate: (() -> Unit)?): (() -> Unit)? =
    when (key) {
        "retry_saved_reading", "retry_saved_summary", "retry_saved_translation", "reading_failed", "reading_busy",
        "paused_configuration" -> process
        "retranslation_failed" -> retranslate
        else -> null
    }

@Composable
internal fun ArticleAiReader(
    view: ArticleAiView,
    title: String,
    original: String,
    modifier: Modifier = Modifier,
    failureKey: String? = null,
    onRetry: (() -> Unit)? = null,
    onRecover: ((String) -> Unit)? = null,
) {
    val summary = view.summary.takeUnless { !view.sourceSummary && view.shortBody && !view.original.isNullOrBlank() }
    val excerptOnly = view.kind == ArticleBodyKind.MISSING
    val bodyTranslation = if (excerptOnly && summary == null) view.excerptTranslation else view.translation
    val originalBody = if (excerptOnly) view.sourceIntroduction.orEmpty().takeIf { summary == null }.orEmpty()
        else view.original ?: original
    val displayTitle = view.translatedTitle ?: title
    val body = remember(bodyTranslation, displayTitle, originalBody) {
        bodyTranslation?.let { tidyArticleTranslation(it, displayTitle) } ?: originalBody
    }
    val translated = bodyTranslation != null
    val blocks = remember(body) { articleReaderBlocks(body) }
    val scroll = rememberArticleReadingScroll(blocks, translated)
    val padding = if (translated) MarkdownStyles.translationPadding() else MarkdownStyles.readingPadding()
    val typography = MarkdownStyles.readingTypography()
    val metric = if (translated) Modifier.performanceTab(ArticleReadMode.TRANSLATION.performanceScreen(), PerformanceResult.OK)
        else Modifier
    SelectionContainer(modifier = modifier.fillMaxSize()) {
        LazyColumn(modifier = Modifier.fillMaxSize().performanceTab(ArticleReadMode.ORIGINAL.performanceScreen(),
            if (body.isBlank() && summary == null) PerformanceResult.EMPTY else PerformanceResult.OK).then(metric),
            state = scroll) {
            item(key = "reader-title") { ArticleReadingTitle(displayTitle) }
            item(key = "reader-content") {
                ArticleReadingStatus(view, failureKey, onRetry, onRecover)
                Column(Modifier.padding(horizontal = Spacing.l).padding(top = Spacing.s)) {
                    ArticleReadingIntro(summary, body, articleReadingNotes(view, ArticleReadMode.SUMMARY),
                        if (excerptOnly && body.isNotBlank()) listOf("preview")
                        else articleReadingNotes(view, if (view.translation == null) ArticleReadMode.ORIGINAL else ArticleReadMode.TRANSLATION))
                }
            }
            items(blocks.parts.size, key = { it }) { index ->
                val markdown = blocks.references + blocks.parts[index]
                // Keep the list key but measure replacement text without animating from its old height.
                key(markdown, translated) {
                    Markdown(markdown, modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.l),
                        typography = typography, padding = padding)
                }
            }
            item(key = "reader-bottom") { Spacer(Modifier.height(Spacing.s)) }
        }
    }
}

internal data class ArticleReaderBlocks(val parts: List<String>, val references: String)

internal fun articleReaderBlocks(markdown: String): ArticleReaderBlocks {
    if (markdown.isBlank()) return ArticleReaderBlocks(emptyList(), "")
    val nodes = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown).children
    val starts = nodes.filter { it.type != MarkdownTokenTypes.EOL && it.type != LINK_DEFINITION }.map { it.startOffset }
    // Keep compound blocks and their whitespace intact, and supply document-wide link definitions.
    val parts = starts.mapIndexed { index, start ->
        markdown.substring(if (index == 0) 0 else start, starts.getOrNull(index + 1) ?: markdown.length)
    }
    val references = nodes.filter { it.type == LINK_DEFINITION }
        .joinToString("\n\n", postfix = "\n\n") { markdown.substring(it.startOffset, it.endOffset) }
        .takeIf { it.isNotBlank() }.orEmpty()
    return ArticleReaderBlocks(parts, references)
}

@Composable
private fun rememberArticleReadingScroll(blocks: ArticleReaderBlocks, translated: Boolean): LazyListState {
    val state = rememberLazyListState()
    val anchor = remember(blocks, translated) {
        // Read the old layout before the new text is measured, without observing scroll frames.
        Snapshot.withoutReadObservation {
            state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex }?.let { first ->
                val ordinal = first.key as? Int ?: return@let null
                if (first.size == 0) null
                else ordinal to (state.firstVisibleItemScrollOffset.toFloat() / first.size).coerceIn(0f, 1f)
            }
        }
    }
    LaunchedEffect(blocks, translated) {
        if (anchor != null && blocks.parts.isNotEmpty()) {
            val (ordinal, fraction) = anchor
            val key = ordinal.coerceAtMost(blocks.parts.lastIndex)
            state.scrollToItem(key + 2) // Title and reading intro precede the body.
            val block = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
            if (block != null) state.scrollBy(block.size * fraction)
        }
    }
    return state
}

@Composable
private fun ArticleReadingStatus(
    view: ArticleAiView, failureKey: String?, onRetry: (() -> Unit)?, onRecover: ((String) -> Unit)?,
) {
    val stateKey = when {
        view.jobState == "running" -> "processing"
        view.blocked.isNotEmpty() -> articleAiPauseKey(view.blocked)
        view.error == "http_429" && view.jobState in setOf("queued", "failed") -> "paused_rate"
        view.jobState == "queued" -> "queued_status"
        view.jobState == "failed" -> "reading_failed"
        else -> null
    }
    if (view.jobState in setOf("queued", "running") && view.blocked.isEmpty()) {
        stateKey?.let { Column(Modifier.padding(horizontal = Spacing.l)) { ReadingNote(it) } }
    } else (stateKey?.takeIf { view.blocked.isNotEmpty() } ?: failureKey ?: stateKey)?.let { key ->
        if (view.blocked.isNotEmpty()) {
            val action = onRecover?.let { { it(view.blocked) } }
            val label = if (view.blocked in setOf("configuration", "http_401", "http_403"))
                "open_configuration" else "open_queue"
            ArticleRefreshError(key, action, label)
        } else ArticleRefreshError(key, onRetry)
    }
}

@Composable
internal fun remoteTranslationAction(
    view: ArticleAiView?,
    reader: ArticleAiReaderViewModel?,
    onRecover: ((String) -> Unit)?,
    forceRedo: Boolean = false,
): () -> Unit {
    val context = androidx.compose.ui.platform.LocalContext.current
    val i18n = koinInject<I18nService>()
    return {
        val key = when {
            view == null -> "processing"
            view.blocked.isNotEmpty() -> articleAiPauseKey(view.blocked).also { onRecover?.invoke(view.blocked) }
            view.jobState == "running" -> "processing"
            view.jobState == "failed" && !forceRedo -> {
                reader?.retry()
                "queued_status"
            }
            !view.canTranslate && !view.canRequestReading() -> "nothing_to_translate"
            else -> {
                val mode = if (view.canTranslate) ArticleAiMode.TRANSLATION else ArticleAiMode.SUMMARY
                reader?.request(mode, forceRedo || view.hasCompleteTranslationForAction())
                "queued_status"
            }
        }
        android.widget.Toast.makeText(context, i18n.t("article_ai.$key"), android.widget.Toast.LENGTH_SHORT).show()
    }
}

@Composable
internal fun ArticleReadingTitle(title: String) {
    val i18n = koinInject<I18nService>()
    Text(
        text = title.ifBlank { i18n.t("article.detail_title") },
        modifier = Modifier.fillMaxWidth().padding(start = Spacing.l, end = Spacing.l, top = Spacing.m, bottom = Spacing.xs),
        style = MaterialTheme.typography.headlineSmall.editorial(),
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
internal fun ArticleOriginalMetadata(source: String?, url: String?, meta: List<String>, modifier: Modifier = Modifier) {
    val i18n = koinInject<I18nService>()
    val domain = articleDisplayDomain(url).takeUnless { it == "文章详情" }
    val sources = listOfNotNull(source?.takeIf { it.isNotBlank() }, domain).joinToString(" · ")
    val metadata = articleReaderMetadata(sources, meta, i18n.t("article.source_unknown"))
    Text(
        text = "${i18n.t("article.source")}: $metadata",
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ArticleReadingContent(
    summary: String?, body: String, translated: Boolean = false,
    summaryNotes: List<String> = emptyList(), bodyNotes: List<String> = emptyList(),
) {
    Column(Modifier.padding(horizontal = Spacing.l, vertical = Spacing.s)) {
        ArticleReadingIntro(summary, body, summaryNotes, bodyNotes)
        if (body.isNotBlank()) ArticleReaderBody(body, typography = MarkdownStyles.readingTypography(),
            padding = if (translated) MarkdownStyles.translationPadding() else MarkdownStyles.readingPadding(),
            modifier = if (translated) Modifier.performanceTab(ArticleReadMode.TRANSLATION.performanceScreen(), PerformanceResult.OK) else Modifier)
    }
}

@Composable
private fun ArticleReadingIntro(
    summary: String?, body: String, summaryNotes: List<String>, bodyNotes: List<String>,
) {
    val i18n = koinInject<I18nService>()
    val distinctSummary = remember(summary, body) {
        summary?.let(::articleReaderSummary)?.trim()?.takeIf { it.isNotBlank() && it != body.trim() }
    }
    if (distinctSummary != null) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.m),
            shape = RoundedCornerShape(Radius.card),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
        ) {
            Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs + Spacing.xxs)) {
                    Box(Modifier.size(Spacing.xs + Spacing.xxs).background(MaterialTheme.colorScheme.primary, CircleShape))
                    Text(
                        i18n.t("article_ai.summary_title"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                summaryNotes.forEach { ReadingNote(it) }
                ArticleReaderBody(articleDetailPageContent(0, distinctSummary, null),
                    typography = MarkdownStyles.readingTypography(), padding = MarkdownStyles.summaryPadding(),
                    modifier = Modifier.performanceTab(ArticleReadMode.SUMMARY.performanceScreen(), PerformanceResult.OK))
            }
        }
    }
    bodyNotes.forEach { ReadingNote(it) }
}

@Composable
internal fun ReadingNote(key: String) {
    val i18n = koinInject<I18nService>()
    Text(i18n.t("article_ai.$key"), modifier = Modifier.padding(bottom = Spacing.xs),
        style = AppTypography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun articleReadingNotes(view: ArticleAiView, mode: ArticleReadMode): List<String> = buildList {
    when {
        mode == ArticleReadMode.SUMMARY && view.summary != null -> {
            add(if (view.sourceSummary) "source_summary" else "ai_summary")
            if (view.summaryPartial) add("partial")
        }
        mode == ArticleReadMode.TRANSLATION && view.translation != null -> {
            add("ai_translation")
            if (view.kind == ArticleBodyKind.PREVIEW || view.kind == ArticleBodyKind.UNVERIFIED) add("translate_excerpt_note")
            if (view.translationPartial) add("partial")
        }
        view.kind == ArticleBodyKind.PREVIEW -> add("preview")
        view.kind == ArticleBodyKind.SOURCE_SUMMARY -> add("source_summary")
        view.kind == ArticleBodyKind.UNVERIFIED -> add("unverified")
    }
}

internal fun articleAiPauseKey(reason: String): String = when (reason) {
    "configuration" -> "paused_configuration"
    "http_401", "http_403" -> "paused_auth"
    "http_402" -> "paused_billing"
    "http_429" -> "paused_rate"
    else -> "queue_paused"
}
