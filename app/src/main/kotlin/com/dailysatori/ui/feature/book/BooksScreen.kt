package com.dailysatori.ui.feature.book

import com.dailysatori.core.diagnostics.performanceTab
import com.dailysatori.service.diagnostics.PerformanceScreen
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.appbar.LocalAssistantLauncher
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.ui.res.stringResource
import com.dailysatori.R

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dailysatori.shared.db.Book
import com.dailysatori.ui.component.dialog.ConfirmDialog
import com.dailysatori.ui.component.indicator.EmptyState
import com.dailysatori.ui.component.indicator.LoadingIndicator
import com.dailysatori.ui.component.scaffold.AppScaffold
import com.dailysatori.ui.feature.book.component.BookAddSearchSheet
import com.dailysatori.ui.feature.book.component.BookContentSearchSheet
import com.dailysatori.ui.feature.book.component.BookPickerSwipeRow
import com.dailysatori.ui.feature.book.component.WisdomPickerRow
import com.dailysatori.ui.theme.BorderWidth
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BooksScreen(
    selectedBookId: Long? = null,
    selectedViewpointId: Long? = null,
    bookAnalysisMessage: String? = null,
    onSelectedBookConsumed: () -> Unit = {},
    onBookAnalysisMessageConsumed: () -> Unit = {},
    onCoverVisibility: (Boolean) -> Unit = {},
) {
    val viewModel: BooksViewModel = koinViewModel()
    val addBookViewModel: BookSearchViewModel = koinViewModel()
    val contentSearchViewModel: BookContentSearchViewModel = koinViewModel()
    val reflectionViewModel: BookReflectionViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val addState by addBookViewModel.state.collectAsState()
    val contentSearchState by contentSearchViewModel.state.collectAsState()
    val reflectionState by reflectionViewModel.state.collectAsState()
    var showDeleteDialog by remember { mutableStateOf<Book?>(null) }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    val readingScroll = expandedId?.let { rememberReadingScroll(it) }
    var showBookSheet by remember { mutableStateOf(false) }
    var showReflectionSheet by remember { mutableStateOf(false) }
    var reflectionInput by remember { mutableStateOf("") }
    var inlineMode by remember { mutableStateOf(BooksInlineMode.Reading) }
    var inlineBookAnalysisMessage by remember { mutableStateOf<String?>(null) }
    var searchReturnLocation by rememberSaveable { mutableStateOf<Pair<Long?, Int>?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (expandedId == null && searchReturnLocation == null && state.targetViewpointId == null &&
            inlineMode == BooksInlineMode.Reading && !showBookSheet) viewModel.resumeCalendar()
    }

    LaunchedEffect(addState.addedBookId) {
        addState.addedBookId?.let {
            viewModel.selectBook(it)
            inlineBookAnalysisMessage = addState.analysisMessage
            inlineMode = BooksInlineMode.Reading
            addBookViewModel.clearAdded()
        }
    }

    LaunchedEffect(bookAnalysisMessage) {
        if (bookAnalysisMessage != null) {
            inlineBookAnalysisMessage = bookAnalysisMessage
            onBookAnalysisMessageConsumed()
        }
    }

    LaunchedEffect(inlineBookAnalysisMessage) {
        if (inlineBookAnalysisMessage != null) {
            delay(booksAnalysisNoticeDurationMs())
            inlineBookAnalysisMessage = null
        }
    }

    LaunchedEffect(state.refreshMessage) {
        if (state.refreshMessage != null) {
            delay(booksAnalysisNoticeDurationMs())
            viewModel.clearRefreshMessage()
        }
    }

    LaunchedEffect(inlineMode, contentSearchState.query) {
        val query = contentSearchState.query.trim()
        if (inlineMode == BooksInlineMode.ContentSearch && query.isNotBlank()) {
            delay(250)
            if (contentSearchState.query.trim() == query) contentSearchViewModel.search()
        }
    }

    LaunchedEffect(selectedBookId, selectedViewpointId) {
        selectedBookId?.let {
            expandedId = null
            viewModel.selectBook(it, viewpointId = selectedViewpointId)
            onSelectedBookConsumed()
        }
    }

    val currentBook = state.books.find { it.id == state.currentBookId }
    val pages: List<CalendarReading> = remember(state.showingWisdom, state.wisdom, state.viewpoints, currentBook) {
        if (state.showingWisdom) state.wisdom else {
            val art = readingArt(state.viewpoints)
            state.viewpoints.mapIndexed { index, point ->
                LibraryReading(point, currentBook?.title.orEmpty(), currentBook?.author.orEmpty(), art[index].drawable)
            }
        }
    }

    fun openReflectionForCurrentPage() {
        val vp = state.viewpoints.getOrNull(state.currentPage) ?: return
        reflectionViewModel.stopGeneration()
        reflectionInput = ""
        reflectionViewModel.openViewpoint(
            viewpointId = vp.id,
            bookTitle = currentBook?.title.orEmpty(),
            author = currentBook?.author.orEmpty(),
            viewpointTitle = vp.title,
            viewpointContent = vp.content,
            viewpointExample = vp.example,
        )
        showReflectionSheet = true
    }

    val assistant = LocalAssistantLauncher.current
    val assistantLabel = stringResource(R.string.assistant_open)
    val pageActions = buildList {
        add(PageAction(booksAddActionContentDescription(), Icons.Default.Add) { inlineMode = BooksInlineMode.AddBook })
        add(PageAction(booksContentSearchActionContentDescription(), Icons.Default.Search) { inlineMode = BooksInlineMode.ContentSearch })
        add(PageAction(booksFilterMenuText(), Icons.Default.FilterList) { showBookSheet = true })
        if (state.currentBookId != null) add(PageAction(booksRefreshCurrentBookMenuText(), Icons.Default.Refresh,
            enabled = state.refreshingBookId == null, onClick = viewModel::refreshCurrentBook))
        if (state.viewpoints.isNotEmpty() && assistant != null) {
            add(PageAction(assistantLabel, Icons.Default.AutoAwesome, onClick = assistant))
        }
        if (state.books.isNotEmpty()) add(PageAction("随机", Icons.Default.Refresh, onClick = viewModel::shuffle))
        if (state.currentBookId != null) add(PageAction("删除", Icons.Default.Delete, destructive = true) {
            showDeleteDialog = state.books.find { it.id == state.currentBookId }
        })
    }
    val notices: @Composable () -> Unit = {
        val visibleAnalysisMessage = booksAnalysisBannerMessage(bookAnalysisMessage, inlineBookAnalysisMessage)
        if (visibleAnalysisMessage != null) {
            BooksInlineNotice(text = visibleAnalysisMessage)
        }
        if (state.refreshingBookId != null) {
            val refreshingTitle = state.books.find { it.id == state.refreshingBookId }?.title ?: currentBook?.title.orEmpty()
            BooksInlineNotice(text = booksRefreshInProgressText(refreshingTitle))
        }
        state.refreshMessage?.let { message ->
            BooksInlineNotice(text = message)
        }
        state.error?.let { error ->
            BooksInlineNotice(text = error)
        }
        searchReturnLocation?.let { (bookId, page) ->
            BooksInlineNotice(
                text = booksRestoreReadingText(),
                onClick = {
                    viewModel.selectBook(bookId, page)
                    searchReturnLocation = null
                },
            )
        }
    }
    val hasCover = pages.isNotEmpty() && state.viewpointsLoadedFor == state.currentBookId
    val selected = pages.getOrNull(state.currentPage)
    val selectionReady = !state.isLoading && state.booksLoaded && state.viewpointsLoadedFor == state.currentBookId
    LaunchedEffect(selectionReady, selected?.key) {
        if (selectionReady && expandedId != null && expandedId != selected?.key) expandedId = null
    }
    SideEffect { onCoverVisibility(hasCover) }
    if (!hasCover) {
        AppScaffold(
            title = booksReaderTitle(currentBook?.title, currentBook?.author),
            showBack = false,
            isMainPage = true,
            pageActions = pageActions,
        ) { modifier ->
            Column(modifier = modifier.fillMaxSize()) {
                notices()
                val loaded = state.booksLoaded && (state.books.isEmpty() ||
                    state.currentBookId != null && state.viewpointsLoadedFor == state.currentBookId)
                Box(Modifier.fillMaxSize().performanceContent(if (loaded) PerformanceResult.EMPTY else null)) {
                    if (!loaded) LoadingIndicator() else EmptyState(
                        modifier = Modifier.align(Alignment.Center),
                        icon = Icons.AutoMirrored.Filled.MenuBook,
                        title = "暂无读书观点",
                        subtitle = booksEmptyStateSubtitle(state.currentBookId != null),
                    )
                }
            }
        }
    } else key(state.currentBookId) {
        val keys = remember(pages) { pages.map { it.key } }
        val bookId = state.currentBookId
        val selectedPage = state.currentPage
        val pagerState = rememberReadingPager(keys, selectedPage, expandedId != null) { page ->
            viewModel.settlePage(bookId, selectedPage, page)
        }
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().performanceContent(PerformanceResult.OK),
            key = { pages[it].key },
        ) { page ->
            val reading = pages[page]
            val pageModifier = if (page == pagerState.settledPage) {
                Modifier.performanceTab(PerformanceScreen.BOOK_VIEWPOINT, PerformanceResult.OK, reading.key)
            } else Modifier
            Box(pageModifier) {
                ReadingCalendarCover(
                    reading = reading, progress = booksReadingProgressText(page, pages.size),
                    date = state.readingDate, expanded = expandedId == reading.key, actions = pageActions,
                    onPick = { showBookSheet = true },
                    onOpen = { viewModel.setPage(page); expandedId = reading.key },
                    onRetry = viewModel::regenerateViewpoint,
                    notices = notices,
                )
            }
        }
        if (selected != null && expandedId == selected.key && readingScroll != null) {
            ReadingPaperSheet(
                reading = selected, progress = booksReadingProgressText(state.currentPage, pages.size),
                scroll = readingScroll,
                onReflect = ::openReflectionForCurrentPage,
                onClose = { expandedId = null },
            )
        }
    }

    if (inlineMode != BooksInlineMode.Reading) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val scope = rememberCoroutineScope()
        val mode = inlineMode
        val adding = mode == BooksInlineMode.AddBook
        fun dismiss() {
            if (inlineMode != mode) return
            if (adding) addBookViewModel.cancelSearch()
            inlineMode = BooksInlineMode.Reading
        }
        ModalBottomSheet(
            onDismissRequest = ::dismiss,
            sheetState = sheetState,
            dragHandle = if (adding) null else ({ BottomSheetDefaults.DragHandle() }),
            containerColor = if (adding) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
            tonalElevation = 0.dp,
        ) {
            when (inlineMode) {
                BooksInlineMode.AddBook -> BookAddSearchSheet(
                    state = addState,
                    onQueryChange = { addBookViewModel.updateQuery(it) },
                    onSearch = addBookViewModel::search,
                    onCancel = addBookViewModel::cancelSearch,
                    onRetry = addBookViewModel::retry,
                    onAdd = { addBookViewModel.addAndAnalyzeBook(it) },
                    onClose = {
                        scope.launch {
                            sheetState.hide()
                            if (!sheetState.isVisible) dismiss()
                        }
                    },
                )
                BooksInlineMode.ContentSearch -> BookContentSearchSheet(
                    state = contentSearchState,
                    onQueryChange = { contentSearchViewModel.updateQuery(it) },
                    onResultClick = { result ->
                        searchReturnLocation = searchReturnLocation ?: (state.currentBookId to state.currentPage)
                        viewModel.selectBook(result.bookId, viewpointId = result.viewpointId)
                        inlineMode = BooksInlineMode.Reading
                    },
                )
                BooksInlineMode.Reading -> Unit
            }
        }
    }

    if (showReflectionSheet) {
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { it != SheetValue.Hidden },
        )
        val closeReflectionSheet = {
            reflectionViewModel.stopGeneration()
            reflectionInput = ""
            showReflectionSheet = false
        }
        ModalBottomSheet(
            onDismissRequest = closeReflectionSheet,
            sheetState = sheetState,
            dragHandle = {
                ReflectionSheetDragHandle(onDismiss = closeReflectionSheet)
            },
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
            tonalElevation = 0.dp,
        ) {
            BookReflectionSheet(
                state = reflectionState,
                inputText = reflectionInput,
                onInputChange = { reflectionInput = it },
                onSend = {
                    if (reflectionInput.isNotBlank()) {
                        reflectionViewModel.sendMessage(reflectionInput)
                        reflectionInput = ""
                    }
                },
                onStop = reflectionViewModel::stopGeneration,
                onPromptClick = { prompt ->
                    reflectionInput = prompt
                    reflectionViewModel.sendMessage(prompt)
                    reflectionInput = ""
                },
                onGenerateSummary = reflectionViewModel::generateSummary,
                onNewQuestion = reflectionViewModel::createNewSegment,
                onShowCurrent = reflectionViewModel::showCurrent,
                onShowHistory = reflectionViewModel::showHistory,
                onShowSettled = reflectionViewModel::showSettled,
                onSelectSession = reflectionViewModel::selectSession,
                onDeleteSession = reflectionViewModel::deleteSession,
                onRetryLatest = reflectionViewModel::retryLatest,
            )
        }
    }

    if (showBookSheet) {
        val sheetState = rememberModalBottomSheetState()
        val scope = rememberCoroutineScope()
        fun pickBook(id: Long?) {
            viewModel.selectBook(id)
            scope.launch { sheetState.hide() }.invokeOnCompletion {
                if (!sheetState.isVisible) showBookSheet = false
            }
        }

        ModalBottomSheet(
            onDismissRequest = {
                scope.launch { sheetState.hide() }.invokeOnCompletion {
                    if (!sheetState.isVisible) showBookSheet = false
                }
            },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
            tonalElevation = 0.dp,
            dragHandle = {
                Box(
                    modifier = Modifier
                        .padding(vertical = Spacing.s)
                        .width(32.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                )
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.m)
                    .padding(bottom = Spacing.xxl),
            ) {
                Text(
                    "选择书籍",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(bottom = Spacing.m),
                )

                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                    contentPadding = PaddingValues(bottom = bookPickerBottomPaddingDp().dp),
                ) {
                    if (state.wisdom.isNotEmpty()) {
                        item(key = "wisdom") {
                            WisdomPickerRow(state.showingWisdom) { pickBook(null) }
                            Spacer(modifier = Modifier.height(Spacing.xs))
                        }
                    }
                    items(state.books, key = { it.id }) { book ->
                        BookPickerSwipeRow(
                            book = book,
                            isSelected = book.id == state.currentBookId,
                            onSelect = { pickBook(book.id) },
                            onDelete = { viewModel.deleteBook(book.id) },
                            onRefresh = { viewModel.refreshBook(book.id) },
                            isRefreshing = state.refreshingBookId == book.id,
                        )
                        Spacer(modifier = Modifier.height(Spacing.xs))
                    }
                }
            }
        }
    }

    showDeleteDialog?.let { book ->
        ConfirmDialog(
            title = "删除书籍",
            message = "确定要删除《${book.title}》及其所有观点吗？",
            onConfirm = {
                viewModel.deleteBook(book.id)
                showDeleteDialog = null
            },
            onDismiss = { showDeleteDialog = null },
        )
    }
}

