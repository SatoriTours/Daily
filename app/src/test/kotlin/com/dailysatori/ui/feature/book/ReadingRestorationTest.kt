package com.dailysatori.ui.feature.book

import android.app.Application
import android.content.Context
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.dailysatori.shared.db.Book
import com.dailysatori.shared.db.Book_viewpoint
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class ReadingRestorationTest {
    @get:Rule val compose = createComposeRule()

    private val date = LocalDate.of(2026, 12, 31)
    private fun book(id: Long) = Book(id, "书$id", "作者$id", "", "", "", 0, 0, 0)
    private fun points(book: Long, count: Long = 4) = (1L..count).map {
        Book_viewpoint(book * 10 + it, book, "观点$it", "", "", "ready", "", "", "", 0, 0)
    }

    @Test
    fun replacedSearchHitDoesNotBlockSwipeOrRollItBackOnRecreation() {
        val restore = StateRestorationTester(compose)
        var state by mutableStateOf(BooksState(readingDate = date)
            .withLibrary(listOf(book(5), book(6)), points(5) + points(6))
            .selectReading(5, 49))
        val first = state.currentPage
        val next = (first + 1) % state.pageCount
        restore.setContent {
            val keys = state.viewpoints.map { "book:${it.id}" }
            ReadingPager(keys, state.currentPage, false, true, Modifier.fillMaxSize().testTag("results"),
                onSelect = { from, to -> state = state.settlePage(from, to) },
            ) { index, settled ->
                if (settled) Text("position $index")
            }
        }
        compose.onNodeWithText("position $first").assertIsDisplayed()
        compose.onNodeWithTag("results").performTouchInput { swipeLeft() }
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("position $next").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(next, state.currentPage)
            assertNull(state.pendingSelection)
        }
    }

    @Test
    fun explicitLocationAndDelayedSelectionWinWithoutUsingAnotherBooksTarget() {
        val books = listOf(book(5), book(6))
        val previous = BooksState(readingDate = date).withLibrary(books, points(5)).selectReading(5, 52)
        val location = previous.location()
        val pending = previous.selectReading(6, viewpointId = 62)
        assertEquals(52L, pending.currentViewpoint?.id)
        val loaded = pending.withLibrary(books, points(5) + points(6))
        assertEquals(62L, loaded.currentViewpoint?.id)
        assertNull(loaded.pendingSelection)
        assertEquals(loaded, loaded.settlePage("book:52", "book:53"))
        val wrongBook = loaded.selectReading(6, viewpointId = 53)
        assertEquals(62L, wrongBook.currentViewpoint?.id)
        val returned = loaded.selectReading(location.bookId, location.viewpointId)
        assertEquals(52L, returned.currentViewpoint?.id)
        assertEquals(8, returned.pageCount)
    }

    @Test
    fun bothDirectionsCrossTheSeamAndOneRoundVisitsEveryViewpoint() {
        val rows = points(5, 7) + points(6, 7)
        val books = listOf(book(5), book(6))
        val readings = libraryReadings(
            BooksState(readingDate = date).withLibrary(books, rows).viewpoints,
            books.associateBy { it.id },
        )
        var state by mutableStateOf(BooksState(readingDate = date).withLibrary(books, rows)
            .selectPage(readings.first().key))
        compose.setContent {
            ReadingPager(readings.map { it.key }, state.currentPage, false, true,
                Modifier.fillMaxSize().testTag("library"),
                onSelect = { from, to -> state = state.settlePage(from, to) },
            ) { index, settled ->
                val reading = readings[index]
                if (settled) Text("${reading.book} ${reading.author} · ${index + 1} / ${readings.size}")
            }
        }
        fun assertPage(index: Int) {
            val reading = readings[index]
            val bookId = rows.single { it.id == reading.viewpoint.id }.book_id
            compose.onNodeWithText("书$bookId 作者$bookId · ${index + 1} / 14").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(reading.viewpoint.id, state.currentViewpoint?.id)
                assertEquals(bookId, state.currentBookId)
            }
        }
        assertPage(0)
        compose.onNodeWithTag("library").performTouchInput { swipeRight() }
        assertPage(13)
        val visited = mutableSetOf<Long>()
        repeat(14) { index ->
            compose.onNodeWithTag("library").performTouchInput { swipeLeft() }
            assertPage(index)
            compose.runOnIdle { assertTrue(visited.add(checkNotNull(state.currentViewpoint).id)) }
        }
        assertEquals(rows.map { it.id }.toSet(), visited)
        assertTrue((readings + readings.first()).zipWithNext().all { (a, b) -> a.viewpoint.book_id != b.viewpoint.book_id })
    }

    @Test
    fun idleRepositionCannotSelectLastPageButSwipeAndExternalSelectionStillWork() {
        val keys = List(40) { "reading:$it" }
        var selected by mutableIntStateOf(24)
        var expanded by mutableStateOf(true)
        lateinit var pager: PagerState
        compose.setContent {
            pager = rememberReadingPager(keys, selected, expanded) { selected = it }
            HorizontalPager(pager, Modifier.fillMaxSize().testTag("pager"), key = { keys[it] }) {
                Box(Modifier.fillMaxSize())
            }
        }
        for (open in listOf(true, false)) {
            compose.runOnIdle { expanded = open }
            compose.runOnIdle { pager.requestScrollToPage(keys.lastIndex) }
            compose.runOnIdle {
                assertEquals(24, selected)
                assertEquals(24, pager.settledPage)
            }
        }
        compose.onNodeWithTag("pager").performTouchInput { swipeLeft() }
        compose.runOnIdle {
            assertEquals(25, selected)
            selected = 7
        }
        compose.runOnIdle { assertEquals(7, pager.settledPage) }
    }

    @Test
    fun refreshAndDeleteKeepReadingPositionAndNeverUseOrphanedRows() {
        val books = listOf(book(5), book(6))
        val rows = points(5) + points(6)
        val original = BooksState(readingDate = date).withLibrary(books, rows).selectReading(5, 52)
        val failed = rows.map { if (it.id == 52L) it.copy(status = "failed") else it }
        val updated = original.withLibrary(books, failed.reversed())
        assertEquals("failed", updated.currentViewpoint?.status)
        val refreshed = failed.map { if (it.id == 52L) it.copy(id = 500L, status = "ready") else it }
        val replacement = updated.withLibrary(books, refreshed)
        assertEquals(500L, replacement.currentViewpoint?.id)
        val removed = replacement.withLibrary(listOf(book(6)), refreshed)
        assertEquals(6L, removed.currentBookId)
        assertEquals(4, removed.pageCount)
        val single = removed.withLibrary(listOf(book(6)), points(6, 1))
        assertEquals(1, single.pageCount)
        assertEquals(61L, single.currentViewpoint?.id)
        val empty = single.withLibrary(emptyList(), refreshed)
        assertEquals(0, empty.currentPage)
        assertEquals(0, empty.pageCount)
        assertNull(empty.currentBookId)
    }

    @Test
    fun savedBookmarkRestoresSameOrderAndNewDayStartsOnAnotherBook() {
        val prefs = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("library-restoration-test", Context.MODE_PRIVATE)
        val rows = points(5) + points(6)
        val books = listOf(book(5), book(6))
        val original = BooksState(readingDate = date).withLibrary(books, rows).selectReading(5, 54)
        prefs.writeLibraryBookmark(checkNotNull(original.bookmark))
        fun rebuild(today: LocalDate) =
            BooksState(readingDate = today, bookmark = prefs.readLibraryBookmark()).withLibrary(books, rows.reversed())
        val sameDay = rebuild(date)
        assertEquals(original.viewpoints, sameDay.viewpoints)
        assertEquals(54L, sameDay.currentViewpoint?.id)
        assertEquals(sameDay, sameDay.onDate(date))
        val tomorrow = rebuild(date.plusDays(1))
        assertEquals(6L, tomorrow.currentBookId)
        assertEquals(tomorrow, original.onDate(date.plusDays(1)))
        assertEquals(51L, tomorrow.selectReading(5, 51).currentViewpoint?.id)
        val oneBook = original.withLibrary(books.take(1), points(5))
        assertTrue(oneBook.onDate(date.plusDays(1)).currentViewpoint?.id != 54L)
    }

    @Test
    fun scrollAnchorSurvivesAFullFitBetweenRecreationsAndResetsForNextKey() {
        val restore = StateRestorationTester(compose)
        var height by mutableStateOf(900.dp)
        var key by mutableStateOf("a")
        lateinit var scroll: ScrollState
        restore.setContent {
            scroll = rememberReadingScroll(key)
            Box(Modifier.height(300.dp).verticalScroll(scroll)) { Spacer(Modifier.height(height)) }
        }
        compose.runOnIdle { scroll.dispatchRawDelta(scroll.maxValue.toFloat()) }
        compose.runOnIdle { assertTrue(scroll.value > 0 && scroll.value == scroll.maxValue) }
        height = 200.dp
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(0, scroll.maxValue) }
        height = 800.dp
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertTrue(scroll.value > 0 && scroll.value == scroll.maxValue) }
        compose.runOnIdle { scroll.dispatchRawDelta(-scroll.maxValue / 2f) }
        compose.waitForIdle()
        height = 1100.dp
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(kotlin.math.abs(scroll.maxValue / 2 - scroll.value) <= 1)
            key = "b"
        }
        compose.runOnIdle { assertEquals(0, scroll.value) }
    }
}
