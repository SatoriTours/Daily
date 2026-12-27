package com.dailysatori.ui.feature.article

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import com.dailysatori.ui.theme.DailySatoriTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class ArticleProcessingRenderTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun stageAndReadingStayVisibleAtLargeFontInBothThemes() {
        var dark by mutableStateOf(false)
        var status by mutableStateOf("webContentFetched")
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.6f)) {
                DailySatoriTheme(darkTheme = dark) {
                    Surface {
                        Column {
                            ArticleProcessingStepper(status, null)
                            Text("AChep/keyguard-app")
                        }
                    }
                }
            }
        }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night }
            val stage = compose.onNodeWithText("正在更新 · 提取正文", useUnmergedTree = true).assertIsDisplayed()
            val count = compose.onNodeWithText("2/7", useUnmergedTree = true).assertIsDisplayed()
            val title = compose.onNodeWithText("AChep/keyguard-app").assertIsDisplayed()
            check(stage.fetchSemanticsNode().boundsInRoot.right <= count.fetchSemanticsNode().boundsInRoot.left)
            check(count.fetchSemanticsNode().boundsInRoot.bottom < title.fetchSemanticsNode().boundsInRoot.top)
        }
        compose.runOnIdle { status = "retrying" }
        compose.onNodeWithText("正在更新 · 等待自动重试", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("1/7", useUnmergedTree = true).assertDoesNotExist()
    }
}
