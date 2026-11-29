package com.dailysatori.ui.feature.article

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArticleProcessingUiTextTest {
    @Test
    fun failedStagesPointToTheCorrectActionWithoutShowingExceptionText() {
        assertEquals("retry_saved_summary", articleDetailFailureKey(
            com.dailysatori.service.parser.ArticleAiProcessingException(true, false), "fetch_failed"))
        assertEquals("retry_saved_translation", articleDetailFailureKey(
            com.dailysatori.service.parser.ArticleAiProcessingException(false, true), "retry_saved_reading"))
        assertEquals("retranslation_failed", articleDetailFailureKey(
            com.dailysatori.service.parser.ArticleAiProcessingException(false, true), "retranslation_failed"))
        assertEquals("paused_configuration", articleDetailFailureKey(
            com.dailysatori.service.parser.ArticleAiConfigurationMissingException(), "retry_saved_reading"))
        assertEquals("fetch_failed", articleDetailFailureKey(IllegalStateException("sensitive raw response"), "fetch_failed"))
    }

    @Test
    fun mapsArticleStatusesToReadableMessages() {
        assertEquals("正在打开网页...", articleProcessingMessage("pending"))
        assertEquals("正在通过 X API 获取内容...", articleProcessingMessage("pending", "Fetching X post"))
        assertEquals("网页内容已获取，正在整理...", articleProcessingMessage("webContentFetched"))
        assertEquals("正在处理文章...", articleProcessingMessage("aiProcessing"))
        assertEquals("文章已更新", articleProcessingMessage("completed"))
        assertEquals("处理失败，请稍后重试", articleProcessingMessage("error"))
    }

    @Test
    fun mapsAiProgressToReadableMessages() {
        assertEquals("正在优化标题...", articleProcessingMessage("aiProcessing", "Generating title"))
        assertEquals("正在生成摘要...", articleProcessingMessage("aiProcessing", "Generating summary"))
        assertEquals("正在整理原文排版...", articleProcessingMessage("aiProcessing", "Converting to Markdown"))
        assertEquals("正在并行处理标题、摘要和原文...", articleProcessingMessage("aiProcessing", "Running AI tasks"))
        assertEquals("正在保存封面图...", articleProcessingMessage("aiProcessing", "Downloading cover image"))
        assertEquals("正在处理文章...", articleProcessingMessage("aiProcessing", "Starting AI tasks"))
    }

    @Test
    fun detectsProcessingStatuses() {
        assertTrue(isArticleProcessing("pending"))
        assertTrue(isArticleProcessing("webContentFetched"))
        assertTrue(isArticleProcessing("aiProcessing"))
        assertFalse(isArticleProcessing("completed"))
        assertFalse(isArticleProcessing("error"))
        assertFalse(isArticleProcessing("paused_configuration"))
        assertFalse(isArticleProcessing(null))
    }

    @Test
    fun configurationPauseIsAStableReasonNotAProcessingState() {
        assertNull(articleProcessingCardMessage("paused_configuration"))
        assertNull(articleProcessingMessage("paused_configuration"))
        assertEquals("paused_configuration", articleDetailErrorKey(null, "paused_configuration", false, true, false))
        assertEquals("paused_configuration", articleDetailErrorKey(null, "paused_configuration", false, false, false))
        assertEquals("retry_saved_reading", articleDetailErrorKey(null, "error", false, true, false))
        assertEquals("retranslation_failed", articleDetailErrorKey(null, "error", false, false, true))
        assertEquals("reading_failed", articleDetailErrorKey(null, "error", false, false, false))
        assertEquals("paused_configuration",
            articleDetailErrorKey("paused_configuration", "completed", false, true, true))
        assertNull(articleDetailErrorKey(null, "paused_configuration", true, true, false))
        assertNull(articleDetailErrorKey(null, "completed", false, true, true))
    }

    @Test
    fun reloadsArticleWhenProcessingReachesTerminalState() {
        assertTrue(shouldReloadArticleAfterProcessingState("completed"))
        assertTrue(shouldReloadArticleAfterProcessingState("error"))
        assertTrue(shouldReloadArticleAfterProcessingState("paused_configuration"))
        assertFalse(shouldReloadArticleAfterProcessingState("aiProcessing"))
        assertFalse(shouldReloadArticleAfterProcessingState(null))
    }

    @Test
    fun ignoresUnknownBlankAndCompletedStatusForPersistentCardMessage() {
        assertNull(articleProcessingCardMessage("completed"))
        assertEquals("处理失败，点击查看", articleProcessingCardMessage("error"))
        assertNull(articleProcessingCardMessage(""))
        assertNull(articleProcessingCardMessage("archived"))
    }

    @Test
    fun mapsProcessingStateToStepIndex() {
        assertEquals(0, articleProcessingStepIndex("pending"))
        assertEquals(1, articleProcessingStepIndex("webContentFetched"))
        assertEquals(2, articleProcessingStepIndex("aiProcessing", "Generating title"))
        assertEquals(3, articleProcessingStepIndex("aiProcessing", "Generating summary"))
        assertEquals(4, articleProcessingStepIndex("aiProcessing", "Converting to Markdown"))
        assertEquals(5, articleProcessingStepIndex("aiProcessing", "Downloading cover image"))
        assertEquals(6, articleProcessingStepIndex("completed"))
        assertEquals(-1, articleProcessingStepIndex("error"))
    }

    @Test
    fun exposesProcessingStepLabelsInOrder() {
        assertEquals(
            listOf("打开网页", "提取正文", "优化标题", "生成摘要", "整理原文", "保存封面", "完成更新"),
            articleProcessingStepLabels,
        )
    }

    @Test
    fun mapsProcessingStateToDeterminateProgress() {
        assertEquals(1f / 7f, articleProcessingProgress("pending"))
        assertEquals(5f / 7f, articleProcessingProgress("aiProcessing", "Converting to Markdown"))
        assertEquals(1f, articleProcessingProgress("completed"))
        assertEquals(0f, articleProcessingProgress("error"))
    }
}
