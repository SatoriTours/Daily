package com.dailysatori.ui.feature.book

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.dailysatori.ui.theme.DailySatoriTheme
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class WisdomRenderTest {
    @get:Rule val compose = createComposeRule()
    private val proofs = System.getenv("DAILY_WISDOM_PROOFS") == "1"
    private val entries by lazy { loadDailyWisdom(ApplicationProvider.getApplicationContext<Application>().resources) }
    private val intactPhrases = mapOf(
        "069" to "我失去了", "173" to "择其善者而从之", "181" to "一时明白起来", "216" to "另一种处境",
        "232" to "得到极大的乐趣", "249" to "困住我", "288" to "有意识", "296" to "不染者",
        "306" to "两个词里", "312" to "如隙中窥月", "315" to "无善无恶是心之体",
        "328" to "逆耳之言", "350" to "心外之事",
    )
    private val samples = intactPhrases.keys + setOf("001", "227", "365")
    private val date = LocalDate.of(2026, 12, 13)

    private fun progress(index: Int) = booksReadingProgressText(index, entries.size)

    @Test fun actualResourcesAndSwipeUseDensePageNumbersAtBothEnds() {
        assertEquals(305, entries.size)
        assertEquals(305, entries.map { it.artwork }.distinct().size)
        val keys = entries.map { it.key }
        var current by mutableIntStateOf(0)
        compose.setContent {
            DailySatoriTheme {
                val pager = rememberReadingPager(keys, current, false) { current = it }
                HorizontalPager(pager, Modifier.fillMaxSize().testTag("collection"), key = { keys[it] }) {
                    ReadingCalendarCover(entries[it], progress(it), date, false, emptyList(), {}, {}, {}, {})
                }
            }
        }
        compose.onNodeWithText("每日一悟 1 / 305").assertIsDisplayed()
        compose.onNodeWithTag("collection").performTouchInput { swipeLeft() }
        compose.runOnIdle { assertEquals(1, current); current = entries.lastIndex - 1 }
        compose.onNodeWithText("每日一悟 304 / 305").assertIsDisplayed()
        compose.onNodeWithTag("collection").performTouchInput { swipeLeft() }
        compose.onNodeWithText("每日一悟 305 / 305").assertIsDisplayed()
        compose.runOnIdle { assertEquals("365", entries[current].id) }
        compose.onNodeWithTag("collection").performTouchInput { swipeRight() }
        compose.runOnIdle { assertEquals(303, current) }
    }

    @Test fun coversPreserveWholeManuscriptQuotes() = render(cover = true)
    @Test fun paperPreservesQuoteStoryAndSources() = render(cover = false)
    @Test fun nightPaperPreservesQuoteStoryAndSources() = render(cover = false, dark = true)

    private fun render(cover: Boolean, dark: Boolean = false) {
        val indices = entries.indices.filter { entries[it].id in samples || proofs && !dark && entries[it].id > "216" }
        var current by mutableIntStateOf(indices.first())
        compose.setContent {
            DailySatoriTheme(darkTheme = dark) {
                if (cover) ReadingCalendarCover(entries[current], progress(current), date, false, emptyList(), {}, {}, {}, {})
                else ReadingPaperSheet(entries[current], progress(current), {}, {})
            }
        }
        for (index in indices) {
            compose.runOnIdle { current = index }
            val entry = entries[index]
            val quote = compose.onNode(SemanticsMatcher("complete quote ${entry.id}") { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any {
                    it.text.replace("\n", "") == entry.quote
                } == true
            }, useUnmergedTree = true).assertIsDisplayed()
            intactPhrases[entry.id]?.let { phrase ->
                val layouts = mutableListOf<TextLayoutResult>()
                quote.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                val start = layout.layoutInput.text.text.indexOf(phrase)
                assertTrue(start >= 0, phrase)
                assertEquals(layout.getLineForOffset(start), layout.getLineForOffset(start + phrase.lastIndex), phrase)
                assertEquals(layout.layoutInput.text.text.lines().size, layout.lineCount, entry.id)
            }
            if (cover) compose.onNodeWithText("上滑阅读").assertIsDisplayed()
            else compose.onNodeWithContentDescription("收起阅读").assertIsDisplayed()
            if (proofs) capture(entry.id, if (cover) "cover" else if (dark) "night" else "paper")
            if (!cover && entry.selfTranslated) checkTranslationLabel(entry)
            if (!cover && entry.id in samples) {
                compose.onNodeWithText(entry.storyTitle).performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(entry.storyNote).performScrollTo().assertIsDisplayed()
                val credit = "底本 · ${entry.edition}" + if (entry.selfTranslated) "（自译）" else ""
                compose.onNodeWithText(credit).performScrollTo().assertIsDisplayed()
                if (proofs) capture(entry.id, if (dark) "night-source" else "source")
            }
        }
    }

    private fun checkTranslationLabel(entry: WisdomEntry) {
        val expected = "《${entry.book}·${entry.ref}》 · ${entry.author} · 自译"
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(expected, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals(expected, layout.layoutInput.text.text)
        assertTrue(!layout.hasVisualOverflow, entry.id)
        assertEquals(layout.getLineForOffset(expected.lastIndex - 1), layout.getLineForOffset(expected.lastIndex), entry.id)
    }

    private fun capture(id: String, mode: String) {
        val bitmap = if (mode == "cover") compose.onRoot().captureToImage().asAndroidBitmap()
        else compose.runOnIdle {
            val view = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        val file = File("build/test-screenshots/wisdom", "$id-$mode.png")
        checkNotNull(file.parentFile).mkdirs()
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
