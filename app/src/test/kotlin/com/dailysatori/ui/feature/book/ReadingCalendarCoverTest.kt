package com.dailysatori.ui.feature.book

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.dailysatori.R
import com.dailysatori.shared.db.Book_viewpoint
import com.dailysatori.ui.theme.DailySatoriTheme
import java.io.File
import java.time.LocalDate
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
class ReadingCalendarCoverTest {
    @get:Rule val compose = createComposeRule()

    private val proofs = System.getenv("DAILY_READING_COVER_PROOFS") == "1"
    private val date = LocalDate.of(2026, 12, 15)
    private val content = "不落阶级：不是用来标榜清高，而是提醒人放下固定标签。禅宗常用公案让人看见当下的心。"

    private fun hasQuote(text: String) = SemanticsMatcher("quote " + text) { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.replace("\n", "") == text } == true
    }

    private fun reading(
        status: String = "ready", title: String = "不落阶级", body: String = content,
        book: String = "禅宗公案", author: String = "作者",
    ) = LibraryReading(
        Book_viewpoint(3, 8, title, body, "故事", status, "", "", "", 0, 0),
        book, author, R.drawable.reading_lake,
    )

    @Test
    fun readyLibraryCoverShowsSourcedQuoteAndExplanation() {
        val reading = reading()
        val cover = viewpointCoverText(reading.book, reading.quote, reading.content)
        assertEquals("当何所务，即不落阶级？", cover.quote)
        assertTrue(cover.preview.isNotBlank())
        compose.setContent {
            DailySatoriTheme {
                ReadingCalendarCover(reading, "3 / 10", date, false, emptyList(), {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("不落阶级").assertDoesNotExist()
        val title = compose.onNode(hasQuote(cover.quote), useUnmergedTree = true).assertIsDisplayed()
        val body = compose.onNodeWithText(cover.preview, useUnmergedTree = true).assertIsDisplayed()
        val swipeHint = compose.onNodeWithText("上滑阅读", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(title.getUnclippedBoundsInRoot().bottom <= body.getUnclippedBoundsInRoot().top)
        assertTrue(body.getUnclippedBoundsInRoot().bottom <= swipeHint.getUnclippedBoundsInRoot().top)
        val layouts = mutableListOf<TextLayoutResult>()
        body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().lineCount in 1..4)
        capture("cover-preview")
    }

    @Test
    fun generalBookShortConceptShowsExtractedSentenceAndDistinctPreview() {
        val reading = reading(
            title = "尊重节奏", book = "小王子", author = "圣埃克苏佩里",
            body = "尊重别人的节奏，也给自己留下耐心。真正的陪伴，是让彼此在自己的节奏里慢慢成长。",
        )
        val cover = viewpointCoverText(reading.book, reading.quote, reading.content)
        assertEquals("尊重别人的节奏，也给自己留下耐心。", cover.quote)
        assertEquals("真正的陪伴，是让彼此在自己的节奏里慢慢成长。", cover.preview)
        compose.setContent {
            DailySatoriTheme {
                ReadingCalendarCover(reading, "3 / 10", date, false, emptyList(), {}, {}, {}, {})
            }
        }
        val quote = compose.onNode(hasQuote(cover.quote), useUnmergedTree = true).assertIsDisplayed()
        val body = compose.onNodeWithText(cover.preview, useUnmergedTree = true).assertIsDisplayed()
        assertTrue(quote.getUnclippedBoundsInRoot().bottom <= body.getUnclippedBoundsInRoot().top)
        assertTrue(compose.onAllNodesWithText("尊重节奏").fetchSemanticsNodes().isEmpty())
        capture("cover-general-book")
    }

    @Test
    fun longTitleAndLargeFontKeepTextReadableAboveSwipeHint() {
        val longTitle = "真正的自由不是随心所欲而是懂得承担自己每一个选择带来的后果与代价"
        val bodyContent = longTitle + "。自由不是逃避责任，而是在看清代价后仍愿意选择。"
        val reading = reading(title = longTitle, body = bodyContent)
        val cover = viewpointCoverText(reading.book, reading.quote, reading.content)
        assertEquals(longTitle, cover.quote)
        val preview = cover.preview
        assertTrue(preview.isNotBlank())
        lateinit var layoutDensity: Density
        compose.setContent {
            DailySatoriTheme {
                val density = LocalDensity.current
                layoutDensity = density
                CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                    ReadingCalendarCover(reading, "3 / 10", date, false, emptyList(), {}, {}, {}, {})
                }
            }
        }
        val title = compose.onNodeWithText(longTitle, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val titleLayout = layouts.single()
        assertTrue(!titleLayout.hasVisualOverflow, "Long title text overflowed")
        val layoutHeight = with(layoutDensity) { titleLayout.size.height.toDp() }
        val visible = title.getBoundsInRoot()
        val full = title.getUnclippedBoundsInRoot()
        assertTrue(
            visible.run { bottom - top } >= full.run { bottom - top } - 1.dp,
            "Long title clipped: visible=" + visible.run { bottom - top } + ", full=" + full.run { bottom - top },
        )
        assertTrue(
            full.run { bottom - top } >= layoutHeight - 1.dp,
            "Long title viewport shorter than text: bounds=" + full.run { bottom - top } + ", text=" + layoutHeight,
        )
        val swipeHint = compose.onNodeWithText("上滑阅读", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(full.bottom <= swipeHint.getUnclippedBoundsInRoot().top)
        val previewNodes = compose.onAllNodesWithText(preview, useUnmergedTree = true).fetchSemanticsNodes()
        if (previewNodes.isNotEmpty()) {
            val body = compose.onNodeWithText(preview, useUnmergedTree = true).assertIsDisplayed()
            assertTrue(body.getUnclippedBoundsInRoot().top >= full.bottom)
            assertTrue(body.getUnclippedBoundsInRoot().bottom <= swipeHint.getUnclippedBoundsInRoot().top)
        }
        capture("cover-long-large-font")
    }

    private fun capture(name: String) {
        if (!proofs) return
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val file = File("build/test-screenshots/reading-cover/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test
    fun nonReadyLibraryViewpointsDoNotShowPreview() {
        var current by mutableStateOf(reading(status = "generating"))
        compose.setContent {
            DailySatoriTheme {
                ReadingCalendarCover(current, "3 / 10", date, false, emptyList(), {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("正在重新生成这个观点").assertIsDisplayed()
        compose.onNodeWithText("不是用来标榜清高", substring = true).assertDoesNotExist()
        compose.onNodeWithText("当何所务，即不落阶级？").assertDoesNotExist()
        compose.runOnIdle { current = reading(status = "failed") }
        compose.onNodeWithText("重新生成这个观点").assertIsDisplayed()
        compose.onNodeWithText("不是用来标榜清高", substring = true).assertDoesNotExist()
        compose.onNodeWithText("当何所务，即不落阶级？").assertDoesNotExist()
    }

    @Test
    fun expandedCoverKeepsTextAndDisablesCoverOpenGesture() {
        var expanded by mutableStateOf(true)
        var opens by mutableIntStateOf(0)
        val reading = reading()
        compose.setContent {
            DailySatoriTheme {
                ReadingCalendarCover(reading, "3 / 10", date, expanded, emptyList(), {}, { opens++ }, {}, {})
            }
        }
        val cover = viewpointCoverText(reading.book, reading.quote, reading.content)
        compose.onNode(hasQuote(cover.quote)).assertIsDisplayed()
        compose.onNodeWithText(cover.preview).assertIsDisplayed()
        compose.onRoot().performTouchInput { click() }
        compose.runOnIdle { assertEquals(0, opens) }
        compose.runOnIdle { expanded = false }
        compose.onNode(hasQuote(cover.quote)).assertIsDisplayed()
        compose.onNodeWithText("上滑阅读").assertIsDisplayed()
    }
}
