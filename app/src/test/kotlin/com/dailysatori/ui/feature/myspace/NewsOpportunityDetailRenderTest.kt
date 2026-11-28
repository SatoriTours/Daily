package com.dailysatori.ui.feature.myspace

import android.app.Application
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.dailysatori.service.opportunity.NewsOpportunity
import com.dailysatori.service.opportunity.OpportunityPreview
import com.dailysatori.service.opportunity.ReadNewsArticle
import com.dailysatori.ui.theme.DailySatoriTheme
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
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w400dp-h2400dp")
class NewsOpportunityDetailRenderTest {
    private val controllers = mutableListOf<org.robolectric.android.controller.ActivityController<ComponentActivity>>()

    @After
    fun close() {
        controllers.forEach { it.pause().stop().destroy() }
    }

    @Test
    fun detailRendersContinuousParagraphsWithoutSectionHeadingsAndTogglesEvidenceInline() {
        val item = sampleItem()
        var openedOriginal = 0
        var expandedState by mutableStateOf(false)
        val harness = createHarness {
            NewsOpportunityDetailBody(
                item = item,
                failure = false,
                evidenceExpanded = expandedState,
                onToggleEvidence = { expandedState = !expandedState },
                onOpenOriginal = { openedOriginal++ },
                modifier = Modifier.fillMaxSize(),
            )
        }

        val initial = harness.snapshot()
        assertTrue(initial.any { it.text() == "AI 供应链安全工具" })
        assertEquals(1, initial.count { it.text() == "GGUF 模型文件预检工具" }, "标题不应重复显示")
        assertTrue(initial.any { it.text().contains("加载前核对模型来源和完整性") })
        assertTrue(initial.any { it.text().contains("开发者下载后常直接加载") })
        assertTrue(initial.any { it.text().contains("第一版先做文件校验和风险提示") })
        assertTrue(initial.any { it.text().contains("注意：需确认开发者是否愿意多一步预检。") })
        assertFalse(initial.any { it.text() == "新闻里的信号" }, "不应保留每段蓝色小标题")
        assertFalse(initial.any { it.text() == "最小可做版本" }, "不应保留每段蓝色小标题")
        assertFalse(initial.any { it.text() == "还需验证什么" }, "不应保留每段蓝色小标题")
        assertFalse(initial.any { it.text() == "谁需要它，为什么适合我 · 推断" }, "不应保留每段蓝色小标题")

        // Evidence is collapsed by default.
        assertTrue(initial.any { it.text() == "新闻依据" })
        assertTrue(initial.any { it.text() == item.article.title })
        assertFalse(initial.any { it.text() == item.fact }, "默认收起时不应展开新闻事实")
        assertFalse(initial.any { it.text() == "阅读原文" }, "默认收起时不应显示阅读原文入口")

        // Tap evidence row -> expands inline without opening original.
        val toggleNode = initial.single { it.text() == "新闻依据" }
        generateSequence(toggleNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        val expanded = harness.snapshot()
        assertEquals(0, openedOriginal, "展开新闻依据不应打开原文或新页面")
        assertTrue(expanded.any { it.text() == item.fact })
        assertTrue(expanded.any { it.text() == item.quote })
        assertTrue(expanded.any { it.text() == "Hacker News · 2026-11-28" })
        assertTrue(expanded.any { it.text() == "阅读原文" })

        // Tap 阅读原文 -> triggers original route.
        val originalNode = expanded.single { it.text() == "阅读原文" }
        generateSequence(originalNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        assertEquals(1, openedOriginal)

        // Tap evidence row again -> collapses inline.
        val collapseNode = expanded.single { it.text() == "新闻依据" }
        generateSequence(collapseNode) { it.parent }
            .first { it.config.getOrNull(SemanticsActions.OnClick) != null }
            .config[SemanticsActions.OnClick].action!!.invoke()
        val collapsedAgain = harness.snapshot()
        assertFalse(collapsedAgain.any { it.text() == item.fact })
        assertFalse(collapsedAgain.any { it.text() == "阅读原文" })
    }

    @Test
    fun missingEvidenceAndSourceAreHonestAndNeverSubstituteAiJudgment() {
        val item = sampleItem().copy(
            fact = "",
            quote = "",
            article = ReadNewsArticle(
                key = "k",
                title = "",
                content = "",
                url = null,
                source = "",
                publishedAt = null,
                readAt = 1L,
                localArticleId = null,
            ),
        )
        val harness = createHarness {
            NewsOpportunityDetailBody(
                item = item,
                failure = false,
                evidenceExpanded = true,
                onToggleEvidence = {},
                onOpenOriginal = {},
                modifier = Modifier.fillMaxSize(),
            )
        }
        val nodes = harness.snapshot()
        assertTrue(nodes.any { it.text() == "暂无已保存的新闻事实或原文摘录" })
        assertTrue(nodes.any { it.text() == "暂缺原文链接" })
        assertFalse(nodes.any { it.text() == "阅读原文" })
    }

    private fun sampleItem() = NewsOpportunity(
        id = "opp-1",
        article = ReadNewsArticle(
            key = "k1",
            title = "开源 GGUF 文件的篡改风险",
            content = "正文",
            url = "https://example.com/gguf",
            source = "Hacker News",
            publishedAt = "2026-11-28",
            readAt = 1L,
            localArticleId = 42L,
        ),
        title = "GGUF 模型文件预检工具",
        category = "AI 供应链安全工具",
        fact = "报道指出，开发者可能下载到被篡改的开源 GGUF 文件，下载后直接加载会带来安全风险。",
        relevance = "开源模型开发者：需要在加载模型前校验来源和完整性。\n开发者下载后常直接加载，手动核对哈希太麻烦。",
        action = "第一版先做文件校验和风险提示。",
        caveat = "需确认开发者是否愿意多一步预检。",
        quote = "Tampered GGUF files pose security risks when loaded directly.",
        createdAt = 1L,
        preview = OpportunityPreview(
            title = "GGUF 模型文件预检工具",
            reason = "手动查来源和比对哈希太麻烦",
            opportunity = "给下载开源模型的开发者做本地预检工具，加载前核对模型来源和完整性。",
        ),
    )

    private fun createHarness(content: @Composable () -> Unit): Harness {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        controllers += controller
        val view = ComposeView(controller.get())
        view.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                DailySatoriTheme {
                    Surface {
                        content()
                    }
                }
            }
        }
        controller.get().setContentView(view)
        return Harness(view)
    }

    private class Harness(private val view: ComposeView) {
        fun snapshot(): List<SemanticsNode> {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            view.requestLayout()
            view.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            val root = view.getChildAt(0) as ViewRootForTest
            root.measureAndLayoutForTest()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            root.measureAndLayoutForTest()
            fun collect(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::collect)
            return collect(root.semanticsOwner.unmergedRootSemanticsNode)
        }
    }

    private fun SemanticsNode.text() =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
}
