package com.dailysatori.ui.feature.book

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.io.File

class BooksScreenUiTextTest {
    @Test
    fun topBarActionsUseAddAndContentSearchLabels() {
        assertEquals("添加新书", booksAddActionContentDescription())
        assertEquals("搜索读书内容", booksContentSearchActionContentDescription())
        assertEquals("筛选书籍", booksFilterMenuText())
        assertEquals("刷新此书", booksRefreshCurrentBookMenuText())
        assertEquals(1, booksTopLevelActionCount())
    }

    @Test
    fun moreMenuRefreshesCurrentBookOnly() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        val menuBlock = source.extractBetween(
            start = "pageActions = buildList {",
            end = "\n    }\n    val notices",
        )

        assertTrue(menuBlock.contains("booksRefreshCurrentBookMenuText()"))
        assertTrue(menuBlock.contains("onClick = viewModel::refreshCurrentBook"))
        assertTrue(menuBlock.contains("state.currentBookId != null"))
    }

    @Test
    fun immersiveReaderRemovesChromeAndKeepsSwipePaging() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        assertEquals("读书", booksReaderTitle(null, null))
        assertEquals("原则", booksReaderTitle("原则", "Ray Dalio"))
        assertEquals("更多读书操作", booksMoreActionsContentDescription())
        assertTrue(source.contains("HorizontalPager("))
        assertTrue(source.contains("ReadingCalendarCover("))
        assertTrue(source.contains("ReadingPaperSheet("))
        assertFalse(source.contains("MiniReflectButton("))
    }

    @Test
    fun viewpointReaderCentersTitleAndHidesProgressByDefault() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/ViewpointCard.kt").readText()

        assertTrue(source.contains("showProgress: Boolean = false"))
        assertTrue(source.contains("textAlign = TextAlign.Center"))
        assertTrue(source.contains("horizontalAlignment = Alignment.CenterHorizontally"))
        assertFalse(source.contains("Modifier.weight(1f)"))
    }

    @Test
    fun inlineModesSwitchBetweenAddSearchAndReading() {
        assertEquals(BooksInlineMode.AddBook, BooksInlineMode.Reading.toggleAdd())
        assertEquals(BooksInlineMode.Reading, BooksInlineMode.AddBook.toggleAdd())
        assertEquals(BooksInlineMode.AddBook, BooksInlineMode.Reading.openAdd())
        assertEquals(BooksInlineMode.ContentSearch, BooksInlineMode.AddBook.openContentSearch())
        assertEquals(BooksInlineMode.Reading, BooksInlineMode.ContentSearch.toggleContentSearch())
        assertEquals(BooksInlineMode.ContentSearch, BooksInlineMode.Reading.toggleContentSearch())
    }

    @Test
    fun emptyStateSubtitleInvitesRetryWhenCurrentBookHasNoViewpoints() {
        assertEquals(
            "从更多菜单选择“刷新此书”，用 AI 生成观点和故事",
            booksEmptyStateSubtitle(hasCurrentBook = true),
        )
    }

    @Test
    fun emptyStateSubtitleKeepsAddBookPromptWhenNoCurrentBook() {
        assertEquals(
            "搜索并添加一本书开始阅读",
            booksEmptyStateSubtitle(hasCurrentBook = false),
        )
    }

    @Test
    fun inlineAddBookKeepsAnalysisMessageAfterSelectingBook() {
        assertEquals("已生成 6 个观点，可稍后重试补全", booksAnalysisBannerMessage(null, "已生成 6 个观点，可稍后重试补全"))
        assertEquals("路由消息", booksAnalysisBannerMessage("路由消息", "内联消息"))
    }

    @Test
    fun bookAnalysisNoticeAutoDismissesAfterShortDelay() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()

        assertEquals(4_000L, booksAnalysisNoticeDurationMs())
        assertTrue(source.contains("LaunchedEffect(bookAnalysisMessage)"))
        assertTrue(source.contains("LaunchedEffect(inlineBookAnalysisMessage)"))
        assertTrue(source.contains("delay(booksAnalysisNoticeDurationMs())"))
        assertTrue(source.contains("inlineBookAnalysisMessage = null"))
        assertTrue(source.contains("onBookAnalysisMessageConsumed()"))
    }

    @Test
    fun readerShowsBookRefreshErrorNotice() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()

        assertTrue(source.contains("state.error?.let { error ->"))
        assertTrue(source.contains("BooksInlineNotice(text = error)"))
    }

    @Test
    fun readerShowsBookRefreshProgressAndSuccessNotice() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        val viewModelSource = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksViewModel.kt").readText()

        assertEquals("正在更新《禅宗公案》的读书观点", booksRefreshInProgressText("禅宗公案"))
        assertEquals("《禅宗公案》读书观点已更新", booksRefreshSuccessText("禅宗公案"))
        assertEquals("《禅宗公案》观点更新已加入任务", booksRefreshQueuedText("禅宗公案"))
        assertTrue(source.contains("state.refreshingBookId != null"))
        assertTrue(source.contains("booksRefreshInProgressText"))
        assertTrue(source.contains("state.refreshMessage?.let { message ->"))
        assertTrue(viewModelSource.contains("refreshingBookId = bookId"))
        assertTrue(viewModelSource.contains("refreshMessage = booksRefreshQueuedText(book.title)"))
        assertTrue(viewModelSource.contains("refreshingBookId = null"))
    }

    @Test
    fun refreshBookWritesDiagnosticLogWhenQueued() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksViewModel.kt").readText()

        assertTrue(source.contains("Logger.withTag(\"BooksRefresh\")"))
        assertTrue(source.contains("Book refresh queued"))
    }

    @Test
    fun bottomSheetLabelsExplainSearchProgress() {
        assertEquals("添加书籍", booksAddSheetTitle())
        assertEquals("搜索读书内容", booksContentSearchSheetTitle())
        assertEquals("默认 AI 正在搜书…", booksAddSearchLoadingText())
        assertEquals("正在搜索本地书籍和观点", booksContentSearchLoadingText())
    }

    @Test
    fun booksReflectionActionTextIsRestrained() {
        assertEquals("想一想", booksReflectionActionText())
    }

    @Test
    fun reflectionDraftClearsWhenOpeningAndDismissingSheet() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        val reflectionOpenBlock = source.extractBetween(
            start = "fun openReflectionForCurrentPage()",
            end = "        showReflectionSheet = true",
        )

        assertTrue(reflectionOpenBlock.contains("reflectionInput = \"\""))
        assertTrue(source.contains("val closeReflectionSheet = {"))
        assertTrue(source.contains("reflectionViewModel.stopGeneration()"))
        assertTrue(source.contains("reflectionInput = \"\""))
        assertTrue(source.contains("showReflectionSheet = false"))
        assertTrue(source.contains("onDismissRequest = closeReflectionSheet"))
    }

    @Test
    fun reflectionSheetDisablesContentSwipeDismissButKeepsHandleDismiss() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        val reflectionSheetBlock = source.extractBetween(
            start = "if (showReflectionSheet) {",
            end = "\n    if (showBookSheet)",
        )

        assertTrue(reflectionSheetBlock.contains("confirmValueChange = { it != SheetValue.Hidden }"))
        assertTrue(reflectionSheetBlock.contains("dragHandle = {"))
        assertTrue(reflectionSheetBlock.contains("ReflectionSheetDragHandle("))
        assertTrue(source.contains("detectVerticalDragGestures"))
        assertTrue(source.contains("reflectionSheetDragDismissThresholdPx"))
        assertTrue(reflectionSheetBlock.contains("onDismiss = closeReflectionSheet"))
        assertTrue(reflectionSheetBlock.contains("onDismissRequest = closeReflectionSheet"))
    }

    @Test
    fun paperReflectButtonOpensCurrentViewpoint() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()

        assertTrue(source.contains("onReflect = ::openReflectionForCurrentPage"))
        assertTrue(source.contains("fun openReflectionForCurrentPage()"))
        assertTrue(source.contains("val vp = state.viewpoints.getOrNull(state.currentPage) ?: return"))
    }

    @Test
    fun keepsPreviousReadingLocationAfterOpeningSearchResult() {
        val location = BookReadingLocation(bookId = 7, page = 3)

        assertEquals("返回搜索前阅读", booksRestoreReadingText())
        assertEquals(location, rememberReadingLocation(currentBookId = 7, currentPage = 3))
        assertEquals(null, rememberReadingLocation(currentBookId = null, currentPage = 3))
    }

    @Test
    fun bookPickerSupportsDirectSwipeDeleteAndRightSwipeRefresh() {
        assertEquals("删除", booksSwipeDeleteActionText())
        assertEquals("更新", booksSwipeRefreshActionText())
        assertEquals(true, booksPickerUsesSwipeDelete())
        assertEquals(true, booksPickerUsesSwipeRefresh())
        assertEquals(false, booksSwipeDeleteRequiresConfirmation())
        assertEquals(true, booksSwipeDeleteStateKeyedByBookId())
        assertEquals(72, booksSwipeDeleteActionWidthDp())
        assertEquals(72, booksSwipeRefreshActionWidthDp())
        assertEquals(false, booksSwipeDeleteUsesFullRowBackground())
        assertEquals(72, booksSwipeDeleteMaxRevealDp())
        assertEquals(72, booksSwipeRefreshMaxRevealDp())
        assertEquals(72, booksPickerRowMinHeightDp())
        assertEquals(true, booksSwipeDeleteActionMatchesRowHeight())
        assertEquals(true, booksSwipeRefreshActionMatchesRowHeight())
        assertEquals(true, booksSwipeDeleteActionIsSquare())
        assertEquals(true, booksSwipeRefreshActionIsSquare())
        assertEquals(true, booksPickerRowUsesFixedHeight())
        assertEquals(true, booksPickerRowTextUsesSingleLine())
        assertEquals(true, booksSwipeDeleteUsesJoinedEdgeShapes())
        assertEquals(true, booksSwipeRefreshUsesJoinedEdgeShapes())
    }

    private fun String.extractBetween(start: String, end: String): String {
        assertTrue(contains(start), "Missing start anchor: $start")
        val afterStart = substringAfter(start)
        assertTrue(afterStart.contains(end), "Missing end anchor after $start: $end")
        return afterStart.substringBefore(end)
    }
}
