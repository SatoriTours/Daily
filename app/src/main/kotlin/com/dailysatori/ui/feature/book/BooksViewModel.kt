package com.dailysatori.ui.feature.book

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import com.dailysatori.core.task.bookViewpointGenerateTaskPayloadJson
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.BookRepository
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.service.book.BookGenerationException
import com.dailysatori.service.book.BookIntelligenceService
import com.dailysatori.service.asynctask.AsyncTaskType
import kotlinx.coroutines.CancellationException
import com.dailysatori.shared.db.Book
import com.dailysatori.shared.db.Book_viewpoint
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BooksState(
    val books: List<Book> = emptyList(),
    val wisdom: List<WisdomEntry> = emptyList(),
    val viewpoints: List<Book_viewpoint> = emptyList(),
    val currentBookId: Long? = null,
    val currentPage: Int = 0,
    val readingDate: LocalDate = LocalDate.now(),
    val requestedPage: Int? = null,
    val targetViewpointId: Long? = null,
    val isLoading: Boolean = false,
    val booksLoaded: Boolean = false,
    val viewpointsLoadedFor: Long? = null,
    val refreshingBookId: Long? = null,
    val refreshMessage: String? = null,
    val error: String? = null,
) {
    val showingWisdom get() = booksLoaded && currentBookId == null && wisdom.isNotEmpty()
    val pageCount get() = if (showingWisdom) wisdom.size else viewpoints.size
}

@OptIn(ExperimentalCoroutinesApi::class)
class BooksViewModel(
    private val bookRepo: BookRepository,
    private val viewpointRepo: BookViewpointRepository,
    private val bookIntelligenceService: BookIntelligenceService,
    private val asyncTaskRepo: AsyncTaskRepository,
    private val asyncTaskScheduler: AsyncTaskScheduler,
    private val wisdomLoader: () -> List<WisdomEntry> = { emptyList() },
) : ViewModel() {
    private val _state = MutableStateFlow(BooksState())
    val state: StateFlow<BooksState> = _state.asStateFlow()
    private val log = Logger.withTag("BooksRefresh")
    private var loadJob: Job? = null

    init {
        loadBooks()
        observeViewpoints()
    }

    fun loadBooks() {
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copy(isLoading = true) }
            val wisdom = try {
                wisdomLoader()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            bookRepo.getAll().collect { books ->
                _state.update { it.copy(wisdom = wisdom).withBooks(books) }
            }
        }
    }

    fun selectBook(bookId: Long?, page: Int? = null, viewpointId: Long? = null) {
        _state.update { it.selectReading(bookId, page, viewpointId) }
    }

    fun settlePage(bookId: Long?, from: Int, page: Int) {
        _state.update { it.settlePage(bookId, from, page) }
    }

    fun resumeCalendar() {
        val today = LocalDate.now()
        _state.update { it.onDate(today) }
    }

    private fun observeViewpoints() {
        viewModelScope.launch(Dispatchers.IO) {
            _state.map { it.currentBookId }
                .distinctUntilChanged()
                .flatMapLatest { bookId ->
                    val viewpoints = if (bookId == null) emptyFlow() else viewpointRepo.getByBook(bookId)
                    viewpoints.map { bookId to it }
                }.collect { (bookId, viewpoints) ->
                    _state.update { if (it.currentBookId == bookId) it.loaded(viewpoints) else it }
                }
        }
    }

    fun shuffle() {
        val books = _state.value.books
        if (books.isNotEmpty()) {
            val randomBook = books.random()
            selectBook(randomBook.id)
        }
    }

    fun refresh() {
        loadBooks()
    }

    fun refreshCurrentBook() {
        val snapshot = _state.value
        val bookId = snapshot.currentBookId ?: snapshot.viewpoints.getOrNull(snapshot.currentPage)?.book_id ?: return
        refreshBook(bookId)
    }

    fun refreshBook(bookId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val book = bookRepo.getById(bookId) ?: return@launch
            val taskId = asyncTaskRepo.enqueue(
                type = AsyncTaskType.book_viewpoint_generate.name,
                payloadJson = bookViewpointGenerateTaskPayloadJson(bookId),
                uniqueKey = "book_viewpoint_generate:$bookId",
            )
            asyncTaskScheduler.enqueue(taskId)
            log.i { "Book refresh queued task=$taskId" }
            _state.update {
                it.copy(
                    refreshingBookId = bookId,
                    refreshMessage = booksRefreshQueuedText(book.title),
                    error = null,
                )
            }
            selectBook(bookId)
            _state.update { it.copy(refreshingBookId = null) }
        }
    }

    fun clearRefreshMessage() {
        _state.update { it.copy(refreshMessage = null) }
    }

    fun setPage(page: Int) {
        _state.update { if (page in 0 until it.pageCount) it.copy(currentPage = page) else it }
    }

    fun deleteBook(bookId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            viewpointRepo.deleteByBook(bookId)
            bookRepo.delete(bookId)
        }
    }

    fun regenerateViewpoint(viewpointId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val viewpoint = viewpointRepo.getById(viewpointId) ?: return@launch
            val book = bookRepo.getById(viewpoint.book_id) ?: return@launch
            val pending = viewpointRepo.updateContextIfUnchanged(
                viewpoint, viewpoint.copy(status = "generating", error_message = ""),
            ) ?: return@launch
            try {
                val draft = bookIntelligenceService.regenerate(book.title, book.author, viewpoint.title)
                viewpointRepo.updateContextIfUnchanged(pending, viewpoint.copy(
                    status = "ready", error_message = "", content = draft.content, example = draft.example,
                    outline_json = draft.outlineJson(viewpoint.outline_json), source_notes = "",
                ))
            } catch (cancelled: CancellationException) {
                viewpointRepo.updateContextIfUnchanged(pending, viewpoint)
                throw cancelled
            } catch (error: BookGenerationException) {
                viewpointRepo.updateContextIfUnchanged(pending, viewpoint.copy(status = "failed", error_message = error.message))
            }
        }
    }
}
