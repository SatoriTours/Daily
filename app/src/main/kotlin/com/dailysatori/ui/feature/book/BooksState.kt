package com.dailysatori.ui.feature.book

import com.dailysatori.shared.db.Book
import com.dailysatori.shared.db.Book_viewpoint
import java.time.LocalDate
import kotlin.random.Random

internal data class BooksState(
    val books: List<Book> = emptyList(),
    val wisdom: List<WisdomEntry> = emptyList(),
    val viewpoints: List<Book_viewpoint> = emptyList(),
    val readingDate: LocalDate = LocalDate.now(),
    val libraryPage: Int = 0,
    val wisdomPage: Int = 0,
    val wisdomSelected: Boolean = false,
    val pendingSelection: BookReadingLocation? = null,
    val bookmark: LibraryBookmark? = null,
    val booksLoaded: Boolean = false,
    val refreshingBookId: Long? = null,
    val refreshMessage: String? = null,
) {
    val showingWisdom get() = booksLoaded && wisdom.isNotEmpty() && (wisdomSelected || books.isEmpty())
    val currentPage get() = if (showingWisdom) wisdomPage else libraryPage
    val pageCount get() = if (showingWisdom) wisdom.size else viewpoints.size
    val currentViewpoint get() = viewpoints.getOrNull(libraryPage)?.takeUnless { showingWisdom }
    val currentBookId get() = if (showingWisdom) null else currentViewpoint?.book_id
        ?: books.firstOrNull { it.id == pendingSelection?.bookId }?.id ?: books.firstOrNull()?.id

    fun location() = BookReadingLocation(currentBookId, currentViewpoint?.id, wisdomPage)

    fun withLibrary(books: List<Book>, rows: List<Book_viewpoint>, wisdom: List<WisdomEntry> = this.wisdom): BooksState {
        val bookIds = books.mapTo(HashSet()) { it.id }
        val available = rows.filter { it.book_id in bookIds }
        val ordered = libraryOrder(available, readingDate)
        val previous = viewpoints.getOrNull(libraryPage)
        val retained = previous?.let { old ->
            ordered.find { it.id == old.id }
                ?: ordered.find { it.book_id == old.book_id && it.title == old.title }
                ?: ordered.find { it.book_id == old.book_id }
                ?: nextSurvivor(ordered)
        }
        val pending = pendingSelection?.takeUnless { it.bookId !in bookIds && this.books.any { b -> b.id == it.bookId } }
        return copy(books = books, viewpoints = ordered, wisdom = wisdom, booksLoaded = true,
            wisdomSelected = wisdomSelected || (showingWisdom && this.books.isEmpty() && books.isNotEmpty() && pending == null),
            pendingSelection = pending,
            wisdomPage = if (booksLoaded) wisdomPage else dailyWisdomPage(readingDate, wisdom.size))
            .positionLibrary(retained ?: dailyStart(ordered, readingDate, bookmark))
    }

    private fun nextSurvivor(ordered: List<Book_viewpoint>): Book_viewpoint? {
        val remaining = ordered.associateBy { it.id }
        for (offset in 1 until viewpoints.size) {
            remaining[viewpoints[(libraryPage + offset) % viewpoints.size].id]?.let { return it }
        }
        return null
    }

    fun selectReading(bookId: Long?, viewpointId: Long? = null, wisdomPage: Int? = null): BooksState {
        if (bookId == null) {
            val page = wisdomPage ?: if (showingWisdom) this.wisdomPage else dailyWisdomPage(readingDate, wisdom.size)
            return copy(wisdomSelected = true, pendingSelection = null,
                wisdomPage = page.coerceIn(0, wisdom.lastIndex.coerceAtLeast(0)))
        }
        return copy(wisdomSelected = false, pendingSelection = BookReadingLocation(bookId, viewpointId))
            .positionLibrary(viewpoints.getOrNull(libraryPage))
    }

    private fun positionLibrary(fallback: Book_viewpoint?): BooksState {
        val target = pendingSelection
        val bookRows = if (target == null) emptyList() else viewpoints.filter { it.book_id == target.bookId }
        val hit = if (target?.viewpointId == null) bookRows.firstOrNull()
            else bookRows.find { it.id == target.viewpointId }
        // A new book or search hit may reach navigation before the repository snapshot.
        val selected = hit ?: fallback?.takeIf { bookRows.isEmpty() || it.book_id == target?.bookId } ?: bookRows.firstOrNull()
        return copy(pendingSelection = if (hit == null) target else null)
            .atLibraryPage(viewpoints.indexOf(selected).coerceAtLeast(0))
    }

    fun settlePage(fromKey: String, toKey: String): BooksState =
        if (pageKey(currentPage) == fromKey) selectPage(toKey) else this

    fun selectPage(key: String): BooksState {
        val id = key.removePrefix("book:").toLongOrNull()
        val page = if (showingWisdom) wisdom.indexOfFirst { it.key == key } else viewpoints.indexOfFirst { it.id == id }
        return when {
            page < 0 -> this
            showingWisdom -> copy(wisdomPage = page)
            else -> copy(pendingSelection = null).atLibraryPage(page)
        }
    }

    fun pageKey(page: Int): String? =
        if (showingWisdom) wisdom.getOrNull(page)?.key else viewpoints.getOrNull(page)?.let { "book:${it.id}" }

    fun onDate(date: LocalDate): BooksState {
        if (date == readingDate) return this
        val ordered = libraryOrder(viewpoints, date)
        return copy(readingDate = date, viewpoints = ordered, pendingSelection = null,
            wisdomPage = dailyWisdomPage(date, wisdom.size))
            .positionLibrary(dailyStart(ordered, date, bookmark))
    }

    private fun atLibraryPage(page: Int): BooksState {
        val point = viewpoints.getOrNull(page)
        val nextBookmark = if (point != null && !showingWisdom) LibraryBookmark(readingDate, point.id, point.book_id) else bookmark
        return copy(libraryPage = page, bookmark = nextBookmark)
    }
}

private fun dailyWisdomPage(date: LocalDate, count: Int) =
    if (count == 0) 0 else Math.floorMod(date.toEpochDay(), count.toLong()).toInt()

private fun dailyStart(rows: List<Book_viewpoint>, date: LocalDate, bookmark: LibraryBookmark?): Book_viewpoint? {
    if (rows.isEmpty()) return null
    val random = Random(date.toEpochDay())
    if (bookmark == null) return rows.random(random)
    if (date == bookmark.date) {
        return rows.find { it.id == bookmark.viewpointId }
            ?: rows.filter { it.book_id == bookmark.bookId }.randomOrNull(random)
            ?: rows.random(random)
    }
    return rows.filter { it.book_id != bookmark.bookId && it.id != bookmark.viewpointId }.randomOrNull(random)
        ?: rows.filter { it.id != bookmark.viewpointId }.randomOrNull(random)
        ?: rows.first()
}

private fun libraryOrder(rows: List<Book_viewpoint>, date: LocalDate): List<Book_viewpoint> {
    if (rows.size <= 1) return rows
    val groups = rows.sortedBy { it.id }.shuffled(Random(date.toEpochDay()))
        .groupBy { it.book_id }.values.sortedByDescending { it.size }
    // Fill alternate slots with the largest groups first: unlike a linear greedy
    // shuffle, the seam also alternates when no book has a majority.
    val result = rows.toMutableList()
    val evens = (rows.size + 1) / 2
    groups.flatten().forEachIndexed { i, row ->
        result[if (i < evens) i * 2 else (i - evens) * 2 + 1] = row
    }
    return result
}
