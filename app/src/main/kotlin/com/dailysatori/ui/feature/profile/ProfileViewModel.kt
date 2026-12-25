package com.dailysatori.ui.feature.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.articleai.ArticleAiQueue
import com.dailysatori.service.asynctask.AsyncTaskFilter
import com.dailysatori.service.asynctask.AsyncTaskOverview
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.recentTaskFailureCutoffs
import com.dailysatori.ui.feature.settings.taskcenter.TASK_CENTER_ARTICLE_FAILURE_CAP
import com.dailysatori.ui.feature.settings.taskcenter.ArticleQueuePhase
import com.dailysatori.ui.feature.settings.taskcenter.TaskCenterTab
import com.dailysatori.ui.feature.settings.taskcenter.articleQueueItem
import com.dailysatori.ui.feature.settings.taskcenter.taskCenterCurrentBreakdown
import com.dailysatori.ui.feature.settings.taskcenter.taskCenterEffectiveStatuses
import com.dailysatori.ui.feature.settings.taskcenter.taskCenterPendingPage
import com.dailysatori.ui.feature.settings.taskcenter.toUi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import com.dailysatori.service.reminder.ReminderSummary
import com.dailysatori.service.reminder.Reminder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.atStartOfDayIn

data class ProfileDestination(val id: String, val title: String, val subtitle: String = "")

data class ProfileUiState(
    val favoriteCount: Int = 0,
    val externalFavoriteCount: Int = 0,
    val enabledExternalSourceCount: Int = 0,
    val remoteNewsArticleCount: Long = 0,
    val enabledRemoteNewsSourceCount: Long = 0,
    val runningTaskCount: Long = 0,
    val queuedTaskCount: Long = 0,
    val pausedTaskCount: Long = 0,
    val pendingTaskCount: Long = 0,
    val taskAttentionCount: Int = 0,
    val taskProgressLabel: String? = null,
    val destinations: List<ProfileDestination> = profileDestinations,
)

data class ProfileReminderSummary(val count: Int, val nextContent: String?, val nextTime: String?)
data class ProfileTaskSummary(
    val runningCount: Long,
    val queuedCount: Long,
    val pausedCount: Long,
    val pendingCount: Long,
    val progressLabel: String?,
    val canOpenFailedTasks: Boolean,
)
private data class ProfileExternalFavorites(val itemCount: Int, val enabledSourceCount: Int)
private data class ProfileRemoteNews(val articleCount: Long, val enabledSourceCount: Long)

fun remoteNewsProfileSubtitle(articleCount: Long, enabledSourceCount: Long): String =
    if (enabledSourceCount == 0L) "尚未配置来源" else "已同步 $articleCount 篇 · $enabledSourceCount 个来源"

fun profileReminderSummary(reminders: List<Reminder>, today: LocalDate): ProfileReminderSummary {
    val pending = ReminderSummary.todayPendingReminders(reminders, today)
    val next = pending.minByOrNull { it.firstReminderTime }
    return ProfileReminderSummary(pending.size, next?.content, next?.firstReminderTime?.toString())
}

fun profileTaskSummary(
    overview: AsyncTaskOverview,
    dbRunningCount: Long,
    pendingTotal: Long = overview.failedCount,
    queuePhase: ArticleQueuePhase? = null,
): ProfileTaskSummary {
    val current = taskCenterCurrentBreakdown(dbRunningCount, overview.activeCount, queuePhase)
    return ProfileTaskSummary(
        runningCount = current.running,
        queuedCount = current.queued,
        pausedCount = current.paused,
        pendingCount = pendingTotal,
        progressLabel = overview.progressTotal.takeIf { it > 0 }?.let { "${overview.progressCurrent}/$it" },
        canOpenFailedTasks = pendingTotal > 0,
    )
}

fun localDayTicker(): Flow<LocalDate> = flow {
    while (true) {
        val now = Clock.System.now()
        val zone = TimeZone.currentSystemDefault()
        val today = now.toLocalDateTime(zone).date
        emit(today)
        val nextMidnight = today.plus(1, DateTimeUnit.DAY).atStartOfDayIn(zone)
        delay((nextMidnight - now).inWholeMilliseconds.coerceAtLeast(1))
    }
}

