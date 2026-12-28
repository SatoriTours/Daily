package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
import com.dailysatori.core.task.ArticlePostProcessingScheduler
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.*
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.remotenews.RemoteArticleFavoriteService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.component.appbar.LocalAssistantLauncher
import com.dailysatori.ui.feature.settings.contentsources.ContentSourcesSettingsScreen
import com.dailysatori.ui.feature.settings.contentsources.ContentSourcesSettingsViewModel
import com.dailysatori.ui.theme.AppTypography
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.context.GlobalContext
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN")
class HotNewsLayoutTest {
    private val driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, org.robolectric.RuntimeEnvironment.getApplication(), null)
    private val db = DailySatoriDatabase(driver)
    private val models = mutableListOf<ViewModel>()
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
        models.forEach { it.viewModelScope.cancel() }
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
                onManage = {},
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
                onManage = {},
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
                onManage = {},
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
    fun allPlatformsFeedReportsFailuresOnceAboveStoriesWithoutPerItemActions() {
        val ghItems = listOf(
            HotNewsItem("gh-1", HotNewsPlatform.GITHUB, 1, "Repo One", "https://gh/1", heat = "1372"),
            HotNewsItem("gh-2", HotNewsPlatform.GITHUB, 2, "Repo Two", "https://gh/2", heat = "809"),
        )
        val hnItems = listOf(
            HotNewsItem("hn-1", HotNewsPlatform.HACKER_NEWS, 1, "Story One", "https://hn/1", heat = "454", comments = 182),
        )
        val ttItems = listOf(
            HotNewsItem("tt-1", HotNewsPlatform.TOUTIAO, 1, "中文热榜新闻", "https://tt/1", chineseTitle = "中文热榜新闻", heat = "1000"),
        )
        val boards = listOf(
            HotNewsBoard(HotNewsPlatform.GITHUB, items = ghItems, error = HotNewsError.AI_NOT_CONFIGURED),
            HotNewsBoard(HotNewsPlatform.HACKER_NEWS, items = hnItems, error = HotNewsError.FETCH_FAILED),
            HotNewsBoard(HotNewsPlatform.TOUTIAO, items = ttItems),
        )

        val managed = mutableListOf<HotNewsPlatform?>()
        val opened = mutableListOf<String>()
        val layout = render(width = 320, height = 1800) {
            HotNewsFeedList(
                boards = boards,
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = { opened += it.id },
                onManage = { managed += it },
            )
        }

        // The cached stories stay readable; nothing on a story row offers configure or retry.
        assertFalse(layout.nodes.any { it.text() == "重试" || it.text() == "重试翻译" || it.text() == "配置" },
            "文章行不应再有配置或重试动作")
        val notice = layout.nodes.single { it.text().startsWith("Hacker News · ") }
        val firstStory = layout.text("Repo One")
        assertTrue(notice.boundsInRoot.bottom <= firstStory.boundsInRoot.top,
            "榜单刷新失败提示应在列表顶部")
        assertEquals(1, layout.nodes.count { it.text().contains("暂时无法刷新") })

        val manage = layout.text("平台设置")
        val manageClickable = generateSequence(manage) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertTrue(manageClickable.boundsInRoot.height >= 48f && manageClickable.boundsInRoot.width >= 48f,
            "管理入口必须保留至少 48dp 触控目标")
        manageClickable.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(listOf<HotNewsPlatform?>(HotNewsPlatform.HACKER_NEWS), managed)

        // Opening a story still works and never triggers management.
        generateSequence(firstStory) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(listOf("gh-1"), opened)
        assertEquals(1, managed.size)
    }

    @Test
    fun oneFailedPlatformOpensThatPlatformEvenInTheAggregateFeed() {
        val errors = listOf(
            HotNewsError.X_ACCESS_DENIED,
            HotNewsError.X_QUOTA_EXCEEDED,
            HotNewsError.X_RATE_LIMITED,
            HotNewsError.FEED_NOT_CONFIGURED,
            HotNewsError.FETCH_FAILED,
            HotNewsError.AI_NOT_CONFIGURED,
        )
        for (error in errors) {
            var managed: HotNewsPlatform? = null
            val layout = render {
                HotNewsFailureNotice(
                    failedBoards = listOf(HotNewsBoard(HotNewsPlatform.X, error = error)),
                    onManage = { managed = it },
                )
            }
            generateSequence(layout.text("平台设置")) { it.parent }
                .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(HotNewsPlatform.X, managed, error.name)
        }
    }

    @Test
    fun searchMatchesStayBelowTheSingleFailureNotice() {
        val xhsBoard = HotNewsBoard(HotNewsPlatform.XIAOHONGSHU, items = emptyList(), error = HotNewsError.FEED_NOT_CONFIGURED)
        val ghBoard = HotNewsBoard(
            HotNewsPlatform.GITHUB,
            items = listOf(HotNewsItem("gh-4", HotNewsPlatform.GITHUB, 4, "Rust CLI", "https://gh/4", chineseTitle = "Rust 命令行工具")),
        )
        var managed: HotNewsPlatform? = null
        val layout = render(height = 1400) {
            HotNewsFeedList(
                boards = listOf(xhsBoard, ghBoard),
                selectedPlatform = null,
                query = "Rust",
                favoriteUrls = emptySet(),
                onOpen = {},
                onManage = { managed = it },
            )
        }
        val match = layout.text("Rust 命令行工具")
        val notice = layout.nodes.single { it.text().startsWith("小红书 · ") }
        assertTrue(notice.boundsInRoot.bottom <= match.boundsInRoot.top,
            "失败提示应在匹配项之上，且只有一条")
        generateSequence(layout.text("平台设置")) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(HotNewsPlatform.XIAOHONGSHU, managed,
            "聚合视图中只有一个平台失败时应直达该平台")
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
                onManage = {},
            )
        }
        val empty = layout.text("暂未获取榜单")
        assertTrue(layout.bounds.bottom - empty.boundsInRoot.bottom >= 15f)
        assertFalse(layout.nodes.any { it.text().startsWith("更新于") })
    }

    @Test
    fun singlePlatformNoticeStaysReadableAtLargeFontSize() {
        var managed: HotNewsPlatform? = null
        val layout = render(width = 320, fontScale = 1.5f) {
            HotNewsFailureNotice(
                failedBoards = listOf(HotNewsBoard(HotNewsPlatform.XIAOHONGSHU, error = HotNewsError.FEED_NOT_CONFIGURED)),
                onManage = { managed = it },
            )
        }
        val description = layout.nodes.single { it.text().startsWith("小红书 · ") }
        assertTextFits(description, maxLines = 2)
        generateSequence(layout.text("平台设置")) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(HotNewsPlatform.XIAOHONGSHU, managed)
    }

    @Test
    fun multipleFailuresOnlyClaimACachedListWhenSomeBoardReallyKeptItems() {
        var managed: HotNewsPlatform? = null
        val withCache = render(height = 1200) {
            HotNewsFeedList(
                boards = listOf(
                    HotNewsBoard(
                        HotNewsPlatform.GITHUB,
                        items = listOf(HotNewsItem("gh-1", HotNewsPlatform.GITHUB, 1, "Cached", "https://gh/1")),
                        error = HotNewsError.FETCH_FAILED,
                    ),
                    HotNewsBoard(HotNewsPlatform.HACKER_NEWS, error = HotNewsError.FETCH_FAILED),
                ),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = {},
                onManage = { managed = it },
            )
        }
        withCache.text("2 个平台更新失败，已保留上次榜单")
        generateSequence(withCache.text("管理热榜")) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertNull(managed, "多个失败应打开热榜管理")

        val withoutCache = render(height = 1200) {
            HotNewsFeedList(
                boards = listOf(
                    HotNewsBoard(HotNewsPlatform.GITHUB, error = HotNewsError.FETCH_FAILED),
                    HotNewsBoard(HotNewsPlatform.HACKER_NEWS, error = HotNewsError.FETCH_FAILED),
                ),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = {},
                onManage = {},
            )
        }
        assertFalse(withoutCache.nodes.any { it.text().contains("已保留上次榜单") },
            "没有任何缓存时不能声称保留了上次榜单")
        withoutCache.text("2 个平台更新失败")
    }

    @Test
    fun anEmptyAggregatePageShowsOnePrimaryEntryInsteadOfRepeatingTheNotice() {
        var managed: HotNewsPlatform? = null
        val layout = render(height = 900) {
            HotNewsFeedList(
                boards = listOf(
                    HotNewsBoard(HotNewsPlatform.GITHUB, error = HotNewsError.FETCH_FAILED),
                    HotNewsBoard(HotNewsPlatform.HACKER_NEWS, error = HotNewsError.FETCH_FAILED),
                ),
                selectedPlatform = null,
                query = "",
                favoriteUrls = emptySet(),
                onOpen = {},
                onManage = { managed = it },
            )
        }
        assertEquals(1, layout.nodes.count { it.text() == "管理热榜" },
            "空态只能有一个管理入口，不能与顶部提示重复")
        val entry = layout.text("管理热榜")
        generateSequence(entry) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertNull(managed)
    }

    @Test
    fun returningToTheSameRankingEntryKeepsTheChoiceButANewModelOpensTheRanking() = runBlocking {
        withMockHotNews { service, _, _ ->
            val key = HotNewsPlatform.HACKER_NEWS.key
            val model = newsModel(service)
            model.openInitialHotNewsRanking(key)
            withTimeout(5_000) { model.state.first { it.selectedHotNewsPlatform == HotNewsPlatform.HACKER_NEWS } }

            model.selectHotNewsPlatform(null)
            model.search("保留搜索")
            model.openInitialHotNewsRanking(key)
            assertNull(model.state.value.selectedHotNewsPlatform)
            assertNull(model.state.value.pendingHotNewsPlatform)
            assertEquals("保留搜索", model.state.value.searchQuery)

            val restored = newsModel(service)
            assertEquals(UnifiedNewsSourceSelection.Summary, restored.state.value.sourceSelection)
            restored.openInitialHotNewsRanking(key)
            val selected = withTimeout(5_000) {
                restored.state.first { it.selectedHotNewsPlatform == HotNewsPlatform.HACKER_NEWS }
            }
            assertEquals(UnifiedNewsSourceSelection.Hotlists, selected.sourceSelection)
        }
    }

    @Test
    fun allDisabledManagementEntryCanEnableTheSourceInPlace() = runBlocking {
        withMockHotNews(enabled = false) { service, client, requests ->
            val model = newsModel(service)
            model.selectHotNewsSource()
            var openManagement = 0
            val disabled = render(height = 800) {
                HotNewsContent(model.state.value, model, isActive = false, onOpenSourceSettings = {
                    assertNull(it)
                    openManagement++
                })
            }
            disabled.text("所有热榜来源已关闭")
            disabled.text("管理热榜").click()
            assertEquals(1, openManagement)
            assertEquals(0, requests.get())

            GlobalContext.get().get<I18nService>().loadTranslationBundle("zh", File("src/main/assets/i18n/zh.txt").readText())
            val settingsModel = contentSourcesModel(service, client)
            val management = render(height = 800) {
                ContentSourcesSettingsScreen(onBack = {}, hotlistsFirst = true, viewModel = settingsModel)
            }
            management.text("热榜")
            management.nodes.single { it.contentDescription() == HotNewsPlatform.HACKER_NEWS.hotListTitle }.click()
            withTimeout(5_000) {
                model.state.first { it.hotNewsBoards.any { board -> board.platform == HotNewsPlatform.HACKER_NEWS } }
            }
            assertTrue(service.preferences.value.source(HotNewsPlatform.HACKER_NEWS).enabled)
            model.refreshHotNews()
            val reopened = withTimeout(5_000) {
                model.state.first { it.hotNewsBoards.any { board -> board.items.isNotEmpty() } }
            }
            render(height = 800) { HotNewsContent(reopened, model, isActive = false) }.text("恢复后的榜单")
        }
    }

    @Test
    fun aNetworkFailureCanRetryInPlaceAndShowTheRecoveredRanking() = runBlocking {
        withMockHotNews(failFirstFetch = true) { service, _, requests ->
            val model = newsModel(service)
            model.openInitialHotNewsRanking(HotNewsPlatform.HACKER_NEWS.key)
            val failed = withTimeout(5_000) {
                model.state.first { state ->
                    state.selectedHotNewsPlatform == HotNewsPlatform.HACKER_NEWS &&
                        state.hotNewsBoards.any { it.error == HotNewsError.FETCH_FAILED && !it.refreshing }
                }
            }
            var managementOpened = false
            val failurePage = render(height = 800) {
                HotNewsContent(failed, model, isActive = false, onOpenSourceSettings = { managementOpened = true })
            }
            failurePage.text("Hacker News · 暂未获取榜单，请检查网络或来源")
            failurePage.text("重试").click()
            val recovered = withTimeout(5_000) {
                model.state.first { state ->
                    state.hotNewsBoards.any { it.items.isNotEmpty() && !it.refreshing }
                }
            }
            assertFalse(managementOpened)
            assertEquals(2, requests.get())
            assertEquals(HotNewsPlatform.HACKER_NEWS, recovered.selectedHotNewsPlatform)
            assertNull(recovered.hotNewsBoards.single().error)
            val recoveredPage = render(height = 800) { HotNewsContent(recovered, model, isActive = false) }
            recoveredPage.text("恢复后的榜单")
            assertFalse(recoveredPage.nodes.any { it.text() == "重试" })
        }
    }

    private suspend fun withMockHotNews(
        enabled: Boolean = true,
        failFirstFetch: Boolean = false,
        block: suspend (HotNewsService, HotNewsClient, AtomicInteger) -> Unit,
    ) {
        val requests = AtomicInteger()
        HttpClient(MockEngine {
            val firstFetch = requests.incrementAndGet() == 1
            if (firstFetch && failFirstFetch) respond("", HttpStatusCode.ServiceUnavailable)
            else respond("""<rss version="2.0"><channel><item><title>恢复后的榜单</title>
                <link>https://feed.example/story</link></item></channel></rss>""")
        }).use { http ->
            val client = HotNewsClient(http)
            val settings = SettingRepository(db).apply { upsert("hot_news.sources.v1", "{}") }
            val service = HotNewsService(client, HotNewsStore(settings), { error("Chinese RSS needs no AI") })
            service.configure(HotNewsPlatform.HACKER_NEWS, enabled, "https://feed.example/hn.rss")
            block(service, client, requests)
        }
    }

    private fun newsModel(service: HotNewsService): UnifiedNewsViewModel {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val articles = ArticleRepository(db)
        val tasks = AsyncTaskRepository(db)
        return UnifiedNewsViewModel(
            summaryRepo = UnifiedNewsSummaryRepository(db),
            settingRepo = SettingRepository(db),
            asyncTaskRepo = tasks,
            asyncTaskScheduler = AsyncTaskScheduler(context),
            remoteNewsService = lazy { error("No remote news in a hot-list test") },
            remoteNewsSourceRepo = RemoteNewsSourceRepository(db),
            externalFavoriteSourceRepo = ExternalFavoriteSourceRepository(db),
            articleRepo = articles,
            remoteArticleSyncRepo = RemoteArticleSyncRepository(db),
            remoteArticleSyncService = lazy { error("No remote sync in a hot-list test") },
            remoteArticleFavoriteService = RemoteArticleFavoriteService(articles),
            postProcessingScheduler = ArticlePostProcessingScheduler(context, tasks),
            hotNews = lazyOf(service),
            webpageParser = lazy { error("No detail load in a hot-list test") },
            newsArticleQueue = lazy { error("No article queue in a hot-list test") },
        ).also { models += it }
    }

    private fun contentSourcesModel(service: HotNewsService, client: HotNewsClient): ContentSourcesSettingsViewModel {
        val favorites = ExternalFavoriteSourceRepository(db)
        val news = RemoteNewsSourceRepository(db)
        val links = ContentSourceLinkRepository(db)
        return ContentSourcesSettingsViewModel(
            favoriteSourceRepo = favorites,
            favoriteItemRepo = ExternalFavoriteItemRepository(db),
            remoteNewsSourceRepo = news,
            remoteArticleRepo = RemoteArticleSyncRepository(db),
            linkRepo = links,
            linkService = ContentSourceLinkService(links),
            removalService = ContentSourceRemovalService(db, favorites, news, links),
            historyRepo = RemoteFeedHistoryRepository(db),
            hotNewsService = service,
            hotNewsClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        ).also { models += it }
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

private fun SemanticsNode.click() {
    val action = generateSequence(this) { it.parent }.firstNotNullOf { it.config.getOrNull(SemanticsActions.OnClick) }
    assertTrue(action.action!!.invoke())
}
