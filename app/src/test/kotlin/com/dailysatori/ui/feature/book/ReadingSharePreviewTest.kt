package com.dailysatori.ui.feature.book

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToString
import com.dailysatori.R
import com.dailysatori.shared.db.Book_viewpoint
import com.dailysatori.ui.theme.DailySatoriTheme
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class ReadingSharePreviewTest {
    @get:Rule val compose = createComposeRule()

    private fun reading(artwork: Int = R.drawable.reading_lake) = LibraryReading(
        Book_viewpoint(3, 8, "不落阶级", "不落阶级：不是用来标榜清高，而是提醒人放下固定标签。", "故事", "ready", "", "", "", 0, 0),
        "禅宗公案", "作者", artwork,
    )

    @Test
    fun previewDefaultsToDateToggleAndCloses() {
        var closed = 0
        compose.setContent {
            DailySatoriTheme {
                ReadingSharePreviewDialog(
                    reading = reading(), date = LocalDate.of(2026, 12, 31),
                    sourceIndex = DailyWisdomQuoteIndex.Empty, onClose = { closed++ },
                )
            }
        }
        awaitUi("preview image") {
            compose.onAllNodesWithContentDescription("读书日签预览").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("读书日签预览").assertIsDisplayed()
        compose.onNodeWithText("显示日期").assertIsOn()
        compose.onNodeWithText("保存到相册").assertIsEnabled()
        compose.onNodeWithText("分享").assertIsEnabled()
        compose.onNodeWithText("显示日期").performClick()
        compose.onNodeWithText("显示日期").assertIsOff()
        awaitUi("preview image after date toggle") {
            compose.onAllNodesWithContentDescription("读书日签预览").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("关闭预览").performClick()
        compose.runOnIdle { assertEquals(1, closed) }
    }

    @Test
    fun failedRenderShowsErrorAndDisablesSaveAndShare() {
        compose.setContent {
            DailySatoriTheme {
                ReadingSharePreviewDialog(
                    reading = reading(artwork = 0), date = LocalDate.of(2026, 12, 31),
                    sourceIndex = DailyWisdomQuoteIndex.Empty, onClose = {},
                )
            }
        }
        awaitUi("preview failure message") {
            compose.onAllNodesWithText("无法生成日签，请重试").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("保存到相册").assertIsNotEnabled()
        compose.onNodeWithText("分享").assertIsNotEnabled()
    }

    private fun awaitUi(message: String, condition: () -> Boolean) {
        try {
            compose.waitUntil(15_000) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                compose.mainClock.advanceTimeByFrame()
                condition()
            }
        } catch (e: Throwable) {
            val roots = compose.onAllNodes(isRoot())
            val trees = (0 until roots.fetchSemanticsNodes().size).joinToString("\n") { roots[it].printToString() }
            assertTrue(false, "Timed out waiting for " + message + "\n" + trees)
        }
    }
}
