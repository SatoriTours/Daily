package com.dailysatori.ui.feature.book

import android.icu.util.Calendar
import android.icu.util.ChineseCalendar
import com.dailysatori.shared.db.Book
import com.dailysatori.shared.db.Book_viewpoint
import java.time.LocalDate
import java.time.ZoneId

private fun dailyPage(date: LocalDate, count: Int): Int =
    if (count == 0) 0 else Math.floorMod(date.toEpochDay(), count.toLong()).toInt()

internal fun BooksState.onDate(date: LocalDate): BooksState =
    if (date == readingDate) this else copy(readingDate = date, currentPage = dailyPage(date, pageCount))

internal fun BooksState.withBooks(rows: List<Book>): BooksState {
    val selection = when {
        currentBookId == null && booksLoaded -> this
        rows.any { it.id == currentBookId } -> this
        else -> selectReading(rows.firstOrNull()?.id)
    }
    return selection.copy(books = rows, isLoading = false, booksLoaded = true)
}

internal fun BooksState.selectReading(bookId: Long?, page: Int? = null, viewpointId: Long? = null): BooksState {
    if (bookId == null) {
        val index = page ?: if (showingWisdom) currentPage else dailyPage(readingDate, wisdom.size)
        return copy(currentBookId = null, currentPage = index.coerceIn(0, wisdom.lastIndex.coerceAtLeast(0)),
            requestedPage = null, targetViewpointId = null, viewpoints = emptyList(), viewpointsLoadedFor = null)
    }
    if (viewpointId != null && booksLoaded && !isLoading && books.none { it.id == bookId }) {
        return copy(targetViewpointId = null)
    }
    val selection = copy(requestedPage = page, targetViewpointId = viewpointId)
    if (currentBookId == bookId && viewpointsLoadedFor == bookId) return selection.loaded(viewpoints)
    return selection.copy(currentBookId = bookId, currentPage = 0,
        viewpoints = emptyList(), viewpointsLoadedFor = null)
}

internal fun BooksState.settlePage(bookId: Long?, from: Int, page: Int): BooksState {
    if (targetViewpointId != null || currentBookId != bookId || currentPage != from || page !in 0 until pageCount) return this
    return copy(currentPage = page)
}

internal fun BooksState.loaded(rows: List<Book_viewpoint>): BooksState {
    val existing = viewpoints.getOrNull(currentPage)?.id
    val retained = rows.indexOfFirst { it.id == existing }.takeIf { it >= 0 }
    // Only selected-book results reach loaded(). A missing hit after replacement
    // is final, unlike the temporary empty list created while switching books.
    val target = targetViewpointId?.let { id -> rows.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
    val page = target ?: requestedPage ?: retained ?: dailyPage(readingDate, rows.size)
    return copy(viewpoints = rows, viewpointsLoadedFor = currentBookId, requestedPage = null, targetViewpointId = null,
        currentPage = page.coerceIn(0, rows.lastIndex.coerceAtLeast(0)))
}

// Prefer punctuation, then a word boundary near the middle of a short couplet.
// Longer prose and mixed scripts keep Compose's normal line breaking and font fallback.
internal fun quoteLines(text: String, boundaries: List<Int>): String {
    if (text.length !in 9..28 || boundaries.isEmpty() || '\n' in text || text.any { it.isSurrogate() }) return text
    val punctuation = "，。！？、；：,.!?"
    val breaks = mutableListOf<Int>()
    var start = 0
    while (text.length - start > 8) {
        val end = minOf(start + 8, text.length - 3)
        val choices = boundaries.filter { it in (start + 3)..end && text[it] !in punctuation }
        val ideal = start + (text.length - start) / ((text.length - start + 7) / 8)
        start = choices.lastOrNull { text[it - 1] in punctuation }
            ?: choices.minByOrNull { kotlin.math.abs(it - ideal) } ?: return text
        breaks.add(start)
    }
    return buildString {
        text.forEachIndexed { index, c ->
            if (index in breaks) append('\n')
            append(c)
        }
    }
}

internal fun lunarDate(date: LocalDate): String {
    val calendar = ChineseCalendar()
    calendar.timeInMillis = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    return lunarLabel(calendar[Calendar.MONTH], calendar[Calendar.DAY_OF_MONTH], calendar[Calendar.IS_LEAP_MONTH] == 1)
}

internal fun lunarLabel(month: Int, day: Int, leap: Boolean): String {
    val monthName = "正二三四五六七八九十冬腊"[month]
    val dayName = when (day) {
        10 -> "初十"
        20 -> "二十"
        30 -> "三十"
        else -> "初十廿"[day / 10].toString() + "一二三四五六七八九"[day % 10 - 1]
    }
    return "农历" + (if (leap) "闰" else "") + monthName + "月" + dayName
}
