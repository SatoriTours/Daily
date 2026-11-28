package com.dailysatori.ui.feature.myspace

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.dailysatori.service.opportunity.NewsOpportunity
import com.dailysatori.service.opportunity.OpportunityPreview
import com.dailysatori.service.opportunity.ReadNewsArticle
import com.dailysatori.ui.theme.DailySatoriTheme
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
class NewsOpportunityDetailRenderTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun detailRendersContinuousParagraphsWithoutSectionHeadingsAndTogglesEvidenceInline() {
        val item = sampleItem()
        var openedOriginal = 0
        compose.setContent {
            var expandedState by remember { mutableStateOf(false) }
            DailySatoriTheme {
                Surface {
                    NewsOpportunityDetailBody(
                        item = item,
                        failure = false,
                        evidenceExpanded = expandedState,
                        onToggleEvidence = { expandedState = !expandedState },
                        onOpenOriginal = { openedOriginal++ },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        val list = compose.onNode(hasScrollAction())
        compose.onNodeWithText("AI 供应链安全工具").assertIsDisplayed()
        compose.onAllNodesWithText("GGUF 模型文件预检工具").assertCountEquals(1)
        compose.onNodeWithText("加载前核对模型来源和完整性", substring = true).assertExists()
        compose.onNodeWithText("开发者下载后常直接加载", substring = true).assertExists()
        list.performScrollToNode(hasText("第一版先做文件校验和风险提示", substring = true))
        compose.onNodeWithText("第一版先做文件校验和风险提示", substring = true).assertIsDisplayed()
        list.performScrollToNode(hasText("注意：需确认开发者是否愿意多一步预检。", substring = true))
        compose.onNodeWithText("注意：需确认开发者是否愿意多一步预检。", substring = true).assertIsDisplayed()

        compose.onNodeWithText("新闻里的信号").assertDoesNotExist()
        compose.onNodeWithText("最小可做版本").assertDoesNotExist()
        compose.onNodeWithText("还需验证什么").assertDoesNotExist()
        compose.onNodeWithText("谁需要它，为什么适合我 · 推断").assertDoesNotExist()

        // Evidence is collapsed by default.
        list.performScrollToNode(hasText("新闻依据"))
        compose.onNodeWithText("新闻依据").assertIsDisplayed()
        compose.onNodeWithText(item.article.title).assertIsDisplayed()
        compose.onNodeWithText(item.fact).assertDoesNotExist()
        compose.onNodeWithText("阅读原文").assertDoesNotExist()

        // Tap evidence row -> expands inline without opening original.
        compose.onNodeWithText("新闻依据").performClick()
        compose.waitForIdle()
        assertEquals(0, openedOriginal, "展开新闻依据不应打开原文或新页面")

        list.performScrollToNode(hasText(item.fact))
        compose.onNodeWithText(item.fact).assertIsDisplayed()
        list.performScrollToNode(hasText(item.quote))
        compose.onNodeWithText(item.quote).assertIsDisplayed()
        list.performScrollToNode(hasText("Hacker News · 2026-11-28"))
        compose.onNodeWithText("Hacker News · 2026-11-28").assertIsDisplayed()
        list.performScrollToNode(hasText("阅读原文"))
        compose.onNodeWithText("阅读原文").assertIsDisplayed()

        // Tap 阅读原文 -> triggers original route.
        compose.onNodeWithText("阅读原文").performClick()
        compose.waitForIdle()
        assertEquals(1, openedOriginal)

        // Tap evidence row again -> collapses inline.
        list.performScrollToNode(hasText("新闻依据"))
        compose.onNodeWithText("新闻依据").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(item.fact).assertDoesNotExist()
        compose.onNodeWithText("阅读原文").assertDoesNotExist()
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
        compose.setContent {
            DailySatoriTheme {
                Surface {
                    NewsOpportunityDetailBody(
                        item = item,
                        failure = false,
                        evidenceExpanded = true,
                        onToggleEvidence = {},
                        onOpenOriginal = {},
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("暂无已保存的新闻事实或原文摘录"))
        compose.onNodeWithText("暂无已保存的新闻事实或原文摘录").assertIsDisplayed()
        list.performScrollToNode(hasText("暂缺原文链接"))
        compose.onNodeWithText("暂缺原文链接").assertIsDisplayed()
        compose.onNodeWithText("阅读原文").assertDoesNotExist()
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
}
