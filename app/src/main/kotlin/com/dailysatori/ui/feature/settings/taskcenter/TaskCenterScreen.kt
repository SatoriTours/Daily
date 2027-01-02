package com.dailysatori.ui.feature.settings.taskcenter

import com.dailysatori.core.diagnostics.performanceTab
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.service.diagnostics.PerformanceScreen
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.R
import com.dailysatori.data.repository.ArticleAiActivity
import com.dailysatori.service.asynctask.AsyncTaskListItem
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.asynctask.asyncTaskStatusDisplayName
import com.dailysatori.service.asynctask.asyncTaskTypeDisplayName
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.indicator.EmptyState
import com.dailysatori.ui.component.settings.SettingsScaffold as AppScaffold
import com.dailysatori.ui.theme.BorderWidth
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import com.dailysatori.ui.theme.editorial
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.koin.androidx.compose.koinViewModel

@Composable
fun TaskCenterScreen(
    onBack: () -> Unit,
    recentFailures: Boolean = false,
    initialType: String? = null,
    headlineId: Long? = null,
    generatedAt: Long? = null,
    onOpenArticle: ((Long) -> Unit)? = null,
    onOpenRemoteNewsSettings: (() -> Unit)? = null,
    onOpenOpportunities: (() -> Unit)? = null,
) {
    val viewModel: TaskCenterViewModel = koinViewModel()
    val context = LocalContext.current
    var linkedHeadline by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(viewModel, headlineId, generatedAt) {
        if (headlineId != null && generatedAt != null) {
            linkedHeadline = viewModel.openHeadlineTask(headlineId, generatedAt)
            if (!linkedHeadline) android.widget.Toast.makeText(
                context, R.string.task_center_missing_headline, android.widget.Toast.LENGTH_LONG,
            ).show()
        } else viewModel.applyEntryFilter(recentFailures, initialType)
    }
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val bulkCancel = viewModel.bulkCancel.collectAsStateWithLifecycle().value
    val articleAiCancel = viewModel.articleAiCancel.collectAsStateWithLifecycle().value
    val selected = state.selectedTask
    var logOpen by rememberSaveable(selected?.id) { mutableStateOf(false) }
    var logQuery by rememberSaveable(selected?.id) { mutableStateOf("") }
    var logFilter by rememberSaveable(selected?.id) { mutableStateOf(TaskCenterLogFilter.All) }
    val logCopy = taskCenterCopy()
    val backFromDetail: () -> Unit = {
        when {
            logOpen -> logOpen = false
            linkedHeadline && !viewModel.showingRelatedSync() -> onBack()
            else -> viewModel.closeTask()
        }
    }
    BackHandler(enabled = selected != null, onBack = backFromDetail)

    AppScaffold(
        title = if (logOpen) {
            stringResource(R.string.task_center_log_title)
        } else {
            stringResource(R.string.task_center_title)
        },
        onBack = if (selected == null) onBack else backFromDetail,
        searchQuery = logQuery,
        onSearchQueryChange = if (logOpen) ({ logQuery = it }) else null,
        inlinePageActions = logOpen,
        searchActionLabel = if (logOpen) logCopy.logSearchAction else null,
        showAssistant = !logOpen,
        pageActions = if (logOpen) {
            listOf(
                taskCenterLogFilterAction(
                    filter = logFilter,
                    allLabel = logCopy.logFilterAll,
                    abnormalLabel = logCopy.logFilterAbnormal,
                    filterLabelFormat = logCopy.logFilter,
                ) { logFilter = it },
            )
        } else if (selected == null) {
            listOf(
                taskCenterBulkCancelAction(
                    state = bulkCancel,
                    activeTotal = state.activeTotal,
                    articleQueueAvailable = state.articleAiActivity?.hasWork == true,
                    onRequest = viewModel::requestBulkCancel,
                    onRequestArticleAi = viewModel::requestArticleAiCancel,
                ),
            )
        } else {
            emptyList()
        },
    ) { modifier ->
        val task = state.selectedTask
        when {
            task != null && logOpen -> TaskCenterTaskLogScreen(
                task = task,
                title = taskCenterTaskName(task.type),
                source = taskCenterTaskSource(task.type, task.payload_json, state.sourceNames),
                taskLog = state.taskLog,
                httpLog = state.httpLog,
                query = logQuery,
                filter = logFilter,
                modifier = modifier.performanceTab(PerformanceScreen.TASK_LOG, PerformanceResult.OK, task.id),
            )
            task != null -> {
                val sourceTarget = taskCenterSourceTarget(task.type, task.payload_json)
                val openSourceTarget: ((TaskCenterSourceTarget) -> Unit)? = when (sourceTarget) {
                    is TaskCenterSourceTarget.Article -> onOpenArticle?.let { open -> { open(sourceTarget.articleId) } }
                    TaskCenterSourceTarget.RemoteNewsSettings -> onOpenRemoteNewsSettings?.let { open -> { open() } }
                    TaskCenterSourceTarget.Opportunities -> onOpenOpportunities?.let { open -> { open() } }
                    null -> null
                }
                TaskCenterTaskDetail(
                    task = task,
                    title = taskCenterTaskName(task.type),
                    source = taskCenterTaskSource(task.type, task.payload_json, state.sourceNames),
                    taskLog = state.taskLog,
                    failureSuperseded = state.selectedFailureSuperseded,
                    needsAttention = state.attentionTasks.any { it.id == task.id },
                    onAcknowledge = { viewModel.acknowledgeFailure(task.id, task.updated_at) },
                    onResumeAssistant = { viewModel.resumeAssistantBackground(task.id) },
                    onCancel = { viewModel.cancel(task.id) },
                    canRetry = taskCenterCanRetry(task, state.selectedFailureSuperseded),
                    onRetry = { viewModel.retryTask(task) },
                    sourceTarget = sourceTarget,
                    onOpenSourceTarget = openSourceTarget,
                    assistantResumeBlocked = state.assistantResumeBlocked,
                    httpLog = state.httpLog,
                    captureState = state.captureState,
                    onArmCapture = { viewModel.armCapture(task.id, task.type) },
                    onDisarmCapture = { viewModel.disarmCapture(task.id) },
                    onOpenLog = { logOpen = true },
                    relatedSync = state.relatedSync,
                    onOpenRelatedSync = viewModel::openRelatedSync,
                    modifier = modifier.performanceTab(PerformanceScreen.TASK_DETAIL, PerformanceResult.OK, task.id),
                )
            }
            else -> TaskCenterTaskList(
                state = state,
                viewModel = viewModel,
                onOpenArticle = onOpenArticle,
                onOpenQueueManagement = onOpenRemoteNewsSettings,
                modifier = modifier,
            )
        }
    }
    TaskCenterBulkCancelDialog(bulkCancel, viewModel::dismissBulkCancel, viewModel::confirmBulkCancel)
    TaskCenterArticleAiCancelDialog(
        state = articleAiCancel,
        onDismiss = viewModel::dismissArticleAiCancel,
        onConfirm = viewModel::confirmArticleAiCancel,
    )
}

