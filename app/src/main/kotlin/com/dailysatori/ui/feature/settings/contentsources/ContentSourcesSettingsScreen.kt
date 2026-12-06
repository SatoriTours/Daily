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
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.koinInject
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.service.contentsource.ContentSourceKind
import com.dailysatori.service.contentsource.LogicalContentSource
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.settings.SettingsActionRow
import com.dailysatori.ui.component.settings.SettingsCard
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel

private enum class ContentSourceDestination {
    LIST,
    ADD_SOURCE,
}

/** Where a row sends the user: the subscription that currently pulls the content. */
private sealed interface SourceTarget {
    data class XSource(val sourceId: Long?) : SourceTarget
    data class External(val sourceId: Long?, val addPlatform: String? = null) : SourceTarget
    data class News(val sourceId: Long?, val addTransport: String? = null) : SourceTarget
}

@Composable
fun ContentSourcesSettingsScreen(
    onBack: () -> Unit,
    onOpenArticleAiTasks: (() -> Unit)? = null,
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
    onOpenExternalSource: ((Long?, String?) -> Unit)? = null,
    onOpenNewsSource: ((Long?, String?) -> Unit)? = null,
    onOpenHotNews: (() -> Unit)? = null,
    viewModel: ContentSourcesSettingsViewModel = koinViewModel(),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val lifecycleOwner = LocalLifecycleOwner.current
    var destination by rememberSaveable { mutableStateOf(ContentSourceDestination.LIST) }

    val returnToList: () -> Unit = {
        destination = ContentSourceDestination.LIST
        viewModel.load()
    }

    LaunchedEffect(Unit) { viewModel.load() }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.load()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(enabled = destination != ContentSourceDestination.LIST) { returnToList() }

    val openTarget: (SourceTarget) -> Unit = { target ->
        when (target) {
            is SourceTarget.XSource -> onOpenXFavoritesRss?.invoke(target.sourceId)
            is SourceTarget.External -> onOpenExternalSource?.invoke(target.sourceId, target.addPlatform)
            is SourceTarget.News -> onOpenNewsSource?.invoke(target.sourceId, target.addTransport)
        }
    }

    when (destination) {
        ContentSourceDestination.LIST -> ContentSourcesListPage(
            state = state,
            onBack = onBack,
            onConsumeNotice = viewModel::consumeNotice,
            onAddSource = { destination = ContentSourceDestination.ADD_SOURCE },
            onOpen = { row ->
                if (row.opensExternalDetail()) {
                    SourceTarget.External(row.externalSourceId)
                } else if (row.remoteSourceId != null) {
                    SourceTarget.News(row.remoteSourceId)
                } else {
                    SourceTarget.XSource(row.externalSourceId)
                }
            },
            openTarget = openTarget,
            linkCandidates = viewModel::linkCandidates,
            onLink = viewModel::link,
            linkSideCounts = viewModel::linkSideCounts,
            onSetActiveSide = viewModel::setActiveSide,
            onUnlink = viewModel::unlink,
            onOpenHotNews = onOpenHotNews ?: {},
            onOpenArticleAiTasks = onOpenArticleAiTasks,
        )

        ContentSourceDestination.ADD_SOURCE -> AddContentSourceScreen(
            onBack = returnToList,
            onXApi = { returnToList(); openTarget(SourceTarget.External(null, "x")) },
            onXRss = { returnToList(); openTarget(SourceTarget.XSource(null)) },
            onGitHubApi = { returnToList(); openTarget(SourceTarget.External(null, "github")) },
            onGitHubRss = { returnToList(); openTarget(SourceTarget.External(null, "github-rss")) },
            onNewsRss = { returnToList(); openTarget(SourceTarget.News(null, "rss")) },
            onNewsApi = { returnToList(); openTarget(SourceTarget.News(null, "api")) },
        )
    }
}

