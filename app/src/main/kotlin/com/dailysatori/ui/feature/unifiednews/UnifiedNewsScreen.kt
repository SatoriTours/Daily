package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.core.diagnostics.LocalUiVisit
import com.dailysatori.core.diagnostics.MeasuredUi
import com.dailysatori.core.diagnostics.rememberUiVisit
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.service.diagnostics.PerformanceScreen
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Lightbulb
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.theme.MoreActionsIcon
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.res.stringResource
import com.dailysatori.R
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.ui.component.appbar.HomeCompactTab
import com.dailysatori.ui.component.indicator.EmptyState
import com.dailysatori.ui.component.indicator.LoadingIndicator
import com.dailysatori.ui.component.scaffold.AppScaffold
import com.dailysatori.ui.feature.article.ArticleListScreen
import com.dailysatori.ui.component.news.NewsStatusBanner
import com.dailysatori.ui.feature.remotenews.RemoteArticleDetailScreen
import com.dailysatori.ui.feature.remotenews.RemoteDigestDetailScreen
import com.dailysatori.ui.feature.settings.SettingsScreen
import com.dailysatori.ui.feature.settings.SettingsViewModel
import com.dailysatori.ui.theme.Height
import com.dailysatori.ui.theme.IconSize
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import org.koin.androidx.compose.koinViewModel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/**
 * Per-entry effects kept out of the routing function: a content row opens that platform's ranking, and
 * an open hot-news detail owns the back/bottom-bar state for as long as it is visible.
 */
@Composable
private fun HotNewsScreenEntryEffects(
    platformKey: String?,
    viewModel: UnifiedNewsViewModel,
    isDetailOpen: Boolean,
    onDetailVisibleChange: (Boolean) -> Unit,
) {
    LaunchedEffect(viewModel, platformKey) {
        platformKey?.let(viewModel::openInitialHotNewsRanking)
    }
    DisposableEffect(isDetailOpen) {
        onDetailVisibleChange(isDetailOpen)
        onDispose { if (isDetailOpen) onDetailVisibleChange(false) }
    }
}

@Composable
fun UnifiedNewsScreen(
    settingsViewModel: SettingsViewModel,
    onArticleClick: (Long) -> Unit = {},
    onMyClick: () -> Unit = {},
    avatarBadgeCount: Int = 0,
    onBriefing: (Long) -> Unit = {},
    onHeadlineTasks: (Long, Long) -> Unit = { _, _ -> },
    onOpportunities: () -> Unit = {},
    onOpportunity: (String) -> Unit = {},
    onTopic: (String) -> Unit = {},
    onOpenHotNewsSettings: (String?) -> Unit = {},
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
    onHotNewsDetailVisibleChange: (Boolean) -> Unit = {},
    initialHotNewsPlatform: String? = null,
    onRecoverArticleAi: ((String) -> Unit)? = null,
) {
    val viewModel: UnifiedNewsViewModel = koinViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    HotNewsScreenEntryEffects(
        platformKey = initialHotNewsPlatform,
        viewModel = viewModel,
        isDetailOpen = state.selectedHotNews != null,
        onDetailVisibleChange = onHotNewsDetailVisibleChange,
    )

    LaunchedEffect(state.navigationTarget) {
        val target = state.navigationTarget as? UnifiedNewsNavigationTarget.LocalArticle ?: return@LaunchedEffect
        onArticleClick(target.id)
        viewModel.closeSourceDetail()
    }

    if (MeasuredUnifiedNewsDetailRoute(state, viewModel, onTopic, onRecoverArticleAi)) return
    UnifiedNewsMainPageRoute(
        state = state,
        viewModel = viewModel,
        settingsViewModel = settingsViewModel,
        onArticleClick = onArticleClick,
        onMyClick = onMyClick,
        avatarBadgeCount = avatarBadgeCount,
        onBriefing = onBriefing,
        onHeadlineTasks = onHeadlineTasks,
        onOpportunities = onOpportunities,
        onOpportunity = onOpportunity,
        onTopic = onTopic,
        onOpenHotNewsSettings = onOpenHotNewsSettings,
        onOpenXFavoritesRss = onOpenXFavoritesRss,
    )
}