@Composable
private fun taskCenterBulkCancelAction(
    state: TaskCenterBulkCancelState,
    activeTotal: Long?,
    articleQueueAvailable: Boolean,
    onRequest: () -> Unit,
    onRequestArticleAi: () -> Unit,
): PageAction = PageAction(
    label = stringResource(R.string.page_actions_more),
    enabled = state == TaskCenterBulkCancelState.Idle,
    menuContent = { closeMenu ->
        DropdownMenuItem(
            text = { Text(stringResource(R.string.task_center_bulk_cancel_title)) },
            enabled = activeTotal != 0L,
            onClick = { closeMenu(); onRequest() },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.task_center_article_ai_cancel_menu)) },
            enabled = articleQueueAvailable,
            onClick = { closeMenu(); onRequestArticleAi() },
        )
    },
    onClick = {},
)

@Composable
internal fun TaskCenterArticleAiCancelDialog(
    state: TaskCenterArticleAiCancelState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val message = when (state) {
        is TaskCenterArticleAiCancelState.Confirm -> stringResource(
            R.string.task_center_article_ai_cancel_message,
            state.activeCount,
            state.retainedQueued,
        )
        TaskCenterArticleAiCancelState.Empty -> stringResource(R.string.task_center_article_ai_cancel_empty)
        TaskCenterArticleAiCancelState.Noop -> stringResource(R.string.task_center_article_ai_cancel_noop)
        TaskCenterArticleAiCancelState.Failed -> stringResource(R.string.task_center_article_ai_cancel_failed)
        else -> return
    }
    val confirm = state is TaskCenterArticleAiCancelState.Confirm
    val busy = state == TaskCenterArticleAiCancelState.Cancelling
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.task_center_article_ai_cancel_title)) },
        text = { Text(message) },
        confirmButton = {
            if (confirm) {
                TextButton(onClick = onConfirm, enabled = !busy) {
                    Text(
                        stringResource(R.string.task_center_article_ai_cancel_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.task_center_article_ai_cancel_keep))
                }
            }
        },
        dismissButton = if (confirm) {
            { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.task_center_article_ai_cancel_keep)) } }
        } else null,
    )
}

