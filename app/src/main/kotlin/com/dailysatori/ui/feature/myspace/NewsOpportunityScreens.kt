package com.dailysatori.ui.feature.myspace

import com.dailysatori.core.diagnostics.performanceTab
import com.dailysatori.service.diagnostics.PerformanceScreen
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.ui.component.appbar.PageAction

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.R
import com.dailysatori.service.diary.DiaryThoughtState
import com.dailysatori.service.opportunity.NewsOpportunity
import com.dailysatori.service.i18n.I18nService
import org.koin.compose.koinInject
import com.dailysatori.service.ideatopic.opportunityIdeaCaptureInput
import com.dailysatori.ui.feature.ideatopic.IdeaTopicCaptureSheet
import com.dailysatori.ui.component.scaffold.AppScaffold
import com.dailysatori.ui.feature.article.openArticleUrl
import com.dailysatori.ui.feature.unifiednews.opportunityTargetText
import com.dailysatori.ui.feature.unifiednews.relevanceInferenceText
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NewsOpportunityListScreen(onBack: () -> Unit, onThoughts: () -> Unit, onOpen: (String) -> Unit, onArticle: (Long) -> Unit, onTopic: (String) -> Unit = {}, viewModel: MySpaceViewModel = koinViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val thoughts by viewModel.thoughtState.collectAsStateWithLifecycle()
    val task by viewModel.task.collectAsStateWithLifecycle()
    val failed by viewModel.operationFailed.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(OpportunityFilter.PENDING) }
    var editingFocus by rememberSaveable { mutableStateOf(false) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var choosingContext by rememberSaveable { mutableStateOf(false) }
    var capturingOpportunity by remember { mutableStateOf<NewsOpportunity?>(null) }
    val topicLinks by viewModel.opportunityTopicLinks.collectAsStateWithLifecycle()
    val visibleFilters = remember(state.items, topicLinks) { visibleOpportunityFilters(state.items, topicLinks) }
    LaunchedEffect(visibleFilters) {
        if (filter !in visibleFilters) filter = OpportunityFilter.PENDING
    }
    val action = recommendationAction(state.hasAnalysisContext, state.isUpdating, task?.status)
    val busy = action == RecommendationAction.WAIT
    val analysisError = recommendationError(state, task, stringResource(R.string.my_space_error))
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val backgroundMessage = stringResource(R.string.news_focus_background_running)
    val requestUpdate = {
        when (action) {
            RecommendationAction.UPDATE -> confirming = true
            RecommendationAction.SET_UP_CONTEXT -> choosingContext = true
            RecommendationAction.WAIT -> { scope.launch { snackbar.showSnackbar(backgroundMessage) }; Unit }
        }
    }
    val organizeThoughts = { viewModel.organizeThoughts(); onThoughts() }
    LaunchedEffect(viewModel) { viewModel.observeRecommendations() }
    LaunchedEffect(state.hasAnalysisContext) { if (state.hasAnalysisContext) choosingContext = false }
    BackHandler(onBack = onBack)
    AppScaffold(title = stringResource(R.string.my_space_recommendations_title), onBack = onBack,
        snackbarHost = { SnackbarHost(snackbar) }, pageActions = if (state.hasAnalysisContext) listOf(PageAction(stringResource(R.string.my_space_analyze), Icons.Default.Refresh, onClick = requestUpdate)) else emptyList()) { modifier ->
        Column(modifier.fillMaxSize()) {
            TabRow(
                selectedTabIndex = visibleFilters.indexOf(filter).coerceAtLeast(0),
                containerColor = MaterialTheme.colorScheme.background,
                divider = { HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline) },
            ) {
                visibleFilters.forEach { value ->
                    Tab(selected = filter == value, onClick = { filter = value }, text = {
                        Text(opportunityFilterLabel(value), style = MaterialTheme.typography.labelLarge)
                    })
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth().performanceTab(PerformanceScreen.OPPORTUNITY_FILTER, PerformanceResult.OK, filter),
                contentPadding = PaddingValues(Spacing.m),
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                item {
                    Text(
                        stringResource(R.string.news_focus_continuous_detail) + " · " + stringResource(R.string.news_focus_ranking_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.xs),
                    )
                }
            if (filter == OpportunityFilter.SAVED) item {
                Surface(
                    shape = RoundedCornerShape(Radius.card),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.s),
                ) {
                    Text(
                        stringResource(R.string.my_space_legacy_saved_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Spacing.m),
                    )
                }
            }
            item { RecommendationContextCard(state.hasAnalysisContext, state.focus, thoughts, busy, { editingFocus = true }, organizeThoughts) }
            if (busy) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(task?.progress_message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.my_space_updating_recommendations),
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { viewModel.cancelAnalysis() }) { Text(stringResource(R.string.my_space_cancel)) }
                }
            }
            val error = analysisError
            if (error != null || failed) item {
                Text(error ?: stringResource(R.string.my_space_error), color = MaterialTheme.colorScheme.error)
                Row {
                    TextButton(onClick = requestUpdate, enabled = !busy) { Text(stringResource(R.string.my_space_retry)) }
                    TextButton(onClick = { viewModel.clearError() }) { Text(stringResource(R.string.my_space_close)) }
                }
            }
            if (state.hasAnalysisContext || state.items.isNotEmpty()) {
                val entries = opportunityItems(state.items, filter, topicLinks)
                item { Text(
                    if (filter == OpportunityFilter.PENDING) stringResource(R.string.news_focus_recommended_count, entries.size)
                    else opportunityFilterLabel(filter),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Spacing.s),
                ) }
                if (entries.isEmpty()) item {
                    val hint = if (filter == OpportunityFilter.PENDING) stringResource(when {
                        !state.hasAnalysisContext -> R.string.my_space_analyze_missing
                        state.candidateCount == 0 -> R.string.my_space_opportunity_hint
                        state.items.isEmpty() -> R.string.my_space_no_relation
                        else -> R.string.my_space_no_pending_hint
                    }) else ""
                    MyEmptyBlock(stringResource(when (filter) {
                        OpportunityFilter.PENDING -> R.string.my_space_no_pending
                        OpportunityFilter.SAVED -> R.string.my_space_no_legacy_saved
                        OpportunityFilter.ACTED -> R.string.my_space_no_acted
                        OpportunityFilter.IGNORED -> R.string.my_space_no_ignored
                    }), hint, "", {})
                }
                itemsIndexed(entries, key = { _, it -> it.id }) { index, entry ->
                    val topicId = topicLinks[entry.id]
                    val isCaptured = topicId != null
                    NewsOpportunityCard(
                        item = entry,
                        rank = index + 1,
                        onOpen = { onOpen(entry.id) },
                        isCaptured = isCaptured,
                        onTopicAction = {
                            if (topicId != null) {
                                onTopic(topicId)
                            } else {
                                capturingOpportunity = entry
                            }
                        },
                    )
                }
            }
            }
        }
    }
    capturingOpportunity?.let { opp ->
        val input = opportunityIdeaCaptureInput(opp)
        IdeaTopicCaptureSheet(
            source = input.source,
            initialContent = input.content,
            onCaptured = {
                capturingOpportunity = null
                onTopic(it)
            },
            onDismiss = { capturingOpportunity = null },
        )
    }
    if (choosingContext) AlertDialog(
        onDismissRequest = { choosingContext = false },
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.my_space_recommendation_context_title), style = MaterialTheme.typography.titleLarge.editorial()) },
        text = { Text(stringResource(if (thoughts.isUpdating) R.string.my_space_waiting_for_thoughts else R.string.my_space_recommendation_context_hint)) },
        confirmButton = { TextButton(onClick = { choosingContext = false; organizeThoughts() }) { Text(stringResource(R.string.my_space_organize)) } },
        dismissButton = { TextButton(onClick = { choosingContext = false; editingFocus = true }) { Text(stringResource(R.string.my_space_focus)) } },
    )
    if (editingFocus) FocusDialog(state.focus, failed, { editingFocus = false }) { value -> viewModel.saveFocus(value) { editingFocus = false } }
    if (confirming) AlertDialog(onDismissRequest = { confirming = false },
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.my_space_analyze), style = MaterialTheme.typography.titleLarge.editorial()) },
        text = { Text(stringResource(R.string.my_space_analysis_confirm)) },
        confirmButton = { TextButton(onClick = { confirming = false; viewModel.analyze() }) { Text(stringResource(R.string.my_space_confirm)) } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.my_space_cancel)) } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecommendationContextCard(
    hasContext: Boolean,
    focus: String,
    thoughts: DiaryThoughtState,
    busy: Boolean,
    onEditFocus: () -> Unit,
    onOrganizeThoughts: () -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(horizontal = Spacing.m, vertical = if (hasContext) Spacing.xs else Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            if (hasContext) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.news_focus_direction, focus.ifBlank { stringResource(R.string.my_space_thought_basis) }),
                        Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = onEditFocus, enabled = !busy) { Text(stringResource(R.string.news_focus_adjust)) }
                }
            } else {
                Text(stringResource(R.string.my_space_recommendation_context_title), style = MaterialTheme.typography.titleMedium.editorial())
                Text(stringResource(R.string.my_space_recommendation_context_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (thoughts.isUpdating) Text(stringResource(R.string.my_space_waiting_for_thoughts), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                thoughts.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Button(onClick = onEditFocus, enabled = !busy) { Text(stringResource(R.string.my_space_set_focus)) }
                    if (!thoughts.isUpdating) OutlinedButton(onClick = onOrganizeThoughts) { Text(stringResource(R.string.my_space_organize)) }
                }
                if (!thoughts.useInChat) Text(stringResource(R.string.my_space_permission), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun opportunityFilterLabel(filter: OpportunityFilter) = stringResource(when (filter) {
    OpportunityFilter.PENDING -> R.string.news_focus_recommended
    OpportunityFilter.SAVED -> R.string.my_space_legacy_saved
    OpportunityFilter.ACTED -> R.string.my_space_acted
    OpportunityFilter.IGNORED -> R.string.my_space_ignored
})

@Composable
private fun FocusDialog(initial: String, failed: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.my_space_focus), style = MaterialTheme.typography.titleLarge.editorial()) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                Text(stringResource(R.string.my_space_focus_hint))
                OutlinedTextField(text, { if (it.length <= 2_000) text = it }, modifier = Modifier.fillMaxWidth(), minLines = 3, label = { Text(stringResource(R.string.my_space_focus_placeholder)) })
                Text(stringResource(R.string.my_space_use_thoughts), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.my_space_focus_change), style = MaterialTheme.typography.bodySmall)
                if (failed) Text(stringResource(R.string.my_space_error), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(stringResource(R.string.my_space_save_changes)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.my_space_cancel)) } },
    )
}