@Composable
internal fun UnifiedNewsDetailRoute(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    onTopic: ((String) -> Unit)? = null,
    onRecoverArticleAi: ((String) -> Unit)? = null,
): Boolean {
    val hotItem = state.selectedHotNews
    if (hotItem != null) {
        val owner = LocalUiVisit.current?.trace
        HotNewsDetailScreen(state, hotItem, viewModel::closeSourceDetail,
            onRetry = { viewModel.openHotNews(hotItem, owner) }, onFavorite = viewModel::toggleHotNewsFavorite)
        return true
    }
    val remoteArticle = state.selectedRemoteArticle
    if (remoteArticle != null) {
        BackHandler(onBack = viewModel::closeSourceDetail)
        Box(Modifier.fillMaxSize().performanceContent()) {
            RemoteArticleDetailScreen(
                article = remoteArticle,
                sourceName = state.remoteSources.firstOrNull { source ->
                    source.id == ((state.navigationTarget as? UnifiedNewsNavigationTarget.RemoteArticle)?.remoteSourceId
                        ?: (state.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource)?.id)
                }?.name,
                sourceIdentity = ((state.navigationTarget as? UnifiedNewsNavigationTarget.RemoteArticle)?.remoteSourceId
                    ?: (state.sourceSelection as? UnifiedNewsSourceSelection.RemoteSource)?.id)?.toString()
                    ?: remoteArticle.domain ?: remoteArticle.feedName.orEmpty(),
                localArticleId = state.selectedRemoteArticleLocalId,
                onBack = viewModel::closeSourceDetail,
                isFavorite = state.selectedRemoteArticleIsFavorite,
                showFavoriteAction = true,
                onFavoriteClick = viewModel::toggleSelectedRemoteArticleFavorite,
                onTopic = onTopic,
                onRecoverArticleAi = onRecoverArticleAi,
            )
        }
        return true
    }

    val remoteDigest = state.selectedRemoteDigest
    if (remoteDigest != null) {
        BackHandler(onBack = viewModel::closeSourceDetail)
        Box(Modifier.fillMaxSize().performanceContent()) {
            RemoteDigestDetailScreen(
                digest = remoteDigest,
                onBack = viewModel::closeSourceDetail,
                onArticleClick = viewModel::openSourceArticle,
            )
        }
        return true
    }

    if (state.navigationTarget != null && state.isLoading) {
        UnifiedNewsSourceDetailLoadingScreen(onBack = viewModel::closeSourceDetail)
        return true
    }

    val detailError = state.error
    if (state.navigationTarget != null && detailError != null) {
        Box(Modifier.fillMaxSize().performanceContent(PerformanceResult.FAILED)) {
            UnifiedNewsSourceDetailErrorScreen(message = detailError, onBack = viewModel::closeSourceDetail)
        }
        return true
    }

    return false
}

@Composable
private fun MeasuredUnifiedNewsDetailRoute(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    onTopic: ((String) -> Unit)? = null,
    onRecoverArticleAi: ((String) -> Unit)? = null,
): Boolean {
    val visible = state.selectedHotNews != null || state.selectedRemoteArticle != null || state.selectedRemoteDigest != null ||
        (state.navigationTarget != null && (state.isLoading || state.error != null))
    if (!visible) return false
    val key = state.navigationTarget ?: state.selectedHotNews ?: PerformanceScreen.NEWS_DETAIL
    val visit = rememberUiVisit(PerformanceScreen.NEWS_DETAIL, key)
    MeasuredUi(visit) { UnifiedNewsDetailRoute(state, viewModel, onTopic, onRecoverArticleAi) }
    return true
}

