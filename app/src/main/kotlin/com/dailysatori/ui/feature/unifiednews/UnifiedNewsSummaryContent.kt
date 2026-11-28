package com.dailysatori.ui.feature.unifiednews

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.R
import com.dailysatori.shared.db.Unified_news_summary
import com.dailysatori.ui.component.appbar.AssistantTopBarAction
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.appbar.PageActions
import com.dailysatori.ui.feature.myspace.*
import com.dailysatori.service.ideatopic.opportunityIdeaCaptureInput
import com.dailysatori.ui.feature.ideatopic.IdeaTopicCaptureSheet
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel

@Composable
internal fun NewsFocusHeader(
    tabs: List<com.dailysatori.ui.component.appbar.HomeCompactTab>,
    selectedTabIndex: Int,
    onSearch: () -> Unit,
    onRefresh: () -> Unit,
    extraActions: List<PageAction> = emptyList(),
) {
    Column(Modifier.fillMaxWidth().statusBarsPadding().background(MaterialTheme.colorScheme.background)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Height.appBarCompact)
                .padding(start = Spacing.m, end = Spacing.s, top = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(end = Spacing.l),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEachIndexed { index, tab ->
                        val selected = index == selectedTabIndex
                        val bringIntoViewRequester = remember { BringIntoViewRequester() }
                        LaunchedEffect(selected) {
                            if (selected) bringIntoViewRequester.bringIntoView()
                        }
                        Column(
                            Modifier
                                .width(IntrinsicSize.Max)
                                .bringIntoViewRequester(bringIntoViewRequester)
                                .selectable(selected, role = Role.Tab, onClick = tab.onClick),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                tab.label,
                                Modifier.padding(vertical = Spacing.s),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            Box(
                                Modifier.fillMaxWidth().height(BorderWidth.l).background(
                                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.background,
                                    shape = androidx.compose.foundation.shape.RoundedCornerShape(Radius.xxs),
                                ),
                            )
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .width(Spacing.l)
                        .height(Height.appBarCompact)
                        .background(
                            Brush.horizontalGradient(
                                listOf(Color.Transparent, MaterialTheme.colorScheme.background),
                            ),
                        ),
                )
            }
            PageActions(
                listOf(
                    PageAction(stringResource(R.string.news_focus_search), Icons.Default.Search, onClick = onSearch),
                    PageAction(stringResource(R.string.news_focus_refresh), Icons.Default.Refresh, onClick = onRefresh),
                ) + extraActions,
            )
            AssistantTopBarAction()
        }
        HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
    }
}

