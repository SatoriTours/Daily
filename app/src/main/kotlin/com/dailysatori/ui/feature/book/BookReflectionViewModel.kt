package com.dailysatori.ui.feature.book

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.BookViewpointAiRepository
import com.dailysatori.service.book.BookReflectionPromptMessage
import com.dailysatori.service.book.BookReflectionService
import com.dailysatori.shared.db.Book_viewpoint_ai_message
import com.dailysatori.shared.db.Book_viewpoint_ai_session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

data class BookReflectionMessageUi(
    val id: String,
    val role: String,
    val content: String,
    val createdAt: Long,
    val status: String,
    val errorMessage: String,
    val isStreaming: Boolean = false,
)

data class BookReflectionSessionUi(
    val id: Long,
    val viewpointId: Long,
    val title: String,
    val summary: String,
    val summaryStatus: String,
    val summaryError: String,
    val updatedAt: Long,
    val summarizedAt: Long?,
)

enum class BookReflectionView {
    Current,
    History,
    Settled,
}

data class BookReflectionState(
    val viewpointId: Long? = null,
    val bookTitle: String = "",
    val author: String = "",
    val viewpointTitle: String = "",
    val viewpointContent: String = "",
    val viewpointExample: String = "",
    val activeSession: BookReflectionSessionUi? = null,
    val sessions: List<BookReflectionSessionUi> = emptyList(),
    val messages: List<BookReflectionMessageUi> = emptyList(),
    val streamingAnswer: BookReflectionMessageUi? = null,
    val isLoading: Boolean = false,
    val isProcessing: Boolean = false,
    val isSummarizing: Boolean = false,
    val reflectionView: BookReflectionView = BookReflectionView.Current,
    val error: String? = null,
)

