package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.dailysatori.service.hotnews.HotNewsBoard
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.opportunity.NewsOpportunity
import com.dailysatori.service.opportunity.OpportunityPreview
import com.dailysatori.service.opportunity.ReadNewsArticle
import com.dailysatori.ui.theme.DailySatoriTheme
import com.dailysatori.ui.theme.Spacing
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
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
class OpportunityReadingItemRenderTest {
    private val controllers = mutableListOf<org.robolectric.android.controller.ActivityController<ComponentActivity>>()

    @After
    fun close() {
        controllers.forEach { it.pause().stop().destroy() }
    }

    @Test
    fun opportunityIndexRowShowsQuietIndexPreviewTitleAndConciseSummaryWithoutReportClutter() {
        var opened = 0
        val item = opportunity()
        val nodes = render {
            OpportunityReadingItem(item = item, index = 1, onOpen = { opened++ })
        }

        assertTrue(nodes.any { it.text() == "01" }, "应显示安静的两位序号")
        assertTrue(nodes.any { it.text() == "临时文本中转" }, "应优先显示点子 preview 短标题")
        assertTrue(nodes.any { it.text() == "无需安装的临时中转" }, "应显示简洁用途简介")
        assertFalse(nodes.any { it.text() == "机会点是什么" }, "点子目录不应再显示机会色块标题")
        assertFalse(nodes.any { it.text() == "为什么值得关注" }, "点子目录不应显示推荐理由区块")
        assertFalse(nodes.any { it.text() == "新闻里的信号" }, "点子目录不应显示新闻事实区块")
        assertFalse(nodes.any { it.text() == item.category }, "点子目录不应显示每条分类标签")
        assertFalse(nodes.any { it.text().contains(item.article.title) }, "点子目录不应显示新闻链接或把新闻标题冒充点子")
        assertFalse(nodes.any { it.text() == "收为点子" }, "点子目录不应显示逐条收录按钮")
        assertFalse(nodes.any { it.text() == "与我无关" }, "点子目录不应显示逐条忽略按钮")

        val titleNode = nodes.single { it.text() == "临时文本中转" }
        val openRegion = generateSequence(titleNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
        openRegion.config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, opened)
    }

    @Test
    fun legacyItemWithoutPreviewFallsBackToOpportunityTitleAndNeedWithoutUsingArticleTitle() {
        val item = opportunity().copy(
            relevance = "独立开发者：需要在设备之间临时传文字。",
            preview = null,
        )
        val nodes = render {
            OpportunityReadingItem(item = item, index = 2, onOpen = {})
        }

        assertTrue(nodes.any { it.text() == "02" })
        assertTrue(nodes.any { it.text() == item.title }, "旧数据无 preview 时应回退到点子标题")
        assertTrue(nodes.any { it.text() == "独立开发者：需要在设备之间临时传文字。" }, "旧数据应回退到既有用途描述")
        assertFalse(nodes.any { it.text().contains(item.article.title) }, "不能把新闻标题冒充点子")
        assertFalse(nodes.any { it.text() == "为什么值得关注" })
        assertFalse(nodes.any { it.text() == item.fact })
    }

    @Test
    fun opportunityStatusRowHidesWhenIdleAndExposesCompactActionsWhenBusyOrFailed() {
        val idleNodes = render {
            OpportunityStatusRow(progress = null, error = null, onRetry = {}, onCancel = {}, onDismiss = {})
        }
        assertTrue(idleNodes.none { it.text().isNotBlank() }, "空闲时不应占独立页头")

        var retried = 0
        var canceled = 0
        var dismissed = 0
        val activeNodes = render {
            OpportunityStatusRow(
                progress = "正在寻找机会…",
                error = "连接中断",
                onRetry = { retried++ },
                onCancel = { canceled++ },
                onDismiss = { dismissed++ },
            )
        }
        assertTrue(activeNodes.any { it.text() == "正在寻找机会…" })
        assertTrue(activeNodes.any { it.text() == "连接中断" })

        val retryNode = activeNodes.single { it.text() == "继续更新" }
        generateSequence(retryNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, retried)

        val cancelNode = activeNodes.single { it.contentDescription() == "取消" }
        generateSequence(cancelNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, canceled)

        val dismissNode = activeNodes.single { it.contentDescription() == "关闭" }
        generateSequence(dismissNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, dismissed)
    }

