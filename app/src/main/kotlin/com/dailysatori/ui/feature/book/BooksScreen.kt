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
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.stopScroll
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
import androidx.compose.material.icons.filled.Share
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dailysatori.shared.db.Book
import com.dailysatori.shared.db.Book_viewpoint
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
    var shareTarget by remember { mutableStateOf<ReadingShareTarget?>(null) }
    var searchReturnLocation by rememberSaveable { mutableStateOf<BookReadingLocation?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (selectedBookId == null) {
            viewModel.resumeCalendar(rotateWisdom = expandedId == null && searchReturnLocation == null &&
                inlineMode == BooksInlineMode.Reading && !showBookSheet)
        }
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
            viewModel.openBook(it, selectedViewpointId)
            onSelectedBookConsumed()
        }
    }

    val booksById = remember(state.books) { state.books.associateBy(Book::id) }
    val wisdomQuoteIndex = remember(state.wisdom) { DailyWisdomQuoteIndex.from(state.wisdom) }
    val currentBook = booksById[state.currentBookId]
    val pages = if (state.showingWisdom) state.wisdom else remember(state.viewpoints, booksById) {
        libraryReadings(state.viewpoints, booksById)
    }

    fun openReflection(reading: CalendarReading) {
        val vp = (reading as? LibraryReading)?.viewpoint ?: return
        reflectionViewModel.stopGeneration()
        reflectionInput = ""
        reflectionViewModel.openViewpoint(
            viewpointId = vp.id,
            bookTitle = reading.book,
            author = reading.author,
            viewpointTitle = vp.title,
            viewpointContent = vp.content,
            viewpointExample = vp.example,
        )
        showReflectionSheet = true
    }

    val assistant = LocalAssistantLauncher.current
    val assistantLabel = stringResource(R.string.assistant_open)
    fun pageActions(book: Book?, reading: CalendarReading? = null) = buildList {
        booksShareImageAction(reading) { shareable -> shareTarget = ReadingShareTarget(shareable, state.readingDate) }?.let(::add)
        add(PageAction(booksAddActionContentDescription(), Icons.Default.Add) { inlineMode = BooksInlineMode.AddBook })
        add(PageAction(booksContentSearchActionContentDescription(), Icons.Default.Search) { inlineMode = BooksInlineMode.ContentSearch })
        add(PageAction(booksFilterMenuText(), Icons.Default.FilterList) { showBookSheet = true })
        if (book != null) add(PageAction(booksRefreshCurrentBookMenuText(), Icons.Default.Refresh,
            enabled = state.refreshingBookId == null, onClick = { viewModel.refreshBook(book.id) }))
        if (book != null && state.viewpoints.isNotEmpty() && assistant != null) {
            add(PageAction(assistantLabel, Icons.Default.AutoAwesome, onClick = assistant))
        }
        if (state.viewpoints.isNotEmpty()) add(PageAction("随机", Icons.Default.Refresh, onClick = viewModel::shuffle))
        if (book != null) add(PageAction("删除", Icons.Default.Delete, destructive = true) { showDeleteDialog = book })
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
        searchReturnLocation?.let { (bookId, viewpointId, wisdomPage) ->
            BooksInlineNotice(
                text = booksRestoreReadingText(),
                onClick = {
                    viewModel.selectBook(bookId, viewpointId, wisdomPage)
                    searchReturnLocation = null
                },
            )
        }
    }
    val hasCover = pages.isNotEmpty()
    val selected = pages.getOrNull(state.currentPage)
    LaunchedEffect(state.booksLoaded, selected?.key) {
        if (state.booksLoaded && expandedId != null && expandedId != selected?.key) expandedId = null
    }
    SideEffect { onCoverVisibility(hasCover) }
    if (!hasCover) {
        AppScaffold(
            title = booksReaderTitle(currentBook?.title, currentBook?.author),
            showBack = false,
            isMainPage = true,
            pageActions = pageActions(currentBook),
        ) { modifier ->
            Column(modifier = modifier.fillMaxSize()) {
                notices()
                val loaded = state.booksLoaded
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
    } else {
        val keys = remember(pages) { pages.map { it.key } }
        ReadingPager(
            keys = keys, selected = state.currentPage, expanded = expandedId != null, cyclic = !state.showingWisdom,
            modifier = Modifier.fillMaxSize().performanceContent(PerformanceResult.OK),
            onSelect = viewModel::settlePage,
        ) { page, settled ->
            val reading = pages[page]
            val book = (reading as? LibraryReading)?.let { booksById[it.viewpoint.book_id] }
            val pageModifier = if (settled) {
                Modifier.performanceTab(PerformanceScreen.BOOK_VIEWPOINT, PerformanceResult.OK, reading.key)
            } else Modifier
            Box(pageModifier) {
                ReadingCalendarCover(
                    reading = reading, progress = booksReadingProgressText(page, pages.size),
                    date = state.readingDate, expanded = expandedId == reading.key, actions = pageActions(book, reading),
                    onPick = { showBookSheet = true },
                    onOpen = { viewModel.selectPage(reading.key); expandedId = reading.key },
                    onRetry = viewModel::regenerateViewpoint,
                    notices = notices,
                    sourceIndex = wisdomQuoteIndex,
                )
            }
        }
        if (selected != null && expandedId == selected.key && readingScroll != null) {
            ReadingPaperSheet(
                reading = selected, progress = booksReadingProgressText(state.currentPage, pages.size),
                scroll = readingScroll,
                onReflect = { openReflection(selected) },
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
                        searchReturnLocation = searchReturnLocation ?: state.location()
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

    shareTarget?.let { target ->
        ReadingSharePreviewDialog(
            reading = target.reading,
            date = target.date,
            sourceIndex = wisdomQuoteIndex,
            onClose = { shareTarget = null },
        )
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
fun booksShareImageActionText(): String = "分享为图片"

internal fun booksShareImageAction(reading: CalendarReading?, onClick: (CalendarReading) -> Unit): PageAction? =
    reading?.takeIf { it.canShareAsImage() }?.let { shareable ->
        PageAction(booksShareImageActionText(), Icons.Default.Share) { onClick(shareable) }
    }
fun booksTopLevelActionCount(): Int = 1
fun booksReaderTitle(title: String?, author: String?): String = title?.takeIf { it.isNotBlank() } ?: "读书"

internal fun libraryReadings(points: List<Book_viewpoint>, books: Map<Long, Book>): List<LibraryReading> {
    // Paintings belong to their book's viewpoints, not to the daily shuffle positions.
    val art = points.sortedBy { it.id }.groupBy { it.book_id }.values.flatMap { rows ->
        rows.map { it.id }.zip(readingArt(rows))
    }.toMap()
    return points.map { point ->
        val book = books.getValue(point.book_id)
        LibraryReading(point, book.title, book.author, art.getValue(point.id).drawable)
    }
}

@Composable
internal fun ReadingPager(
    keys: List<String>, selected: Int, expanded: Boolean, cyclic: Boolean, modifier: Modifier = Modifier,
    onSelect: (from: String, to: String) -> Unit,
    content: @Composable (page: Int, settled: Boolean) -> Unit,
) {
    val wraps = cyclic && keys.size > 1
    // Keep Compose's lazy item provider and its virtual indices on the same snapshot.
    key(keys, wraps) {
        val pager = rememberReadingPager(keys, selected, expanded, wraps) { page -> onSelect(keys[selected], keys[page]) }
        HorizontalPager(
            state = pager, modifier = modifier, userScrollEnabled = !expanded && keys.size > 1,
            key = { if (wraps) it else keys[it] },
        ) { page -> content(if (wraps) page % keys.size else page, page == pager.settledPage) }
    }
}

@Composable
internal fun rememberReadingPager(
    keys: List<String>, selected: Int, expanded: Boolean, cyclic: Boolean = false, onSelect: (Int) -> Unit,
): PagerState {
    // Only the ViewModel owns the selection. A recreated pager can report an idle
    // reposition (even to the last page) without a swipe, including behind the sheet.
    val wraps = cyclic && keys.size > 1
    val anchor = if (wraps) (Int.MAX_VALUE / 2).let { it - it % keys.size } else 0
    val pager = remember(keys, wraps) { PagerState(anchor + selected) { if (wraps) Int.MAX_VALUE else keys.size } }
    val select by rememberUpdatedState(onSelect)
    fun logical(page: Int) = if (wraps) page % keys.size else page
    LaunchedEffect(pager, selected, expanded) {
        if (logical(pager.settledPage) != selected || logical(pager.currentPage) != selected) {
            pager.stopScroll(MutatePriority.PreventUserInput)
            pager.scrollToPage(anchor + selected)
        }
        var scrolling = false
        snapshotFlow { pager.settledPage.takeUnless { pager.isScrollInProgress } }.collect { page ->
            if (page != null && logical(page) != selected) {
                if (scrolling && !expanded) select(logical(page)) else pager.scrollToPage(anchor + selected)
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
fun booksRefreshQueueFailedText(): String = "未能启动观点更新，请重试"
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
