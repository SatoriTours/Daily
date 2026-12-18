package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dailysatori.shared.db.Unified_news_summary
import com.dailysatori.ui.theme.DailySatoriTheme
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class HeadlineUpdateRenderTest {
    @get:Rule val compose = createComposeRule()

    @Test fun updatedMetaShowsTodayAndCrossDayWhileNoticeStaysClickableInBothThemes() {
        val zone = TimeZone.currentSystemDefault()
        val now = LocalDateTime(2026, 12, 18, 14, 0).toInstant(zone).toEpochMilliseconds()
        val today = LocalDateTime(2026, 12, 18, 13, 32).toInstant(zone).toEpochMilliseconds()
        val previous = LocalDateTime(2026, 12, 17, 13, 32).toInstant(zone).toEpochMilliseconds()
        fun summary(stamp: Long, content: String = "有效正文") = Unified_news_summary(
            1, "2026-12-18", "daily", 0, 1, "标题", content, "success", null, null, stamp, stamp, stamp,
        )
        var dark by mutableStateOf(false)
        var clicked = 0
        compose.setContent {
            DailySatoriTheme(darkTheme = dark) {
                Surface {
                    Column {
                        HeadlineUpdatedMeta(summary(today), now)
                        HeadlineUpdatedMeta(summary(previous), now)
                        HeadlineUpdatedMeta(summary(today, content = " "), now)
                        HeadlineUpdatedMeta(summary(today, content = "").copy(generated_at = null, updated_at = 0L), now)
                        HeadlineNewContentButton(onClick = { clicked++ })
                    }
                }
            }
        }
        compose.onNodeWithText("更新于 今天 13:32").assertExists()
        compose.onNodeWithText("更新于 12-17 13:32").assertExists()
        compose.onAllNodesWithText("更新于", substring = true).assertCountEquals(2)
        val notice = compose.onNodeWithText("有新内容 · 查看")
        notice.assertExists()
        notice.performClick()
        compose.runOnIdle { assertEquals(1, clicked) }
        compose.runOnIdle { dark = true }
        compose.waitForIdle()
        notice.assertExists()
        compose.runOnIdle { dark = false }
    }
}