@Composable
private fun ContentSourcesListPage(
    state: ContentSourcesSettingsState,
    onBack: () -> Unit,
    onConsumeNotice: () -> Unit,
    onAddSource: () -> Unit,
    onOpen: (LogicalContentSource) -> SourceTarget,
    openTarget: (SourceTarget) -> Unit,
    linkCandidates: (LogicalContentSource) -> List<LinkCandidateUi>,
    onLink: (LinkCandidateUi, ContentSourceLinkSide) -> Unit,
    linkSideCounts: (LinkCandidateUi) -> Pair<Long, Long>,
    onSetActiveSide: (LogicalContentSource, ContentSourceLinkSide) -> Unit,
    onUnlink: (LogicalContentSource) -> Unit,
    onOpenHotNews: () -> Unit,
    onOpenArticleAiTasks: (() -> Unit)?,
) {
    val i18n: I18nService = koinInject()
    val snackbarHost = remember { SnackbarHostState() }
    var linkingRow by remember { mutableStateOf<LogicalContentSource?>(null) }
    var pendingLink by remember { mutableStateOf<Pair<LogicalContentSource, LinkCandidateUi>?>(null) }
    var unlinkRow by remember { mutableStateOf<LogicalContentSource?>(null) }

    LaunchedEffect(state.notice) {
        val notice = state.notice ?: return@LaunchedEffect
        val message = notice.arg?.let { i18n.t(notice.key, it) } ?: i18n.t(notice.key)
        snackbarHost.showSnackbar(message)
        onConsumeNotice()
    }

    SettingsScaffold(
        title = i18n.t("content_sources.title"),
        onBack = onBack,
        snackbarHost = { SnackbarHost(snackbarHost) },
        pageActions = listOf(PageAction(label = i18n.t("content_sources.add"), icon = Icons.Default.Add, onClick = onAddSource)),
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
            ContentSourceGroup(
                icon = Icons.Outlined.RssFeed,
                title = i18n.t("content_sources.group_accounts"),
                rows = state.sources.filter { it.externalSourceId != null || it.kind != ContentSourceKind.NEWS_FEED },
                onOpen = { openTarget(onOpen(it)) },
                linkCandidates = linkCandidates,
                canLink = { state.canLinkAccountRow },
                onStartLink = { linkingRow = it },
                onSetActiveSide = onSetActiveSide,
                onStartUnlink = { unlinkRow = it },
            )

            ContentSourceGroup(
                icon = Icons.Outlined.RssFeed,
                title = i18n.t("content_sources.group_news"),
                rows = state.sources.filter { it.externalSourceId == null && it.kind == ContentSourceKind.NEWS_FEED },
                onOpen = { openTarget(onOpen(it)) },
                linkCandidates = linkCandidates,
                canLink = { state.canLinkNewsRow },
                onStartLink = { linkingRow = it },
                onSetActiveSide = onSetActiveSide,
                onStartUnlink = { unlinkRow = it },
            )

            ContentSourceManageSection(
                hotNewsEnabledCount = state.hotNewsEnabledCount,
                hotNewsTotalCount = state.hotNewsTotalCount,
                onOpenHotNews = onOpenHotNews,
                onOpenArticleAiTasks = onOpenArticleAiTasks,
            )

            Spacer(Modifier.height(Spacing.s))
        }
    }

    linkingRow?.let { row ->
        LinkSourceDialog(
            row = row,
            candidates = linkCandidates(row),
            onDismiss = { linkingRow = null },
            onPick = { candidate -> pendingLink = row to candidate },
        )
    }
    pendingLink?.let { (row, candidate) ->
        val (remoteCount, externalCount) = linkSideCounts(candidate)
        val defaultRemote = remoteCount > 0 && remoteCount >= externalCount
        LinkSideDialog(
            row = row,
            candidate = candidate,
            remoteCount = remoteCount,
            externalCount = externalCount,
            defaultRemote = defaultRemote,
            onDismiss = { pendingLink = null },
            onPick = { side ->
                pendingLink = null
                linkingRow = null
                onLink(candidate, side)
            },
        )
    }
    unlinkRow?.let { row ->
        AlertDialog(
            onDismissRequest = { unlinkRow = null },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            title = { Text(i18n.t("content_sources.unlink_title"), style = MaterialTheme.typography.titleMedium) },
            text = { Text(i18n.t("content_sources.unlink_body")) },
            confirmButton = {
                TextButton(onClick = { unlinkRow = null; onUnlink(row) }) {
                    Text(i18n.t("content_sources.unlink_confirm"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { unlinkRow = null }) { Text(i18n.t("content_sources.cancel")) } },
        )
    }
}

@Composable
private fun LinkSourceDialog(
    row: LogicalContentSource,
    candidates: List<LinkCandidateUi>,
    onDismiss: () -> Unit,
    onPick: (LinkCandidateUi) -> Unit,
) {
    val i18n: I18nService = koinInject()
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        title = { Text(i18n.t("content_sources.link_title"), style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Text(
                    if (row.externalSourceId != null) {
                        i18n.t("content_sources.link_body_account", row.title)
                    } else {
                        i18n.t("content_sources.link_body_news", row.title)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (candidates.isEmpty()) {
                    Text(i18n.t("content_sources.link_empty"), style = MaterialTheme.typography.bodyMedium)
                } else {
                    candidates.take(8).forEach { candidate ->
                        SettingsActionRow(
                            title = candidate.label,
                            description = candidate.detail,
                            onClick = { onPick(candidate) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * Second step of linking: both persisted sides with their real item counts, and the user picks the
 * one that keeps pulling. The other side is only paused from pulling.
 */
@Composable
private fun LinkSideDialog(
    row: LogicalContentSource,
    candidate: LinkCandidateUi,
    remoteCount: Long,
    externalCount: Long,
    defaultRemote: Boolean,
    onDismiss: () -> Unit,
    onPick: (ContentSourceLinkSide) -> Unit,
) {
    val i18n: I18nService = koinInject()
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        title = { Text(i18n.t("content_sources.link_side_title"), style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Text(
                    i18n.t("content_sources.link_side_body"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SettingsActionRow(
                    title = i18n.t("content_sources.link_by_account"),
                    description = (row.title.ifBlank { "收藏账号" }) + " · " + externalCount + " 条",
                    onClick = { onPick(ContentSourceLinkSide.EXTERNAL) },
                    trailing = if (!defaultRemote) {
                        { Text(i18n.t("content_sources.recommended"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                    } else null,
                )
                SettingsActionRow(
                    title = i18n.t("content_sources.link_by_news"),
                    description = candidate.label + " · " + remoteCount + " 条",
                    onClick = { onPick(ContentSourceLinkSide.REMOTE) },
                    showDivider = false,
                    trailing = if (defaultRemote) {
                        { Text(i18n.t("content_sources.recommended"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                    } else null,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(i18n.t("content_sources.cancel")) } },
    )
}

@Composable
private fun ContentSourceGroup(
    icon: ImageVector,
    title: String,
    rows: List<LogicalContentSource>,
    onOpen: (LogicalContentSource) -> Unit,
    linkCandidates: (LogicalContentSource) -> List<LinkCandidateUi>,
    canLink: () -> Boolean,
    onStartLink: (LogicalContentSource) -> Unit,
    onSetActiveSide: (LogicalContentSource, ContentSourceLinkSide) -> Unit,
    onStartUnlink: (LogicalContentSource) -> Unit,
) {
    if (rows.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(IconSize.xs))
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SettingsCard {
            rows.forEachIndexed { index, row ->
                ContentSourceRow(
                    row = row,
                    showDivider = index < rows.lastIndex,
                    onOpen = { onOpen(row) },
                    canLink = canLink(),
                    onStartLink = { onStartLink(row) },
                    onSetActiveSide = { side -> onSetActiveSide(row, side) },
                    onStartUnlink = { onStartUnlink(row) },
                )
            }
        }
    }
}

@Composable
private fun ContentSourceRow(
    row: LogicalContentSource,
    showDivider: Boolean,
    onOpen: () -> Unit,
    canLink: Boolean,
    onStartLink: () -> Unit,
    onSetActiveSide: (ContentSourceLinkSide) -> Unit,
    onStartUnlink: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    var menuExpanded by remember { mutableStateOf(false) }
    val linked = row.linkId != null
    Surface(onClick = onOpen, color = MaterialTheme.colorScheme.surface) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = Height.listItem + Spacing.s)
                    .padding(start = Spacing.m, top = Spacing.s, bottom = Spacing.s, end = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                ContentSourceBadge(row.kind)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = buildString {
                            if (row.accountLabel.isNotBlank()) append(row.accountLabel).append(" · ")
                            append(
                                if (linked) i18n.t("content_sources.current_prefix", row.activeTransportLabel())
                                else row.protocolLabel(),
                            )
                            if (row.itemCount > 0) append(" · ").append(i18n.t("content_sources.count", row.itemCount))
                            row.otherSideItemCount?.takeIf { it > 0 }?.let {
                                append(" · ").append(i18n.t("content_sources.other_side_count", it))
                            }
                            if (linked) append(" · ").append(i18n.t("content_sources.linked_suffix"))
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = row.statusArg?.let { i18n.t(row.statusKey, it) } ?: i18n.t(row.statusKey),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (row.needsAttention) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (row.needsAttention) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多操作", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text(i18n.t("content_sources.menu_open")) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                            onClick = { menuExpanded = false; onOpen() },
                        )
                        if (!linked && canLink) {
                            DropdownMenuItem(
                                text = { Text(i18n.t("content_sources.menu_link")) },
                                leadingIcon = { Icon(Icons.Default.Link, contentDescription = null) },
                                onClick = { menuExpanded = false; onStartLink() },
                            )
                        }
                        if (linked) {
                            DropdownMenuItem(
                                text = { Text(i18n.t("content_sources.menu_switch")) },
                                leadingIcon = { Icon(Icons.Outlined.Hub, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onSetActiveSide(
                                        if (row.linkActiveSide == ContentSourceLinkSide.REMOTE.value) {
                                            ContentSourceLinkSide.EXTERNAL
                                        } else {
                                            ContentSourceLinkSide.REMOTE
                                        },
                                    )
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(i18n.t("content_sources.menu_unlink"), color = MaterialTheme.colorScheme.error) },
                                onClick = { menuExpanded = false; onStartUnlink() },
                            )
                        }
                    }
                }
            }
            if (showDivider) {
                HorizontalDivider(
                    modifier = Modifier.padding(start = Spacing.m + IconSize.xl + Spacing.s, end = Spacing.m),
                    thickness = BorderWidth.xs,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}

@Composable
private fun ContentSourceBadge(kind: ContentSourceKind) {
    Surface(
        modifier = Modifier.size(IconSize.xl),
        shape = RoundedCornerShape(Radius.s),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Box(contentAlignment = Alignment.Center) {
            when (kind) {
                ContentSourceKind.X_FAVORITES, ContentSourceKind.X_TIMELINE -> XBrandMark(
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(IconSize.s),
                )
                ContentSourceKind.GITHUB_STARS -> Icon(
                    Icons.Default.Code,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.s),
                )
                ContentSourceKind.NEWS_FEED -> Icon(
                    Icons.Outlined.RssFeed,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.s),
                )
            }
        }
    }
}

@Composable
private fun AddContentSourceScreen(
    onBack: () -> Unit,
    onXApi: () -> Unit,
    onXRss: () -> Unit,
    onGitHubApi: () -> Unit,
    onGitHubRss: () -> Unit,
    onNewsRss: () -> Unit,
    onNewsApi: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    SettingsScaffold(title = i18n.t("content_sources.add"), onBack = onBack) { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.m, vertical = Spacing.m)
                .performanceContent(),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            AddSourceSection(title = i18n.t("content_sources.add_x")) {
                SettingsActionRow(
                    title = i18n.t("content_sources.mode_x_api"),
                    description = i18n.t("content_sources.mode_x_api_detail"),
                    onClick = onXApi,
                )
                SettingsActionRow(
                    title = i18n.t("content_sources.mode_rss"),
                    description = i18n.t("content_sources.mode_rss_detail"),
                    onClick = onXRss,
                    showDivider = false,
                )
            }
            AddSourceSection(title = i18n.t("content_sources.add_github")) {
                SettingsActionRow(
                    title = i18n.t("content_sources.mode_gh_api"),
                    description = i18n.t("content_sources.mode_gh_api_detail"),
                    onClick = onGitHubApi,
                )
                SettingsActionRow(
                    title = i18n.t("content_sources.mode_rss"),
                    description = i18n.t("content_sources.mode_gh_rss_detail"),
                    onClick = onGitHubRss,
                    showDivider = false,
                )
            }
            AddSourceSection(title = i18n.t("content_sources.add_news")) {
                SettingsActionRow(
                    title = i18n.t("content_sources.mode_rss"),
                    description = i18n.t("content_sources.mode_news_rss_detail"),
                    onClick = onNewsRss,
                )
                SettingsActionRow(
                    title = i18n.t("content_sources.mode_news_api"),
                    description = i18n.t("content_sources.mode_news_api_detail"),
                    onClick = onNewsApi,
                    showDivider = false,
                )
            }
            Text(
                i18n.t("content_sources.add_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs),
            )
        }
    }
}

@Composable
private fun AddSourceSection(title: String, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.xs),
        )
        SettingsCard { content() }
    }
}

@Composable
private fun ContentSourceManageSection(
    hotNewsEnabledCount: Int,
    hotNewsTotalCount: Int,
    onOpenHotNews: () -> Unit,
    onOpenArticleAiTasks: (() -> Unit)?,
) {
    val i18n: I18nService = koinInject()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(Icons.Outlined.Hub, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(IconSize.xs))
            Text(
                i18n.t("content_sources.manage"),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SettingsCard {
            SettingsActionRow(
                title = i18n.t("content_sources.hot_news"),
                description = i18n.t("content_sources.enabled_count", hotNewsEnabledCount, hotNewsTotalCount),
                onClick = onOpenHotNews,
                showDivider = onOpenArticleAiTasks != null,
            )
            if (onOpenArticleAiTasks != null) {
                SettingsActionRow(
                    title = i18n.t("content_sources.all_articles"),
                    description = i18n.t("content_sources.all_articles_detail"),
                    onClick = onOpenArticleAiTasks,
                    showDivider = false,
                )
            }
        }
    }
}
