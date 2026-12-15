package com.dailysatori.ui.theme

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MainContentRhythmTest {
    @Test
    fun newsSummaryUsesConsistentReadingInsetsBelowTitleBar() {
        val news = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsScreen.kt").readText()
        val summary = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/UnifiedNewsSummaryContent.kt").readText()
        val layouts = File("src/main/kotlin/com/dailysatori/ui/component/news/NewsListLayouts.kt").readText()
        val compactStatePadding = ".padding(start = Spacing.m, end = Spacing.m, top = Spacing.xs, bottom = Spacing.s)"
        val refreshMessage = news.extractCallExpression("NewsStatusBanner(")

        val summaryPadding = summary.extractCallBlock("LazyColumn(")
            .extractCallExpression("contentPadding = PaddingValues(")
            .replace(Regex("\\s+"), "")
        assertTrue(summaryPadding.contains("start=Spacing.l"))
        assertTrue(summaryPadding.contains("end=Spacing.l"))
        assertTrue(summaryPadding.contains("top=Spacing.l"))
        assertTrue(summaryPadding.contains("bottom=Height.navBar+Spacing.xxl"))
        assertTrue(layouts.contains("PaddingValues(start = Spacing.m, end = Spacing.m, top = Spacing.xs, bottom = Spacing.m)"))
        assertFalse(summary.contains("contentPadding = PaddingValues(Spacing.m)"))
        assertTrue(refreshMessage.contains(compactStatePadding))
        assertFalse(news.contains("private fun UnifiedNewsGeneratingSkeleton"))
    }

    @Test
    fun booksReadingUsesCompactHeaderAndReadableBody() {
        val spacing = File("src/main/kotlin/com/dailysatori/ui/theme/Spacing.kt").readText()
        val books = File("src/main/kotlin/com/dailysatori/ui/feature/book/BooksScreen.kt").readText()
        val viewpoint = File("src/main/kotlin/com/dailysatori/ui/feature/book/ViewpointCard.kt").readText()
        val readingPager = books.extractCallBlock("\n        ReadingPager(")
        val pagerWrapper = books.extractCallBlock("internal fun ReadingPager(")
        val horizontalPager = pagerWrapper.extractCallExpression("HorizontalPager(")
        val viewpointBody = viewpoint.extractCallBlock("fun ViewpointCard(")
        val viewpointContent = viewpoint.extractCallBlock("private fun ViewpointBody(")

        assertTrue(spacing.contains("val appBarCompact = 48.dp"))
        assertTrue(books.contains("AppScaffold("))
        assertTrue(books.contains("Column(modifier = modifier.fillMaxSize())"))
        assertFalse(books.contains("AppTopBar("))
        assertTrue(readingPager.contains("modifier = Modifier.fillMaxSize()"), "读书入口应占满可用空间")
        assertTrue(horizontalPager.contains("modifier = modifier,"), "HorizontalPager 应原样接收入口 Modifier")
        assertFalse(readingPager.contains(".padding("), "读书入口不应增加 Pager 边距")
        assertFalse(pagerWrapper.contains(".padding("), "ReadingPager 不应额外包装边距")
        assertFalse(horizontalPager.contains("contentPadding"), "HorizontalPager 不应增加内容边距")
        assertTrue(viewpointBody.contains("verticalScroll(rememberScrollState())"))
        assertFalse(viewpointBody.contains("\n    Card("))
        assertTrue(countOccurrences(viewpointContent, "typography = MarkdownStyles.bookTypography()") >= 2)
        assertTrue(countOccurrences(viewpointContent, "padding = MarkdownStyles.cardPadding()") >= 2)
    }

    @Test
    fun mainCardsUseSharedPaddingAndMarkdownPreset() {
        val diary = File("src/main/kotlin/com/dailysatori/ui/component/card/DiaryCard.kt").readText()
        val diaryScreen = File("src/main/kotlin/com/dailysatori/ui/feature/diary/DiaryScreen.kt").readText()
        val viewpoint = File("src/main/kotlin/com/dailysatori/ui/feature/book/ViewpointCard.kt").readText()
        val message = File("src/main/kotlin/com/dailysatori/ui/feature/aichat/MessageBubble.kt").readText()
        val citation = File("src/main/kotlin/com/dailysatori/ui/feature/unifiednews/CitationText.kt").readText()
        val diaryBody = diary.extractCallBlock("fun DiaryCard(")
        val diaryContent = diaryScreen.extractCallBlock("Column(")
        val viewpointBody = viewpoint.extractCallBlock("fun ViewpointCard(")
        val viewpointHeader = viewpoint.extractCallBlock("private fun ViewpointHeader(")
        val viewpointContent = viewpoint.extractCallBlock("private fun ViewpointBody(")
        val messageBody = message.extractCallBlock("fun MessageBubble(")
        val citationBody = citation.extractCallBlock("fun CitationText(")

        assertTrue(diaryBody.contains("Modifier.padding(Spacing.m)") ||
            diaryContent.contains(".padding(horizontal = Spacing.m)"), "Diary content uses shared horizontal spacing")
        assertTrue(diaryBody.contains("hasOverflow || expanded") && diaryBody.contains("expanded = !expanded"))
        val diaryMenu = diary.extractBetween("IconButton(onClick = { onMenuChange(true) }", "DropdownMenu(expanded = menuExpanded")
        assertTrue(diaryMenu.contains("MoreActionsIcon"))
        assertTrue(diaryMenu.contains("Modifier.size(Height.touchTarget)"))
        assertTrue(diaryMenu.contains("Modifier.size(IconSize.l)"))
        assertFalse(diaryMenu.contains("Icons.Default.MoreHoriz") || diaryMenu.contains("Icons.Default.MoreVert"))
        assertTrue(diaryScreen.contains("AppScaffold("))
        assertTrue(diaryScreen.contains("isMainPage = true"))
        assertFalse(diaryScreen.contains("onMyNavigationClick = onMyClick"))
        assertTrue(diaryScreen.contains("val diaryListState = rememberLazyListState()"))
        assertFalse(diaryScreen.contains("border = BorderStroke("))
        assertFalse(diaryScreen.contains("statusBarsPadding()"))
        assertFalse(diaryScreen.contains("private fun DiaryTopBar("))
        assertFalse(diaryScreen.contains("DiaryQuickStrip(diaries)"))
        assertFalse(diaryScreen.contains("private fun DiaryQuickStrip("))
        assertTrue(diaryScreen.contains("DiaryMonthHeader("))
        assertTrue(diaryScreen.contains("bottom = FloatingControl.scrollClearance"))
        assertTrue(diaryScreen.contains("state = diaryListState"))
        assertFalse(diaryScreen.contains("DiaryDateHeader("))
        assertTrue(diary.contains("diaryCardDateTime("))
        assertTrue(diary.contains("maxLines = 3"))
        val diaryFooter = diary.extractCallBlock("private fun DiaryCardFooter(")
        assertFalse(diaryFooter.contains("if (tags.isEmpty() && !isLongContent) return"),
            "续写入口不能因日记无标签或正文较短而隐藏")
        assertTrue(diaryFooter.contains("R.string.diary_card_action_continue"))
        assertTrue(diaryFooter.contains(".clickable(onClick = onContinue)"))
        assertFalse(diary.contains("Surface(shape = RoundedCornerShape(Radius.circular), color = MaterialTheme.colorScheme.surfaceContainerHighest)"))
        assertTrue(diary.contains("horizontalArrangement = Arrangement.spacedBy(Spacing.s)"))
        assertTrue(diary.contains("itemsIndexed(imagePaths)"))
        assertTrue(diary.contains("DiaryPhotoWall(imagePaths, context.filesDir, expanded)"))
        assertTrue(diary.contains("maxLines = 1"))
        assertTrue(diary.contains("MarkdownStyles.cardTypography()"))
        assertTrue(diary.contains("MarkdownStyles.cardPadding()"))
        assertFalse(diary.contains("primaryContainer.copy(alpha = 0.35f)"))
        assertFalse(diary.contains("Modifier.width(3.dp).height(120.dp).background(MaterialTheme.colorScheme.primary)"))
        assertFalse(viewpointBody.contains("shape = RoundedCornerShape(Radius.l)"))
        assertFalse(viewpointBody.contains("border = BorderStroke(BorderWidth.s, MaterialTheme.colorScheme.outline)"))
        assertTrue(viewpointHeader.contains("style = MaterialTheme.typography.headlineSmall"))
        assertTrue(viewpointContent.contains("MarkdownStyles.bookTypography()"))
        assertTrue(viewpointContent.contains("MarkdownStyles.cardPadding()"))
        assertTrue(viewpointHeader.contains("style = MaterialTheme.typography.labelMedium"))
        assertTrue(viewpointHeader.contains("color = MaterialTheme.colorScheme.onSurfaceVariant"))
        assertFalse(
            viewpointBody.contains(
                "bookTitle,\n" +
                    "                style = MaterialTheme.typography.titleSmall,\n" +
                    "                color = MaterialTheme.colorScheme.primary",
            ),
        )
        assertTrue(messageBody.contains("StructuredAssistantMessage("))
        assertTrue(message.contains("MarkdownStyles.summaryTypography()"))
        assertTrue(message.contains("MarkdownStyles.summaryPadding()"))
        assertTrue(citationBody.contains("MarkdownStyles.summaryTypography()"))
        assertFalse(citationBody.contains("style = MaterialTheme.typography.bodyLarge"))
    }

    @Test
    fun bookViewpointUsesLargerReadingTypographyThanSharedCards() {
        val styles = File("src/main/kotlin/com/dailysatori/ui/theme/MarkdownStyles.kt").readText()
        val viewpoint = File("src/main/kotlin/com/dailysatori/ui/feature/book/ViewpointCard.kt").readText()
        val viewpointHeader = viewpoint.extractCallBlock("private fun ViewpointHeader(")
        val viewpointBody = viewpoint.extractCallBlock("private fun ViewpointBody(")

        assertTrue(styles.contains("fun bookTypography(): MarkdownTypography = typographyFrom("))
        assertTrue(styles.contains("body = bookTextStyle()"))
        assertTrue(styles.contains("private fun bookTextStyle(): TextStyle = MaterialTheme.typography.bodyLarge.copy"))
        assertEquals(2, countOccurrences(viewpointBody, "typography = MarkdownStyles.bookTypography()"))
        assertTrue(viewpointHeader.contains("style = MaterialTheme.typography.headlineSmall"))
        assertTrue(viewpointHeader.contains("style = MaterialTheme.typography.labelMedium"))
        assertTrue(viewpointBody.contains("style = MaterialTheme.typography.titleMedium"))
    }

    private fun String.extractCallBlock(anchor: String): String {
        assertTrue(contains(anchor), "Missing call anchor: $anchor")
        val start = indexOf(anchor)
        val bodyStart = findBodyStart(start)
        assertTrue(bodyStart >= 0, "Missing block body for call anchor: $anchor")

        var depth = 0
        for (index in bodyStart until length) {
            when (this[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return substring(start, index + 1)
                }
            }
        }
        throw AssertionError("Missing closing brace for call anchor: $anchor")
    }

    private fun String.extractBetween(start: String, end: String): String {
        assertTrue(contains(start), "Missing start anchor: $start")
        val afterStart = substringAfter(start)
        assertTrue(afterStart.contains(end), "Missing end anchor after start: $end")
        return afterStart.substringBefore(end)
    }

    private fun String.extractCallExpression(anchor: String): String {
        assertTrue(contains(anchor), "Missing call anchor: $anchor")
        val start = indexOf(anchor)
        val parenStart = indexOf('(', start)
        assertTrue(parenStart >= 0, "Missing call paren for anchor: $anchor")

        var depth = 0
        for (index in parenStart until length) {
            when (this[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return substring(start, index + 1)
                }
            }
        }
        throw AssertionError("Missing closing paren for call anchor: $anchor")
    }

    private fun String.findBodyStart(start: Int): Int {
        var parenDepth = 0
        for (index in start until length) {
            when (this[index]) {
                '(' -> parenDepth++
                ')' -> if (parenDepth > 0) parenDepth--
                '{' -> if (parenDepth == 0) return index
            }
        }
        return -1
    }

    private fun countOccurrences(source: String, needle: String): Int =
        source.windowed(needle.length).count { it == needle }
}
