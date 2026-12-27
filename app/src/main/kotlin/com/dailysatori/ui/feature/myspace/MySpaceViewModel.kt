package com.dailysatori.ui.feature.myspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.core.util.withUiObservationError
import com.dailysatori.core.task.NewsOpportunityTaskHandler
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ReminderRepository
import com.dailysatori.service.diary.DiaryThoughtArchive
import com.dailysatori.service.diary.DiaryThoughtService
import com.dailysatori.service.diary.DiaryThoughtState
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.service.diagnostics.DiagnosticLevel
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import com.dailysatori.service.opportunity.NewsOpportunityService
import com.dailysatori.service.opportunity.OpportunityState
import com.dailysatori.service.opportunity.ReadNewsArticle
import com.dailysatori.service.ideatopic.IdeaSourceKey
import com.dailysatori.service.ideatopic.IdeaSourceTypes
import com.dailysatori.service.ideatopic.IdeaTopicService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MySpaceViewModel(
    private val service: NewsOpportunityService,
    private val tasks: AsyncTaskRepository,
    private val scheduler: AsyncTaskScheduler,
    private val reminders: ReminderRepository,
    private val thoughts: DiaryThoughtService,
    private val ideaTopics: IdeaTopicService,
) : ViewModel() {
    val state = service.state
    val thoughtState = thoughts.state
    private val _operationFailed = MutableStateFlow(false)
    val operationFailed = _operationFailed.asStateFlow()
    val task = tasks.observeLatestByUniqueKey(NewsOpportunityTaskHandler.TYPE)
        .withUiObservationError { _operationFailed.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val activeReminderIds = reminders.observeAll().map { entries -> entries.map { it.id }.toSet() }
        .withUiObservationError { _operationFailed.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    val opportunityTopicLinks = observeOpportunityTopicLinks(service.state, ideaTopics)
        .withUiObservationError { _operationFailed.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    init { refresh() }

    fun refresh() = mutate { service.refresh() }
    fun saveFocus(text: String, onSaved: () -> Unit) = mutate {
        service.saveFocus(text)
        scheduleAutomaticAnalysis()
        withContext(Dispatchers.Main) { onSaved() }
    }
    fun setSaved(id: String, value: Boolean) = mutate { service.setSaved(id, value) }
    fun setIgnored(id: String, value: Boolean) = mutate { service.setIgnored(id, value) }
    fun markRead(article: ReadNewsArticle, onSaved: () -> Unit) = mutate {
        service.markRead(article)
        withContext(Dispatchers.Main) { onSaved() }
    }
    fun markUnread(key: String, onSaved: () -> Unit) = mutate {
        service.markUnread(key)
        withContext(Dispatchers.Main) { onSaved() }
    }
    fun linkReminder(id: String, reminderId: String, onSaved: () -> Unit) = mutate {
        service.linkReminder(id, reminderId)
        withContext(Dispatchers.Main) { onSaved() }
    }
    fun analyze() = mutate { enqueueAnalysis(automatic = false) }
    fun refreshRecommendations() = mutate { scheduleAutomaticAnalysis() }
    // Collected only while a recommendation page is visible; progress ticks do not reschedule work.
    suspend fun observeRecommendations() = withContext(Dispatchers.IO) {
        try {
            observeRecommendationContext(thoughts.state, service) { enqueueAnalysis(automatic = true) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) { recordOperationFailure(error) }
    }

    fun organizeThoughts() {
        if (!thoughts.state.value.isUpdating) thoughts.requestRefresh()
    }

    private fun enqueueAnalysis(automatic: Boolean) {
        val task = tasks.enqueueWithResult(NewsOpportunityTaskHandler.TYPE, "{\"automatic\":$automatic}",
            uniqueKey = NewsOpportunityTaskHandler.TYPE, maxAttempts = NewsOpportunityTaskHandler.MAX_ATTEMPTS,
            priority = if (automatic) 0 else 10)
        if (!task.wake) return
        if (automatic) scheduler.enqueue(task.taskId) else scheduler.enqueueManualOpportunity(task.taskId)
    }
    private suspend fun scheduleAutomaticAnalysis() = refreshRecommendationsIfReady(thoughts.state.value, service) {
        enqueueAnalysis(automatic = true)
    }
    fun clearError() = mutate {
        service.clearError(tasks.getLatestByUniqueKey(NewsOpportunityTaskHandler.TYPE)?.id)
    }

    fun cancelAnalysis() = mutate {
        val id = tasks.cancelLatestByUniqueKey(NewsOpportunityTaskHandler.TYPE)
        if (id != null) scheduler.cancel(id)
        service.clearError(id)
    }

    private fun mutate(block: suspend () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        _operationFailed.value = false
        try { block() } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) { recordOperationFailure(error) }
    }

    private fun recordOperationFailure(error: Exception) {
        DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_FAILED, DiagnosticSource.APP,
            DiagnosticLevel.ERROR, error = error)
        _operationFailed.value = true
    }
}

internal suspend fun observeRecommendationContext(
    thoughts: Flow<DiaryThoughtState>,
    service: NewsOpportunityService,
    onReady: suspend () -> Unit,
) {
    thoughts.distinctUntilChangedBy {
        RecommendationThoughtSnapshot(it.archive, it.corrections, it.useInChat, it.isStale, it.isUpdating)
    }.collect {
        refreshRecommendationsIfReady(it, service, onReady)
    }
}

internal fun observeOpportunityTopicLinks(
    opportunities: Flow<OpportunityState>,
    ideaTopics: IdeaTopicService,
): Flow<Map<String, String>> = combine(opportunities, ideaTopics.observeSummaries()) { oppState, _ ->
    oppState.items.mapNotNull { item ->
        val topicId = ideaTopics.findBySourceSync(IdeaSourceKey(IdeaSourceTypes.NewsOpportunity, item.id))
        topicId?.let { item.id to it }
    }.toMap()
}.flowOn(Dispatchers.IO)

internal suspend fun refreshRecommendationsIfReady(
    thoughts: DiaryThoughtState,
    service: NewsOpportunityService,
    onReady: suspend () -> Unit,
) {
    service.refresh()
    if (service.state.value.hasAnalysisContext && !(thoughts.useInChat && thoughts.isUpdating)) onReady()
}

private data class RecommendationThoughtSnapshot(
    val archive: DiaryThoughtArchive,
    val corrections: String,
    val useInChat: Boolean,
    val isStale: Boolean,
    val isUpdating: Boolean,
)
