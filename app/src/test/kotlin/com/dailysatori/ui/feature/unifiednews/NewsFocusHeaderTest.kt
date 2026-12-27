package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.dailysatori.ui.component.appbar.HomeCompactTab
import com.dailysatori.ui.component.appbar.LocalAssistantLauncher
import com.dailysatori.ui.theme.DailySatoriTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class NewsFocusHeaderTest {
    @get:Rule val compose = createComposeRule()

    @Test fun shortAndLongSelectedTabsStayVisibleAndAlignedInLightTheme() = checkHeader(darkTheme = false)

    @Test fun shortAndLongSelectedTabsStayVisibleAndAlignedInDarkTheme() = checkHeader(darkTheme = true)

    private fun checkHeader(darkTheme: Boolean) {
        val labels = listOf("今日要闻", "我的机会", "热榜", "news.waif.space", "x时间轴", "一条在窄屏标题栏需要折行的新闻订阅来源")
        val selected = mutableIntStateOf(0)
        var underlineColor = 0
        compose.setContent {
            DailySatoriTheme(darkTheme = darkTheme) {
                val primary = MaterialTheme.colorScheme.primary.toArgb()
                SideEffect { underlineColor = primary }
                CompositionLocalProvider(LocalAssistantLauncher provides {}) {
                    Box(Modifier.width(320.dp)) {
                        NewsFocusHeader(labels.mapIndexed { index, label -> HomeCompactTab(label) { selected.intValue = index } },
                            selected.intValue, onSearch = {}, onRefresh = {})
                    }
                }
            }
        }
        val more = compose.onNodeWithContentDescription("更多", useUnmergedTree = true)
        val assistant = compose.onNodeWithContentDescription("打开 AI 助手", useUnmergedTree = true)
        var underlineBottom: Int? = null
        for (index in listOf(4, 5, 0)) {
            compose.runOnIdle { selected.intValue = index }
            compose.onNodeWithText(labels[index]).assertIsSelected()
            val text = compose.onNodeWithText(labels[index], useUnmergedTree = true).fetchSemanticsNode()
            val moreBounds = more.fetchSemanticsNode().boundsInRoot
            val assistantBounds = assistant.fetchSemanticsNode().boundsInRoot
            assertTrue(abs(text.boundsInRoot.width - text.size.width) <= 1f, "Label is clipped: ${labels[index]}")
            assertTrue(text.boundsInRoot.right <= moreBounds.left)
            assertTrue(abs(text.boundsInRoot.center.y - moreBounds.center.y) <= 1f)
            assertTrue(abs(text.boundsInRoot.center.y - assistantBounds.center.y) <= 1f)
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            val x = text.boundsInRoot.center.x.toInt()
            val bottom = (bitmap.height - 1 downTo 0).first { y -> bitmap.getPixel(x, y) == underlineColor }
            underlineBottom?.let { assertEquals(it, bottom, "Underline moved for ${labels[index]}") }
            underlineBottom = bottom
            if (index != 0) saveHeaderProof(bitmap, index, darkTheme)
        }
        compose.onNodeWithText(labels[1]).performTouchInput { click(center) }
        compose.onNodeWithText(labels[1]).assertIsSelected()
    }

    private fun saveHeaderProof(bitmap: Bitmap, index: Int, darkTheme: Boolean) {
        if (System.getenv("DAILY_NEWS_TAB_PROOFS") != "1") return
        val directory = File("build/test-screenshots/news-tabs").apply { mkdirs() }
        val file = File(directory, "tab-$index-dark-$darkTheme.png")
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