class BookReflectionViewModel(
    private val reflectionRepo: BookViewpointAiRepository,
    private val reflectionService: BookReflectionService,
) : ViewModel() {
    private val _state = MutableStateFlow(BookReflectionState())
    val state: StateFlow<BookReflectionState> = _state.asStateFlow()
    private var activeJob: Job? = null

    fun openViewpoint(
        viewpointId: Long,
        bookTitle: String,
        author: String,
        viewpointTitle: String,
        viewpointContent: String,
        viewpointExample: String,
    ) {
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(
                    isLoading = true,
                    isProcessing = false,
                    isSummarizing = false,
                    error = null,
                )
            }
            val session = reflectionRepo.getLastOpenedSession(viewpointId)
                ?: reflectionRepo.getLatestUnsummarizedSession(viewpointId)
                ?: reflectionRepo.createSession(viewpointId).let { reflectionRepo.getSessionById(it)!! }
            reflectionRepo.markOpened(session.id)
            val sessions = reflectionRepo.getSessionsByViewpoint(viewpointId).map(::toSessionUi)
            val messages = reflectionRepo.getMessagesBySession(session.id).map(::toMessageUi)
            _state.update {
                it.copy(
                    viewpointId = viewpointId,
                    bookTitle = bookTitle,
                    author = author,
                    viewpointTitle = viewpointTitle,
                    viewpointContent = viewpointContent,
                    viewpointExample = viewpointExample,
                    activeSession = toSessionUi(session),
                    sessions = sessions,
                    messages = messages,
                    isLoading = false,
                )
            }
        }
    }

    fun sendMessage(content: String) {
        val question = content.trim()
        val snapshot = _state.value
        val session = snapshot.activeSession ?: return
        if (question.isBlank() || snapshot.isProcessing) return
        _state.update { it.copy(isProcessing = true) }
        startGeneration(sendAssistantResponse(session.id, question, snapshot, insertUserMessage = true))
    }

    private fun startGeneration(job: Job) {
        activeJob = job
        job.invokeOnCompletion {
            viewModelScope.launch {
                if (activeJob === job) {
                    activeJob = null
                    _state.update { it.copy(isProcessing = false, streamingAnswer = null) }
                }
            }
        }
        job.start()
    }

    private fun sendAssistantResponse(
        sessionId: Long,
        question: String,
        snapshot: BookReflectionState,
        insertUserMessage: Boolean,
    ): Job = viewModelScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
        if (insertUserMessage) {
            reflectionRepo.insertMessage(sessionId, "user", question)
            if (snapshot.messages.none { it.role == "user" }) {
                reflectionRepo.updateTitle(sessionId, bookReflectionTitleFromQuestion(question))
            }
            reloadActiveSession(sessionId)
        }
        val assistantId = reflectionRepo.insertMessage(sessionId, "assistant", "", status = "streaming")
        val streamed = StringBuilder()
        var nextCheckpoint = 0L
        reloadMessages(sessionId)
        try {
            val result = reflectionService.answer(
                bookTitle = snapshot.bookTitle,
                author = snapshot.author,
                viewpointTitle = snapshot.viewpointTitle,
                viewpointContent = snapshot.viewpointContent,
                viewpointExample = snapshot.viewpointExample,
                existingSummaries = snapshot.sessions.mapNotNull { it.summary.takeIf(String::isNotBlank) },
                recentMessages = reflectionRepo.getMessagesBySession(sessionId).takeLast(12).map {
                    BookReflectionPromptMessage(it.role, it.content)
                },
                userQuestion = question,
                conversationId = sessionId,
                onChunk = { chunk ->
                    streamed.append(chunk)
                    val partial = streamed.toString()
                    val now = System.nanoTime()
                    if (nextCheckpoint == 0L || now >= nextCheckpoint) {
                        reflectionRepo.updateMessage(assistantId, partial, "streaming")
                        nextCheckpoint = now + 500_000_000L
                    }
                    _state.update { current ->
                        if (current.activeSession?.id != sessionId || current.messages.lastOrNull()?.id != assistantId.toString()) current
                        else current.copy(streamingAnswer = current.messages.last().copy(content = partial))
                    }
                },
            )
            currentCoroutineContext().ensureActive()
            reflectionRepo.updateMessage(assistantId, result.content, "ready")
        } catch (error: CancellationException) {
            reflectionRepo.updateMessage(
                messageId = assistantId,
                content = streamed.toString(),
                status = "stopped",
                errorMessage = "",
            )
        } catch (error: Exception) {
            reflectionRepo.updateMessage(
                messageId = assistantId,
                content = streamed.toString(),
                status = "failed",
                errorMessage = error.message.orEmpty(),
            )
        } finally {
            reloadActiveSession(sessionId)
        }
    }

    fun createNewSegment() {
        val viewpointId = _state.value.viewpointId ?: return
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val sessionId = reflectionRepo.createSession(viewpointId)
            reloadActiveSession(sessionId, force = true)
        }
    }

    fun generateSummary() {
        val snapshot = _state.value
        val session = snapshot.activeSession ?: return
        val hasStreamingMessage = snapshot.messages.any { it.isStreaming || it.status == "streaming" }
        if (snapshot.isProcessing || snapshot.isSummarizing || snapshot.messages.isEmpty() || hasStreamingMessage) return
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isSummarizing = true) }
            reflectionRepo.updateSummaryStatus(session.id, "generating")
            try {
                val messages = reflectionRepo.getMessagesBySession(session.id).map {
                    BookReflectionPromptMessage(it.role, it.content)
                }
                val summary = reflectionService.summarize(snapshot.bookTitle, snapshot.viewpointTitle, messages, conversationId = session.id)
                reflectionRepo.updateSummary(session.id, bookReflectionTitleFromSummary(summary), summary)
            } catch (error: Exception) {
                reflectionRepo.updateSummaryStatus(session.id, "failed", error.message.orEmpty())
            } finally {
                reloadActiveSession(session.id)
                _state.update { it.copy(isSummarizing = false) }
            }
        }
    }

    fun retryLatest() {
        val snapshot = _state.value
        val session = snapshot.activeSession ?: return
        val messages = snapshot.messages
        if (!bookReflectionCanRetryLatest(messages) || snapshot.isProcessing) return
        val latestQuestion = messages.asReversed().firstOrNull { it.role == "user" }?.content ?: return
        _state.update { it.copy(isProcessing = true) }
        startGeneration(sendAssistantResponse(session.id, latestQuestion, snapshot, insertUserMessage = false))
    }

    fun toggleHistory() {
        _state.update {
            it.copy(
                reflectionView = if (it.reflectionView == BookReflectionView.History) {
                    BookReflectionView.Current
                } else {
                    BookReflectionView.History
                },
            )
        }
    }

    fun showCurrent() {
        _state.update { it.copy(reflectionView = BookReflectionView.Current) }
    }

    fun showHistory() {
        _state.update { it.copy(reflectionView = BookReflectionView.History) }
    }

    fun showSettled() {
        _state.update { it.copy(reflectionView = BookReflectionView.Settled) }
    }

    fun selectSession(sessionId: Long) {
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            reflectionRepo.markOpened(sessionId)
            reloadActiveSession(sessionId, force = true)
            _state.update { it.copy(reflectionView = BookReflectionView.Current) }
        }
    }

    fun deleteSession(sessionId: Long) {
        val viewpointId = _state.value.viewpointId ?: return
        val deletedActiveSession = _state.value.activeSession?.id == sessionId
        stopGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            reflectionRepo.deleteMessagesBySession(sessionId)
            reflectionRepo.deleteSession(sessionId)
            val sessions = reflectionRepo.getSessionsByViewpoint(viewpointId)
            val nextSession = if (deletedActiveSession) {
                sessions.firstOrNull()
                    ?: reflectionRepo.createSession(viewpointId).let { reflectionRepo.getSessionById(it) }
            } else {
                _state.value.activeSession?.id?.let(reflectionRepo::getSessionById)
            }
            if (nextSession != null) {
                reloadActiveSession(nextSession.id, force = true)
            } else {
                _state.update { it.copy(sessions = sessions.map(::toSessionUi), messages = emptyList()) }
            }
        }
    }

    fun stopGeneration() {
        activeJob?.cancel()
    }

    private fun reloadActiveSession(sessionId: Long, force: Boolean = false) {
        val session = reflectionRepo.getSessionById(sessionId) ?: return
        val sessions = reflectionRepo.getSessionsByViewpoint(session.viewpoint_id).map(::toSessionUi)
        val messages = reflectionRepo.getMessagesBySession(sessionId).map(::toMessageUi)
        _state.update {
            if (!force && it.activeSession?.id != sessionId) return@update it
            it.copy(activeSession = toSessionUi(session), sessions = sessions, messages = messages, isLoading = false)
        }
    }

    private fun reloadMessages(sessionId: Long, force: Boolean = false) {
        val messages = reflectionRepo.getMessagesBySession(sessionId).map(::toMessageUi)
        _state.update {
            if (!force && it.activeSession?.id != sessionId) return@update it
            it.copy(messages = messages)
        }
    }
}

