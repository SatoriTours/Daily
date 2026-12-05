package com.dailysatori.ui.feature.settings.contentsources

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.settings.SettingsActionRow
import com.dailysatori.ui.component.settings.SettingsCard
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.feature.settings.externalfavorites.ExternalFavoritesSettingsScreen
import com.dailysatori.ui.feature.settings.hotnews.HotNewsSettingsScreen
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsSettingsScreen
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel

private enum class ContentSourceDestination {
    LIST,
    ADD_SOURCE,
    REMOTE_RSS,
    GITHUB_FAVORITES,
    HOT_NEWS,
}

@Composable
fun ContentSourcesSettingsScreen(
    onBack: () -> Unit,
    onOpenArticleAiTasks: (() -> Unit)? = null,
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
    xRssSwitchedNotice: String? = null,
    onConsumeXRssSwitchedNotice: () -> Unit = {},
    viewModel: ContentSourcesSettingsViewModel = koinViewModel(),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val lifecycleOwner = LocalLifecycleOwner.current
    var destination by rememberSaveable { mutableStateOf(ContentSourceDestination.LIST) }
    var openRemoteAdd by rememberSaveable { mutableStateOf(false) }
    var openGitHubAdd by rememberSaveable { mutableStateOf(false) }

    val returnToList: () -> Unit = {
        destination = ContentSourceDestination.LIST
        openRemoteAdd = false
        openGitHubAdd = false
        viewModel.load()
    }

    LaunchedEffect(Unit) {
        viewModel.load()
    }

    LaunchedEffect(xRssSwitchedNotice) {
        val notice = xRssSwitchedNotice ?: return@LaunchedEffect
        destination = ContentSourceDestination.LIST
        openRemoteAdd = false
        openGitHubAdd = false
        viewModel.load()
        viewModel.showNotice(notice)
        onConsumeXRssSwitchedNotice()
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.load()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(enabled = destination != ContentSourceDestination.LIST) {
        returnToList()
    }

    when (destination) {
        ContentSourceDestination.LIST -> ContentSourcesListPage(
            state = state,
            onBack = onBack,
            onConsumeNotice = viewModel::consumeNotice,
            onAddSource = { destination = ContentSourceDestination.ADD_SOURCE },
            onRowClick = { row ->
                when (row.kind) {
                    ContentSourceRowKind.X_FAVORITES -> row.sourceId?.let { id ->
                        onOpenXFavoritesRss?.invoke(id)
                    }
                    ContentSourceRowKind.REMOTE_RSS,
                    ContentSourceRowKind.REMOTE_RSS_EMPTY,
                    -> {
                        openRemoteAdd = false
                        destination = ContentSourceDestination.REMOTE_RSS
                    }
                    ContentSourceRowKind.GITHUB_STARS -> {
                        openGitHubAdd = false
                        destination = ContentSourceDestination.GITHUB_FAVORITES
                    }
                    ContentSourceRowKind.GITHUB_STARS_EMPTY -> {
                        openGitHubAdd = true
                        destination = ContentSourceDestination.GITHUB_FAVORITES
                    }
                }
            },
            canOpenXSettings = onOpenXFavoritesRss != null,
            onOpenHotNews = { destination = ContentSourceDestination.HOT_NEWS },
            onOpenFavoritesManager = {
                openGitHubAdd = false
                destination = ContentSourceDestination.GITHUB_FAVORITES
            },
        )

        ContentSourceDestination.ADD_SOURCE -> AddContentSourceScreen(
            onBack = returnToList,
            onAddNewsRss = {
                openRemoteAdd = true
                destination = ContentSourceDestination.REMOTE_RSS
            },
            onAddXFavoritesRss = onOpenXFavoritesRss?.let { openX -> { openX(null) } },
            onConnectGitHub = {
                openGitHubAdd = true
                destination = ContentSourceDestination.GITHUB_FAVORITES
            },
        )

        ContentSourceDestination.REMOTE_RSS -> RemoteNewsSettingsScreen(
            onBack = returnToList,
            onOpenArticleAiTasks = onOpenArticleAiTasks,
            initialOpenAdd = openRemoteAdd,
        )

        ContentSourceDestination.GITHUB_FAVORITES -> ExternalFavoritesSettingsScreen(
            onBack = returnToList,
            initialOpenGitHub = openGitHubAdd,
            onOpenXFavoritesRss = onOpenXFavoritesRss,
            xRssSwitchedNotice = xRssSwitchedNotice,
            onConsumeXRssSwitchedNotice = onConsumeXRssSwitchedNotice,
        )

        ContentSourceDestination.HOT_NEWS -> HotNewsSettingsScreen(onBack = returnToList)
    }
}

@Composable
private fun ContentSourcesListPage(
    state: ContentSourcesSettingsState,
    onBack: () -> Unit,
    onConsumeNotice: () -> Unit,
    onAddSource: () -> Unit,
    onRowClick: (ContentSourceRowUi) -> Unit,
    canOpenXSettings: Boolean = true,
    onOpenHotNews: () -> Unit,
    onOpenFavoritesManager: () -> Unit,
) {
    val snackbarHost = remember { SnackbarHostState() }
    LaunchedEffect(state.snackbarMessage) {
        val message = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHost.showSnackbar(message)
        onConsumeNotice()
    }

    SettingsScaffold(
        title = "内容来源",
        onBack = onBack,
        snackbarHost = { SnackbarHost(snackbarHost) },
        pageActions = listOf(
            PageAction(
                label = "新增来源",
                icon = Icons.Default.Add,
                onClick = onAddSource,
            ),
        ),
    ) { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.m, vertical = Spacing.m)
                .performanceContent(),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            ContentSourceGroupSection(
                icon = Icons.Outlined.RssFeed,
                title = "RSS 订阅",
                rows = state.rssRows,
                canOpenXSettings = canOpenXSettings,
                onRowClick = onRowClick,
            )

            ContentSourceGroupSection(
                icon = Icons.Outlined.Link,
                title = "账号直连",
                rows = state.directRows,
                canOpenXSettings = canOpenXSettings,
                onRowClick = onRowClick,
            )

            ContentSourceManageSection(
                hotNewsEnabledCount = state.hotNewsEnabledCount,
                hotNewsTotalCount = state.hotNewsTotalCount,
                hasExternalFavorites = state.hasExternalFavorites,
                onOpenHotNews = onOpenHotNews,
                onOpenFavoritesManager = onOpenFavoritesManager,
            )

            Spacer(Modifier.height(Spacing.s))
        }
    }
}