@Composable
fun NewsOpportunityDetailScreen(id: String, onBack: () -> Unit, onChat: () -> Unit, onArticle: (Long) -> Unit, onTopic: (String) -> Unit = {}, viewModel: MySpaceViewModel = koinViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val failure by viewModel.operationFailed.collectAsStateWithLifecycle()
    val activeReminders by viewModel.activeReminderIds.collectAsStateWithLifecycle()
    val item = state.items.firstOrNull { it.id == id }
    var evidence by rememberSaveable(id) { mutableStateOf(false) }
    var reminder by rememberSaveable(id) { mutableStateOf(false) }
    var capturingOpportunity by remember { mutableStateOf<NewsOpportunity?>(null) }
    val topicLinks by viewModel.opportunityTopicLinks.collectAsStateWithLifecycle()
    val topicId = topicLinks[id]
    val isCaptured = topicId != null
    val context = LocalContext.current
    val i18n: I18nService = koinInject()
    val pageActions = if (item != null) {
        listOf(
            PageAction(
                label = i18n.t(opportunityActionLabelKey(isCaptured)),
                icon = Icons.Outlined.Lightbulb,
                onClick = {
                    if (topicId != null) onTopic(topicId) else capturingOpportunity = item
                },
            ),
            PageAction(
                label = stringResource(if (item.ignored) R.string.my_space_restore else R.string.my_space_irrelevant),
                icon = if (item.ignored) Icons.Outlined.Restore else Icons.Outlined.VisibilityOff,
                onClick = { viewModel.setIgnored(id, !item.ignored) },
            ),
        )
    } else emptyList()
    BackHandler(onBack = onBack)
    AppScaffold(
        title = stringResource(R.string.my_space_idea_detail),
        onBack = onBack,
        pageActions = pageActions,
        showAssistant = false,
        bottomBar = {
            if (item != null) {
                OpportunityDetailBottomBar(
                    hasActiveReminder = opportunityReminderId(id) in activeReminders || item.reminderId in activeReminders,
                    onChat = onChat,
                    onConvert = { reminder = true },
                )
            }
        },
    ) { modifier ->
        if (item == null) {
            Text(stringResource(R.string.my_space_unavailable), modifier.padding(Spacing.l))
        } else {
            NewsOpportunityDetailBody(
                item = item,
                failure = failure,
                evidenceExpanded = evidence,
                onToggleEvidence = { evidence = !evidence },
                onOpenOriginal = {
                    val localId = item.article.localArticleId
                    if (localId != null) onArticle(localId) else openArticleUrl(context, item.article.url)
                },
                modifier = modifier.fillMaxSize().performanceContent(),
            )
        }
    }
    if (reminder && item != null) OpportunityReminderSheet(item, viewModel) { reminder = false }
    capturingOpportunity?.let { opp ->
        val input = opportunityIdeaCaptureInput(opp)
        IdeaTopicCaptureSheet(
            source = input.source,
            initialContent = input.content,
            onCaptured = {
                capturingOpportunity = null
                onTopic(it)
            },
            onDismiss = { capturingOpportunity = null },
        )
    }
}

