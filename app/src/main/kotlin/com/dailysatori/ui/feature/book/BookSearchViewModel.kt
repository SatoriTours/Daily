package com.dailysatori.ui.feature.book

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.BookRepository
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.service.book.BookIntelligenceService
import com.dailysatori.service.book.BookSearchResult
import com.dailysatori.service.book.BookGenerationException
import com.dailysatori.service.book.BookSearchEngine
import com.dailysatori.service.book.BookSearchException
import com.dailysatori.service.book.BookSearchMode
import com.dailysatori.service.book.publicBookSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

data class BookSearchState(
    val query: String = "",
    val results: List<BookSearchResult> = emptyList(),
    val isLoading: Boolean = false,
    val mode: BookSearchMode? = null,
    internal val requestId: Long = 0,
    val isAnalyzing: Boolean = false,
    val analysisStep: String = "",
    val failedAnalysis: BookSearchResult? = null,
    val analysisMessage: String? = null,
    val addedBookTitle: String? = null,
    val addedBookId: Long? = null,
    val error: String? = null,
) {
    val canSubmit: Boolean
        get() = query.isNotBlank() && !isLoading && !isAnalyzing && failedAnalysis == null

    val visibleResults: List<BookSearchResult>
        get() = if (query.isBlank()) emptyList() else results
}

class BookSearchViewModel(
    private val searchEngine: BookSearchEngine,
    private val bookIntelligenceService: BookIntelligenceService,
    private val bookRepo: BookRepository,
    private val viewpointRepo: BookViewpointRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(BookSearchState())
    val state: StateFlow<BookSearchState> = _state.asStateFlow()
    private var searchJob: Job? = null

    fun updateQuery(query: String) {
        if (state.value.isAnalyzing || state.value.query == query) return
        _state.update {
            it.copy(query = query, results = emptyList(), mode = null, isLoading = false,
                error = null, failedAnalysis = null, requestId = it.requestId + 1)
        }
        searchJob?.cancel()
    }

    fun cancelSearch() {
        if (!state.value.isLoading) return
        _state.update { it.copy(isLoading = false, requestId = it.requestId + 1) }
        searchJob?.cancel()
    }

    fun retry() {
        val failed = state.value.failedAnalysis
        if (failed != null) addAndAnalyzeBook(failed) else search()
    }

    fun search() {
        val previous = state.value
        if (!previous.canSubmit) return
        val requestId = previous.requestId + 1
        val pending = previous.copy(isLoading = true, requestId = requestId, error = null,
            mode = null, results = emptyList(), addedBookTitle = null)
        if (!_state.compareAndSet(previous, pending)) return

        fun finish(result: BookSearchState.() -> BookSearchState) {
            _state.update { if (it.requestId == requestId) it.result().copy(isLoading = false) else it }
        }
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val response = withTimeout(bookSearchTimeoutMs()) { searchEngine.search(previous.query.trim()) }
                finish {
                    copy(results = response.books, mode = response.mode,
                        error = if (response.books.isEmpty()) "未找到可靠书籍资料，请换个关键词再试" else null)
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                finish { copy(error = bookSearchTimeoutMessage()) }
            } catch (error: CancellationException) {
                finish { this }
                throw error
            } catch (error: Exception) {
                finish { copy(error = bookSearchFailureMessage(error)) }
            }
        }
    }

    fun addAndAnalyzeBook(result: BookSearchResult) {
        if (_state.value.isAnalyzing || _state.value.isLoading) return
        _state.update {
            it.copy(
                isAnalyzing = true,
                failedAnalysis = null,
                analysisStep = bookAnalysisStartStep(result.title),
                analysisMessage = null,
                error = null,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            var insertedBookId: Long? = null
            try {
                _state.update { it.copy(analysisStep = bookAnalysisGeneratingStep()) }
                val drafts = bookIntelligenceService.generateViewpoints(result.title, result.author)
                val bookId = bookRepo.insertAndReturnId(
                    title = result.title,
                    author = result.author,
                    category = result.category,
                    coverImage = "",
                    introduction = result.introduction,
                )
                insertedBookId = bookId
                drafts.forEach { draft -> viewpointRepo.insertDraft(bookId, draft) }
                val message = bookAnalysisCompletionNotice(result.title, drafts.size)
                _state.update {
                    it.copy(
                        isAnalyzing = false,
                        analysisStep = "",
                        analysisMessage = message,
                        addedBookTitle = result.title,
                        addedBookId = bookId,
                    )
                }
            } catch (error: CancellationException) {
                _state.update { it.copy(isAnalyzing = false, analysisStep = "") }
                throw error
            } catch (error: Exception) {
                insertedBookId?.let { bookId -> bookRepo.delete(bookId) }
                val visibleError = bookAnalysisFailureError(error)
                _state.update {
                    it.copy(
                        isAnalyzing = false,
                        analysisStep = "",
                        analysisMessage = null,
                        addedBookTitle = null,
                        addedBookId = null,
                        error = visibleError,
                        failedAnalysis = result,
                    )
                }
            }
        }
    }

    fun addBook(result: BookSearchResult) {
        addAndAnalyzeBook(result)
    }

    fun clearAdded() {
        _state.update { it.copy(analysisMessage = null, addedBookTitle = null, addedBookId = null) }
    }
}

fun bookAnalysisFailureError(error: Throwable): String =
    (error as? BookGenerationException)?.message ?: "添加失败，请重试"

fun bookAnalysisStartStep(title: String): String = "正在添加《$title》"

fun bookAnalysisGeneratingStep(): String = "AI 正在生成观点和故事"

fun bookAiGeneratedDisclosure(): String = "由 AI 生成，非书中原文"

fun bookAnalysisCompletionNotice(title: String, count: Int): String =
    "《$title》已添加，$count 个观点已生成（${bookAiGeneratedDisclosure()}）"

fun bookAnalysisStatusVisible(isAnalyzing: Boolean, analysisMessage: String?): Boolean =
    isAnalyzing || analysisMessage != null

fun bookSearchTimeoutMs(): Long = 90_000L

fun bookSearchTimeoutMessage(): String = "搜索超时，请换个关键词再试"

fun bookSearchFailureMessage(error: Throwable): String = when (error) {
    is kotlinx.coroutines.TimeoutCancellationException -> bookSearchTimeoutMessage()
    is BookSearchException -> error.message
    else -> "AI 搜书失败，请稍后重试"
}

fun bookSearchNotice(mode: BookSearchMode?): String = when (mode) {
    null -> "AI 找书 · 按需联网，可能产生费用"
    BookSearchMode.ModelOnly -> "当前配置不支持联网 · 书目由 AI 生成"
    BookSearchMode.Unverified -> "未确认联网 · 以下为 AI 生成的候选书籍"
    BookSearchMode.Online -> "AI 已联网 · 仅匹配的书籍显示来源"
}

fun bookSourceUrl(result: BookSearchResult): String? = publicBookSource(result.sourceUrl)

fun bookSourceOpenFailureMessage(): String = "无法打开书籍来源"
