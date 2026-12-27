package com.dailysatori.ui.feature.book

import android.content.SharedPreferences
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
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BooksViewModel(
    private val bookRepo: BookRepository,
    private val viewpointRepo: BookViewpointRepository,
    private val bookIntelligenceService: BookIntelligenceService,
    private val asyncTaskRepo: AsyncTaskRepository,
    private val asyncTaskScheduler: AsyncTaskScheduler,
    private val readingPreferences: SharedPreferences? = null,
    private val today: () -> LocalDate = LocalDate::now,
    private val wisdomLoader: () -> List<WisdomEntry> = { emptyList() },
) : ViewModel() {
    private val _state = MutableStateFlow(BooksState(readingDate = today(), bookmark = readingPreferences?.readLibraryBookmark()))
    internal val state: StateFlow<BooksState> = _state.asStateFlow()
    private val log = Logger.withTag("BooksRefresh")
    private var loadJob: Job? = null

    init {
        loadBooks()
    }

    fun loadBooks() {
        if (loadJob?.isActive == true) return
        loadJob = viewModelScope.launch {
            val wisdom = try {
                withContext(Dispatchers.IO) { wisdomLoader() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            bookRepo.getAll().combine(viewpointRepo.getAll(), ::Pair).collect { (books, viewpoints) ->
                updateReading { it.withLibrary(books, viewpoints, wisdom) }
            }
        }
    }

    fun selectBook(bookId: Long?, viewpointId: Long? = null, wisdomPage: Int? = null) {
        updateReading { it.selectReading(bookId, viewpointId, wisdomPage) }
    }

    fun openBook(bookId: Long, viewpointId: Long?) {
        updateReading { it.onDate(today()).selectReading(bookId, viewpointId) }
    }

    fun settlePage(fromKey: String, toKey: String) {
        updateReading { it.settlePage(fromKey, toKey) }
    }

    fun resumeCalendar(rotateWisdom: Boolean = true) {
        updateReading { if (!it.showingWisdom || rotateWisdom) it.onDate(today()) else it }
    }

    // UI events and repository snapshots reduce serially on Main, including bookmark writes.
    private inline fun updateReading(transform: (BooksState) -> BooksState) {
        val previous = _state.value
        val next = transform(previous)
        if (next.bookmark != null && next.bookmark != previous.bookmark) {
            readingPreferences?.writeLibraryBookmark(next.bookmark)
        }
        _state.value = next
    }

    fun shuffle() {
        val snapshot = _state.value
        val current = snapshot.currentViewpoint
        val next = snapshot.viewpoints.filter { it.book_id != current?.book_id }.randomOrNull()
            ?: snapshot.viewpoints.filter { it.id != current?.id }.randomOrNull()
            ?: snapshot.viewpoints.firstOrNull()
        if (next != null) selectBook(next.book_id, next.id)
    }

    fun refreshBook(bookId: Long) {
        if (_state.value.refreshingBookId != null) return
        updateReading { it.copy(refreshingBookId = bookId) }
        viewModelScope.launch {
            try {
                val message = withContext(Dispatchers.IO) { enqueueBookRefresh(bookId) }
                if (message != null) updateReading { it.copy(refreshMessage = message) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log.w { "Book refresh could not be scheduled: ${failure.javaClass.simpleName}" }
                updateReading { it.copy(refreshMessage = booksRefreshQueueFailedText()) }
            } finally {
                updateReading { it.copy(refreshingBookId = null) }
            }
        }
    }

    private suspend fun enqueueBookRefresh(bookId: Long): String? {
        val book = bookRepo.getById(bookId) ?: return null
        val task = asyncTaskRepo.enqueueWithResult(
            type = AsyncTaskType.book_viewpoint_generate.name,
            payloadJson = bookViewpointGenerateTaskPayloadJson(bookId),
            uniqueKey = "book_viewpoint_generate:$bookId",
        )
        if (!task.wake) return null
        asyncTaskScheduler.enqueue(task.taskId)
        log.i { "Book refresh queued task=${task.taskId}" }
        return booksRefreshQueuedText(book.title)
    }

    fun clearRefreshMessage() {
        updateReading { it.copy(refreshMessage = null) }
    }

    fun selectPage(key: String) {
        updateReading { it.selectPage(key) }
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
