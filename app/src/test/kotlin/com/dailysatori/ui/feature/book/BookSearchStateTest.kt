package com.dailysatori.ui.feature.book

import kotlin.test.Test
import kotlin.test.assertEquals

class BookSearchStateTest {
    @Test
    fun formatsVisibleAddAndCompletionStatus() {
        assertEquals("正在添加《供应链架构师》", bookAnalysisStartStep("供应链架构师"))
        assertEquals("AI 正在生成观点和故事", bookAnalysisGeneratingStep())
        assertEquals("《供应链架构师》已添加，10 个观点已生成（由 AI 生成，非书中原文）", bookAnalysisCompletionNotice("供应链架构师", 10))
        assertEquals(true, bookAnalysisShowsProgressIndicator(isAnalyzing = true))
    }

    @Test
    fun analysisStatusStaysVisibleWithoutSearchResults() {
        assertEquals(true, bookAnalysisStatusVisible(isAnalyzing = true, analysisMessage = null))
        assertEquals(true, bookAnalysisStatusVisible(isAnalyzing = false, analysisMessage = "《供应链架构师》已添加，10 个观点已生成"))
        assertEquals(false, bookAnalysisStatusVisible(isAnalyzing = false, analysisMessage = null))
    }
}
