package com.dailysatori.ui.feature.book

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.dailysatori.R
import com.dailysatori.shared.db.Book_viewpoint
import com.dailysatori.ui.theme.DailySatoriTheme
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class ReadingPaperSheetTest {
    @get:Rule val compose = createComposeRule()

    private val entries by lazy {
        loadDailyWisdom(ApplicationProvider.getApplicationContext<Application>().resources)
    }

    @Test
    fun wisdomShowsBothTextsAndSourcesInOneScrollWithoutTabs() {
        val entry = entries.single { it.id == "046" }
        open(entry)
        compose.onNodeWithText("38 / 305").assertIsDisplayed()
        compose.onNodeWithText("爱不占有，\n也不愿被占有；\n爱有爱，\n便已足够。").assertIsDisplayed()
        compose.onNodeWithText("《先知·论爱》 · 纪伯伦 · 自译").assertIsDisplayed()
        checkProse(entry.content)
        compose.onNodeWithText(entry.storyTitle).performScrollTo().assertIsDisplayed()
        checkProse(entry.story)
        compose.onNodeWithText(entry.storyNote).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("底本 · ${entry.edition}（自译）").performScrollTo().assertIsDisplayed().assertHasNoClickAction()
        compose.onNodeWithText("解读").assertDoesNotExist()
        compose.onNodeWithText("想一想").assertDoesNotExist()
    }

    private fun checkProse(original: String) {
        val lines = paperParagraphs(original)
        assertEquals(original, lines.joinToString(""))
        lines.forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
    }

    @Test
    fun layoutNeverRewritesTheManuscriptOrOrphansPunctuation() {
        entries.forEach { entry ->
            for (text in listOf(entry.content, entry.story)) {
                assertEquals(text, paperParagraphs(text).joinToString(""))
            }
            for (width in listOf(11, 14)) {
                val lines = paperQuote(entry.quote, width)
                assertEquals(entry.quote, lines.replace("\n", ""))
                assertTrue(lines.lines().none { it.isBlank() || it.first() in "，。；、！？：" })
            }
        }
        fun sample(id: String) = paperQuote(entries.single { it.id == id }.quote, 14).lines().map { it.length }
        assertEquals(listOf(5, 8), sample("001"))
        assertEquals(listOf(10, 9, 9), sample("029"))
        assertEquals(listOf(14, 14), sample("044"))
    }

    @Test
    fun libraryRendersBothMarkdownBlocksAndKeepsReflectionReachable() {
        open(library("**故事末尾**"))
        compose.onNodeWithText("正文开头").assertIsDisplayed()
        compose.onNodeWithText("故事").assertHasNoClickAction()
        compose.onNodeWithText("故事末尾").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("想一想").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithContentDescription("收起阅读").assertIsDisplayed()
    }

    @Test
    fun blankStoryAddsNoHeadingToLibraryReading() {
        open(library("  \n"))
        compose.onNodeWithText("正文开头").assertIsDisplayed()
        compose.onNodeWithText("故事").assertDoesNotExist()
    }

    private fun library(story: String) = LibraryReading(
        Book_viewpoint(1, 5, "一段观点", "**正文开头**\n\n" + "一段较长的正文。".repeat(60),
            story, "ready", "", "", "", 0, 0),
        "一本书", "作者", R.drawable.reading_lake,
    )

    private fun open(reading: CalendarReading) {
        val progress = if (reading is WisdomEntry) booksReadingProgressText(entries.indexOf(reading), entries.size) else "1 / 1"
        compose.setContent {
            DailySatoriTheme { ReadingPaperSheet(reading, progress, onReflect = {}, onClose = {}) }
        }
    }
}