@Composable
private fun UnifiedNewsMainPageRoute(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    settingsViewModel: SettingsViewModel,
    onArticleClick: (Long) -> Unit,
    onMyClick: () -> Unit,
    avatarBadgeCount: Int,
    onBriefing: (Long) -> Unit,
    onHeadlineTasks: (Long, Long) -> Unit,
    onOpportunities: () -> Unit,
    onOpportunity: (String) -> Unit,
    onTopic: (String) -> Unit = {},
    onOpenHotNewsSettings: (String?) -> Unit = {},
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
) {
    BackHandler(enabled = state.page != UnifiedNewsPage.SUMMARY) {
        viewModel.switchPage(UnifiedNewsPage.SUMMARY)
    }
    BackHandler(enabled = state.page == UnifiedNewsPage.SUMMARY && state.isSearchVisible) {
        viewModel.closeSearch()
    }

    when (state.page) {
        UnifiedNewsPage.SUMMARY -> UnifiedNewsSummaryPage(
            state, viewModel, onArticleClick, onMyClick, avatarBadgeCount, onBriefing,
            onOpportunities, onOpportunity, onTopic, onOpenHotNewsSettings,
            onHeadlineTasks = onHeadlineTasks,
        )
        UnifiedNewsPage.LOCAL_ARTICLES -> ArticleListScreen(
            onArticleClick = onArticleClick,
            onBack = { viewModel.switchPage(UnifiedNewsPage.SUMMARY) },
            reserveHomeBottomBar = true,
        )
        UnifiedNewsPage.LOCAL_FAVORITES -> ArticleListScreen(
            onArticleClick = onArticleClick,
            onBack = { viewModel.switchPage(UnifiedNewsPage.SUMMARY) },
            showFavoritesOnly = true,
            lockFavoritesFilter = true,
            reserveHomeBottomBar = true,
        )
        UnifiedNewsPage.SETTINGS -> SettingsScreen(
            settingsViewModel,
            onBack = { viewModel.switchPage(UnifiedNewsPage.SUMMARY) },
            onOpenXFavoritesRss = onOpenXFavoritesRss,
        )
    }
}

