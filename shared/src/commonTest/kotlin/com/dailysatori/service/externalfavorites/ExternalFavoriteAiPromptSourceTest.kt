package com.dailysatori.service.externalfavorites

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExternalFavoriteAiPromptSourceTest {
    @Test
    fun promptRequiresDirectContentVoiceInsteadOfThirdPersonArticleSummary() {
        val source = File("src/commonMain/kotlin/com/dailysatori/service/externalfavorites/ExternalFavoriteAiOrganizer.kt").readText()

        assertTrue(source.contains("直接输出内容本身"))
        assertTrue(source.contains("不要用第三方视角"))
        assertTrue(source.contains("禁止使用“本文"))
        assertTrue(source.contains("不要写“谁分享了"))
    }

    @Test
    fun promptUsesTheGeneralArticleChineseTranslationAndSummaryRules() {
        val prompt = externalFavoriteAnalysisPrompt()

        assertTrue(prompt.contains("中文翻译和内容整理"))
        assertTrue(prompt.contains("内容较长时必须包含简短总结和关键观点列表"))
        assertTrue(prompt.contains("将原文主要内容转换为中文 Markdown"))
        assertEquals(prompt, externalFavoriteAnalysisPrompt())
    }

    @Test
    fun githubOverviewRequiresShortChineseProse() {
        assertFalse(validGitHubOverview("This is still an English summary."))
        assertFalse(validGitHubOverview("# 这是一篇还带有 Markdown 标题的中文简介。"))
        assertFalse(validGitHubOverview("这是一篇过长的中文介绍。".repeat(30)))
        assertTrue(validGitHubOverview("这是一个兼容 Bitwarden 的密码管理器，可以自动填充网站登录信息。"))
    }
}
