package com.dailysatori.ui.feature.book

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BookSearchUiTextTest {
    @Test
    fun primaryBookActionAddsAndAnalyzes() {
        assertEquals("添加并分析", bookResultPrimaryActionText(isAnalyzing = false))
        assertEquals("分析中", bookResultPrimaryActionText(isAnalyzing = true))
    }

    @Test
    fun addBookSearchUsesSingleInputIconAndCompactAction() {
        val root = File("src/main/kotlin/com/dailysatori/ui/feature/book")
        val both = listOf("BooksScreen.kt", "BookSearchScreen.kt").map { File(root, it).readText() }
        assertTrue(both.none { "delay(500)" in it })
        assertTrue(both.all { "BookAddSearchSheet(" in it })
        assertTrue("delay(250)" in both.first())
    }

    @Test
    fun bookSearchShowsTimeoutInsteadOfLoadingForever() {
        assertEquals("搜索超时，请换个关键词再试", bookSearchTimeoutMessage())
        kotlin.test.assertTrue(bookSearchTimeoutMs() >= 30_000L)
        kotlinx.coroutines.runBlocking {
            val error = try {
                kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(10) }
                error("expected timeout")
            } catch (error: Exception) {
                error
            }
            assertEquals("搜索超时，请换个关键词再试", bookSearchFailureMessage(error))
        }
    }

    @Test
    fun errorsDoNotExposeProviderBodiesAndModesAreDistinct() {
        assertEquals("AI 搜书失败，请稍后重试", bookSearchFailureMessage(IllegalStateException("secret")))
        val notices = com.dailysatori.service.book.BookSearchMode.entries.map { bookSearchNotice(it) }
        assertEquals(3, notices.distinct().size)
    }

    @Test
    fun hidesSearchResultsWhenQueryIsBlank() {
        val state = BookSearchState(
            query = "",
            results = listOf(
                com.dailysatori.service.book.BookSearchResult(
                    title = "原则",
                    author = "Ray Dalio",
                    category = "管理",
                    introduction = "",
                    coverUrl = "",
                    sourceSummary = "",
                ),
            ),
        )

        assertEquals(emptyList(), state.visibleResults)
    }

    @Test
    fun onlySafeSourcesHaveActionsAndThereIsNoFallback() {
        val book = com.dailysatori.service.book.BookSearchResult("三体", "刘慈欣")
        assertEquals(null, bookSourceUrl(book))
        assertEquals(null, bookSourceUrl(book.copy(sourceUrl = "weread://reading")))
        val url = "https://example.org/books"
        assertEquals(url, bookSourceUrl(book.copy(sourceUrl = url)))
    }

    @Test
    fun addFailureAfterInsertDoesNotLeaveEmptyBookSelected() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BookSearchViewModel.kt").readText()

        assertTrue(source.contains("bookRepo.delete(bookId)"))
        assertTrue(source.contains("bookAnalysisFailureError(error)"))
        assertTrue(source.contains("error = visibleError"))
    }

    @Test
    fun sourceOpenFailureHasUserFacingMessage() {
        assertEquals("无法打开书籍来源", bookSourceOpenFailureMessage())
    }

    @Test
    fun reportsAiInterpretationWithoutClaimingWeReadEvidence() {
        assertEquals("由 AI 生成，非书中原文", bookAiGeneratedDisclosure())
        assertEquals("《三体》已添加，10 个观点已生成（由 AI 生成，非书中原文）", bookAnalysisCompletionNotice("三体", 10))
    }

    @Test
    fun bookResultActionsUseIconsWithAccessibleLabels() {
        assertEquals("打开书籍来源", bookResultSourceActionDescription())
        assertEquals("添加并分析", bookResultAddActionDescription())
        assertEquals("重新搜索", bookSearchRetryActionText())
        assertEquals(true, bookResultActionsUseBottomRow())
    }

    @Test
    fun bookPickerSheetUsesScrollableListWithSafeBottomPadding() {
        assertEquals(true, bookPickerUsesLazyList())
        assertTrue(bookPickerBottomPaddingDp() >= 32)
    }

    @Test
    fun addBookResultPrioritizesIntroductionAndClearPrimaryAction() {
        assertTrue(bookResultIntroductionPreviewLength() >= 160)
        assertEquals("添加并分析", bookResultPrimaryActionText(isAnalyzing = false))
        assertEquals("分析中", bookResultPrimaryActionText(isAnalyzing = true))
        assertEquals(true, bookResultActionsUseBottomRow())
        assertEquals("查看来源", bookResultSourceActionText())
    }
}