@Composable
internal fun TaskCenterBulkCancelDialog(
    state: TaskCenterBulkCancelState,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val message = when (state) {
        is TaskCenterBulkCancelState.Confirm -> stringResource(
            R.string.task_center_bulk_cancel_message, state.queued, state.running, state.retrying,
        )
        TaskCenterBulkCancelState.Empty -> stringResource(R.string.task_center_bulk_cancel_empty)
        TaskCenterBulkCancelState.Failed -> stringResource(R.string.task_center_bulk_cancel_failed)
        else -> return
    }
    val confirm = state is TaskCenterBulkCancelState.Confirm
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(stringResource(R.string.task_center_bulk_cancel_title)) },
        text = { Text(message) },
        confirmButton = {
            if (confirm) TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.task_center_bulk_cancel_confirm), color = MaterialTheme.colorScheme.error)
            } else TextButton(onClick = onDismiss) { Text(stringResource(R.string.task_center_bulk_cancel_back)) }
        },
        dismissButton = if (confirm) {
            { TextButton(onClick = onDismiss) { Text(stringResource(R.string.task_center_bulk_cancel_back)) } }
        } else null,
    )
}

@Composable
private fun TaskCenterTaskList(
    state: TaskCenterState,
    viewModel: TaskCenterViewModel,
    onOpenArticle: ((Long) -> Unit)?,
    onOpenQueueManagement: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val copy = taskCenterCopy()
    val offline = com.dailysatori.core.diagnostics.DiagnosticRuntime.validatedNetwork.collectAsStateWithLifecycle().value == false
    val tab = when (state.tab) {
        TaskCenterTab.Current -> PerformanceScreen.TASK_CURRENT
        TaskCenterTab.Pending -> PerformanceScreen.TASK_PENDING
        TaskCenterTab.History -> PerformanceScreen.TASK_HISTORY
    }
    val hasItems = when (state.tab) {
        TaskCenterTab.Current -> state.currentItems.isNotEmpty() || state.recentTasks.isNotEmpty()
        TaskCenterTab.Pending -> state.pendingItems.isNotEmpty()
        TaskCenterTab.History -> state.historyItems.isNotEmpty()
    }
    Column(modifier = modifier.fillMaxSize().performanceTab(tab, when {
        !state.tasksLoaded -> null
        !hasItems -> PerformanceResult.EMPTY
        else -> PerformanceResult.OK
    })) {
        TaskCenterTabRow(
            tab = state.tab,
            activeTotal = state.activeTotal,
            pendingTotal = state.pendingTotal,
            onSelect = viewModel::selectTab,
        )
        if (state.tab == TaskCenterTab.Current) TaskCenterBackgroundStatus(viewModel, offline, copy)
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = Spacing.m, end = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                Text(
                    when (state.tab) {
                        TaskCenterTab.Current -> copy.sectionCurrent
                        TaskCenterTab.Pending -> copy.sectionPending
                        TaskCenterTab.History -> copy.sectionHistory
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.tab == TaskCenterTab.Current) {
                    val summary = taskCountSummaryText(
                        counts = state.currentCountBreakdown,
                        includePending = false,
                        separator = " · ",
                    )
                    if (summary.isNotBlank()) {
                        Text(
                            summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            TextButton(onClick = viewModel::toggleFilters) {
                Text(if (state.filtersExpanded) copy.filterCollapse else copy.filter)
            }
        }
        if (state.filtersExpanded) {
            TaskCenterFilterBar(state = state, viewModel = viewModel)
        }
        if (state.updatedSince != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.management_recent_tasks),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                )
                TextButton(onClick = viewModel::showAllTasks) {
                    Text(stringResource(R.string.management_all_tasks))
                }
            }
        }
        if (!hasItems) {
            EmptyState(
                icon = Icons.Default.Refresh,
                title = copy.emptyTitle,
                subtitle = when (state.tab) {
                    TaskCenterTab.Current -> copy.emptyCurrent
                    TaskCenterTab.Pending -> copy.emptyPending
                    TaskCenterTab.History -> copy.emptyHistory
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = Spacing.l),
            ) {
                when (state.tab) {
                    TaskCenterTab.Current -> items(state.currentItems, key = { it.key }) { item ->
                        when (item) {
                            is TaskCenterCurrentItem.Queue -> TaskCenterArticleQueueCard(
                                item = item.item,
                                onManage = onOpenQueueManagement,
                                modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
                            )
                            is TaskCenterCurrentItem.Task -> TaskCenterTaskRow(
                                task = item.item,
                                title = taskCenterTaskTitle(item.item.type, item.item.payloadJson, state.sourceNames),
                                offline = offline,
                                onOpen = { viewModel.openTask(item.item.id) },
                            )
                        }
                        TaskCenterRowDivider()
                    }
                    TaskCenterTab.Pending -> items(state.pendingItems, key = { it.key }) { item ->
                        when (item) {
                            is TaskCenterPendingItem.ArticleFailure -> TaskCenterArticleFailureRow(
                                failure = item.item,
                                occurrences = item.occurrences,
                                onOpen = { onOpenArticle?.invoke(item.item.articleId) },
                                onRetry = if (state.articleAiActivity?.blocked.isNullOrBlank())
                                    ({ viewModel.retryArticleReading(item.item.articleId, item.item.jobId) }) else null,
                            )
                            is TaskCenterPendingItem.Task -> TaskCenterTaskRow(
                                task = item.item,
                                occurrences = item.occurrences,
                                title = taskCenterTaskTitle(item.item.type, item.item.payloadJson, state.sourceNames),
                                onOpen = { viewModel.openTask(item.item.id) },
                            )
                        }
                        TaskCenterRowDivider()
                    }
                    TaskCenterTab.History -> items(state.historyItems, key = { it.key }) { item ->
                        when (item) {
                            is TaskCenterHistoryItem.Task -> TaskCenterTaskRow(
                                task = item.item,
                                title = taskCenterTaskTitle(item.item.type, item.item.payloadJson, state.sourceNames),
                                onOpen = { viewModel.openTask(item.item.id) },
                            )
                            is TaskCenterHistoryItem.Article -> TaskCenterArticleHistoryRow(
                                record = item.item,
                                onOpen = { onOpenArticle?.invoke(item.item.articleId) },
                            )
                        }
                        TaskCenterRowDivider()
                    }
                }
                if (state.tab == TaskCenterTab.Current && state.recentTasks.isNotEmpty()) {
                    item(key = "recent-heading") {
                        Text(stringResource(R.string.task_center_recent_completed),
                            modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(state.recentTasks, key = { "recent-${it.id}" }) { recent ->
                        TaskCenterTaskRow(
                            task = recent,
                            title = taskCenterTaskTitle(recent.type, recent.payloadJson, state.sourceNames),
                            onOpen = { viewModel.openTask(recent.id) },
                        )
                        TaskCenterRowDivider()
                    }
                }
                if (state.tab == TaskCenterTab.Current) {
                    item(key = "task-center-merge-hint") {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.m),
                            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
                        ) {
                            Text(
                                copy.mergeHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                copy.supersededHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (state.hasMore) {
                    item(key = "task-center-load-more") {
                        TaskCenterLoadMoreRow(
                            loadedCount = state.loadedCount,
                            requestedLimit = state.requestedLimit,
                            loadMore = { viewModel.loadMore() },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskCenterBackgroundStatus(viewModel: TaskCenterViewModel, offline: Boolean, copy: TaskCenterCopy) {
    val latest = viewModel.lastContentSuccess.collectAsStateWithLifecycle().value
    val context = LocalContext.current
    val activity = context.getSystemService(android.app.ActivityManager::class.java)
    val restricted = android.os.Build.VERSION.SDK_INT >= 28 && activity?.isBackgroundRestricted == true
    val owner = LocalLifecycleOwner.current
    var refreshKey by remember { mutableStateOf(0) }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refreshKey++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    val planFlow = remember(context, refreshKey) { observeTaskCenterBackgroundPlan(context) }
    val plan by planFlow.collectAsStateWithLifecycle(initialValue = TaskCenterBackgroundPlanSnapshot())
    var nowMs by remember { mutableStateOf(Clock.System.now().toEpochMilliseconds()) }
    val model = taskCenterBackgroundModel(plan.plans, nowMs, offline, restricted)
    val scheduledAt = (model.nextCheck as? TaskCenterNextCheck.Scheduled)?.atMs
    LaunchedEffect(plan.plans, scheduledAt, offline, restricted) {
        nowMs = Clock.System.now().toEpochMilliseconds()
        if (scheduledAt != null) {
            val wait = scheduledAt - nowMs + 1L
            if (wait > 0L) {
                delay(wait)
                nowMs = Clock.System.now().toEpochMilliseconds()
            }
        }
    }
    val success = latest?.let {
        stringResource(R.string.task_center_background_recent_success, taskCenterWhenText(it, copy))
    } ?: stringResource(R.string.task_center_background_no_success)
    val next = when (val check = model.nextCheck) {
        TaskCenterNextCheck.Checking -> stringResource(R.string.task_center_background_checking)
        is TaskCenterNextCheck.Scheduled -> stringResource(R.string.task_center_background_next_check, taskCenterWhenText(check.atMs, copy))
        is TaskCenterNextCheck.Overdue -> stringResource(R.string.task_center_background_overdue, taskCenterWhenText(check.atMs, copy))
        TaskCenterNextCheck.Unknown -> stringResource(R.string.task_center_background_unknown)
    }
    val reason = when (model.blocker) {
        TaskCenterBackgroundBlocker.SystemRestricted -> stringResource(R.string.task_center_background_restricted)
        TaskCenterBackgroundBlocker.Offline -> stringResource(R.string.task_center_background_offline)
        null -> when (model.nextCheck) {
            is TaskCenterNextCheck.Overdue -> stringResource(R.string.task_center_background_overdue_detail)
            TaskCenterNextCheck.Unknown -> stringResource(R.string.task_center_background_unknown_detail)
            else -> null
        }
    }
    TaskCenterBackgroundStatusContent(
        successText = success,
        nextCheckText = next,
        reason = reason,
        detailText = stringResource(R.string.task_center_background_details),
        errorReason = model.blocker != null,
    )
}

@Composable
internal fun TaskCenterBackgroundStatusContent(
    successText: String,
    nextCheckText: String,
    reason: String?,
    detailText: String,
    errorReason: Boolean,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = detailText) { expanded = !expanded }
            .padding(horizontal = Spacing.m, vertical = Spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        Text(
            listOf(successText, nextCheckText).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        reason?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = if (errorReason) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            Text(
                detailText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TaskCenterTabRow(
    tab: TaskCenterTab,
    activeTotal: Long?,
    pendingTotal: Long?,
    onSelect: (TaskCenterTab) -> Unit,
) {
    val copy = taskCenterCopy()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.m, vertical = Spacing.s)
            .clip(RoundedCornerShape(Radius.m))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(Spacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        TaskCenterTab.entries.forEach { value ->
            val total = when (value) {
                TaskCenterTab.Current -> activeTotal
                TaskCenterTab.Pending -> pendingTotal
                TaskCenterTab.History -> null
            }
            val count = taskCenterTabCountText(loaded = 0, total = total)
            val label = when (value) {
                TaskCenterTab.Current -> copy.tabCurrent
                TaskCenterTab.Pending -> copy.tabPending
                TaskCenterTab.History -> copy.tabHistory
            }
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .selectable(selected = value == tab, role = Role.Tab) { onSelect(value) },
                shape = RoundedCornerShape(Radius.s),
                color = if (value == tab) MaterialTheme.colorScheme.surface else androidx.compose.ui.graphics.Color.Transparent,
            ) {
                Text(
                    if (count.isBlank()) label else "${label} ${count}",
                    modifier = Modifier.padding(vertical = Spacing.s),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (value == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The reading queue is one item. It only exists while it has real queued/running work, and it obeys the
 * same type/status/time filters as task rows, so selecting 执行中 cannot show a paused queue.
 */
@Composable
internal fun TaskCenterArticleQueueCard(
    item: ArticleQueueItem,
    onManage: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val copy = taskCenterCopy()
    val activity = item.activity
    val phase = item.phase
    val headline = when (phase) {
        ArticleQueuePhase.Running -> activity.runningTitle?.takeIf { it.isNotBlank() }
            ?.let { stringResource(R.string.task_center_article_ai_current, it) }
            ?: stringResource(R.string.task_center_article_ai_current_unknown)
        ArticleQueuePhase.Paused -> stringResource(R.string.task_center_article_ai_paused)
        ArticleQueuePhase.HistoryPaused -> stringResource(R.string.task_center_article_ai_history_paused)
        ArticleQueuePhase.Retrying -> stringResource(R.string.task_center_article_ai_retrying, activity.retrying)
        ArticleQueuePhase.Waiting -> stringResource(R.string.task_center_article_ai_waiting)
        ArticleQueuePhase.Queued -> stringResource(R.string.task_center_article_ai_schedulable, activity.schedulableQueued)
    }
    val paused = phase == ArticleQueuePhase.Paused || phase == ArticleQueuePhase.HistoryPaused
    val meta = buildList {
        when (phase) {
            ArticleQueuePhase.Paused -> add(stringResource(R.string.task_center_article_ai_retained, activity.retainedQueued))
            ArticleQueuePhase.HistoryPaused -> add(
                stringResource(R.string.task_center_article_ai_retained_history, activity.retainedQueued),
            )
            else -> if (activity.schedulableQueued > 0 && phase != ArticleQueuePhase.Retrying) {
                add(stringResource(R.string.task_center_article_ai_schedulable, activity.schedulableQueued))
            }
        }
        if (!paused) {
            activity.nextAtMs?.let { next ->
                add(
                    if (next <= Clock.System.now().toEpochMilliseconds()) {
                        stringResource(R.string.task_center_article_ai_soon)
                    } else {
                        stringResource(R.string.task_center_article_ai_next, taskCenterWhenText(next, copy))
                    },
                )
            }
        }
        if (!paused && phase != ArticleQueuePhase.Retrying && activity.retrying > 0) {
            add(stringResource(R.string.task_center_article_ai_retrying, activity.retrying))
        }
        if (activity.historyQueued > 0 && !activity.historyOnly) {
            add(stringResource(R.string.task_center_article_ai_history_parked, activity.historyQueued))
        }
        when {
            phase == ArticleQueuePhase.Paused && activity.blocked.isNotBlank() ->
                add(stringResource(R.string.task_center_article_ai_paused_reason, taskCenterArticleAiBlockedReason(activity.blocked)))
            phase == ArticleQueuePhase.HistoryPaused && activity.blocked.isNotBlank() ->
                add(stringResource(R.string.task_center_article_ai_paused_reason, taskCenterArticleAiBlockedReason(activity.blocked)))
            phase == ArticleQueuePhase.HistoryPaused ->
                add(stringResource(R.string.task_center_article_ai_history_disabled))
        }
    }.joinToString(" · ")
    Surface(
        modifier = modifier.fillMaxWidth()
            .then(if (onManage != null) Modifier.clickable(onClick = onManage) else Modifier),
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.task_center_article_ai_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (onManage != null) {
                    Text(
                        stringResource(R.string.task_center_article_ai_manage),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                headline,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A real per-article job record; the wake task is never used to claim this article finished. */
@Composable
internal fun TaskCenterArticleHistoryRow(
    record: com.dailysatori.data.repository.ArticleAiHistoryRecord,
    onOpen: (() -> Unit)?,
) {
    val copy = taskCenterCopy()
    val title = record.articleTitle ?: stringResource(R.string.task_center_article_failure_unknown, record.articleId)
    val label = when (record.state) {
        "succeeded" -> stringResource(R.string.task_center_status_succeeded)
        "obsolete" -> stringResource(R.string.task_center_article_history_skipped)
        else -> stringResource(R.string.task_center_article_history_failed)
    }
    val labelColor = when (record.state) {
        "succeeded" -> MaterialTheme.colorScheme.tertiary
        "obsolete" -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    val meta = buildList {
        add(taskCenterWhenText(record.atMs, copy))
        if (record.requests > 0) add(stringResource(R.string.task_center_article_history_requests, record.requests))
    }.joinToString(" · ")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(horizontal = Spacing.m, vertical = Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.editorial(),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                stringResource(R.string.task_center_article_history_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(label, style = MaterialTheme.typography.labelSmall, color = labelColor)
            if (onOpen != null) {
                Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (record.state != "succeeded") {
            Text(
                stringResource(R.string.task_center_article_failure_reason, taskCenterArticleFailureReason(record.code)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * A real per-article failure; retry hands the original reading intent back to its queue.
 */
@Composable
internal fun TaskCenterArticleFailureRow(
    failure: ArticleAiFailureUi,
    onOpen: (() -> Unit)?,
    occurrences: Int = 1,
    onRetry: (() -> Unit)? = null,
) {
    val copy = taskCenterCopy()
    val title = failure.articleTitle ?: stringResource(R.string.task_center_article_failure_unknown, failure.articleId)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onOpen != null) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(horizontal = Spacing.m, vertical = Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.editorial(),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                stringResource(R.string.task_center_article_failure_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
            )
            if (onOpen != null) {
                Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            stringResource(R.string.task_center_article_failure_reason, taskCenterArticleFailureReason(failure.code)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.task_center_article_failure_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            if (occurrences > 1) stringResource(R.string.task_center_issue_repeated, occurrences,
                taskCenterWhenText(failure.attemptedAtMs, copy)) else taskCenterWhenText(failure.attemptedAtMs, copy),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (onRetry != null) TextButton(onClick = onRetry) { Text(stringResource(R.string.task_center_detail_retry)) }
    }
}

/** Blocked queue codes are internal; only the reasons a reader can act on are translated. */
@Composable
private fun taskCenterArticleAiBlockedReason(code: String): String = when {
    code == "wake_unavailable" -> stringResource(R.string.task_center_article_ai_blocked_wake)
    code == "user_cancelled" -> stringResource(R.string.task_center_article_ai_blocked_user)
    code == "configuration" -> stringResource(R.string.task_center_article_ai_blocked_config)
    code.startsWith("http_401") || code.startsWith("http_403") -> stringResource(R.string.task_center_article_ai_blocked_auth)
    code.startsWith("http_402") -> stringResource(R.string.task_center_article_ai_blocked_quota)
    code.startsWith("http_429") -> stringResource(R.string.task_center_article_ai_blocked_rate)
    else -> stringResource(R.string.task_center_article_failure_unknown_reason)
}

/** Real failure codes only; an unknown code is shown as is instead of being guessed. */
@Composable
private fun taskCenterArticleFailureReason(code: String): String = when {
    code == "configuration" -> stringResource(R.string.task_center_article_ai_blocked_config)
    code == "interrupted" -> stringResource(R.string.task_center_article_failure_interrupted)
    code == "budget" -> stringResource(R.string.task_center_article_failure_budget)
    code == "incomplete" -> stringResource(R.string.task_center_article_failure_incomplete)
    code.startsWith("http_401") || code.startsWith("http_403") -> stringResource(R.string.task_center_article_ai_blocked_auth)
    code.startsWith("http_402") -> stringResource(R.string.task_center_article_ai_blocked_quota)
    code.startsWith("http_429") -> stringResource(R.string.task_center_article_ai_blocked_rate)
    code.startsWith("http_5") -> stringResource(R.string.task_center_article_failure_server)
    code.isBlank() -> stringResource(R.string.task_center_article_failure_unknown_reason)
    else -> code
}

@Composable
internal fun TaskCenterRowDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.m)
            .height(BorderWidth.xs)
            .background(MaterialTheme.colorScheme.outline),
    )
}

@Composable
internal fun TaskCenterTaskRow(
    task: AsyncTaskListItem, title: String, onOpen: () -> Unit, offline: Boolean = false, occurrences: Int = 1,
) {
    val copy = taskCenterCopy()
    val waitsForNetwork = offline && com.dailysatori.core.worker.isNetworkAsyncTask(task.type, task.payloadJson) &&
        task.status in setOf(AsyncTaskStatus.queued.name, AsyncTaskStatus.retrying.name) &&
        (task.runAfterMs ?: 0L) <= Clock.System.now().toEpochMilliseconds()
    val row = taskCenterRowText(task, copy.strings)
    val progress = if (task.finishedAt == null) taskCenterProgress(task) else null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = Spacing.m, vertical = Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.editorial(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TaskCenterStatusPill(
                task.status,
                yielded = taskCenterIsYield(task.status, task.lastErrorCode, task.lastErrorMessage),
                waitingForNetwork = waitsForNetwork,
            )
            Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!waitsForNetwork && row.headline.isNotBlank()) {
            Text(row.headline, style = MaterialTheme.typography.bodyMedium)
        }
        if (row.detail.isNotBlank()) {
            Text(
                row.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            if (occurrences > 1) stringResource(R.string.task_center_issue_repeated, occurrences,
                taskCenterWhenText(task.updatedAt, copy)) else taskCenterRowMetaText(
                task,
                row.retryAtMs,
                taskCenterIsYield(task.status, task.lastErrorCode, task.lastErrorMessage),
                copy,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (progress != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(RoundedCornerShape(Radius.xxs))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress.fraction)
                            .height(4.dp)
                            .clip(RoundedCornerShape(Radius.xxs))
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
                Text(
                    progress.text,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun taskCenterRowMetaText(
    task: AsyncTaskListItem,
    retryAtMs: Long?,
    yielded: Boolean,
    copy: TaskCenterCopy,
): String = buildList {
    add("#${task.id}")
    val created = taskCenterWhenText(task.createdAt, copy)
    val startedAt = task.startedAt
    if (startedAt == null) {
        add(String.format(copy.metaCreated, created))
        val waited = Clock.System.now().toEpochMilliseconds() - task.createdAt
        if (taskCenterIsActive(task.status) && waited > 0) {
            add(String.format(copy.metaWaited, taskCenterDurationText(waited, copy.strings)))
        }
    } else {
        val finished = task.finishedAt
        if (finished != null) add(String.format(copy.metaFinished, taskCenterWhenText(finished, copy)))
        else add(String.format(copy.metaStarted, taskCenterWhenText(startedAt, copy)))
        val elapsedEnd = task.finishedAt ?: task.updatedAt
        val elapsed = elapsedEnd - task.createdAt
        if (elapsed >= 0) add(String.format(copy.metaElapsed, taskCenterDurationText(elapsed, copy.strings)))
    }
    retryAtMs?.let {
        add(
            String.format(
                if (yielded) copy.metaNextRound else copy.metaRetryAt,
                taskCenterTimestampText(it, copy.strings),
            ),
        )
    }
}.joinToString(" · ")

internal fun taskCenterWhenText(value: Long?, copy: TaskCenterCopy): String {
    if (value == null || value <= 0L) return copy.notStarted
    val zone = TimeZone.currentSystemDefault()
    val time = Instant.fromEpochMilliseconds(value).toLocalDateTime(zone)
    val now = Clock.System.now().toLocalDateTime(zone)
    val clock = "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
    return if (time.date == now.date) {
        String.format(copy.today, clock)
    } else {
        "${time.monthNumber.toString().padStart(2, '0')}-${time.dayOfMonth.toString().padStart(2, '0')} $clock"
    }
}

@Composable
private fun TaskCenterLoadMoreRow(loadedCount: Int, requestedLimit: Int, loadMore: () -> Unit) {
    val copy = taskCenterCopy()
    LaunchedEffect(loadedCount, requestedLimit) {
        loadMore()
    }
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.s),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.s),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                String.format(copy.loadedOf, loadedCount, requestedLimit),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(copy.loadingMore, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun TaskCenterFilterBar(
    state: TaskCenterState,
    viewModel: TaskCenterViewModel,
    modifier: Modifier = Modifier,
) {
    val copy = taskCenterCopy()
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        TaskCenterMultiSelectDropdown(
            label = copy.filterType,
            summary = taskCenterTypeFilterSummary(state.types, copy),
            options = AsyncTaskType.entries.map { it.name to it.displayName },
            selected = state.types,
            onToggle = viewModel::toggleType,
            onClear = viewModel::clearTypes,
            modifier = Modifier.weight(1f).widthIn(min = 0.dp),
        )
        TaskCenterMultiSelectDropdown(
            label = copy.filterStatus,
            summary = taskCenterStatusFilterSummary(state.statuses, copy),
            options = AsyncTaskStatus.entries.map { it.name to asyncTaskStatusDisplayName(it.name) },
            selected = state.statuses,
            onToggle = viewModel::toggleStatus,
            onClear = viewModel::clearStatuses,
            modifier = Modifier.weight(1f).widthIn(min = 0.dp),
        )
    }
}

@Composable
private fun TaskCenterMultiSelectDropdown(
    label: String,
    summary: String,
    options: List<Pair<String, String>>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val copy = taskCenterCopy()
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier) {
        TextButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text("$label：$summary", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(copy.filterAll) },
                leadingIcon = { Checkbox(checked = selected.isEmpty(), onCheckedChange = null) },
                onClick = onClear,
            )
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    leadingIcon = { Checkbox(checked = value in selected, onCheckedChange = null) },
                    onClick = { onToggle(value) },
                )
            }
        }
    }
}

@Composable
internal fun TaskCenterStatusPill(status: String, yielded: Boolean = false, waitingForNetwork: Boolean = false) {
    val color = taskCenterStatusColor(status)
    Text(
        when {
            waitingForNetwork -> stringResource(R.string.task_center_status_waiting_network)
            yielded -> stringResource(R.string.task_center_status_waiting_next)
            else -> asyncTaskStatusDisplayName(status)
        },
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .background(color.copy(alpha = 0.12f), RoundedCornerShape(Radius.circular))
            .padding(horizontal = Spacing.s, vertical = Spacing.xxs),
    )
}

@Composable
internal fun taskCenterStatusColor(status: String): androidx.compose.ui.graphics.Color = when (status) {
    AsyncTaskStatus.succeeded.name -> MaterialTheme.colorScheme.tertiary
    AsyncTaskStatus.failed.name -> MaterialTheme.colorScheme.error
    AsyncTaskStatus.cancelled.name -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.primary
}

private fun taskCenterTypeFilterSummary(selected: Set<String>, copy: TaskCenterCopy): String =
    if (selected.isEmpty()) copy.filterAll else selected.joinToString("、") { asyncTaskTypeDisplayName(it) }

private fun taskCenterStatusFilterSummary(selected: Set<String>, copy: TaskCenterCopy): String =
    if (selected.isEmpty()) copy.filterAll else selected.joinToString("、") { asyncTaskStatusDisplayName(it) }