@Composable
private fun UnifiedNewsSummaryPage(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    onArticleClick: (Long) -> Unit,
    onMyClick: () -> Unit,
    avatarBadgeCount: Int,
    onBriefing: (Long) -> Unit,
    onOpportunities: () -> Unit,
    onOpportunity: (String) -> Unit,
    onTopic: (String) -> Unit = {},
    onOpenHotNewsSettings: (String?) -> Unit = {},
    onHeadlineTasks: (Long, Long) -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    val runningMessage by rememberUpdatedState(stringResource(R.string.news_focus_background_running))
    val startedMessage by rememberUpdatedState(stringResource(R.string.news_focus_background_started))
    LaunchedEffect(viewModel, snackbar) {
        viewModel.state.map { it.manualRefreshNotice }.filterNotNull().collect { notice ->
            viewModel.clearManualRefreshNotice()
            snackbar.showSnackbar(if (notice == NewsManualRefreshNotice.ALREADY_RUNNING) runningMessage else startedMessage)
        }
    }
    val pages = remember(state.remoteSources, state.externalFavoriteSources) { unifiedNewsSourcePages(state) }
    val currentPages = rememberUpdatedState(pages)
    val pagerState = rememberUnifiedNewsSourcePager(
        currentPages, state.sourceSelection, { viewModel.state.value.sourceSelection }, viewModel::selectNewsPage,
    )
    val pageKey = remember(currentPages) { unifiedNewsSourcePagerKey(currentPages) }
    val selectedKey = unifiedNewsSourcePageKey(state.sourceSelection)
    val pageVisit = rememberUiVisit(performanceScreen(state.sourceSelection), selectedKey)
    val scrollRequests = remember { mutableStateMapOf<String, Int>() }
    val refreshRequests = remember { mutableStateMapOf<String, Int>() }
    LaunchedEffect(state.scrollToTopRequestKey) {
        scrollRequests[selectedKey] = state.scrollToTopRequestKey
    }
    LaunchedEffect(state.localArticleRefreshRequestKey) {
        refreshRequests[selectedKey] = state.localArticleRefreshRequestKey
    }
    val headerTabs = unifiedNewsHeaderTabs(pages) { index ->
        val target = pages[index]
        pagerState.selectUnifiedNewsTab(
            index, unifiedNewsSourcePageKey(target) == unifiedNewsSourcePageKey(viewModel.state.value.sourceSelection),
            onSelect = { viewModel.selectNewsPage(target) }, onReselect = viewModel::requestScrollToTop,
        )
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            val displayedIndex = pagerState.currentPage.coerceIn(pages.indices)
            UnifiedNewsTopBar(
                state = state,
                viewModel = viewModel,
                activeSelection = pages[displayedIndex],
                tabs = headerTabs,
                selectedTabIndex = displayedIndex,
                onOpportunities = onOpportunities,
                onManageHotNews = { onOpenHotNewsSettings(null) },
            )
        },
    ) { innerPadding ->
        val modifier = Modifier.padding(innerPadding)
        Column(modifier = modifier.fillMaxSize()) {
            val refreshMessage = state.manualRefreshMessage ?: state.error ?: state.auxiliaryReadError
            if (!refreshMessage.isNullOrBlank()) {
                NewsStatusBanner(
                    message = refreshMessage,
                    modifier = Modifier.fillMaxWidth()
                        .padding(start = Spacing.m, end = Spacing.m, top = Spacing.xs, bottom = Spacing.s),
                )
            }
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                key = pageKey,
            ) { page ->
                val selection = currentPages.value.getOrNull(page) ?: return@HorizontalPager
                val pageKey = unifiedNewsSourcePageKey(selection)
                val pageState = unifiedNewsSourcePageState(state, selection, scrollRequests[pageKey] ?: 0, refreshRequests[pageKey] ?: 0)
                MeasuredUi(pageVisit.takeIf { pageKey == selectedKey }) {
                    when (selection) {
                        UnifiedNewsSourceSelection.Summary -> UnifiedNewsHeadlinesContent(pageState, viewModel, onBriefing, onHeadlineTasks)
                        UnifiedNewsSourceSelection.Opportunities -> UnifiedNewsOpportunitiesContent(
                            pageState, onOpportunities, onOpportunity, onTopic,
                            onArticleClick = onArticleClick,
                            onRefreshConsumed = viewModel::clearOpportunityRefreshRequest,
                        )
                        UnifiedNewsSourceSelection.Hotlists -> HotNewsContent(
                            state = pageState,
                            viewModel = viewModel,
                            isActive = pageKey == selectedKey,
                            onOpenSourceSettings = { platform -> onOpenHotNewsSettings(platform?.key) },
                        )
                        is UnifiedNewsSourceSelection.RemoteSource -> UnifiedNewsSourceArticleContent(pageState, selection, viewModel, isActive = pageKey == selectedKey)
                        is UnifiedNewsSourceSelection.ExternalFavoriteSource -> ArticleListScreen(
                            isActive = pageKey == selectedKey,
                            onArticleClick = onArticleClick,
                            showTopBar = false,
                            viewModelKey = pageKey,
                            refreshRequestKey = pageState.localArticleRefreshRequestKey,
                            externalFavoriteSourceId = selection.id,
                            embeddedSearchQuery = pageState.searchQuery,
                            scrollToTopRequestKey = pageState.scrollToTopRequestKey,
                            reserveHomeBottomBar = true,
                        )
                        UnifiedNewsSourceSelection.Favorites -> ArticleListScreen(
                            isActive = pageKey == selectedKey,
                            onArticleClick = onArticleClick,
                            showTopBar = false,
                            showFavoritesOnly = true,
                            lockFavoritesFilter = true,
                            viewModelKey = pageKey,
                            refreshRequestKey = pageState.localArticleRefreshRequestKey,
                            embeddedSearchQuery = pageState.searchQuery,
                            scrollToTopRequestKey = pageState.scrollToTopRequestKey,
                            reserveHomeBottomBar = true,
                        )
                        UnifiedNewsSourceSelection.LocalArticles -> ArticleListScreen(
                            isActive = pageKey == selectedKey,
                            onArticleClick = onArticleClick,
                            showTopBar = false,
                            viewModelKey = pageKey,
                            refreshRequestKey = pageState.localArticleRefreshRequestKey,
                            embeddedSearchQuery = pageState.searchQuery,
                            scrollToTopRequestKey = pageState.scrollToTopRequestKey,
                            reserveHomeBottomBar = true,
                        )
                    }
                }
            }
        }
    }
}

