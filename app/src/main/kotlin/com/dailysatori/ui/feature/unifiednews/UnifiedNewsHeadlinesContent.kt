package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import com.dailysatori.DailySatoriApplication
import com.dailysatori.R
import com.dailysatori.shared.db.Unified_news_source
import com.dailysatori.shared.db.Unified_news_summary
import com.dailysatori.ui.theme.*

private const val StorySummaryInkAlpha = 0.82f
private const val StoryChevronAlpha = 0.82f

@Composable
internal fun UnifiedNewsHeadlinesContent(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    onBriefing: (Long) -> Unit,
    onHeadlineTasks: (Long, Long) -> Unit,
) {
    val app = LocalContext.current.applicationContext as? DailySatoriApplication
    val searching = state.searchQuery.isNotBlank()
    val summaries = filteredUnifiedNewsSummaries(state.summaries, state.sourcesBySummaryId, state.searchQuery)
    val summary = latestHeadlinesSummary(state.summaries, state.lastSuccessfulSummary)
    val readingSummary = if (searching) null else state.displayedHeadline
        ?: summary.takeUnless { state.citationReadFailed }
    val loaded = if (!searching) state.initialSummariesLoaded else state.historyLoaded && state.historySourcesLoaded
    val headlineSummaries = if (!searching) listOfNotNull(readingSummary) else summaries.filter { it.content.isNotBlank() }
    val articleSummariesBySource = remember(state.articleIdsByNewsSource, state.articleSummariesById) {
        state.articleIdsByNewsSource.mapNotNull { (sourceId, articleId) ->
            state.articleSummariesById[articleId]?.let { sourceId to it }
        }.toMap()
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(state.scrollToTopRequestKey) {
        if (state.scrollToTopRequestKey > 0) listState.scrollToItem(0)
    }
    LaunchedEffect(listState, searching) {
        if (searching) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
            .distinctUntilChanged()
            .collect { away -> viewModel.setHeadlineReadingAwayFromTop(away) }
    }
    val pending = state.pendingHeadline?.takeIf { !searching && it.content.isNotBlank() }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().drawWithContent {
                drawContent()
                if (headlineSummaries.isNotEmpty() || loaded) app?.onFirstBusinessFrame()
            }.performanceContent(when {
                headlineSummaries.isNotEmpty() -> PerformanceResult.OK
                loaded -> PerformanceResult.EMPTY
                else -> null
            }),
            contentPadding = PaddingValues(start = Spacing.m, end = Spacing.m, top = Spacing.xs, bottom = Height.navBar + Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            items(headlineSummaries, key = { "headlines-" + it.id }) { entry ->
                val sources = if (searching) state.sourcesBySummaryId[entry.id].orEmpty()
                else if (state.displayedHeadline != null) state.displayedHeadlineSources
                else state.sourcesBySummaryId[entry.id].orEmpty()
                LaunchedEffect(entry.id, sources) { viewModel.prepareBriefingArticles(sources) }
                val digest = remember(entry.content, sources, articleSummariesBySource, state.searchQuery) {
                    dailyHeadlineDigest(entry, sources, articleSummariesBySource, state.searchQuery)
                }
                Column(Modifier.fillMaxWidth()) {
                    HeadlineDigestBody(
                        entry = entry,
                        digest = digest,
                        query = state.searchQuery,
                        onHeadlineTasks = if (searching) null else onHeadlineTasks,
                        onBriefing = { onBriefing(entry.id) },
                        onSourceClick = viewModel::openCitation,
                        onCitationClick = { citation -> headlineCitationSource(sources, citation)?.let(viewModel::openCitation) },
                    )
                }
            }
            if (headlineSummaries.isEmpty() && loaded) item(key = "headlines-empty") {
                Column(
                    Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.m),
                    verticalArrangement = Arrangement.spacedBy(Spacing.s),
                ) {
                    Text(stringResource(R.string.news_focus_empty), style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(R.string.news_focus_empty_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (pending != null) {
            HeadlineNewContentButton(
                modifier = Modifier.align(Alignment.TopCenter).padding(top = Spacing.s),
                onClick = {
                    scope.launch {
                        listState.scrollToItem(0)
                        viewModel.applyPendingHeadline()
                    }
                },
            )
        }
    }
}

internal fun headlineCitationSource(
    sources: List<Unified_news_source>,
    citation: String,
): Unified_news_source? = sources.firstOrNull { it.ref_key == citation }

@Composable
internal fun HeadlineUpdatedMeta(
    summary: Unified_news_summary,
    nowMs: Long = Clock.System.now().toEpochMilliseconds(),
    onOpen: (Long, Long) -> Unit = { _, _ -> },
) {
    if (summary.content.isBlank()) return
    val timestamp = summary.generated_at?.takeIf { it > 0L } ?: summary.updated_at.takeIf { it > 0L } ?: return
    val label = headlineUpdatedLabel(timestamp, nowMs) ?: return
    val text = if (label.sameDay) {
        stringResource(R.string.news_focus_briefing_updated_today, label.clock)
    } else {
        stringResource(R.string.news_focus_briefing_updated_date, label.dateClock)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Row(
            modifier = Modifier.heightIn(min = Height.touchTarget)
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.news_focus_generation_log)) {
                    onOpen(summary.id, timestamp)
                }.padding(horizontal = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            Text(text, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Icon(Icons.Default.ChevronRight, contentDescription = null, modifier = Modifier.size(IconSize.xs),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun HeadlineNewContentButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.heightIn(min = Height.touchTarget).clip(RoundedCornerShape(Radius.circular))
            .clickable(role = Role.Button, onClick = onClick),
        shape = RoundedCornerShape(Radius.circular),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier.heightIn(min = Height.touchTarget).padding(horizontal = Spacing.m),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.news_focus_new_content),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun HeadlineDigestBody(
    entry: Unified_news_summary,
    digest: DailyHeadlineDigest,
    query: String,
    onBriefing: () -> Unit,
    onSourceClick: (Unified_news_source) -> Unit,
    onCitationClick: (String) -> Unit,
    onHeadlineTasks: ((Long, Long) -> Unit)? = null,
) {
    val overviewLayout = remember(digest.overview) { headlineOverviewLayout(digest.overview) }
    val hasRemaining = query.isBlank() && digest.remaining.isNotBlank()
    val hasContentBelowTop = digest.stories.isNotEmpty() || hasRemaining
    val showFallbackHeader = overviewLayout == null && entry.content.isNotBlank()

    Column(Modifier.fillMaxWidth()) {
        if (overviewLayout != null) {
            HeadlineOverviewBlock(layout = overviewLayout, onBriefing = onBriefing)
        } else if (showFallbackHeader) {
            HeadlineBriefingFallbackHeader(dateLabel = entry.summary_date, onBriefing = onBriefing)
        }
        if (onHeadlineTasks != null) HeadlineUpdatedMeta(entry, onOpen = onHeadlineTasks)
        if (hasContentBelowTop && (overviewLayout != null || showFallbackHeader)) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = Spacing.xs),
                thickness = BorderWidth.xs,
                color = MaterialTheme.colorScheme.outlineVariant,
            )
        }
        if (digest.stories.isNotEmpty()) {
            Column(Modifier.fillMaxWidth()) {
                digest.stories.forEachIndexed { index, story ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = Spacing.xs + Spacing.l + Spacing.s, end = Spacing.xs),
                            thickness = BorderWidth.xs,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                    HeadlineStoryBlock(story = story, onSourceClick = onSourceClick, index = index + 1)
                }
            }
        }
        if (hasRemaining) {
            if (digest.stories.isNotEmpty()) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = Spacing.xs),
                    thickness = BorderWidth.xs,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
            CitationText(
                content = digest.remaining,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xs, vertical = Spacing.m),
                onCitationClick = onCitationClick,
            )
        }
    }
}

@Composable
private fun HeadlineOverviewBlock(
    layout: HeadlineOverviewLayout,
    onBriefing: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val firstParagraphAsTop = layout.lead == null && layout.paragraphs.isNotEmpty()
    val bodyParagraphs = if (firstParagraphAsTop) layout.paragraphs.drop(1) else layout.paragraphs

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.inset))
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = MaterialTheme.colorScheme.primary),
                role = Role.Button,
                onClickLabel = stringResource(R.string.news_focus_read_briefing),
                onClick = onBriefing,
            )
            .padding(horizontal = Spacing.xs).padding(top = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs + Spacing.xxs),
            verticalAlignment = Alignment.Top,
        ) {
            if (layout.lead != null) {
                Text(
                    text = layout.lead,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            } else if (firstParagraphAsTop) {
                Text(
                    text = layout.paragraphs.first(),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                modifier = Modifier.padding(top = Spacing.xs).size(IconSize.xs),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        bodyParagraphs.forEach { paragraph ->
            Text(
                text = paragraph,
                modifier = Modifier.fillMaxWidth().padding(end = Spacing.xs + Spacing.xxs),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun HeadlineBriefingFallbackHeader(
    dateLabel: String,
    onBriefing: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Height.touchTarget)
            .clip(RoundedCornerShape(Radius.inset))
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(color = MaterialTheme.colorScheme.primary),
                role = Role.Button,
                onClickLabel = stringResource(R.string.news_focus_read_briefing),
                onClick = onBriefing,
            )
            .padding(horizontal = Spacing.xs, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Text(
            text = dateLabel,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(IconSize.xs),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
internal fun HeadlineStoryBlock(
    story: DailyHeadlineStory,
    onSourceClick: (Unified_news_source) -> Unit,
    index: Int? = null,
) {
    val hasSources = story.sources.isNotEmpty()
    val hasMultipleSources = story.sources.size > 1
    var sourceMenuExpanded by remember(story.sources) { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val clickLabel = if (hasMultipleSources) {
        stringResource(R.string.news_focus_choose_source)
    } else {
        stringResource(R.string.news_focus_view_source)
    }

    val rowModifier = Modifier
        .fillMaxWidth()
        .let { base ->
            if (!hasSources) base
            else base
                .clip(RoundedCornerShape(Radius.inset))
                .clickable(
                    interactionSource = interactionSource,
                    indication = ripple(color = MaterialTheme.colorScheme.primary),
                    role = Role.Button,
                    onClickLabel = clickLabel,
                    onClick = {
                        if (hasMultipleSources) sourceMenuExpanded = true
                        else onSourceClick(story.sources.single())
                    },
                )
        }
        .padding(horizontal = Spacing.xs, vertical = Spacing.s + Spacing.xs)

    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = rowModifier,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.Top,
        ) {
            if (index != null) {
                Text(
                    text = index.toString().padStart(2, '0'),
                    modifier = Modifier.width(Spacing.l).padding(top = Spacing.xs),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs + Spacing.xxs),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs + Spacing.xxs),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = story.title,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium.editorial(),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (hasSources) {
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = null,
                            modifier = Modifier.padding(top = Spacing.xs).size(IconSize.xs),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = StoryChevronAlpha),
                        )
                    }
                }
                story.paragraphs.firstOrNull()?.let { preview ->
                    Text(
                        text = preview,
                        modifier = Modifier.fillMaxWidth().padding(end = Spacing.xs + Spacing.xxs),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = StorySummaryInkAlpha),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (hasMultipleSources) {
            DropdownMenu(
                expanded = sourceMenuExpanded,
                onDismissRequest = { sourceMenuExpanded = false },
            ) {
                story.sources.forEach { source ->
                    DropdownMenuItem(
                        text = { Text(source.title.ifBlank { headlineSourceMeta(source).ifBlank { source.ref_key } }) },
                        onClick = {
                            sourceMenuExpanded = false
                            onSourceClick(source)
                        },
                    )
                }
            }
        }
    }
}