private fun toSessionUi(session: Book_viewpoint_ai_session): BookReflectionSessionUi =
    BookReflectionSessionUi(
        id = session.id,
        viewpointId = session.viewpoint_id,
        title = session.title,
        summary = session.summary,
        summaryStatus = session.summary_status,
        summaryError = session.summary_error,
        updatedAt = session.updated_at,
        summarizedAt = session.summarized_at,
    )

private fun toMessageUi(message: Book_viewpoint_ai_message): BookReflectionMessageUi =
    BookReflectionMessageUi(
        id = message.id.toString(),
        role = message.role,
        content = message.content,
        createdAt = message.created_at,
        status = message.status,
        errorMessage = message.error_message,
        isStreaming = message.status == "streaming",
    )

fun bookReflectionSummaryActionText(summary: String): String =
    if (summary.isBlank()) "沉淀这一段" else "更新沉淀"

fun bookReflectionStartingPrompts(): List<String> = listOf(
    "这个观点我可能漏掉了哪些角度？",
    "帮我用更具体的例子解释一下",
    "你反问我几个问题，帮我想清楚",
)

fun bookReflectionAlternativePrompt(): String = "换个角度看这个观点，它还可能提醒我什么？"

fun bookReflectionTitleFromQuestion(question: String): String {
    val firstLine = question.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        .trimEnd('？', '?', '。', '.', '！', '!')
    return firstLine.take(20).ifBlank { "新的思考" }
}

fun bookReflectionTitleFromSummary(summary: String): String {
    val core = summary.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("我理解到的核心：") }
        ?.removePrefix("我理解到的核心：")
        ?.trim()
        ?.trimEnd('。', '.', '？', '?', '！', '!')
        .orEmpty()
    return core.take(20).ifBlank { "新的思考" }
}

fun bookReflectionCanRetryLatest(messages: List<BookReflectionMessageUi>): Boolean {
    val last = messages.lastOrNull() ?: return false
    return last.role == "user" || (last.role == "assistant" && last.status in setOf("failed", "stopped", "interrupted"))
}

data class BookReflectionHeaderActionState(
    val newQuestionEnabled: Boolean,
    val historySelected: Boolean,
    val settledSelected: Boolean,
    val historyEnabled: Boolean,
    val settledEnabled: Boolean,
)

fun bookReflectionHeaderActionState(state: BookReflectionState): BookReflectionHeaderActionState {
    val isBusy = state.isLoading || state.isProcessing || state.isSummarizing
    return BookReflectionHeaderActionState(
        newQuestionEnabled = !isBusy,
        historySelected = state.reflectionView == BookReflectionView.History,
        settledSelected = state.reflectionView == BookReflectionView.Settled,
        historyEnabled = !isBusy,
        settledEnabled = !isBusy,
    )
}

fun bookReflectionSettledSessions(sessions: List<BookReflectionSessionUi>): List<BookReflectionSessionUi> =
    sessions.filter { it.summary.isNotBlank() }

fun bookReflectionHistorySessions(
    sessions: List<BookReflectionSessionUi>,
    activeSession: BookReflectionSessionUi?,
    activeMessages: List<BookReflectionMessageUi>,
): List<BookReflectionSessionUi> =
    if (activeSession != null && activeMessages.isEmpty()) {
        sessions.filterNot { it.id == activeSession.id }
    } else {
        sessions
    }

fun bookReflectionShouldShowSettleAction(messages: List<BookReflectionMessageUi>, reflectionView: BookReflectionView): Boolean {
    if (reflectionView != BookReflectionView.Current) return false
    return messages.any { it.role == "assistant" && it.status in setOf("ready", "stopped", "interrupted") && it.content.isNotBlank() }
}