private const val reflectionSheetDragDismissThresholdPx = 80f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReflectionSheetDragHandle(onDismiss: () -> Unit) {
    var dragDistancePx by remember { mutableStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.s, bottom = Spacing.xs)
            .pointerInput(onDismiss) {
                detectVerticalDragGestures(
                    onDragStart = { dragDistancePx = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        if (dragAmount > 0f) {
                            dragDistancePx += dragAmount
                        }
                    },
                    onDragEnd = {
                        if (dragDistancePx >= reflectionSheetDragDismissThresholdPx) {
                            onDismiss()
                        }
                        dragDistancePx = 0f
                    },
                    onDragCancel = {
                        dragDistancePx = 0f
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        BottomSheetDefaults.DragHandle()
    }
}

@Composable
private fun BooksInlineNotice(text: String, onClick: (() -> Unit)? = null) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.m, vertical = Spacing.xs)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
        )
    }
}

fun booksEmptyStateSubtitle(hasCurrentBook: Boolean): String =
    if (hasCurrentBook) "从更多菜单选择“刷新此书”，用 AI 生成观点和故事" else "搜索并添加一本书开始阅读"

fun booksAddActionContentDescription(): String = "添加新书"

fun booksContentSearchActionContentDescription(): String = "搜索读书内容"
fun booksMoreActionsContentDescription(): String = "更多读书操作"
fun booksFilterMenuText(): String = "筛选书籍"
fun booksRefreshCurrentBookMenuText(): String = "刷新此书"
fun booksTopLevelActionCount(): Int = 1
fun booksReaderTitle(title: String?, author: String?): String = title?.takeIf { it.isNotBlank() } ?: "读书"

