package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.shared.db.Unified_news_source
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UnifiedNewsTabSplitTest {
    @Test
    fun opportunitiesTabFollowsHeadlinesBeforeHotlistsAndRemoteSources() {
        val state = UnifiedNewsState(
            remoteSources = listOf(UnifiedNewsRemoteSourceOption(3, "远程新闻")),
            externalFavoriteSources = listOf(UnifiedNewsExternalFavoriteSourceOption(4, "爱马仕")),
        )

        assertEquals(
            listOf(
                UnifiedNewsSourceSelection.Summary,
                UnifiedNewsSourceSelection.Opportunities,
                UnifiedNewsSourceSelection.Hotlists,
                UnifiedNewsSourceSelection.RemoteSource(3, "远程新闻"),
                UnifiedNewsSourceSelection.ExternalFavoriteSource(4, "爱马仕"),
                UnifiedNewsSourceSelection.LocalArticles,
                UnifiedNewsSourceSelection.Favorites,
            ),
            unifiedNewsSourcePages(state),
        )
        assertEquals("news-opportunities", unifiedNewsSourcePageKey(UnifiedNewsSourceSelection.Opportunities))
    }

    @Test
    fun opportunityRefreshRequestOnlyReachesTheSelectedOpportunitiesPage() {
        val state = UnifiedNewsState(
            sourceSelection = UnifiedNewsSourceSelection.Opportunities,
            opportunityRefreshRequestKey = 3,
        )

        assertEquals(3, unifiedNewsSourcePageState(state, UnifiedNewsSourceSelection.Opportunities, 0, 0)
            .opportunityRefreshRequestKey)
        assertEquals(0, unifiedNewsSourcePageState(state, UnifiedNewsSourceSelection.Summary, 0, 0)
            .opportunityRefreshRequestKey)
    }

    @Test
    fun screenRoutesSummaryToHeadlinesAndOpportunitiesToTheOpportunityReadingSurface() {
        val screen = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()

        assertTrue(screen.contains("UnifiedNewsSourceSelection.Summary -> UnifiedNewsHeadlinesContent(pageState, viewModel, onBriefing, onHeadlineTasks)"))
        assertTrue(screen.contains("UnifiedNewsSourceSelection.Opportunities -> UnifiedNewsOpportunitiesContent("))
        assertTrue(screen.contains("R.string.news_focus_opportunities_tab"))
    }

    @Test
    fun headlineReadingSurfaceKeepsFullOverviewAndBriefingEntry() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsHeadlinesContent.kt").readText()

        assertTrue(source.contains("dailyHeadlineDigest("))
        assertTrue(source.contains("headlineOverviewLayout("))
        assertTrue(source.contains("digest.remaining"))
        assertTrue(source.contains("R.string.news_focus_read_briefing"))
        assertTrue(source.contains("R.string.news_focus_view_source"))
        assertTrue(source.contains("R.string.news_focus_choose_source"))
        assertFalse(source.contains("HeadlineOverviewPreviewLength"), "总览不再固定字数切断")
        assertFalse(source.contains("HeadlineBriefingAction"), "总览不再渲染独立简报按钮卡片")
        assertFalse(source.contains("headlineStorySourceMeta(story)"), "新闻行不再渲染独立来源元信息行")
        assertFalse(source.contains("take(3)"), "要闻不再只显示三条")
        assertFalse(source.contains(".take("), "要闻不再截断生成内容")
        assertFalse(Regex("Text\\(\\s*paragraph,[^)]*maxLines").containsMatchIn(source), "正文段落不限制行数")
    }

    @Test
    fun opportunityDirectoryUsesQuietIndexAndConciseSummaryWithoutReportClutter() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsOpportunitiesContent.kt").readText()

        assertTrue(source.contains("opportunityIndexTitle(item)"))
        assertTrue(source.contains("opportunityIndexSummary(item)"))
        assertFalse(source.contains("R.string.news_focus_opportunities_intro"), "不再渲染独立 intro 页头")
        assertFalse(source.contains("R.string.news_focus_opportunity_point"), "不再渲染机会色块标题")
        assertFalse(source.contains("R.string.news_focus_why_watch"), "不再渲染推荐理由区块")
        assertFalse(source.contains("R.string.news_focus_news_basis"), "列表页不再渲染逐条新闻依据链接")
        assertFalse(source.contains("HorizontalDivider"), "点子目录不再添加逐条分割线")
    }

    @Test
    fun opportunityIndexUsesPreviewTitleAndPurposeWithLegacyFallbackAndNeverArticleTitle() {
        val withPreview = newsOpportunityWith(
            relevance = "独立开发者：需要在设备之间临时传文字。\n推断：现有步骤多。",
            fact = "Text Dropbox 通过浏览器同步纯文本。",
            preview = OpportunityPreviewFixture("临时文本中转", "值得尝试", "无需安装的临时中转"),
        )
        assertEquals("临时文本中转", opportunityIndexTitle(withPreview))
        assertEquals("无需安装的临时中转", opportunityIndexSummary(withPreview))

        val legacy = newsOpportunityWith(
            relevance = "独立开发者：需要跨设备传文字；推断：现有步骤过多。",
            fact = "客观新闻事实。",
            preview = null,
        )
        assertEquals("机会标题", opportunityIndexTitle(legacy))
        assertEquals("独立开发者：需要跨设备传文字", opportunityIndexSummary(legacy))
        assertFalse(opportunityIndexTitle(legacy).contains(legacy.article.title))
        assertFalse(opportunityIndexSummary(legacy).contains(legacy.fact))
    }

    private fun newsOpportunityWith(
        relevance: String,
        fact: String,
        preview: com.dailysatori.service.opportunity.OpportunityPreview?,
    ) = com.dailysatori.service.opportunity.NewsOpportunity(
        id = "1",
        article = com.dailysatori.service.opportunity.ReadNewsArticle(
            key = "k", title = "新闻标题", content = "正文", source = "来源", readAt = 1, localArticleId = null,
        ),
        title = "机会标题",
        category = "分类",
        fact = fact,
        relevance = relevance,
        action = "不应展示的验证步骤",
        caveat = "不应展示的验证提示",
        quote = "",
        createdAt = 1,
        preview = preview,
    )
}

private typealias OpportunityPreviewFixture = com.dailysatori.service.opportunity.OpportunityPreview