@Composable
internal fun UnifiedNewsSummaryContent(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    onBriefing: (Long) -> Unit,
    onOpportunities: () -> Unit,
    onOpportunity: (String) -> Unit,
    onTopic: (String) -> Unit = {},
) {
    val opportunities: MySpaceViewModel = koinViewModel()
    val opportunityState by opportunities.state.collectAsStateWithLifecycle()
    val topicLinks by opportunities.opportunityTopicLinks.collectAsStateWithLifecycle()
    var capturingOpportunity by remember { mutableStateOf<com.dailysatori.service.opportunity.NewsOpportunity?>(null) }
    val operationFailed by opportunities.operationFailed.collectAsStateWithLifecycle()
    val task by opportunities.task.collectAsStateWithLifecycle()
    val analysisError = recommendationError(opportunityState, task, stringResource(R.string.my_space_error))
    val summaries = filteredUnifiedNewsSummaries(state.summaries, state.sourcesBySummaryId, state.searchQuery)
    val summary = latestHeadlinesSummary(state.summaries, state.lastSuccessfulSummary)
    val headlineSummaries = if (state.searchQuery.isBlank()) listOfNotNull(summary) else summaries.filter { it.content.isNotBlank() }
    val recommendations = recommendedArticles(opportunityState.items)
    val isAnalyzing = opportunityState.isUpdating || task?.status in listOf("queued", "running", "retrying")
    val analysisProgress = if (isAnalyzing) task?.progress_message?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.my_space_updating_recommendations) else null
    val articleSummariesBySource = remember(state.articleIdsByNewsSource, state.articleSummariesById) {
        state.articleIdsByNewsSource.mapNotNull { (sourceId, articleId) ->
            state.articleSummariesById[articleId]?.let { sourceId to it }
        }.toMap()
    }
    val listState = rememberLazyListState()
    LaunchedEffect(opportunities) { opportunities.observeRecommendations() }
    LaunchedEffect(summary?.updated_at) { if (summary != null) opportunities.refreshRecommendations() }
    LaunchedEffect(state.summaryRefreshCompletedToken) {
        if (state.summaryRefreshCompletedToken > 0) listState.scrollToItem(0)
    }
    LaunchedEffect(state.scrollToTopRequestKey) {
        if (state.scrollToTopRequestKey > 0) listState.animateScrollToItem(0)
    }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = Spacing.l, end = Spacing.l, top = Spacing.l, bottom = Height.navBar + Spacing.xxl),
        verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        items(headlineSummaries, key = { "headlines-${it.id}" }) { entry ->
            DailyHeadlinesPreview(entry, state.sourcesBySummaryId[entry.id].orEmpty(), articleSummariesBySource,
                query = state.searchQuery, onOpen = { onBriefing(entry.id) }, onCitationClick = viewModel::openCitation)
        }
        if (headlineSummaries.isEmpty()) item(key = "headlines-empty") {
            Column(Modifier.padding(vertical = Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Text(stringResource(R.string.news_focus_empty), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.news_focus_empty_hint), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (recommendations.isNotEmpty() || isAnalyzing) item(key = "opportunity-header") {
            OpportunitySectionHeader(onMore = onOpportunities, progress = analysisProgress,
                onCancel = { opportunities.cancelAnalysis() })
        }
        if (operationFailed || analysisError != null) item(key = "error") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(analysisError ?: stringResource(R.string.my_space_error), Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { opportunities.analyze() }) { Text(stringResource(R.string.news_hotnews_retry)) }
                IconButton(onClick = { opportunities.clearError() }, modifier = Modifier.size(Height.buttonSmall)) {
                    Icon(Icons.Default.Close, stringResource(R.string.my_space_close), Modifier.size(IconSize.s),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        itemsIndexed(recommendations, key = { _, item -> item.id }) { index, item ->
            val topicId = topicLinks[item.id]
            val isCaptured = topicId != null
            TodayNewsOpportunityCard(
                item = item,
                onOpen = { onOpportunity(item.id) },
                isCaptured = isCaptured,
                showDivider = index < recommendations.lastIndex,
                onTopicAction = {
                    if (topicId != null) {
                        onTopic(topicId)
                    } else {
                        capturingOpportunity = item
                    }
                },
            )
        }
    }
    capturingOpportunity?.let { opp ->
        val input = opportunityIdeaCaptureInput(opp)
        IdeaTopicCaptureSheet(
            source = input.source,
            initialContent = input.content,
            onCaptured = { capturedTopicId ->
                capturingOpportunity = null
                onTopic(capturedTopicId)
            },
            onDismiss = { capturingOpportunity = null },
        )
    }
}

internal fun headlinesTitleResource(date: String): Int =
    if (date == java.time.LocalDate.now().toString()) R.string.news_focus_headlines else R.string.news_focus_past_headlines

internal fun latestHeadlinesSummary(
    summaries: List<Unified_news_summary>,
    retained: Unified_news_summary? = null,
): Unified_news_summary? = summaries.firstOrNull { it.content.isNotBlank() }
    ?: retained?.takeIf { it.content.isNotBlank() }

@Composable
private fun OpportunitySectionHeader(onMore: () -> Unit, progress: String?, onCancel: () -> Unit) {
    Column {
        HorizontalDivider(Modifier.padding(top = Spacing.s, bottom = Spacing.m),
            color = MaterialTheme.colorScheme.outlineVariant)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                Text(stringResource(R.string.news_focus_for_you),
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                if (progress != null) {
                    Text(progress, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (progress != null) {
                IconButton(onClick = onCancel, modifier = Modifier.size(Height.buttonSmall)) {
                    Icon(Icons.Default.Close, stringResource(R.string.my_space_cancel), Modifier.size(IconSize.s),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(onClick = onMore, contentPadding = PaddingValues(Spacing.xs)) {
                Text(stringResource(R.string.news_focus_view_all), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(Icons.Default.ChevronRight, null, Modifier.size(IconSize.s),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun filteredUnifiedNewsSummaries(
    summaries: List<Unified_news_summary>,
    sourcesBySummaryId: Map<Long, List<com.dailysatori.shared.db.Unified_news_source>>,
    query: String,
): List<Unified_news_summary> {
    val keyword = query.trim()
    if (keyword.isBlank()) return summaries
    return summaries.filter { summary ->
        summary.content.contains(keyword, ignoreCase = true) || summary.summary_date.contains(keyword, ignoreCase = true) ||
            sourcesBySummaryId[summary.id].orEmpty().any { source ->
                listOf(source.title, source.summary, source.ref_key, source.source_filename)
                    .any { it?.contains(keyword, ignoreCase = true) == true }
            }
    }
}
