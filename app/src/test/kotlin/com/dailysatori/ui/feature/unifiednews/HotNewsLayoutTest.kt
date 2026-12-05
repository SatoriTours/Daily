package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.component.appbar.LocalAssistantLauncher
import com.dailysatori.ui.theme.AppTypography
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN")
class HotNewsLayoutTest {
    private val driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, org.robolectric.RuntimeEnvironment.getApplication(), null)
    private val controllers = mutableListOf<org.robolectric.android.controller.ActivityController<ComponentActivity>>()

    @Before
    fun prepareTranslations() {
        val i18n = I18nService(SettingRepository(DailySatoriDatabase(driver))).apply {
            loadTranslation(
                "zh",
                """
                news_sources:
                  subscription: RSS 订阅 · 按订阅顺序
                  feed_required: 请在设置 → 内容来源 → 核心平台中配置 RSSHub 订阅地址。
                  all_disabled: 所有热榜来源已关闭
                """.trimIndent(),
            )
        }
        startKoin { modules(module { single { i18n } }) }
    }

    @After
    fun close() {
        controllers.forEach { it.pause().stop().destroy() }
        stopKoin()
        driver.close()
    }

    @Test
    fun singleFeedShowsQuietSourceRankAndHeatWithoutPlatformHeaderOrSeparateRankColumn() {
        val ghItem = HotNewsItem(
            id = "gh-1",
            platform = HotNewsPlatform.GITHUB,
            rank = 1,
            originalTitle = "Claude BugHunter",
            chineseTitle = "Claude BugHunter：漏洞挖掘与红队技能包",
            url = "https://github.com/example/bughunter",
            heat = "1,372",
        )
        val hnItem = HotNewsItem(
            id = "hn-1",
            platform = HotNewsPlatform.HACKER_NEWS,
            rank = 1,
            originalTitle = "Farewell",
            chineseTitle = "告别",
            url = "https://news.ycombinator.com/item?id=1",
            heat = "454",
            comments = 182,
        )
        var opened: HotNewsItem? = null
        val layout = render(height = 1200) {
            HotNewsFeedList(
                boards = listOf(
                    HotNewsBoard(HotNewsPlatform.GITHUB, items = listOf(ghItem)),
                    HotNewsBoard(HotNewsPlatform.HACKER_NEWS, items = listOf(hnItem)),
                ),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = { opened = it },
                onRetry = {},
                onConfigure = {},
            )
        }
        assertTrue(layout.nodes.any { it.text() == "Claude BugHunter：漏洞挖掘与红队技能包" })
        assertTrue(layout.nodes.any { it.text() == "GitHub #1 · 今日新增 1,372 星标" })
        assertTrue(layout.nodes.any { it.text() == "Hacker News #1 · 454 分 · 182 条讨论" })
        assertFalse(layout.nodes.any { it.text() == "今日热门项目" }, "应移除平台小节副标题栏")
        assertFalse(layout.nodes.any { it.text() == "热门文章" }, "应移除平台小节副标题栏")
        assertFalse(layout.nodes.any { it.text() == "01" }, "应移除独立排行列")

        val ghTitle = layout.text("Claude BugHunter：漏洞挖掘与红队技能包")
        val hnTitle = layout.text("告别")
        assertEquals(ghTitle.boundsInRoot.left, hnTitle.boundsInRoot.left, "跨来源标题左边距应统一")
        generateSequence(ghTitle) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(ghItem, opened)
    }

    @Test
    fun defaultFeedTakesTopThreePerPlatformInConfigOrderAndSearchFindsItemsBeyondTopThree() {
        val ghItems = (1..5).map { rank ->
            HotNewsItem("gh-$rank", HotNewsPlatform.GITHUB, rank, "GH $rank", "https://gh/$rank", chineseTitle = "GitHub 第${rank}条")
        }
        val hnItems = (1..4).map { rank ->
            HotNewsItem("hn-$rank", HotNewsPlatform.HACKER_NEWS, rank, "HN $rank", "https://hn/$rank", chineseTitle = "HN 第${rank}条")
        }
        val boards = listOf(
            HotNewsBoard(HotNewsPlatform.GITHUB, items = ghItems),
            HotNewsBoard(HotNewsPlatform.HACKER_NEWS, items = hnItems),
        )

        val defaultFeed = hotNewsFeedEntries(boards, selectedPlatform = null, query = "")
        assertEquals(
            listOf("gh-1", "gh-2", "gh-3", "hn-1", "hn-2", "hn-3"),
            defaultFeed.items.map { it.item.id },
            "默认应依当前平台配置顺序连续取各平台前三",
        )

        val singlePlatformFeed = hotNewsFeedEntries(boards, selectedPlatform = HotNewsPlatform.GITHUB, query = "")
        assertEquals(
            listOf("gh-1", "gh-2", "gh-3", "gh-4", "gh-5"),
            singlePlatformFeed.items.map { it.item.id },
            "选择单一平台时应完整呈现该平台榜单",
        )

        val searchFeed = hotNewsFeedEntries(boards, selectedPlatform = null, query = "第4条")
        assertEquals(
            listOf("gh-4", "hn-4"),
            searchFeed.items.map { it.item.id },
            "搜索应能命中非前三的条目",
        )
    }

    @Test
    fun rssUsesFeedOrderAndXUsesEngagementSampleWithoutPretendingSiteWideRank() {
        val rssItem = HotNewsItem(
            id = "xhs-1",
            platform = HotNewsPlatform.XIAOHONGSHU,
            rank = 1,
            originalTitle = "小红书订阅笔记",
            url = "https://xhs/1",
            fromFeed = true,
        )
        val xItem = HotNewsItem(
            id = "x-1",
            platform = HotNewsPlatform.X,
            rank = 1,
            originalTitle = "X post",
            chineseTitle = "X 趋势帖子",
            url = "https://x.com/1",
            heat = "320",
        )
        val layout = render(height = 1200) {
            HotNewsFeedList(
                boards = listOf(
                    HotNewsBoard(HotNewsPlatform.XIAOHONGSHU, items = listOf(rssItem)),
                    HotNewsBoard(HotNewsPlatform.X, items = listOf(xItem)),
                ),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = {},
                onRetry = {},
                onConfigure = {},
            )
        }
        assertTrue(layout.nodes.any { it.text() == "小红书 · 订阅顺序" })
        assertTrue(layout.nodes.any { it.text() == "X · 互动样本 · 320 次互动" })
        assertFalse(layout.nodes.any { it.text().contains("小红书 #1") })
        assertFalse(layout.nodes.any { it.text().contains("X #1") })
    }

    @Test
    fun untranslatedItemShowsCompactInlineStatusOnMetaRowWithAccessibilityAndFitsNarrowScreen() {
        val pendingItem = HotNewsItem(
            id = "gh-en",
            platform = HotNewsPlatform.GITHUB,
            rank = 1,
            originalTitle = "Open Source Rust Runtime",
            url = "https://github.com/example/rust",
            heat = "1,372",
        )
        val failedItem = HotNewsItem(
            id = "hn-en",
            platform = HotNewsPlatform.HACKER_NEWS,
            rank = 1,
            originalTitle = "Show HN: Local LLM",
            url = "https://news.ycombinator.com/item?id=2",
            heat = "542",
            comments = 233,
        )
        val layout = render(width = 320, height = 1200, fontScale = 1.5f) {
            HotNewsFeedList(
                boards = listOf(
                    HotNewsBoard(HotNewsPlatform.GITHUB, items = listOf(pendingItem), refreshing = true),
                    HotNewsBoard(HotNewsPlatform.HACKER_NEWS, items = listOf(failedItem), refreshing = false),
                ),
                selectedPlatform = null,
                query = "",
                favoriteUrls = setOf(pendingItem.url),
                onOpen = {},
                onRetry = {},
                onConfigure = {},
            )
        }
        assertTrue(layout.nodes.any { it.text() == "Open Source Rust Runtime" })
        assertTrue(layout.nodes.any { it.text() == "Show HN: Local LLM" })
        assertFalse(layout.nodes.any { it.text() == "中文翻译未成功，可重试或打开详情" },
            "每条失败新闻不应再独立占一行重复长提示")
        assertFalse(layout.nodes.any { it.text() == "正在翻译为中文…" },
            "翻译中状态应压进同一行辅助信息，不另占一行")

        val translatingBadge = layout.nodes.single { it.text() == "· 翻译中" }
        val ghMeta = layout.nodes.single { it.text().startsWith("GitHub #1") }
        assertTrue(kotlin.math.abs(translatingBadge.boundsInRoot.center.y - ghMeta.boundsInRoot.center.y) <= 4f,
            "翻译中状态应与来源/排名/热度在同一行")
        assertEquals("正在翻译为中文…", translatingBadge.contentDescription())
        assertTextFits(translatingBadge, maxLines = 1)

        val originalBadge = layout.nodes.single { it.text() == "· 原文" }
        val hnMeta = layout.nodes.single { it.text().startsWith("Hacker News #1") }
        assertTrue(kotlin.math.abs(originalBadge.boundsInRoot.center.y - hnMeta.boundsInRoot.center.y) <= 4f,
            "原文回退状态应与来源/排名/热度在同一行")
        assertEquals("中文翻译未成功，可重试或打开详情", originalBadge.contentDescription())
        assertTextFits(originalBadge, maxLines = 1)
        assertTrue(layout.nodes.any { it.contentDescription() == "已收藏" })
    }

    @Test
    fun allPlatformsFeedEmbedsOneShortActionOnFirstItemMetaRowWithoutStandaloneBanner() {
        val ghItems = listOf(
            HotNewsItem("gh-1", HotNewsPlatform.GITHUB, 1, "Repo One", "https://gh/1", heat = "1372"),
            HotNewsItem("gh-2", HotNewsPlatform.GITHUB, 2, "Repo Two", "https://gh/2", heat = "809"),
        )
        val hnItems = listOf(
            HotNewsItem("hn-1", HotNewsPlatform.HACKER_NEWS, 1, "Story One", "https://hn/1", heat = "454", comments = 182),
            HotNewsItem("hn-2", HotNewsPlatform.HACKER_NEWS, 2, "Story Two", "https://hn/2", heat = "202", comments = 67),
        )
        val toutiaoItems = listOf(
            HotNewsItem("tt-1", HotNewsPlatform.TOUTIAO, 1, "中文热榜新闻", "https://tt/1", chineseTitle = "中文热榜新闻", heat = "1000"),
        )
        val ghBoard = HotNewsBoard(HotNewsPlatform.GITHUB, items = ghItems, error = HotNewsError.AI_NOT_CONFIGURED)
        val hnBoard = HotNewsBoard(HotNewsPlatform.HACKER_NEWS, items = hnItems, error = HotNewsError.FETCH_FAILED)
        val ttBoard = HotNewsBoard(HotNewsPlatform.TOUTIAO, items = toutiaoItems, error = null)

        val retried = mutableListOf<HotNewsPlatform>()
        val opened = mutableListOf<String>()
        val layout = render(width = 320, height = 1800) {
            HotNewsFeedList(
                boards = listOf(ghBoard, hnBoard, ttBoard),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = { opened += it.id },
                onRetry = { retried += it.platform },
                onConfigure = {},
            )
        }

        // No standalone long error banner lines before stories in all-platforms feed.
        assertFalse(layout.nodes.any { it.text().contains("请先配置资料整理用途的 AI") },
            "默认流不应在首条前增加独立长错误说明栏")
        assertFalse(layout.nodes.any { it.text().contains("暂时无法刷新，已保留上次榜单") },
            "默认流不应在首条前增加独立失败提示栏")

        // Exactly one short action per affected source, placed on its first item's meta row.
        val ghActionText = layout.nodes.single { it.text() == "重试翻译" }
        val hnActionText = layout.nodes.single { it.text() == "重试" }
        val ghSourceRank = layout.nodes.single { it.text() == "GitHub #1" }
        val hnSourceRank = layout.nodes.single { it.text() == "Hacker News #1" }
        val ghBadge = layout.nodes.filter { it.text() == "· 原文" }.minBy { it.boundsInRoot.top }
        assertTrue(kotlin.math.abs(ghActionText.boundsInRoot.top - ghSourceRank.boundsInRoot.top) <= 4f,
            "短动作应与首条来源/排名元信息在同一行")
        assertTrue(kotlin.math.abs(ghBadge.boundsInRoot.top - ghSourceRank.boundsInRoot.top) <= 4f,
            "首条原文状态应与来源/排名在同一行")
        assertTrue(ghActionText.boundsInRoot.left > ghBadge.boundsInRoot.right,
            "短动作应靠右且不与元信息重叠")
        assertTrue(kotlin.math.abs(hnActionText.boundsInRoot.top - hnSourceRank.boundsInRoot.top) <= 4f,
            "HN 短动作应与 HN 首条元信息在同一行")
        assertTextFits(ghSourceRank, maxLines = 1)
        assertTextFits(ghBadge, maxLines = 1)
        assertTextFits(ghActionText, maxLines = 1)
        assertTextFits(hnSourceRank, maxLines = 1)
        assertTextFits(hnActionText, maxLines = 1)

        // Verify 48dp touch target and detailed failure reason in accessibility description.
        val ghActionClickable = generateSequence(ghActionText) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertTrue(ghActionClickable.boundsInRoot.height >= 48f && ghActionClickable.boundsInRoot.width >= 48f,
            "短动作必须保留至少 48dp 触控目标")
        assertTrue(ghActionClickable.contentDescription().contains("请先配置资料整理用途的 AI"),
            "准确失败原因应保留在操作无障碍描述中")

        val hnActionClickable = generateSequence(hnActionText) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertTrue(hnActionClickable.boundsInRoot.height >= 48f && hnActionClickable.boundsInRoot.width >= 48f)
        assertTrue(hnActionClickable.contentDescription().contains("暂时无法刷新"))

        // Clicking story must not trigger retry.
        val ghFirst = layout.text("Repo One")
        generateSequence(ghFirst) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(listOf("gh-1"), opened)
        assertTrue(retried.isEmpty(), "点击新闻整行不能误触重试")

        // Clicking each inline action triggers only its own board callback and does not open the story.
        ghActionClickable.config[SemanticsActions.OnClick].action!!.invoke()
        hnActionClickable.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(listOf(HotNewsPlatform.GITHUB, HotNewsPlatform.HACKER_NEWS), retried)
        assertEquals(listOf("gh-1"), opened, "点击短动作不应误触打开新闻")
    }

    @Test
    fun retiredXErrorsOpenFeedSettingsInsteadOfRetrying() {
        for (error in listOf(HotNewsError.X_ACCESS_DENIED, HotNewsError.X_QUOTA_EXCEEDED, HotNewsError.X_RATE_LIMITED)) {
            var configured = 0
            val layout = render {
                HotNewsBoardStatusRow(
                    board = HotNewsBoard(HotNewsPlatform.X, error = error),
                    showPlatformPrefix = false,
                    onRetry = { kotlin.test.fail("Unexpected retry for $error") },
                    onConfigure = { configured++ },
                )
            }
            generateSequence(layout.text("配置来源")) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(1, configured, error.name)
        }
    }

    @Test
    fun searchMatchesStayAboveEmptyFailedBoardsWhilePreservingConfigureAction() {
        val xhsBoard = HotNewsBoard(HotNewsPlatform.XIAOHONGSHU, items = emptyList(), error = HotNewsError.FEED_NOT_CONFIGURED)
        val ghBoard = HotNewsBoard(
            HotNewsPlatform.GITHUB,
            items = listOf(HotNewsItem("gh-4", HotNewsPlatform.GITHUB, 4, "Rust CLI", "https://gh/4", chineseTitle = "Rust 命令行工具")),
        )
        var configured = 0
        val layout = render(height = 1400) {
            HotNewsFeedList(
                boards = listOf(xhsBoard, ghBoard),
                selectedPlatform = null,
                query = "Rust",
                favoriteUrls = emptySet(),
                onOpen = {},
                onRetry = {},
                onConfigure = { configured++ },
            )
        }
        val match = layout.text("Rust 命令行工具")
        val configureAction = layout.text("配置来源")
        assertTrue(match.boundsInRoot.bottom <= configureAction.boundsInRoot.top,
            "搜索时无可见条目的失败来源不应挤开匹配项")
        generateSequence(configureAction) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, configured)
    }

    @Test
    fun emptyBoardKeepsStatusInsideBottomPaddingAndHidesMisleadingUpdateTime() {
        val layout = render(height = 800) {
            HotNewsFeedList(
                boards = listOf(HotNewsBoard(HotNewsPlatform.X, fetchedAt = 1700000000000)),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = {},
                onRetry = {},
                onConfigure = {},
            )
        }
        val empty = layout.text("暂未获取榜单")
        assertTrue(layout.bounds.bottom - empty.boundsInRoot.bottom >= 15f)
        assertFalse(layout.nodes.any { it.text().startsWith("更新于") })
    }

    @Test
    fun configurationActionFlowsBelowLongDescriptionAtLargeFontSize() {
        var configured = 0
        val layout = render(width = 320, fontScale = 1.5f) {
            HotNewsBoardStatusRow(
                board = HotNewsBoard(HotNewsPlatform.XIAOHONGSHU, error = HotNewsError.FEED_NOT_CONFIGURED),
                showPlatformPrefix = false,
                onRetry = {},
                onConfigure = { configured++ },
            )
        }
        val description = layout.text("请在设置 → 内容来源 → 核心平台中配置 RSSHub 订阅地址。")
        val action = layout.text("配置来源")
        assertTrue(action.boundsInRoot.top >= description.boundsInRoot.bottom + 4f,
            "A long configuration message must not compete with the action on one row")
        assertTextFits(description)
        generateSequence(action) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, configured)
    }

    @Test
    fun platformAndRankHaveARealGapInsteadOfAnEmbeddedSpace() {
        val layout = render {
            HotNewsDetailTopBar("Hacker News", 3, true, false, {}, {}, false, true, {})
        }
        val platform = layout.text("Hacker News")
        val rank = layout.nodes.single { it.text().contains("第 3 名") }
        assertTrue(rank.boundsInRoot.left - platform.boundsInRoot.right >= 7f,
            "Platform and rank need layout spacing rather than adjacent text glyphs")
    }

    @Test
    fun readingStatusWrapsWithoutSqueezingTheContentTabs() {
        val layout = render(width = 320, fontScale = 1.5f) {
            HotNewsDetailModeRow(false, {}, {}, HotNewsMetaStatus.READY,
                HotNewsContentLabel.AI_SUMMARY, 12, {})
        }
        val summary = layout.text("摘要")
        val body = layout.text("正文")
        val status = layout.nodes.single { it.text().contains("约 12 分钟") }
        assertTrue(summary.boundsInRoot.right <= body.boundsInRoot.left)
        assertTrue(status.boundsInRoot.top >= body.boundsInRoot.bottom,
            "On a narrow screen with large text, status should flow below the tabs")
        assertTextFits(summary)
        assertTextFits(body)
        assertTextFits(status)
    }

    @Test
    fun singleLineReadingStatusIsVerticallyAlignedWithTabs() {
        val layout = render {
            HotNewsDetailModeRow(false, {}, {}, HotNewsMetaStatus.READY,
                HotNewsContentLabel.AI_SUMMARY, 1, {})
        }
        val tab = layout.text("正文").boundsInRoot
        val status = layout.nodes.single { it.text().contains("约 1 分钟") }.boundsInRoot
        assertTrue(kotlin.math.abs(tab.center.y - status.center.y) <= 3f,
            "A single-line status should align with the tab labels rather than the container top")
    }

    @Test
    fun bottomActionsKeepTheirFullLabelsOnNarrowScreensWithLargeText() {
        val layout = render(width = 320, fontScale = 1.5f) {
            HotNewsDetailBottomBar("https://example.com/story", "https://example.com/discussion", {})
        }
        assertTextFits(layout.text("打开原文"), maxLines = 1)
        assertTextFits(layout.text("查看讨论"), maxLines = 1)
    }

    private fun render(width: Int = 400, height: Int? = null, fontScale: Float = 1f, content: @Composable () -> Unit): Snapshot {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        controllers += controller
        val view = ComposeView(controller.get())
        var bounds = Rect.Zero
        view.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale),
                LocalAssistantLauncher provides {}) {
                MaterialTheme(typography = AppTypography) {
                    Box(Modifier.fillMaxWidth().onGloballyPositioned { bounds = it.boundsInRoot() }) {
                        content()
                    }
                }
            }
        }
        controller.get().setContentView(view)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        val heightSpec = if (height != null) {
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        } else {
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.AT_MOST)
        }
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), heightSpec)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        val root = view.getChildAt(0) as ViewRootForTest
        root.measureAndLayoutForTest()
        fun collect(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::collect)
        val nodes = collect(root.semanticsOwner.unmergedRootSemanticsNode)
        return Snapshot(bounds, nodes)
    }

    private fun assertTextFits(node: SemanticsNode, maxLines: Int = Int.MAX_VALUE) {
        val results = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        assertTrue(results.isNotEmpty())
        assertTrue(node.boundsInRoot.width > 0 && node.boundsInRoot.height > 0)
        assertTrue(results.all { result ->
            val paragraph = result.multiParagraph
            paragraph.lineCount <= maxLines && paragraph.height <= result.size.height + 1f &&
                (0 until paragraph.lineCount).all { line ->
                    paragraph.getLineRight(line) - paragraph.getLineLeft(line) <= result.size.width + 1f
                }
        }, "Text must remain readable: ${node.text()}")
    }

    private data class Snapshot(val bounds: Rect, val nodes: List<SemanticsNode>) {
        fun text(value: String): SemanticsNode = nodes.single { it.text() == value }
    }
}

private fun SemanticsNode.text(): String =
    config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

private fun SemanticsNode.contentDescription(): String =
    config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("").orEmpty()