private fun performanceScreen(selection: UnifiedNewsSourceSelection): PerformanceScreen = when (selection) {
    UnifiedNewsSourceSelection.Summary -> PerformanceScreen.NEWS_FEED
    UnifiedNewsSourceSelection.Opportunities -> PerformanceScreen.NEWS_OPPORTUNITIES
    UnifiedNewsSourceSelection.Hotlists -> PerformanceScreen.NEWS_HOTLISTS
    is UnifiedNewsSourceSelection.RemoteSource -> PerformanceScreen.NEWS_SOURCE
    is UnifiedNewsSourceSelection.ExternalFavoriteSource -> PerformanceScreen.ARTICLE_EXTERNAL_LIST
    UnifiedNewsSourceSelection.LocalArticles -> PerformanceScreen.ARTICLE_LIST
    UnifiedNewsSourceSelection.Favorites -> PerformanceScreen.ARTICLE_FAVORITES
}

@Composable
private fun UnifiedNewsTopBar(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    activeSelection: UnifiedNewsSourceSelection,
    tabs: List<HomeCompactTab>,
    selectedTabIndex: Int,
    onOpportunities: () -> Unit,
    onManageHotNews: () -> Unit,
) {
    if (state.isSearchVisible) {
        UnifiedNewsSearchTopBar(
            query = state.searchQuery,
            onQueryChange = viewModel::search,
            onClose = viewModel::closeSearch,
        )
    } else {
        val extraActions = unifiedNewsTabMenuActions(
            activeSelection = activeSelection,
            state = state,
            onOpportunities = onOpportunities,
            onSelectHotNewsPlatform = viewModel::selectHotNewsPlatform,
            onManageHotNews = onManageHotNews,
        )
        // The embedded article list has no top bar of its own.
        val articleActions = if (activeSelection == UnifiedNewsSourceSelection.LocalArticles) {
            val articles = koinViewModel<com.dailysatori.ui.feature.article.ArticlesViewModel>(
                key = unifiedNewsSourcePageKey(activeSelection),
            )
            listOf(PageAction("添加文章", Icons.Default.Add, onClick = { articles.editAddUrl("") }))
        } else emptyList()
        NewsFocusHeader(
            tabs = tabs,
            selectedTabIndex = selectedTabIndex,
            onSearch = viewModel::toggleSearch,
            onRefresh = {
                if (unifiedNewsSourcePageKey(activeSelection) != unifiedNewsSourcePageKey(viewModel.state.value.sourceSelection)) {
                    viewModel.selectNewsPage(activeSelection)
                }
                viewModel.refreshSelectedSource()
            },
            extraActions = extraActions + articleActions,
        )
    }
}

@Composable
internal fun unifiedNewsTabMenuActions(
    activeSelection: UnifiedNewsSourceSelection,
    state: UnifiedNewsState,
    onOpportunities: () -> Unit,
    onSelectHotNewsPlatform: (com.dailysatori.service.hotnews.HotNewsPlatform?) -> Unit,
    onManageHotNews: (() -> Unit)? = null,
): List<PageAction> = when (activeSelection) {
    UnifiedNewsSourceSelection.Opportunities -> listOf(
        PageAction(
            label = stringResource(R.string.my_space_recommendations_title),
            icon = Icons.Outlined.Lightbulb,
            onClick = onOpportunities,
        ),
    )
    UnifiedNewsSourceSelection.Hotlists -> buildList {
        if (onManageHotNews != null) {
            add(PageAction(label = stringResource(R.string.news_hotnews_manage), onClick = onManageHotNews))
        }
        if (state.hotNewsBoards.isEmpty()) return@buildList
        add(
            PageAction(
                label = stringResource(R.string.news_hotnews_all_platforms),
                icon = Icons.Default.Check.takeIf { state.selectedHotNewsPlatform == null },
                onClick = { onSelectHotNewsPlatform(null) },
            ),
        )
        state.hotNewsBoards.forEach { board ->
            add(
                PageAction(
                    label = board.platform.displayName,
                    icon = Icons.Default.Check.takeIf { state.selectedHotNewsPlatform == board.platform },
                    onClick = { onSelectHotNewsPlatform(board.platform) },
                ),
            )
        }
    }
    else -> emptyList()
}

