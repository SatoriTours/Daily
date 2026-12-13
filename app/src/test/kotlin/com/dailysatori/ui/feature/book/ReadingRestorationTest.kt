package com.dailysatori.ui.feature.book

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.dailysatori.shared.db.Book
import com.dailysatori.shared.db.Book_viewpoint
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class ReadingRestorationTest {
    @get:Rule val compose = createComposeRule()

    private fun book(id: Long) = Book(id, "书$id", "", "", "", "", 0, 0, 0)
    private fun points(book: Long) = (1L..4L).map {
        Book_viewpoint(book * 10 + it, book, "观点$it", "", "", "ready", "", "", "", 0, 0)
    }

    @Test
    fun replacedSearchHitDoesNotBlockSwipeOrRollItBackOnRecreation() {
        val restore = StateRestorationTester(compose)
        val loaded = BooksState().withBooks(listOf(book(5))).selectReading(5, 1).loaded(points(5))
        var state by mutableStateOf(loaded.selectReading(5, viewpointId = 49))
        lateinit var pager: PagerState
        restore.setContent {
            val keys = state.viewpoints.map { "book:${it.id}" }
            val bookId = state.currentBookId
            val from = state.currentPage
            pager = rememberReadingPager(keys, from, false) { state = state.settlePage(bookId, from, it) }
            HorizontalPager(pager, Modifier.fillMaxSize().testTag("results"), key = { keys[it] }) {
                Box(Modifier.fillMaxSize())
            }
        }
        compose.runOnIdle { assertEquals(1, pager.settledPage) }
        compose.onNodeWithTag("results").performTouchInput { swipeLeft() }
        restore.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(2, pager.settledPage)
            assertEquals(2, state.currentPage)
            assertNull(state.targetViewpointId)
        }
    }

    @Test
    fun targetBelongsToSelectedBookAndOnlyItsLoadedRowsResolveIt() {
        val books = listOf(book(5), book(6))
        val previous = BooksState().withBooks(books).loaded(points(5))
        val pending = previous.selectReading(6, viewpointId = 62).withBooks(books)
        assertNull(pending.viewpointsLoadedFor)
        assertTrue(pending.viewpoints.isEmpty())
        assertEquals(62L, pending.targetViewpointId)
        assertEquals(pending, pending.settlePage(5, previous.currentPage, 2))
        val missing = pending.loaded(points(6).drop(2))
        assertNull(missing.targetViewpointId)
        val next = 1 - missing.currentPage
        assertEquals(next, missing.settlePage(6, missing.currentPage, next).currentPage)
        val hit = pending.selectReading(6, viewpointId = 64).loaded(points(6))
        assertEquals(3, hit.currentPage)
        assertNull(hit.targetViewpointId)
        assertEquals(1, hit.selectReading(6, viewpointId = 62).currentPage)
        assertNull(pending.selectReading(5).targetViewpointId)
        assertNull(pending.selectReading(null, 1).targetViewpointId)
    }

    @Test
    fun missingBookOrConfirmedEmptyListCannotLeaveAnUnresolvableTarget() {
        val previous = BooksState().withBooks(listOf(book(5), book(6))).loaded(points(5))
        val pending = previous.selectReading(6, viewpointId = 62)
        assertNull(pending.loaded(emptyList()).targetViewpointId)
        assertNull(pending.withBooks(listOf(book(5))).targetViewpointId)
        assertEquals(71L, previous.copy(isLoading = true).selectReading(7, viewpointId = 71).targetViewpointId)
        assertEquals(previous, previous.selectReading(7, viewpointId = 71))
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
    fun updatedBookKeepsTheSelectedKeyUnlessExplicitTargetOrRemovalSupersedesIt() {
        fun point(id: Long) = Book_viewpoint(id, 5, "观点$id", "", "", "ready", "", "", "", 0, 0)
        val rows = (1L..4).map(::point)
        val original = BooksState(currentBookId = 5, requestedPage = 1).loaded(rows)
        val moved = original.loaded(rows.reversed())
        assertEquals(2L, moved.viewpoints[moved.currentPage].id)
        val targeted = moved.selectReading(5, 0)
        assertEquals(4L, targeted.viewpoints[targeted.currentPage].id)
        val removed = targeted.loaded(rows.take(1))
        assertEquals(1L, removed.viewpoints[removed.currentPage].id)
        assertEquals(0, removed.loaded(emptyList()).currentPage)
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