val profileDestinations = listOf(
    ProfileDestination("favorites", "收藏库"),
    ProfileDestination("external_favorites", "外部收藏"),
    ProfileDestination("remote_news", "远程新闻"),
    ProfileDestination("tasks", "同步与任务"),
    ProfileDestination("settings", "设置"),
    ProfileDestination("privacy", "数据与隐私"),
)

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileViewModel(
    articles: ArticleRepository,
    externalSources: ExternalFavoriteSourceRepository,
    remoteNewsSources: RemoteNewsSourceRepository,
    remoteArticleSync: RemoteArticleSyncRepository,
    tasks: AsyncTaskRepository,
    private val articleAiQueue: ArticleAiQueue? = null,
) : ViewModel() {

    private val externalFavorites = combine(articles.getExternalFavorites(), externalSources.observeEnabled()) { items, sources ->
        ProfileExternalFavorites(items.size, sources.size)
    }
    private val remoteNews = combine(remoteArticleSync.observeCount(), remoteNewsSources.observeEnabledCount()) { articleCount, sourceCount ->
        ProfileRemoteNews(articleCount, sourceCount)
    }

    private data class TaskProjection(
        val overview: AsyncTaskOverview,
        val dbRunningCount: Long,
        val pendingTotal: Long,
        val queuePhase: ArticleQueuePhase?,
    )

    private val taskOverview = recentTaskFailureCutoffs().flatMapLatest { cutoff ->
        combine(
            tasks.observeTaskOverview(cutoff, excludeArticleAiWakes = true),
            tasks.observeTaskCenterCount(
                AsyncTaskFilter(statuses = setOf(AsyncTaskStatus.running.name), showTerminal = true),
                excludeArticleAiWakes = true,
            ),
            tasks.observeTasksNeedingAttention(cutoff, excludeArticleAiWakes = true),
            articleAiQueue?.observeActivity() ?: flowOf(null),
            articleAiQueue?.observeFailures(TASK_CENTER_ARTICLE_FAILURE_CAP) ?: flowOf(emptyList()),
        ) { overview, dbRunningCount, attention, queueActivity, failures ->
            val pending = taskCenterPendingPage(
                attention = attention,
                failures = failures.map { it.toUi() },
                types = emptySet(),
                effectiveStatuses = taskCenterEffectiveStatuses(emptySet(), TaskCenterTab.Pending),
                updatedSince = cutoff,
                limit = 1,
            ).total.toLong()
            val queuePhase = articleQueueItem(
                activity = queueActivity,
                types = emptySet(),
                userStatuses = emptySet(),
                updatedSince = null,
                nowMs = Clock.System.now().toEpochMilliseconds(),
            )?.phase
            TaskProjection(overview, dbRunningCount, pending, queuePhase)
        }
    }

    val state = combine(
        articles.getFavorites(),
        externalFavorites,
        remoteNews,
        taskOverview,
    ) { favoriteItems, externalFavoriteItems, remoteNews, taskState ->
        val tasks = profileTaskSummary(
            taskState.overview,
            taskState.dbRunningCount,
            taskState.pendingTotal,
            taskState.queuePhase,
        )
        ProfileUiState(
            favoriteCount = favoriteItems.size,
            externalFavoriteCount = externalFavoriteItems.itemCount,
            enabledExternalSourceCount = externalFavoriteItems.enabledSourceCount,
            remoteNewsArticleCount = remoteNews.articleCount,
            enabledRemoteNewsSourceCount = remoteNews.enabledSourceCount,
            runningTaskCount = tasks.runningCount,
            queuedTaskCount = tasks.queuedCount,
            pausedTaskCount = tasks.pausedCount,
            pendingTaskCount = tasks.pendingCount,
            taskAttentionCount = taskState.pendingTotal.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            taskProgressLabel = tasks.progressLabel,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ProfileUiState())
}