@Composable
private fun unifiedNewsHeaderTabs(pages: List<UnifiedNewsSourceSelection>, onSelect: (Int) -> Unit): List<HomeCompactTab> {
    val summaryTitle = androidx.compose.ui.res.stringResource(com.dailysatori.R.string.news_focus_tab)
    return pages.mapIndexed { index, selection ->
        val title = when (selection) {
            UnifiedNewsSourceSelection.Summary -> summaryTitle
            UnifiedNewsSourceSelection.Opportunities -> stringResource(R.string.news_focus_opportunities_tab)
            UnifiedNewsSourceSelection.Hotlists -> stringResource(R.string.news_hotlists_tab)
            is UnifiedNewsSourceSelection.RemoteSource -> selection.name
            is UnifiedNewsSourceSelection.ExternalFavoriteSource -> selection.name
            UnifiedNewsSourceSelection.LocalArticles -> stringResource(R.string.news_manual_tab)
            UnifiedNewsSourceSelection.Favorites -> stringResource(R.string.news_favorites_tab)
        }
        HomeCompactTab(title) { onSelect(index) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnifiedNewsSearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    TopAppBar(
        expandedHeight = Height.appBar,
        windowInsets = TopAppBarDefaults.windowInsets,
        title = {
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { }),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { innerTextField ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().height(Height.searchBar),
                        shape = RoundedCornerShape(Radius.circular),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = androidx.compose.foundation.BorderStroke(com.dailysatori.ui.theme.BorderWidth.xs, MaterialTheme.colorScheme.outline),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize().padding(start = Spacing.m, end = Spacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                        ) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = "搜索",
                                modifier = Modifier.size(IconSize.s),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (query.isEmpty()) {
                                    Text(
                                        text = "搜索",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                innerTextField()
                            }
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(Height.buttonSmall)) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "清除",
                                        modifier = Modifier.size(IconSize.s),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                },
            )
        },
        actions = {
            TextButton(onClick = onClose) {
                Text("取消")
            }
            com.dailysatori.ui.component.appbar.AssistantTopBarAction()
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            scrolledContainerColor = MaterialTheme.colorScheme.background,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            actionIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    )
}

@Composable
private fun UnifiedNewsSourceDetailLoadingScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    AppScaffold(title = "来源详情", onBack = onBack) { modifier ->
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            LoadingIndicator()
        }
    }
}

@Composable
private fun UnifiedNewsSourceDetailErrorScreen(message: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    AppScaffold(title = "来源详情", onBack = onBack) { modifier ->
        Box(modifier = modifier.fillMaxSize().padding(Spacing.m), contentAlignment = Alignment.Center) {
            EmptyState(
                icon = Icons.AutoMirrored.Filled.Article,
                title = "来源详情加载失败",
                subtitle = message,
            )
        }
    }
}

@Composable
private fun UnifiedNewsMenu(viewModel: UnifiedNewsViewModel) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(MoreActionsIcon, contentDescription = "更多") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            MenuItem("本地收藏", Icons.Default.Bookmark) { viewModel.switchPage(UnifiedNewsPage.LOCAL_FAVORITES); expanded = false }
        }
    }
}

@Composable
private fun MenuItem(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(text) }, leadingIcon = { Icon(icon, contentDescription = null) }, onClick = onClick)
}
