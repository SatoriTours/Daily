package com.dailysatori.ui.feature.settings.taskcenter

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.data.repository.AsyncTaskCancellationSnapshot
import com.dailysatori.data.repository.AsyncTaskCancellationTarget
import com.dailysatori.data.repository.AsyncTaskCenterPage
import com.dailysatori.data.repository.ArticleAiActivity
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskFilter
import com.dailysatori.service.asynctask.AsyncTaskListItem
import com.dailysatori.service.asynctask.AsyncTaskOverview
import com.dailysatori.service.asynctask.RECENT_TASK_FAILURE_WINDOW_MS
import com.dailysatori.service.asynctask.recentTaskFailureCutoffs
import com.dailysatori.service.articleai.ArticleAiQueue
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.shared.db.Async_task
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.service.diagnostics.TaskHttpCapture
import com.dailysatori.service.diagnostics.TaskHttpCaptureState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import com.dailysatori.service.asynctask.AsyncTaskStatus

internal sealed interface TaskCenterArticleAiCancelState {
    data object Idle : TaskCenterArticleAiCancelState
    data object Loading : TaskCenterArticleAiCancelState
    data object Cancelling : TaskCenterArticleAiCancelState
    /** Nothing active in the article queue; this is a no-op, never a success. */
    data object Empty : TaskCenterArticleAiCancelState
    /** The previewed queue changed (for example a newer request reused the wake); nothing was cancelled. */
    data object Noop : TaskCenterArticleAiCancelState
    data object Failed : TaskCenterArticleAiCancelState
    data class Confirm(
        val snapshot: AsyncTaskCancellationSnapshot,
        val activeCount: Int,
        val retainedQueued: Int,
    ) : TaskCenterArticleAiCancelState
}

internal sealed interface TaskCenterBulkCancelState {
    data object Idle : TaskCenterBulkCancelState
    data object Loading : TaskCenterBulkCancelState
    data object Cancelling : TaskCenterBulkCancelState
    data object Empty : TaskCenterBulkCancelState
    data object Failed : TaskCenterBulkCancelState
    data class Confirm(
        val snapshot: AsyncTaskCancellationSnapshot,
        val queued: Int,
        val running: Int,
        val retrying: Int,
    ) : TaskCenterBulkCancelState
}

data class TaskCenterState(
    val types: Set<String> = emptySet(),
    val statuses: Set<String> = emptySet(),
    val showTerminal: Boolean = true,
    val updatedSince: Long? = null,
    val tasks: List<AsyncTaskListItem> = emptyList(),
    val hasMore: Boolean = false,
    val loadedCount: Int = 0,
    val tasksLoaded: Boolean = false,
    val requestedLimit: Int = DEFAULT_TASK_CENTER_PAGE_SIZE,
    val selectedTask: Async_task? = null,
    val relatedSync: Async_task? = null,
    val recentTasks: List<AsyncTaskListItem> = emptyList(),
    val taskLog: String = "",
    val selectedFailureSuperseded: Boolean = false,
    val attentionTasks: List<AsyncTaskListItem> = emptyList(),
    val attentionOnly: Boolean = false,
    val sourceNames: TaskCenterSourceNames = TaskCenterSourceNames(),
    val assistantResumeBlocked: Boolean = false,
    /** Schema1 capture file for the selected task; empty when capture was never enabled. */
    val httpLog: String = "",
    val captureState: TaskHttpCaptureState = TaskHttpCaptureState.Off,
    val tab: TaskCenterTab = TaskCenterTab.Current,
    /** Count of the same filtered, user-visible items the list can show. */
    val activeTotal: Long? = null,
    /** Current-tab visible rows split by real state; never counts queued or paused as running. */
    val runningTotal: Long = 0,
    val queuedTotal: Long = 0,
    val pausedTotal: Long = 0,
    /** One real reading-queue item, only while it has queued or running work and matches the filter. */
    val articleQueue: ArticleQueueItem? = null,
    val articleFailures: List<ArticleAiFailureUi> = emptyList(),
    /** Current-tab rows after the queue and the page limit are applied. */
    val currentItems: List<TaskCenterCurrentItem> = emptyList(),
    /** Pending-tab rows after filters and the page limit are applied. */
    val pendingItems: List<TaskCenterPendingItem> = emptyList(),
    /** History rows: real per-article jobs merged with task records, already filtered and paged. */
    val historyItems: List<TaskCenterHistoryItem> = emptyList(),
    /** Real reading-queue state; null while the queue is idle, so the activity leaves the screen. */
    val articleAiActivity: ArticleAiActivity? = null,
    val pendingTotal: Long? = null,
    val filtersExpanded: Boolean = false,
) {
    internal val currentCountBreakdown: TaskCountBreakdown
        get() = TaskCountBreakdown(running = runningTotal, queued = queuedTotal, paused = pausedTotal)
}