    @Test
    fun searchMatchesPreviewAndLegacyFieldsAndTopBarMenuActionsStayScopedToEachTab() {
        val item = opportunity()
        assertTrue(item.matchesOpportunityQuery("临时文本中转"))
        assertTrue(item.matchesOpportunityQuery("无需安装"))
        assertTrue(item.matchesOpportunityQuery("Text Dropbox"))

        var openedManagement = 0
        var openedHotListManagement = 0
        var selectedPlatform: HotNewsPlatform? = HotNewsPlatform.GITHUB
        val state = UnifiedNewsState(
            hotNewsBoards = listOf(
                HotNewsBoard(HotNewsPlatform.GITHUB),
                HotNewsBoard(HotNewsPlatform.HACKER_NEWS),
            ),
            selectedHotNewsPlatform = HotNewsPlatform.GITHUB,
        )
        var oppActions = emptyList<com.dailysatori.ui.component.appbar.PageAction>()
        var hotActions = emptyList<com.dailysatori.ui.component.appbar.PageAction>()
        var summaryActions = emptyList<com.dailysatori.ui.component.appbar.PageAction>()
        render {
            oppActions = unifiedNewsTabMenuActions(
                activeSelection = UnifiedNewsSourceSelection.Opportunities,
                state = state,
                onOpportunities = { openedManagement++ },
                onSelectHotNewsPlatform = { selectedPlatform = it },
            )
            hotActions = unifiedNewsTabMenuActions(
                activeSelection = UnifiedNewsSourceSelection.Hotlists,
                state = state,
                onOpportunities = { openedManagement++ },
                onSelectHotNewsPlatform = { selectedPlatform = it },
                onManageHotNews = { openedHotListManagement++ },
            )
            summaryActions = unifiedNewsTabMenuActions(
                activeSelection = UnifiedNewsSourceSelection.Summary,
                state = state,
                onOpportunities = { openedManagement++ },
                onSelectHotNewsPlatform = { selectedPlatform = it },
            )
        }
        assertEquals(listOf("产品机会"), oppActions.map { it.label })
        oppActions.single().perform()
        assertEquals(1, openedManagement)

        assertEquals(listOf("管理热榜", "全部平台", "GitHub", "Hacker News"), hotActions.map { it.label })
        hotActions.first().perform()
        assertEquals(1, openedHotListManagement)
        assertEquals(HotNewsPlatform.GITHUB, selectedPlatform)
        hotActions[1].perform()
        assertEquals(null, selectedPlatform)
        hotActions.last().perform()
        assertEquals(HotNewsPlatform.HACKER_NEWS, selectedPlatform)

        assertTrue(summaryActions.isEmpty(), "其他 Tab 的菜单不应受影响")
    }

    private fun opportunity() = NewsOpportunity(
        id = "1",
        article = ReadNewsArticle("key", "跨设备文本中转调查", "正文", source = "远程新闻", readAt = 1),
        title = "跨设备文本中转工具",
        category = "效率工具",
        fact = "Text Dropbox 通过浏览器同步纯文本。",
        relevance = "独立开发者：需要在设备之间临时传文字。\n与关注方向相关；推断：现有步骤多，轻量中转可减少操作。",
        action = "先验证是否存在重复使用需求。",
        caveat = "还需验证付费意愿。",
        quote = "Through the browser, plain text is synced.",
        createdAt = 1,
        preview = OpportunityPreview("临时文本中转", "值得尝试", "无需安装的临时中转"),
    )

    private fun render(content: @androidx.compose.runtime.Composable () -> Unit): List<SemanticsNode> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        controllers += controller
        val view = ComposeView(controller.get())
        view.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                DailySatoriTheme {
                    Surface {
                        Column(Modifier.fillMaxWidth().padding(Spacing.m)) {
                            content()
                        }
                    }
                }
            }
        }
        controller.get().setContentView(view)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(3000, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        val root = view.getChildAt(0) as ViewRootForTest
        root.measureAndLayoutForTest()
        fun collect(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::collect)
        return collect(root.semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun SemanticsNode.text() =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun SemanticsNode.contentDescription() =
        config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("").orEmpty()
}