@Composable
internal fun OpportunityDetailBottomBar(
    hasActiveReminder: Boolean,
    onChat: () -> Unit,
    onConvert: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = Spacing.l, vertical = Spacing.m),
                horizontalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                OutlinedButton(
                    onClick = onChat,
                    modifier = Modifier.weight(1f).heightIn(min = Height.button),
                    shape = RoundedCornerShape(Radius.circular),
                ) {
                    Text(stringResource(R.string.my_space_discuss))
                }
                Button(
                    onClick = onConvert,
                    modifier = Modifier.weight(1f).heightIn(min = Height.button),
                    shape = RoundedCornerShape(Radius.circular),
                ) {
                    Text(stringResource(if (hasActiveReminder) R.string.my_space_view_reminder else R.string.my_space_convert))
                }
            }
        }
    }
}

internal data class OpportunityDetailModel(
    val category: String,
    val title: String,
    val paragraphs: List<String>,
    val caveat: String,
)

internal fun buildOpportunityDetailModel(item: NewsOpportunity): OpportunityDetailModel {
    val title = item.preview?.title?.trim()?.takeIf { it.isNotBlank() } ?: item.title.trim()
    val lead = mergeDetailSegments(
        listOf(item.preview?.opportunity.orEmpty(), opportunityTargetText(item.relevance))
            .filterNot { it.trim() == title },
    ).ifBlank { item.title.trim().takeIf { it != title }.orEmpty() }
    val why = mergeDetailSegments(
        listOf(relevanceInferenceText(item.relevance), item.preview?.reason.orEmpty())
            .filterNot { seg -> val t = seg.trim(); t == title || (lead.isNotBlank() && lead.contains(t)) },
    )
    val nextStep = item.action.trim().takeUnless {
        it == title || (lead.isNotBlank() && lead.contains(it)) || (why.isNotBlank() && why.contains(it))
    }.orEmpty()
    val paragraphs = listOf(lead, why, nextStep).filter(String::isNotBlank)
    return OpportunityDetailModel(
        category = item.category.trim(),
        title = title,
        paragraphs = paragraphs,
        caveat = item.caveat.trim(),
    )
}