private data class SelectedTaskState(
    val task: Async_task?,
    val log: String,
    val failureSuperseded: Boolean,
    val relatedSync: Async_task? = null,
    val httpLog: String = "",
    val captureState: TaskHttpCaptureState = TaskHttpCaptureState.Off,
)

internal fun taskFailureIsSuperseded(
    selectedId: Long,
    selectedStatus: String,
    latestId: Long?,
    latestStatus: String?,
): Boolean =
    selectedStatus in setOf(AsyncTaskStatus.failed.name, AsyncTaskStatus.cancelled.name) &&
        latestId != null &&
        latestId != selectedId &&
        latestStatus == AsyncTaskStatus.succeeded.name

internal const val TASK_CENTER_NO_MATCH_STATUS = "__task_center_no_match__"

/** Only replaying a whole task is safe: these handlers never duplicate user-visible side effects. */
private val taskCenterRetryableTypes = setOf(
    AsyncTaskType.article_ai.name,
    AsyncTaskType.remote_news_fetch.name,
    AsyncTaskType.remote_article_sync.name,
    AsyncTaskType.news_opportunity_analysis.name,
    AsyncTaskType.save_article.name,
    AsyncTaskType.remote_article_reprocess.name,
    AsyncTaskType.article_cover_download.name,
    AsyncTaskType.book_viewpoint_generate.name,
)

internal fun taskCenterCanRetry(task: Async_task, failureSuperseded: Boolean): Boolean =
    !failureSuperseded &&
        !taskCenterHistoryOnlyFailure(task.last_error_code) &&
        task.last_error_code != "opportunity_request_uncertain" &&
        task.status in setOf(AsyncTaskStatus.failed.name, AsyncTaskStatus.cancelled.name) &&
        task.type in taskCenterRetryableTypes

private data class TaskCenterQueryResult(
    val page: AsyncTaskCenterPage,
    val attentionTasks: List<AsyncTaskListItem>,
    val currentCount: Long,
    val runningCount: Long,
    val articleAiActivity: ArticleAiActivity?,
    val articleFailures: List<com.dailysatori.data.repository.ArticleAiFailure>,
    val articleHistory: List<com.dailysatori.data.repository.ArticleAiHistoryRecord>,
    val articleHistoryCount: Long,
    val historyTaskCount: Long,
)

private data class TaskCenterCoreFacts(
    val page: AsyncTaskCenterPage,
    val attention: List<AsyncTaskListItem>,
    val currentCount: Long,
    val runningCount: Long,
)

private data class TaskCenterQueueFacts(
    val activity: ArticleAiActivity?,
    val failures: List<com.dailysatori.data.repository.ArticleAiFailure>,
)

private data class TaskCenterHistoryFacts(
    val articles: List<com.dailysatori.data.repository.ArticleAiHistoryRecord>,
    val articleCount: Long,
    val taskCount: Long,
)

private data class TaskCenterQuery(
    val effectiveFilter: AsyncTaskFilter,
    val userFilter: AsyncTaskFilter,
    val limit: Int,
    val tab: TaskCenterTab,
    val filtersExpanded: Boolean,
    val failureCutoff: Long,
)

private data class TaskCenterFilterState(
    val effective: AsyncTaskFilter,
    val user: AsyncTaskFilter,
    val tab: TaskCenterTab,
    val failureCutoff: Long,
)