@Composable
fun AddContentSourceScreen(
    onBack: () -> Unit,
    onAddNewsRss: () -> Unit,
    onAddXFavoritesRss: (() -> Unit)?,
    onConnectGitHub: () -> Unit,
) {
    SettingsScaffold(
        title = "新增来源",
        onBack = onBack,
    ) { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.m, vertical = Spacing.m)
                .performanceContent(),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.RssFeed,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(IconSize.xs),
                    )
                    Text(
                        text = "RSS 订阅",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SettingsCard {
                    SettingsActionRow(
                        title = "新闻 RSS",
                        description = "媒体、博客或自定义 RSS / Atom 订阅",
                        onClick = onAddNewsRss,
                        showDivider = onAddXFavoritesRss != null,
                    )
                    if (onAddXFavoritesRss != null) {
                        SettingsActionRow(
                            title = "X 收藏 RSS",
                            description = "私有 RSS 订阅 X 收藏 · 仅当前窗口",
                            onClick = onAddXFavoritesRss,
                            showDivider = false,
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Link,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(IconSize.xs),
                    )
                    Text(
                        text = "账号直连",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SettingsCard {
                    SettingsActionRow(
                        title = "GitHub Stars",
                        description = "使用 GitHub API 账号直连同步 Star 列表",
                        onClick = onConnectGitHub,
                        showDivider = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun ContentSourceGroupSection(
    icon: ImageVector,
    title: String,
    rows: List<ContentSourceRowUi>,
    canOpenXSettings: Boolean,
    onRowClick: (ContentSourceRowUi) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(IconSize.xs),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SettingsCard {
            rows.forEachIndexed { index, row ->
                ContentSourceCompactRow(
                    row = row,
                    enabled = row.kind != ContentSourceRowKind.X_FAVORITES || canOpenXSettings,
                    showDivider = index < rows.lastIndex,
                    onClick = { onRowClick(row) },
                )
            }
        }
    }
}

@Composable
private fun ContentSourceCompactRow(
    row: ContentSourceRowUi,
    enabled: Boolean = true,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = Height.listItem + Spacing.s)
                    .padding(horizontal = Spacing.m, vertical = Spacing.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s + Spacing.xs),
            ) {
                ContentSourceRowBadge(kind = row.kind)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
                ) {
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = row.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
                ) {
                    Text(
                        text = row.statusText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (row.needsAttention) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (row.needsAttention) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = if (row.needsAttention) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(IconSize.s),
                    )
                }
            }
            if (showDivider) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = Spacing.m + IconSize.xl + Spacing.s + Spacing.xs, end = Spacing.m),
                    thickness = BorderWidth.xs,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}

@Composable
private fun ContentSourceRowBadge(kind: ContentSourceRowKind) {
    val isX = kind == ContentSourceRowKind.X_FAVORITES
    Surface(
        modifier = Modifier.size(IconSize.xl),
        shape = RoundedCornerShape(Radius.s),
        color = if (isX) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
        border = if (isX) BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outlineVariant) else null,
    ) {
        Box(contentAlignment = Alignment.Center) {
            when (kind) {
                ContentSourceRowKind.X_FAVORITES -> XBrandMark(
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(IconSize.s),
                )
                ContentSourceRowKind.REMOTE_RSS,
                ContentSourceRowKind.REMOTE_RSS_EMPTY,
                -> Icon(
                    imageVector = Icons.Outlined.RssFeed,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.s),
                )
                ContentSourceRowKind.GITHUB_STARS,
                ContentSourceRowKind.GITHUB_STARS_EMPTY,
                -> Icon(
                    imageVector = Icons.Default.Code,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.s),
                )
            }
        }
    }
}

@Composable
private fun ContentSourceManageSection(
    hotNewsEnabledCount: Int,
    hotNewsTotalCount: Int,
    hasExternalFavorites: Boolean,
    onOpenHotNews: () -> Unit,
    onOpenFavoritesManager: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(
                imageVector = Icons.Outlined.Hub,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(IconSize.xs),
            )
            Text(
                text = "来源管理",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SettingsCard {
            SettingsActionRow(
                title = "平台 RSS",
                description = "已启用 $hotNewsEnabledCount/$hotNewsTotalCount",
                onClick = onOpenHotNews,
                showDivider = hasExternalFavorites,
            )
            if (hasExternalFavorites) {
                SettingsActionRow(
                    title = "收藏同步状态与管理",
                    description = "查看同步进度、手动同步、启停或删除已连接收藏",
                    onClick = onOpenFavoritesManager,
                    showDivider = false,
                )
            }
        }
    }
}