private fun mergeDetailSegments(parts: List<String>): String {
    val merged = mutableListOf<String>()
    parts.map(String::trim).filter(String::isNotBlank).forEach { part ->
        if (merged.any { it.contains(part) }) return@forEach
        merged.removeAll { part.contains(it) }
        merged += part
    }
    return merged.joinToString("\n")
}

@Composable
internal fun NewsOpportunityDetailBody(
    item: NewsOpportunity,
    failure: Boolean,
    evidenceExpanded: Boolean,
    onToggleEvidence: () -> Unit,
    onOpenOriginal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val detail = remember(item) { buildOpportunityDetailModel(item) }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = Spacing.l, end = Spacing.l, top = Spacing.m, bottom = Spacing.xxl),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        item(key = "detail-header") {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                if (detail.category.isNotBlank()) {
                    Text(
                        text = detail.category,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (detail.title.isNotBlank()) {
                    Text(
                        text = detail.title,
                        style = MaterialTheme.typography.headlineLarge.editorial(),
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        if (failure) {
            item(key = "detail-failure") {
                Text(
                    text = stringResource(R.string.my_space_error),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        itemsIndexed(detail.paragraphs, key = { index, _ -> "detail-paragraph-$index" }) { index, paragraph ->
            Text(
                text = paragraph,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (index == 0) FontWeight.Medium else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        if (detail.caveat.isNotBlank()) {
            item(key = "detail-caveat") {
                val caveatText = if (detail.caveat.startsWith("注意") || detail.caveat.startsWith("风险") ||
                    detail.caveat.startsWith("Note", ignoreCase = true) || detail.caveat.startsWith("Caveat", ignoreCase = true)
                ) detail.caveat else stringResource(R.string.my_space_caveat_inline, detail.caveat)
                Text(
                    text = caveatText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item(key = "detail-evidence") {
            OpportunityEvidenceSection(
                item = item,
                expanded = evidenceExpanded,
                onToggle = onToggleEvidence,
                onOpenOriginal = onOpenOriginal,
            )
        }
    }
}

@Composable
private fun OpportunityEvidenceSection(
    item: NewsOpportunity,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenOriginal: () -> Unit,
) {
    val toggleLabel = stringResource(if (expanded) R.string.my_space_collapse_evidence else R.string.my_space_expand_evidence)
    Column(Modifier.fillMaxWidth().padding(top = Spacing.s)) {
        HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outlineVariant)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Height.touchTarget)
                .clip(RoundedCornerShape(Radius.inset))
                .clickable(role = Role.Button, onClickLabel = toggleLabel, onClick = onToggle)
                .padding(vertical = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Text(
                text = stringResource(R.string.news_focus_news_basis),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.article.title.isNotBlank()) {
                Text(
                    text = item.article.title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Icon(
                imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = toggleLabel,
                modifier = Modifier.size(IconSize.m),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        if (expanded) {
            val fact = item.fact.trim()
            val quote = item.quote.trim()
            val sourceMeta = listOfNotNull(
                item.article.source.trim().takeIf { it.isNotBlank() },
                item.article.publishedAt?.trim()?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            val hasOriginal = item.article.localArticleId != null ||
                item.article.url?.startsWith("https://") == true ||
                item.article.url?.startsWith("http://") == true
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs, bottom = Spacing.s),
                verticalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                if (fact.isNotBlank()) {
                    Text(
                        text = fact,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (quote.isNotBlank() && quote != fact) {
                    Text(
                        text = quote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (fact.isBlank() && quote.isBlank()) {
                    Text(
                        text = stringResource(R.string.my_space_evidence_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (sourceMeta.isNotBlank()) {
                    Text(
                        text = sourceMeta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hasOriginal) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = Height.touchTarget)
                            .clip(RoundedCornerShape(Radius.inset))
                            .clickable(role = Role.Button, onClick = onOpenOriginal)
                            .padding(end = Spacing.s),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                    ) {
                        Text(
                            text = stringResource(R.string.my_space_read_original),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.CallMade,
                            contentDescription = null,
                            modifier = Modifier.size(IconSize.xs),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else {
                    Text(
                        text = stringResource(
                            if (fact.isNotBlank() || quote.isNotBlank()) R.string.my_space_source_unavailable
                            else R.string.my_space_source_link_missing,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
