package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import com.dailysatori.ui.theme.Spacing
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

    @Test fun updateLinkFollowsTheOverviewAndOpensTheDisplayedVersionOnly() {
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        val overview = "开源社区发布了新版离线阅读工具。文章可以在不同设备上接续阅读，用户还可以将批注和原文一起导出。"
        val entry = Unified_news_summary(23, "2026-12-26", "daily", 0, 1, "要闻", overview,
            "success", null, null, now, now, now)
        val story = DailyHeadlineStory("离线阅读工具新增批注导出功能", null, null,
            paragraphs = listOf("新版支持按日期整理批注，也能单独保存引用段落。"))
        var dark by mutableStateOf(false)
        var opened: Pair<Long, Long>? = null
        compose.setContent {
            DailySatoriTheme(darkTheme = dark) {
                Surface {
                    Column(Modifier.padding(horizontal = Spacing.m)) {
                        HeadlineDigestBody(entry, DailyHeadlineDigest(listOf(overview), listOf(story)),
                            query = "", onBriefing = { error("Wrong target") }, onSourceClick = {},
                            onCitationClick = {}, onHeadlineTasks = { id, stamp -> opened = id to stamp })
                    }
                }
            }
        }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night }
            val link = compose.onNodeWithText(" 更新", substring = true)
            val bounds = link.fetchSemanticsNode().boundsInRoot
            val lead = compose.onNodeWithText("开源社区", substring = true).fetchSemanticsNode().boundsInRoot
            val next = compose.onNodeWithText("离线阅读工具新增", substring = true).fetchSemanticsNode().boundsInRoot
            check(lead.bottom <= bounds.top && bounds.bottom <= next.top && bounds.left >= lead.center.x)
            link.performClick()
            compose.runOnIdle { assertEquals(23L to now, opened); opened = null }
            if (System.getenv("DAILY_HEADLINE_PROOFS") == "1") {
                val file = java.io.File("build/test-screenshots/headline/overview-$night.png")
                file.parentFile?.mkdirs()
                val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                file.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
            }
        }
    }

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
        var opened: Pair<Long, Long>? = null
        compose.setContent {
            DailySatoriTheme(darkTheme = dark) {
                Surface {
                    Column {
                        HeadlineUpdatedMeta(summary(today), now) { id, stamp -> opened = id to stamp }
                        HeadlineUpdatedMeta(summary(previous), now)
                        HeadlineUpdatedMeta(summary(today, content = " "), now)
                        HeadlineUpdatedMeta(summary(today, content = "").copy(generated_at = null, updated_at = 0L), now)
                        HeadlineNewContentButton(onClick = { clicked++ })
                    }
                }
            }
        }
        compose.onNodeWithText("13:32 更新").performClick()
        compose.runOnIdle { assertEquals(1L to today, opened) }
        compose.onNodeWithText("12-17 13:32 更新").assertExists()
        compose.onAllNodesWithText("更新", substring = true).assertCountEquals(2)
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