@OptIn(ExperimentalCoroutinesApi::class)
class TaskCenterViewModel(
    private val repository: AsyncTaskRepository,
    private val logStore: AsyncTaskLogStore,
    private val scheduler: AsyncTaskScheduler,
    remoteSourceRepository: RemoteNewsSourceRepository,
    favoriteSourceRepository: ExternalFavoriteSourceRepository,
    private val articleAiQueue: ArticleAiQueue? = null,
    /** The scheduler's real stop path; tests replace it to prove the UI never writes cancellation itself. */
    private val cancelSnapshot: (AsyncTaskCancellationSnapshot) -> List<AsyncTaskCancellationTarget> = scheduler::cancelSnapshot,
) : ViewModel() {
    internal val lastContentSuccess = repository.observeLatestCompletedContentTask()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val bulkCancelState = MutableStateFlow<TaskCenterBulkCancelState>(TaskCenterBulkCancelState.Idle)
    internal val bulkCancel = bulkCancelState.asStateFlow()
    private val articleAiCancelState = MutableStateFlow<TaskCenterArticleAiCancelState>(TaskCenterArticleAiCancelState.Idle)
    internal val articleAiCancel = articleAiCancelState.asStateFlow()

    private val sourceNames = remoteSourceRepository.observeAll()
        .combine(favoriteSourceRepository.observeAll()) { remote, favorites ->
            TaskCenterSourceNames(
                remote = remote.associate { it.id to it.name.ifBlank { "新闻源 #${it.id}" } },
                enabledRemote = remote.filter { it.enabled == 1L }
                    .associate { it.id to it.name.ifBlank { "新闻源 #${it.id}" } },
                favorites = favorites.associate {
                    it.id to taskCenterFavoriteSourceName(it.provider, it.display_name, it.account_name)
                },
            )
        }
    private val filter = MutableStateFlow(AsyncTaskFilter())
    private var entryFilterApplied = false
    private val pageLimit = MutableStateFlow(DEFAULT_TASK_CENTER_PAGE_SIZE)
    private val tab = MutableStateFlow(TaskCenterTab.Current)
    private val failureCutoff = recentTaskFailureCutoffs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), Clock.System.now().toEpochMilliseconds() - RECENT_TASK_FAILURE_WINDOW_MS)
    private val filtersExpanded = MutableStateFlow(false)
    private val selectedTaskId = MutableStateFlow<Long?>(null)
    private var parentTaskId: Long? = null
    private val assistantResumeBlocked = MutableStateFlow(false)
    /** Re-read of the capture session; bumped on arm/disarm so the UI shows the real state. */
    private val captureTick = MutableStateFlow(0)
    private val selected = selectedTaskId.flatMapLatest { id ->
        if (id == null) {
            flowOf(SelectedTaskState(null, "", false))
        } else {
            val taskAndSync = repository.observeTaskById(id).flatMapLatest { task ->
                val syncId = if (task?.type == AsyncTaskType.remote_news_fetch.name) {
                    withContext(Dispatchers.IO) { repository.predecessorIdOf(id) }
                } else null
                if (syncId == null) flowOf(task to null)
                else repository.observeTaskById(syncId).map { sync ->
                    task to sync?.takeIf { it.type == AsyncTaskType.remote_article_sync.name }
                }
            }
            combine(taskAndSync, logStore.observe(id), logStore.observeHttp(id)) { (task, sync), log, http ->
                val latest = withContext(Dispatchers.IO) { task?.unique_key?.let(repository::getLatestByUniqueKey) }
                SelectedTaskState(
                    task = task,
                    relatedSync = sync,
                    log = log,
                    failureSuperseded = task?.let {
                        taskFailureIsSuperseded(it.id, it.status, latest?.id, latest?.status)
                    } == true,
                    httpLog = http,
                    captureState = task?.let { TaskHttpCapture.state(it.id) } ?: TaskHttpCaptureState.Off,
                )
            }
        }
    }

    /**
     * Entry intent only selects the Pending tab; Pending itself owns its 24h failure window.
     * The user's type/status filter stays untouched, and Current/History never inherit that window.
     */
    private val filterState = combine(filter, tab, failureCutoff) { current, currentTab, cutoff ->
        val userSince = current.updatedSince?.let { cutoff }
        TaskCenterFilterState(
            effective = AsyncTaskFilter(
                types = current.types,
                statuses = taskCenterEffectiveStatuses(current.statuses, currentTab),
                showTerminal = true,
                updatedSince = if (currentTab == TaskCenterTab.Pending) userSince ?: cutoff else userSince,
            ),
            user = current,
            tab = currentTab,
            failureCutoff = cutoff,
        )
    }.distinctUntilChanged()

    private val queryState: StateFlow<TaskCenterState> = combine(
        filterState,
        pageLimit,
        filtersExpanded,
    ) { filters, limit, expanded ->
        TaskCenterQuery(filters.effective, filters.user, limit, filters.tab, expanded, filters.failureCutoff)
    }
        .flatMapLatest { query ->
            val isHistory = query.tab == TaskCenterTab.History
            val attention = repository.observeTasksNeedingAttention(query.failureCutoff, excludeArticleAiWakes = true)
            // Pending rows come from the attention query so acknowledged/superseded failures stay hidden.
            val page = if (query.tab == TaskCenterTab.Pending) {
                flowOf(AsyncTaskCenterPage(emptyList(), 0, query.limit))
            } else {
                repository.observeTaskCenter(
                    query.effectiveFilter,
                    query.limit,
                    excludeArticleAiWakes = true,
                )
            }
            // The Current badge uses the same filtered rows as its list, never a global unfiltered total.
            val currentStatuses = taskCenterEffectiveStatuses(query.userFilter.statuses, TaskCenterTab.Current)
            val currentUpdatedSince = query.userFilter.updatedSince?.let { query.failureCutoff }
            val currentCount = repository.observeTaskCenterCount(
                AsyncTaskFilter(
                    types = query.userFilter.types,
                    statuses = currentStatuses,
                    showTerminal = true,
                    updatedSince = currentUpdatedSince,
                ),
                excludeArticleAiWakes = true,
            )
            val runningCount = if (AsyncTaskStatus.running.name in currentStatuses) {
                repository.observeTaskCenterCount(
                    AsyncTaskFilter(
                        types = query.userFilter.types,
                        statuses = setOf(AsyncTaskStatus.running.name),
                        showTerminal = true,
                        updatedSince = currentUpdatedSince,
                    ),
                    excludeArticleAiWakes = true,
                )
            } else {
                flowOf(0L)
            }
            // The queue and per-article failures are observed directly, so a new job or a pause flag
            // refreshes the card without waiting for an unrelated task row to change.
            val activity = articleAiQueue?.observeActivity() ?: flowOf(null)
            val failures = articleAiQueue?.observeFailures(TASK_CENTER_ARTICLE_FAILURE_CAP) ?: flowOf(emptyList())

            // History merges real per-article job records with task records; the queue wake itself never
            // stands in for a finished article.
            val historyTypesAllow = query.userFilter.types.isEmpty() ||
                AsyncTaskType.article_ai.name in query.userFilter.types
            val articleStates = if (isHistory) {
                taskCenterArticleHistoryStates(query.effectiveFilter.statuses)
            } else {
                null
            }
            val articleHistoryEnabledForFilters = isHistory &&
                historyTypesAllow &&
                (articleStates == null || articleStates.isNotEmpty())
            val articleHistory = if (articleHistoryEnabledForFilters) {
                articleAiQueue?.observeJobHistory(
                    articleStates,
                    query.effectiveFilter.updatedSince,
                    query.limit + 1,
                ) ?: flowOf(emptyList())
            } else {
                flowOf(emptyList())
            }
            val articleHistoryCount = if (articleHistoryEnabledForFilters) {
                articleAiQueue?.observeJobHistoryCount(articleStates, query.effectiveFilter.updatedSince)
                    ?: flowOf(0L)
            } else {
                flowOf(0L)
            }
            val historyTaskCount = if (isHistory) {
                repository.observeTaskCenterCount(query.effectiveFilter, excludeArticleAiWakes = true)
            } else {
                flowOf(0L)
            }
            val core = combine(page, attention, currentCount, runningCount) { taskPage, attentionTasks, count, running ->
                TaskCenterCoreFacts(taskPage, attentionTasks, count, running)
            }
            val queue = combine(activity, failures) { queueActivity, failureRows ->
                TaskCenterQueueFacts(queueActivity, failureRows)
            }
            val history = combine(articleHistory, articleHistoryCount, historyTaskCount) { articles, articleCount, taskCount ->
                TaskCenterHistoryFacts(articles, articleCount, taskCount)
            }
            combine(core, queue, history) { coreFacts, queueFacts, historyFacts ->
                TaskCenterQueryResult(
                    page = coreFacts.page,
                    attentionTasks = coreFacts.attention,
                    currentCount = coreFacts.currentCount,
                    runningCount = coreFacts.runningCount,
                    articleAiActivity = queueFacts.activity,
                    articleFailures = queueFacts.failures,
                    articleHistory = historyFacts.articles,
                    articleHistoryCount = historyFacts.articleCount,
                    historyTaskCount = historyFacts.taskCount,
                )
            }.combine(selected) { result, selectedTask ->
                buildTaskCenterState(query, result, selectedTask)
            }.combine(recentTasks(query)) { state, recent ->
                state.copy(recentTasks = recent)
            }.catch { error ->
                if (error is CancellationException || error !is Exception) throw error
                Logger.withTag("TaskCenter").w { "Task center query failed (${error::class.simpleName})" }
                emit(emptyQueryState(query))
            }
        }
        .combine(sourceNames) { state, names -> state.copy(sourceNames = names) }
        .combine(assistantResumeBlocked) { state, blocked -> state.copy(assistantResumeBlocked = blocked) }
        .combine(captureTick) { state, _ ->
            state.copy(
                captureState = state.selectedTask?.let { TaskHttpCapture.state(it.id) } ?: TaskHttpCaptureState.Off,
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TaskCenterState())

    val state: StateFlow<TaskCenterState> = combine(tab, queryState) { selectedTab, loaded ->
        if (loaded.tab == selectedTab) loaded else loaded.awaitingTab(selectedTab)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TaskCenterState())

    private fun recentTasks(query: TaskCenterQuery) =
        if (query.tab == TaskCenterTab.Current && query.userFilter == AsyncTaskFilter()) {
            repository.observeTaskCenter(
                AsyncTaskFilter(statuses = setOf(AsyncTaskStatus.succeeded.name)),
                limit = 5, excludeArticleAiWakes = true,
            ).map { it.tasks }
        } else flowOf(emptyList<AsyncTaskListItem>())

    private fun TaskCenterState.awaitingTab(selectedTab: TaskCenterTab): TaskCenterState = copy(
        recentTasks = emptyList(),
        tab = selectedTab,
        updatedSince = null,
        tasks = emptyList(),
        hasMore = false,
        loadedCount = 0,
        tasksLoaded = false,
        attentionOnly = selectedTab == TaskCenterTab.Pending,
        articleQueue = null,
        currentItems = emptyList(),
        pendingItems = emptyList(),
        historyItems = emptyList(),
    )

    private fun emptyQueryState(query: TaskCenterQuery): TaskCenterState = TaskCenterState(
        types = query.userFilter.types,
        statuses = query.userFilter.statuses,
        showTerminal = true,
        updatedSince = when (query.tab) {
            TaskCenterTab.Pending -> query.failureCutoff
            else -> query.userFilter.updatedSince?.let { query.failureCutoff }
        },
        tasksLoaded = false,
        requestedLimit = query.limit,
        tab = query.tab,
        filtersExpanded = query.filtersExpanded,
    )

    private fun buildTaskCenterState(
        query: TaskCenterQuery,
        result: TaskCenterQueryResult,
        selectedTask: SelectedTaskState,
    ): TaskCenterState {
        val now = Clock.System.now().toEpochMilliseconds()
        val failures = result.articleFailures.map { it.toUi() }
        val queue = articleQueueItem(
            activity = result.articleAiActivity,
            types = query.userFilter.types,
            userStatuses = query.userFilter.statuses,
            updatedSince = query.userFilter.updatedSince?.let { query.failureCutoff },
            nowMs = now,
        )
        // The Pending badge is real even while another tab is open, so it is always computed from the
        // same filtered sources; only the visible page depends on the active tab.
        val pending = taskCenterPendingPage(
            attention = result.attentionTasks,
            failures = failures,
            types = query.userFilter.types,
            effectiveStatuses = taskCenterEffectiveStatuses(query.userFilter.statuses, TaskCenterTab.Pending),
            updatedSince = query.failureCutoff,
            limit = if (query.tab == TaskCenterTab.Pending) query.limit else 1,
        )
        val currentCounts = taskCenterCurrentBreakdown(
            dbRunning = result.runningCount,
            dbCurrentTotal = result.currentCount,
            queuePhase = queue?.phase,
        )
        val currentTotal = currentCounts.currentTotal
        val currentItems = if (query.tab == TaskCenterTab.Current) {
            taskCenterCurrentItems(queue, result.page.tasks, query.limit)
        } else {
            emptyList()
        }
        val pendingItems = if (query.tab == TaskCenterTab.Pending) pending.items else emptyList()
        val historyItems = if (query.tab == TaskCenterTab.History) {
            taskCenterHistoryPage(result.page.tasks, result.articleHistory, query.limit)
        } else {
            emptyList()
        }
        val loaded = when (query.tab) {
            TaskCenterTab.Current -> currentItems.size
            TaskCenterTab.Pending -> pendingItems.size
            TaskCenterTab.History -> historyItems.size
        }
        val historyTotal = result.historyTaskCount + result.articleHistoryCount
        val total: Long? = when (query.tab) {
            TaskCenterTab.Current -> currentTotal
            TaskCenterTab.Pending -> pending.total.toLong()
            TaskCenterTab.History -> historyTotal
        }
        return TaskCenterState(
            types = query.userFilter.types,
            statuses = query.userFilter.statuses,
            showTerminal = true,
            updatedSince = when (query.tab) {
                TaskCenterTab.Pending -> query.failureCutoff
                else -> query.userFilter.updatedSince?.let { query.failureCutoff }
            },
            tasks = result.page.tasks,
            hasMore = if (total != null) total > loaded else result.page.hasMore,
            loadedCount = loaded,
            tasksLoaded = true,
            requestedLimit = if (query.tab == TaskCenterTab.History) result.page.requestedLimit else query.limit,
            selectedTask = selectedTask.task,
            relatedSync = selectedTask.relatedSync,
            taskLog = selectedTask.log,
            httpLog = selectedTask.httpLog,
            captureState = selectedTask.captureState,
            selectedFailureSuperseded = selectedTask.failureSuperseded,
            attentionTasks = result.attentionTasks,
            attentionOnly = query.tab == TaskCenterTab.Pending,
            tab = query.tab,
            activeTotal = currentTotal,
            runningTotal = currentCounts.running,
            queuedTotal = currentCounts.queued,
            pausedTotal = currentCounts.paused,
            articleQueue = if (query.tab == TaskCenterTab.Current) queue else null,
            articleFailures = failures,
            currentItems = currentItems,
            pendingItems = pendingItems,
            historyItems = historyItems,
            articleAiActivity = result.articleAiActivity,
            pendingTotal = pending.total.toLong(),
            filtersExpanded = query.filtersExpanded,
        )
    }

    fun applyEntryFilter(recentFailures: Boolean, initialType: String? = null) {
        if (entryFilterApplied) return
        entryFilterApplied = true
        if (recentFailures) {
            resetPaging()
            tab.value = TaskCenterTab.Pending
            filter.value = AsyncTaskFilter()
        } else if (initialType != null) {
            resetPaging()
            tab.value = TaskCenterTab.Current
            filter.value = AsyncTaskFilter(types = setOf(initialType))
        }
    }

    fun selectTab(value: TaskCenterTab) {
        if (tab.value == value) return
        resetPaging()
        tab.value = value
        filter.update { it.copy(updatedSince = null) }
    }

    fun toggleFilters() {
        filtersExpanded.update { !it }
    }

    fun showAllTasks() {
        resetPaging()
        tab.value = TaskCenterTab.Current
        filter.value = AsyncTaskFilter()
    }

    fun showAttentionTasks() {
        resetPaging()
        filter.value = AsyncTaskFilter()
        tab.value = TaskCenterTab.Pending
    }

    fun acknowledgeFailure(taskId: Long, updatedAt: Long) {
        val attention = state.value.attentionTasks
        val key = attention.firstOrNull { it.id == taskId && it.updatedAt == updatedAt }?.let(::taskCenterIssueKey)
        val related = if (key == null) emptyList() else attention.filter { taskCenterIssueKey(it) == key }
        viewModelScope.launch(Dispatchers.IO) {
            if (related.isEmpty()) repository.acknowledgeFailure(taskId, updatedAt)
            else related.forEach { repository.acknowledgeFailure(it.id, it.updatedAt) }
        }
    }

    fun toggleType(type: String) {
        updateFilter {
            it.copy(types = if (type in it.types) it.types - type else it.types + type)
        }
    }

    fun clearTypes() {
        updateFilter { it.copy(types = emptySet()) }
    }

    fun toggleStatus(status: String) {
        updateFilter {
            it.copy(statuses = if (status in it.statuses) it.statuses - status else it.statuses + status)
        }
    }

    fun clearStatuses() {
        updateFilter { it.copy(statuses = emptySet()) }
    }

    fun setShowTerminal(show: Boolean) {
        updateFilter { it.copy(showTerminal = show) }
    }

    fun loadMore() {
        pageLimit.update { it + DEFAULT_TASK_CENTER_PAGE_SIZE }
    }

    fun cancel(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            scheduler.cancel(taskId)
        }
    }

    fun requestBulkCancel() {
        if (!bulkCancelState.compareAndSet(TaskCenterBulkCancelState.Idle, TaskCenterBulkCancelState.Loading)) return
        runBulkCancelAction {
            val snapshot = repository.activeCancellationSnapshot()
            val tasks = snapshot.tasks
            if (tasks.isEmpty()) TaskCenterBulkCancelState.Empty else TaskCenterBulkCancelState.Confirm(
                snapshot = snapshot,
                queued = tasks.count { it.status == AsyncTaskStatus.queued.name },
                running = tasks.count { it.status == AsyncTaskStatus.running.name },
                retrying = tasks.count { it.status == AsyncTaskStatus.retrying.name },
            )
        }
    }

    fun dismissBulkCancel() {
        val current = bulkCancelState.value
        when (current) {
            is TaskCenterBulkCancelState.Confirm, TaskCenterBulkCancelState.Empty, TaskCenterBulkCancelState.Failed ->
                bulkCancelState.compareAndSet(current, TaskCenterBulkCancelState.Idle)
            else -> Unit
        }
    }

    fun confirmBulkCancel() {
        val snapshot = bulkCancelState.value as? TaskCenterBulkCancelState.Confirm ?: return
        if (!bulkCancelState.compareAndSet(snapshot, TaskCenterBulkCancelState.Cancelling)) return
        runBulkCancelAction {
            scheduler.cancelSnapshot(snapshot.snapshot)
            TaskCenterBulkCancelState.Idle
        }
    }

    /**
     * Dedicated preview for the article reading queue only. The confirmation shows what is cancelled and
     * what is kept; an empty or raced preview reports a no-op instead of success.
     */
    fun requestArticleAiCancel() {
        if (!articleAiCancelState.compareAndSet(TaskCenterArticleAiCancelState.Idle, TaskCenterArticleAiCancelState.Loading)) return
        runArticleAiCancelAction {
            val snapshot = repository.articleAiCancellationSnapshot()
            val active = snapshot.tasks.size
            if (active == 0) {
                TaskCenterArticleAiCancelState.Empty
            } else {
                TaskCenterArticleAiCancelState.Confirm(
                    snapshot = snapshot,
                    activeCount = active,
                    retainedQueued = state.value.articleAiActivity?.retainedQueued ?: 0,
                )
            }
        }
    }

    fun dismissArticleAiCancel() {
        val current = articleAiCancelState.value
        when (current) {
            is TaskCenterArticleAiCancelState.Confirm,
            TaskCenterArticleAiCancelState.Empty,
            TaskCenterArticleAiCancelState.Noop,
            TaskCenterArticleAiCancelState.Failed,
            -> articleAiCancelState.compareAndSet(current, TaskCenterArticleAiCancelState.Idle)
            else -> Unit
        }
    }

    fun confirmArticleAiCancel() {
        val preview = articleAiCancelState.value as? TaskCenterArticleAiCancelState.Confirm ?: return
        if (!articleAiCancelState.compareAndSet(preview, TaskCenterArticleAiCancelState.Cancelling)) return
        runArticleAiCancelAction {
            // Reuse the scheduler path so execution is really stopped; the scheduler also returns the
            // targets it cancelled, which decides no-op versus success. No second cancellation write.
            val cancelled = cancelSnapshot(preview.snapshot)
            if (cancelled.isEmpty()) TaskCenterArticleAiCancelState.Noop else TaskCenterArticleAiCancelState.Idle
        }
    }

    private fun runArticleAiCancelAction(action: () -> TaskCenterArticleAiCancelState) =
        launchCancelAction(articleAiCancelState, action, TaskCenterArticleAiCancelState.Failed)

    private fun runBulkCancelAction(action: () -> TaskCenterBulkCancelState) =
        launchCancelAction(bulkCancelState, action, TaskCenterBulkCancelState.Failed)

    private fun <T> launchCancelAction(
        state: MutableStateFlow<T>,
        action: () -> T,
        failure: T,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            state.value = try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failure
            }
        }
    }

    fun resumeAssistantBackground(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val resumed = repository.resumeAssistantBackground(taskId)
            assistantResumeBlocked.value = !resumed
            if (resumed) runCatching { scheduler.enqueue(taskId) }
        }
    }

    /** Enables capture for one task only; the session expires itself and never survives a restart. */
    fun armCapture(taskId: Long, label: String) {
        TaskHttpCapture.arm(taskId, label)
        captureTick.update { it + 1 }
    }

    fun disarmCapture(taskId: Long) {
        TaskHttpCapture.disarm(taskId)
        captureTick.update { it + 1 }
    }

    /** Re-runs one failed or cancelled task as a fresh row; the old terminal row stays as history. */
    fun retryTask(task: Async_task) {
        if (!taskCenterCanRetry(task, false)) return
        viewModelScope.launch(Dispatchers.IO) { retryTaskNow(task) }
    }

    /**
     * The caller may hold a stale detail-page snapshot, so the durable row is re-read before replay:
     * a task that a newer same-key success has already replaced must never be queued again.
     */
    internal fun retryTaskNow(task: Async_task) {
        if (!taskCenterCanRetry(task, false)) return
        val current = repository.getById(task.id) ?: return
        val latest = current.unique_key?.let(repository::getLatestByUniqueKey)
        val superseded = taskFailureIsSuperseded(current.id, current.status, latest?.id, latest?.status)
        if (!taskCenterCanRetry(current, superseded)) return
        val newId = try {
            if (current.type == AsyncTaskType.article_ai.name) retryArticleAi(current) else reenqueue(current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (newId != null) {
            openTask(newId)
        }
    }

    /** Article AI work is owned by its own queue, so restart it there instead of duplicating a job row. */
    private fun retryArticleAi(task: Async_task): Long? {
        val queue = articleAiQueue ?: return reenqueue(task)
        val articleId = taskCenterArticleId(task.payload_json)
        if (articleId == null) queue.resume() else queue.manual(articleId)
        return null
    }

    fun retryArticleReading(articleId: Long, jobId: Long) {
        viewModelScope.launch(Dispatchers.IO) { articleAiQueue?.retry(articleId, jobId) }
    }

    private fun reenqueue(task: Async_task): Long {
        val next = repository.enqueueWithResult(
            type = task.type,
            payloadJson = task.payload_json,
            uniqueKey = task.unique_key,
            maxAttempts = task.max_attempts.coerceAtLeast(1),
        )
        if (next.wake) runCatching { scheduler.enqueue(next.taskId) }
        return next.taskId
    }

    suspend fun openHeadlineTask(summaryId: Long, generatedAt: Long): Boolean {
        val id = withContext(Dispatchers.IO) { repository.headlineTaskId(summaryId, generatedAt) }
        if (id == null) {
            selectTab(TaskCenterTab.History)
            filter.value = AsyncTaskFilter(types = setOf(AsyncTaskType.remote_news_fetch.name))
            return false
        }
        openTask(id)
        return true
    }

    fun openRelatedSync(syncId: Long) {
        parentTaskId = selectedTaskId.value
        openTask(syncId)
    }

    fun openTask(taskId: Long) {
        assistantResumeBlocked.value = false
        selectedTaskId.value = taskId
    }

    fun closeTask() {
        selectedTaskId.value = parentTaskId
        parentTaskId = null
    }

    fun showingRelatedSync() = parentTaskId != null

    private fun resetPaging() {
        pageLimit.value = DEFAULT_TASK_CENTER_PAGE_SIZE
    }

    private fun updateFilter(transform: (AsyncTaskFilter) -> AsyncTaskFilter) {
        resetPaging()
        filter.update(transform)
    }
}

internal const val DEFAULT_TASK_CENTER_PAGE_SIZE = 50

/** Bound for per-article failure rows read in one page; the badge uses the same real list. */
internal const val TASK_CENTER_ARTICLE_FAILURE_CAP = 500
