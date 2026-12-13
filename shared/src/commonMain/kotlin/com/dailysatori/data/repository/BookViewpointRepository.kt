package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.dailysatori.service.book.BookViewpointDraft
import com.dailysatori.shared.db.Book_viewpoint
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow

data class BookContentSearchResult(
    val viewpointId: Long,
    val bookId: Long,
    val bookTitle: String,
    val author: String,
    val title: String,
    val content: String,
    val example: String,
)

class BookViewpointRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries

    fun getByBook(bookId: Long): Flow<List<Book_viewpoint>> =
        q.selectViewpointsByBook(bookId).asFlow().mapToList(Dispatchers.IO)

    fun getAll(): Flow<List<Book_viewpoint>> =
        q.selectAllViewpoints().asFlow().mapToList(Dispatchers.IO)

    fun getById(id: Long) = q.selectViewpointById(id).executeAsOneOrNull()

    fun insert(
        bookId: Long,
        title: String,
        content: String,
        example: String,
        status: String = "ready",
        errorMessage: String = "",
        outlineJson: String = "",
        sourceNotes: String = "",
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.insertViewpoint(bookId, title, content, example, status, errorMessage, outlineJson, sourceNotes, now, now)
    }

    fun insertDraft(bookId: Long, draft: BookViewpointDraft) =
        insert(bookId, draft.title, draft.content, draft.example, outlineJson = draft.outlineJson())

    fun update(id: Long, title: String, content: String, example: String) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateViewpoint(title, content, example, now, id)
    }

    fun updateIfUnchanged(
        expected: Book_viewpoint, title: String, content: String, example: String,
    ): Boolean = q.transactionWithResult {
        if (getById(expected.id) != expected) return@transactionWithResult false
        update(expected.id, title, content, example)
        true
    }

    fun updateContextIfUnchanged(expected: Book_viewpoint, next: Book_viewpoint): Book_viewpoint? =
        q.transactionWithResult {
            if (getById(expected.id) != expected) return@transactionWithResult null
            updateStatusContext(expected.id, next.title, next.content, next.example, next.status,
                next.error_message, next.outline_json, next.source_notes)
            getById(expected.id)
        }

    fun updateStatusContext(
        id: Long,
        title: String,
        content: String,
        example: String,
        status: String,
        errorMessage: String,
        outlineJson: String,
        sourceNotes: String,
    ) {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        q.updateViewpointStatusContext(title, content, example, status, errorMessage, outlineJson, sourceNotes, now, id)
    }

    fun delete(id: Long) {
        q.deleteBookReflectionMessagesByViewpoint(id)
        q.deleteBookReflectionSessionsByViewpoint(id)
        q.deleteViewpoint(id)
    }

    fun replaceForBook(bookId: Long, drafts: List<BookViewpointDraft>) = db.transaction {
        require(drafts.isNotEmpty())
        deleteByBook(bookId)
        drafts.forEach { insertDraft(bookId, it) }
    }

    fun deleteByBook(bookId: Long) {
        q.deleteBookReflectionMessagesByBook(bookId)
        q.deleteBookReflectionSessionsByBook(bookId)
        q.deleteViewpointsByBook(bookId)
    }

    fun getAllSync(): List<Book_viewpoint> = q.selectAllViewpoints().executeAsList()

    fun getByBookSync(bookId: Long): List<Book_viewpoint> = q.selectViewpointsByBook(bookId).executeAsList()

    fun searchByContentSync(keyword: String): List<Book_viewpoint> {
        return if (keyword.isBlank()) {
            q.searchViewpointsByContent(keyword, keyword).executeAsList()
        } else {
            q.searchViewpointsByContentFts(keyword.toFtsPhraseQuery(), keyword).executeAsList()
        }
    }

    fun searchBookContent(keyword: String): List<BookContentSearchResult> =
        if (keyword.isBlank()) {
            q.searchBookContent(keyword, keyword, keyword, keyword, keyword).executeAsList().map { row ->
                BookContentSearchResult(
                    viewpointId = row.viewpoint_id,
                    bookId = row.book_id,
                    bookTitle = row.book_title,
                    author = row.author,
                    title = row.viewpoint_title,
                    content = row.content,
                    example = row.example,
                )
            }
        } else {
            q.searchBookContentFts(keyword.toFtsPhraseQuery(), keyword).executeAsList().map { row ->
                BookContentSearchResult(
                    viewpointId = row.viewpoint_id,
                    bookId = row.book_id,
                    bookTitle = row.book_title,
                    author = row.author,
                    title = row.viewpoint_title,
                    content = row.content,
                    example = row.example,
                )
            }
        }

    fun count(): Long = q.bookViewpointCount().executeAsOne()
}
