package com.dailysatori.ui.feature.unifiednews

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.R
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.service.opportunity.NewsOpportunity
import com.dailysatori.ui.feature.myspace.MySpaceViewModel
import com.dailysatori.ui.feature.myspace.OpportunityFilter
import com.dailysatori.ui.feature.myspace.opportunityItems
import com.dailysatori.ui.feature.myspace.recommendationError
import com.dailysatori.ui.theme.Height
import com.dailysatori.ui.theme.IconSize
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import com.dailysatori.ui.theme.editorial
import org.koin.androidx.compose.koinViewModel

@Composable
internal fun UnifiedNewsOpportunitiesContent(
    state: UnifiedNewsState,
    onOpportunities: () -> Unit,
    onOpportunity: (String) -> Unit,
    onTopic: (String) -> Unit,
    onArticleClick: (Long) -> Unit = {},
    onRefreshConsumed: () -> Unit = {},
) {
    val opportunities: MySpaceViewModel = koinViewModel()
    val opportunityState by opportunities.state.collectAsStateWithLifecycle()
    val topicLinks by opportunities.opportunityTopicLinks.collectAsStateWithLifecycle()
    val task by opportunities.task.collectAsStateWithLifecycle()
    val operationFailed by opportunities.operationFailed.collectAsStateWithLifecycle()
    val analysisError = recommendationError(opportunityState, task, stringResource(R.string.my_space_error))
    val resolvedError = if (operationFailed) analysisError ?: stringResource(R.string.my_space_error) else analysisError
    val isAnalyzing = opportunityState.isUpdating || task?.status in listOf("queued", "running", "retrying")
    val progress = if (isAnalyzing) {
        task?.progress_message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.my_space_updating_recommendations)
    } else null
    val items = remember(opportunityState.items, topicLinks, state.searchQuery) {
        val pending = opportunityItems(opportunityState.items, OpportunityFilter.PENDING, topicLinks)
        val keyword = state.searchQuery.trim()
        if (keyword.isBlank()) pending else pending.filter { item -> item.matchesOpportunityQuery(keyword) }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(opportunities) { opportunities.observeRecommendations() }
    LaunchedEffect(state.opportunityRefreshRequestKey) {
        if (state.opportunityRefreshRequestKey <= 0) return@LaunchedEffect
        if (opportunityState.hasAnalysisContext && !isAnalyzing) opportunities.analyze()
        onRefreshConsumed()
    }
    LaunchedEffect(state.scrollToTopRequestKey) {
        if (state.scrollToTopRequestKey > 0) listState.animateScrollToItem(0)
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().performanceContent(PerformanceResult.OK.takeIf { items.isNotEmpty() }),
            contentPadding = PaddingValues(start = Spacing.l, end = Spacing.l, top = Spacing.m, bottom = Height.navBar + Spacing.xxl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            if (progress != null || resolvedError != null) {
                item(key = "opportunity-status") {
                    OpportunityStatusRow(
                        progress = progress,
                        error = resolvedError,
                        onRetry = opportunities::analyze,
                        onCancel = opportunities::cancelAnalysis,
                        onDismiss = opportunities::clearError,
                    )
                }
            }
            itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                OpportunityReadingItem(
                    item = item,
                    index = index + 1,
                    onOpen = { onOpportunity(item.id) },
                )
            }
            if (items.isEmpty()) item(key = "opportunity-empty") {
                Column(Modifier.padding(vertical = Spacing.l), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    if (state.searchQuery.isNotBlank()) {
                        Text(
                            stringResource(R.string.news_focus_no_opportunity_matches),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(stringResource(R.string.my_space_no_pending), style = MaterialTheme.typography.titleMedium)
                        Text(
                            stringResource(
                                if (!opportunityState.hasAnalysisContext) R.string.my_space_analyze_missing
                                else R.string.my_space_no_pending_hint,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun OpportunityStatusRow(
    progress: String?,
    error: String?,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (progress == null && error == null) return
    Column(Modifier.fillMaxWidth().padding(bottom = Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (progress != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    progress,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                IconButton(onClick = onCancel, modifier = Modifier.size(Height.touchTarget)) {
                    Icon(
                        Icons.Default.Close,
                        stringResource(R.string.my_space_cancel),
                        Modifier.size(IconSize.s),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (error != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    error,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.heightIn(min = Height.touchTarget),
                    contentPadding = PaddingValues(horizontal = Spacing.s),
                ) { Text(stringResource(R.string.my_space_retry)) }
                IconButton(onClick = onDismiss, modifier = Modifier.size(Height.touchTarget)) {
                    Icon(
                        Icons.Default.Close,
                        stringResource(R.string.my_space_close),
                        Modifier.size(IconSize.s),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun OpportunityReadingItem(
    item: NewsOpportunity,
    onOpen: () -> Unit,
    index: Int = 1,
) {
    val title = remember(item) { opportunityIndexTitle(item) }
    val summary = remember(item) { opportunityIndexSummary(item) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.inset))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.news_focus_view_opportunity),
                onClick = onOpen,
            )
            .padding(vertical = Spacing.m),
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = index.toString().padStart(2, '0'),
            modifier = Modifier.width(Spacing.l).padding(top = Spacing.xs),
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs + Spacing.xxs),
        ) {
            if (title.isNotBlank()) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge.editorial(),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (summary.isNotBlank()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Short idea title for the directory; never substitutes the news article headline. */
internal fun opportunityIndexTitle(item: NewsOpportunity): String =
    item.preview?.title?.trim()?.takeIf { it.isNotBlank() } ?: item.title.trim()

/** Concise one-sentence purpose/usage summary with clean fallbacks for legacy items. */
internal fun opportunityIndexSummary(item: NewsOpportunity): String {
    val title = opportunityIndexTitle(item)
    val previewOpportunity = item.preview?.opportunity?.trim()?.takeIf { it.isNotBlank() && it != title }
    if (previewOpportunity != null) return previewOpportunity
    val targetNeed = cleanOpportunityPreview(opportunityTargetText(item.relevance), maxSentences = 1)
        .takeIf { it.isNotBlank() && it != title }
    if (targetNeed != null) return targetNeed
    val actionPreview = cleanOpportunityPreview(item.action, maxSentences = 1)
        .takeIf { it.isNotBlank() && it != title }
    if (actionPreview != null) return actionPreview
    return item.preview?.reason?.trim()?.takeIf { it.isNotBlank() && it != title }.orEmpty()
}

internal fun opportunityTargetText(relevance: String): String {
    val firstLine = relevance.lineSequence().map(String::trim).firstOrNull { it.isNotBlank() }.orEmpty()
    val marker = InferenceMarkerRegex.find(firstLine) ?: return firstLine
    return firstLine.substring(0, marker.range.first).trim().trimEnd('；', ';', '。', '.')
}

internal fun relevanceInferenceText(relevance: String): String {
    val lines = relevance.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
    if (lines.size > 1) return lines.drop(1).joinToString("\n")
    val marker = InferenceMarkerRegex.find(relevance) ?: return ""
    return relevance.substring(marker.range.last + 1).trim()
}

private val InferenceMarkerRegex = Regex("""(?:推断|推测)[：:]""")
private val OpportunityPreviewSentenceEnd = Regex("""[。！？!?][”’"']?|\.(?=\s|$)""")

private fun cleanOpportunityPreview(text: String, maxSentences: Int): String {
    val plain = text.withoutUnifiedNewsBasicMarkdown()
        .replace(Regex("""(?m)^\s*(?:[-*+]|\d+[.)、])\s+"""), "")
        .replace(Regex("\\s+"), " ")
        .trim()
    if (plain.isBlank() || maxSentences <= 0) return plain
    val end = OpportunityPreviewSentenceEnd.findAll(plain).drop(maxSentences - 1).firstOrNull()?.range?.last
    return if (end == null) plain else plain.substring(0, end + 1)
}

internal fun NewsOpportunity.matchesOpportunityQuery(keyword: String): Boolean =
    listOfNotNull(
        title,
        category,
        fact,
        relevance,
        action,
        preview?.title,
        preview?.opportunity,
        preview?.reason,
        article.title,
        article.source,
    ).any { it.contains(keyword, ignoreCase = true) }