@Composable
internal fun rememberReadingPager(
    keys: List<String>, selected: Int, expanded: Boolean, onSelect: (Int) -> Unit,
): PagerState {
    // Only the ViewModel owns the selection. A recreated pager can report an idle
    // reposition (even to the last page) without a swipe, including behind the sheet.
    val pager = remember(keys) { PagerState(currentPage = selected, pageCount = { keys.size }) }
    LaunchedEffect(pager, selected, expanded) {
        if (pager.currentPage != selected) pager.scrollToPage(selected)
        var scrolling = false
        snapshotFlow { pager.settledPage.takeUnless { pager.isScrollInProgress } }.collect { page ->
            if (page != null && page != selected) {
                if (scrolling && !expanded) onSelect(page) else pager.scrollToPage(selected)
            }
            scrolling = page == null
        }
    }
    return pager
}

fun booksReadingProgressText(page: Int, total: Int): String = "${(page + 1).coerceAtMost(total.coerceAtLeast(1))} / ${total.coerceAtLeast(1)}"
fun booksAnalysisBannerMessage(routeMessage: String?, inlineMessage: String?): String? = routeMessage ?: inlineMessage
fun booksAnalysisNoticeDurationMs(): Long = 4_000L
fun booksRefreshInProgressText(title: String): String = "正在更新《${title.ifBlank { "这本书" }}》的读书观点"
fun booksRefreshQueuedText(title: String): String = "《${title.ifBlank { "这本书" }}》观点更新已加入任务"
fun booksRefreshSuccessText(title: String): String = "《${title.ifBlank { "这本书" }}》读书观点已更新"
fun booksAddSheetTitle(): String = "添加书籍"
fun booksContentSearchSheetTitle(): String = "搜索读书内容"
fun booksAddSearchLoadingText(): String = "默认 AI 正在搜书…"
fun booksContentSearchLoadingText(): String = "正在搜索本地书籍和观点"
fun booksReflectionActionText(): String = "想一想"
fun booksRestoreReadingText(): String = "返回搜索前阅读"
fun booksSwipeDeleteActionText(): String = "删除"
fun booksSwipeRefreshActionText(): String = "更新"
fun booksSwipeRefreshingActionText(): String = "更新中"
fun booksPickerUsesSwipeDelete(): Boolean = true
fun booksPickerUsesSwipeRefresh(): Boolean = true
fun booksSwipeDeleteRequiresConfirmation(): Boolean = false
fun booksSwipeDeleteStateKeyedByBookId(): Boolean = true
fun booksSwipeDeleteActionWidthDp(): Int = 72
fun booksSwipeRefreshActionWidthDp(): Int = 72
fun booksSwipeDeleteUsesFullRowBackground(): Boolean = false
fun booksSwipeDeleteMaxRevealDp(): Int = booksSwipeDeleteActionWidthDp()
fun booksSwipeRefreshMaxRevealDp(): Int = booksSwipeRefreshActionWidthDp()
fun booksPickerRowMinHeightDp(): Int = 72
fun booksSwipeDeleteActionMatchesRowHeight(): Boolean = booksSwipeDeleteActionWidthDp() == booksPickerRowMinHeightDp()
fun booksSwipeRefreshActionMatchesRowHeight(): Boolean = booksSwipeRefreshActionWidthDp() == booksPickerRowMinHeightDp()
fun booksSwipeDeleteActionIsSquare(): Boolean = true
fun booksSwipeRefreshActionIsSquare(): Boolean = true
fun booksPickerRowUsesFixedHeight(): Boolean = true
fun booksPickerRowTextUsesSingleLine(): Boolean = true
fun booksSwipeDeleteUsesJoinedEdgeShapes(): Boolean = true
fun booksSwipeRefreshUsesJoinedEdgeShapes(): Boolean = true
fun bookPickerUsesLazyList(): Boolean = true
fun bookPickerBottomPaddingDp(): Int = 48
fun bookResultSourceActionDescription(): String = "打开书籍来源"
fun bookResultSourceActionText(): String = "查看来源"
fun bookResultAddActionDescription(): String = "添加并分析"
fun bookSearchRetryActionText(): String = "重新搜索"
fun bookResultActionsUseBottomRow(): Boolean = true
fun bookResultIntroductionPreviewLength(): Int = 180
fun bookResultPrimaryActionText(isAnalyzing: Boolean): String = if (isAnalyzing) "分析中" else "添加并分析"

enum class BooksInlineMode {
    Reading,
    AddBook,
    ContentSearch;

    fun openAdd(): BooksInlineMode = AddBook
    fun toggleAdd(): BooksInlineMode = if (this == AddBook) Reading else AddBook
    fun openContentSearch(): BooksInlineMode = ContentSearch
    fun toggleContentSearch(): BooksInlineMode = if (this == ContentSearch) Reading else ContentSearch
}
