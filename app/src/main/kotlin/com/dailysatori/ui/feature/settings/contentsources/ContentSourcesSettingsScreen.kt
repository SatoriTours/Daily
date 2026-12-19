package com.dailysatori.ui.feature.settings.contentsources

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.LogicalContentSource
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.settings.SettingsActionRow
import com.dailysatori.ui.component.settings.SettingsCard
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.feature.settings.hotnews.HotNewsSettingsScreen
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel

private enum class ContentSourceDestination {
    LIST,
    ADD_SOURCE,
    PLATFORM_EDITOR,
}

/** Where a row sends the user: the subscription that currently pulls the content. */
internal sealed interface SourceTarget {
    data class XSource(val sourceId: Long?) : SourceTarget
    data class External(val sourceId: Long?, val addPlatform: String? = null) : SourceTarget
    data class News(val sourceId: Long?, val addTransport: String? = null) : SourceTarget
    data class Platform(val platformKey: String) : SourceTarget
}

/**
 * Where one row leads: a platform row opens that platform's own settings, a linked pair opens the side
 * that currently pulls, and every other row opens its own subscription.
 */
internal fun sourceTargetOf(row: LogicalContentSource): SourceTarget {
    val platformKey = row.platformKey
    val remoteSourceId = row.remoteSourceId
    return when {
        platformKey != null -> SourceTarget.Platform(platformKey)
        // An X bookmark row opens its own detail in both directions: that page is where the stored
        // protocol and the two real actions (authorize API / preview RSS) live. A timeline row is a
        // separate subscription, so it opens that subscription instead.
        row.kind == ContentSourceKind.X_FAVORITES -> SourceTarget.XSource(row.externalSourceId)
        row.opensExternalDetail() -> SourceTarget.External(row.externalSourceId)
        remoteSourceId != null -> SourceTarget.News(remoteSourceId)
        else -> SourceTarget.External(row.externalSourceId)
    }
}

/** One preset plus the protocol the user picked is exactly one create screen. */
internal fun createTarget(preset: ContentSourcePreset, transport: ContentTransportMode): SourceTarget = when (preset) {
    ContentSourcePreset.X_FAVORITES -> when (transport) {
        ContentTransportMode.API -> SourceTarget.External(null, "x")
        ContentTransportMode.RSS -> SourceTarget.XSource(null)
    }

    ContentSourcePreset.GITHUB_STARS -> SourceTarget.External(
        null,
        if (transport == ContentTransportMode.API) "github" else "github-rss",
    )

    ContentSourcePreset.NEWS_SERVICE -> SourceTarget.News(null, if (transport == ContentTransportMode.API) "api" else "rss")
    // A custom address is a plain RSS/Atom subscription, never the JSON API form.
    ContentSourcePreset.CUSTOM_FEED -> SourceTarget.News(null, "custom-rss")
    // The personal timeline is its own subscription: a self-provided feed or its own account
    // authorization, never a bookmark row and never a silent transport choice.
    ContentSourcePreset.X_TIMELINE -> SourceTarget.News(
        null,
        if (transport == ContentTransportMode.API) "x-timeline-api" else "x-timeline-rss",
    )
}

@Composable
fun ContentSourcesSettingsScreen(
    onBack: () -> Unit,
    onOpenArticleAiTasks: (() -> Unit)? = null,
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
    onOpenExternalSource: ((Long?, String?) -> Unit)? = null,
    onOpenNewsSource: ((Long?, String?) -> Unit)? = null,
    /** Opens the read-only ranking of one added platform, which is not the same page as its settings. */
    onOpenHotNewsRanking: ((String) -> Unit)? = null,
    initialPlatformKey: String? = null,
    startAdding: Boolean = false,
    initialPlatformAdding: Boolean = false,
    initialPlatformOfficial: Boolean = false,
    viewModel: ContentSourcesSettingsViewModel = koinViewModel(),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val lifecycleOwner = LocalLifecycleOwner.current
    var destination by rememberSaveable {
        mutableStateOf(if (startAdding) ContentSourceDestination.ADD_SOURCE else ContentSourceDestination.LIST)
    }
    var consumedInitialPlatformKey by rememberSaveable { mutableStateOf<String?>(null) }
    var platformEditorKey by rememberSaveable { mutableStateOf<String?>(null) }
    var platformEditorAdding by rememberSaveable { mutableStateOf(false) }
    var platformEditorOfficial by rememberSaveable { mutableStateOf(false) }

    val returnToList: () -> Unit = {
        if (startAdding) onBack() else {
            destination = ContentSourceDestination.LIST
            viewModel.load()
        }
    }
    val openPlatformEditor: (String, Boolean, Boolean) -> Unit = { key, adding, official ->
        platformEditorKey = key
        platformEditorAdding = adding
        platformEditorOfficial = official
        destination = ContentSourceDestination.PLATFORM_EDITOR
    }

    LaunchedEffect(Unit) { viewModel.load() }
    LaunchedEffect(initialPlatformKey) {
        val key = initialPlatformKey ?: return@LaunchedEffect
        if (consumedInitialPlatformKey == key) return@LaunchedEffect
        consumedInitialPlatformKey = key
        if (HotNewsPlatform.entries.none { it.key == key }) return@LaunchedEffect
        openPlatformEditor(key, initialPlatformAdding, initialPlatformOfficial)
    }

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
            is SourceTarget.Platform -> openPlatformEditor(target.platformKey, false, false)
        }
    }

    when (destination) {
        ContentSourceDestination.LIST -> ContentSourcesListPage(
            state = state,
            onBack = onBack,
            onConsumeNotice = viewModel::consumeNotice,
            onAddSource = { destination = ContentSourceDestination.ADD_SOURCE },
            onOpen = ::sourceTargetOf,
            openTarget = openTarget,
            linkCandidates = viewModel::linkCandidates,
            onLink = viewModel::link,
            linkSideCounts = viewModel::linkSideCounts,
            onSetActiveSide = viewModel::setActiveSide,
            onUnlink = viewModel::unlink,
            onOpenArticleAiTasks = onOpenArticleAiTasks,
            onOpenPlatform = { item ->
                if (item.hasFeed) onOpenHotNewsRanking?.invoke(item.platformKey)
                else openPlatformEditor(item.platformKey, false, false)
            },
            onOpenPlatformSettings = { item -> openPlatformEditor(item.platformKey, false, false) },
            testingPlatformKey = state.testingPlatformKey,
            togglingPlatformKey = state.togglingPlatformKey,
            onTogglePlatformEnabled = viewModel::setPlatformEnabled,
            onTestPlatform = viewModel::testPlatform,
            onRenameSubscription = viewModel::rename,
            onRemoveSubscription = viewModel::remove,
            onRenamePlatform = viewModel::renamePlatform,
            onRemovePlatform = viewModel::removePlatform,
        )

        ContentSourceDestination.ADD_SOURCE -> ContentSourceAddScreen(
            onBack = returnToList,
            onConfirm = { preset, transport ->
                returnToList()
                openTarget(createTarget(preset, transport))
            },
            platformsToAdd = state.platformsToAdd,
            onPickPlatform = { platformKey, official ->
                openPlatformEditor(platformKey, true, official)
            },
            onAddPublicGithub = {
                returnToList()
                openTarget(SourceTarget.External(null, "github-public"))
            },
        )

        ContentSourceDestination.PLATFORM_EDITOR -> {
            val key = platformEditorKey
            if (key == null) {
                LaunchedEffect(Unit) { returnToList() }
            } else {
                HotNewsSettingsScreen(
                    onBack = returnToList,
                    initialPlatform = key,
                    adding = platformEditorAdding,
                    addingOfficial = platformEditorOfficial,
                )
            }
        }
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
    onOpenArticleAiTasks: (() -> Unit)?,
    onOpenPlatform: (PlatformSourceUi) -> Unit,
    onOpenPlatformSettings: (PlatformSourceUi) -> Unit,
    testingPlatformKey: String?,
    togglingPlatformKey: String?,
    onTogglePlatformEnabled: (String, Boolean) -> Unit,
    onTestPlatform: (String) -> Unit,
    onRenameSubscription: (LogicalContentSource, String) -> Unit,
    onRemoveSubscription: (LogicalContentSource) -> Unit,
    onRenamePlatform: (String, String) -> Unit,
    onRemovePlatform: (String) -> Unit,
) {
    val i18n: I18nService = koinInject()
    val snackbarHost = remember { SnackbarHostState() }
    var linkingRow by remember { mutableStateOf<LogicalContentSource?>(null) }
    var pendingLink by remember { mutableStateOf<Pair<LogicalContentSource, LinkCandidateUi>?>(null) }
    var unlinkRow by remember { mutableStateOf<LogicalContentSource?>(null) }
    var renamingRow by remember { mutableStateOf<LogicalContentSource?>(null) }
    var removingRow by remember { mutableStateOf<LogicalContentSource?>(null) }
    var renamingPlatform by remember { mutableStateOf<PlatformSourceUi?>(null) }
    var removingPlatform by remember { mutableStateOf<PlatformSourceUi?>(null) }

    LaunchedEffect(state.notice) {
        val notice = state.notice ?: return@LaunchedEffect
        val message = when {
            notice.intArg != null -> i18n.t(notice.key, notice.arg.orEmpty(), notice.intArg)
            notice.arg != null -> i18n.t(notice.key, notice.arg)
            else -> i18n.t(notice.key)
        }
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
            // One flat list of the sources the user added, in reading order. Nothing appears here that
            // the user did not add, and the page action is the only way to add one.
            if (state.sources.isEmpty() && state.platforms.isEmpty()) {
                ContentSourcesEmptyCard(onAddSource = onAddSource)
            } else {
                SettingsCard {
                    state.sources.forEachIndexed { index, row ->
                        ContentSourceRow(
                            row = row,
                            showDivider = index < state.sources.lastIndex || state.platforms.isNotEmpty(),
                            onOpen = { openTarget(onOpen(row)) },
                            canLink = if (row.externalSourceId != null) state.canLinkAccountRow else state.canLinkNewsRow,
                            onStartLink = { linkingRow = row },
                            onSetActiveSide = { side -> onSetActiveSide(row, side) },
                            onStartUnlink = { unlinkRow = row },
                            onRename = { renamingRow = row },
                            onRemove = { removingRow = row },
                        )
                    }
                    state.platforms.forEachIndexed { index, item ->
                        PlatformSourceRow(
                            item = item,
                            showDivider = index < state.platforms.lastIndex,
                            onOpen = { onOpenPlatform(item) },
                            onOpenSettings = { onOpenPlatformSettings(item) },
                            testing = testingPlatformKey == item.platformKey,
                            toggling = togglingPlatformKey == item.platformKey,
                            onToggleEnabled = { onTogglePlatformEnabled(item.platformKey, !item.enabled) },
                            onTest = { onTestPlatform(item.platformKey) },
                            onRename = { renamingPlatform = item },
                            onRemove = { removingPlatform = item },
                        )
                    }
                }
            }

            ContentSourceManageSection(onOpenArticleAiTasks = onOpenArticleAiTasks)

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
            text = {
                Text(
                    row.linkedLabel?.takeIf { it.isNotBlank() }
                        ?.let { counterpart -> i18n.t("content_sources.unlink_body_named", counterpart) }
                        ?: i18n.t("content_sources.unlink_body"),
                )
            },
            confirmButton = {
                TextButton(onClick = { unlinkRow = null; onUnlink(row) }) {
                    Text(i18n.t("content_sources.unlink_confirm"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { unlinkRow = null }) { Text(i18n.t("content_sources.cancel")) } },
        )
    }
    renamingRow?.let { row ->
        RenameSourceDialog(
            currentName = row.title,
            onDismiss = { renamingRow = null },
            onConfirm = { name ->
                renamingRow = null
                onRenameSubscription(row, name)
            },
        )
    }
    renamingPlatform?.let { item ->
        RenameSourceDialog(
            currentName = item.title,
            onDismiss = { renamingPlatform = null },
            onConfirm = { name ->
                renamingPlatform = null
                onRenamePlatform(item.platformKey, name)
            },
        )
    }
    removingRow?.let { row ->
        ConfirmRemoveSourceDialog(
            title = i18n.t("content_sources.remove_title"),
            body = i18n.t("content_sources.remove_body", row.title),
            onDismiss = { removingRow = null },
            onConfirm = {
                removingRow = null
                onRemoveSubscription(row)
            },
        )
    }
    removingPlatform?.let { item ->
        ConfirmRemoveSourceDialog(
            title = i18n.t("content_sources.remove_title"),
            body = i18n.t("content_sources.remove_body", item.title),
            onDismiss = { removingPlatform = null },
            onConfirm = {
                removingPlatform = null
                onRemovePlatform(item.platformKey)
            },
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

/**
 * One added platform row, aligned with ordinary source rows: the platform badge, the user's own
 * name and one status line, with configure/enable/test/rename/remove in the overflow menu.
 */
@Composable
private fun PlatformSourceRow(
    item: PlatformSourceUi,
    showDivider: Boolean,
    onOpen: () -> Unit,
    onOpenSettings: () -> Unit,
    testing: Boolean,
    toggling: Boolean,
    onToggleEnabled: () -> Unit,
    onTest: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    var menuExpanded by remember { mutableStateOf(false) }
    val meta = buildList {
        if (item.hasFeed) add(i18n.t(item.modeKey))
        if (item.itemCount > 0) add(i18n.t("content_sources.count", item.itemCount))
        if (item.statusKey !in ContentSourceRegistry.NORMAL_STATUSES) add(i18n.t(item.statusKey))
        else if (item.needsAttention) add(i18n.t("content_sources.status.failing"))
        if (toggling) add(i18n.t("content_sources.menu_updating"))
        if (testing) add(i18n.t("content_sources.menu_testing"))
    }.joinToString(" · ")
    Surface(onClick = onOpen, color = MaterialTheme.colorScheme.surface) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = Height.listItemSmall + Spacing.xs)
                    .padding(start = Spacing.m, top = Spacing.xs, bottom = Spacing.xs, end = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                ContentSourceBadge(ContentSourceKind.PLATFORM_FEED)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = i18n.t("content_sources.menu_more"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    SourceRowMenu(
                        expanded = menuExpanded,
                        onDismiss = { menuExpanded = false },
                        onOpen = onOpenSettings,
                        openLabelKey = "content_sources.menu_configure",
                        enabled = item.enabled,
                        testing = testing,
                        toggling = toggling,
                        onToggleEnabled = onToggleEnabled,
                        onTest = onTest,
                        onRename = onRename,
                        onRemove = onRemove,
                    )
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
private fun ContentSourceRow(
    row: LogicalContentSource,
    showDivider: Boolean,
    onOpen: () -> Unit,
    canLink: Boolean,
    onStartLink: () -> Unit,
    onSetActiveSide: (ContentSourceLinkSide) -> Unit,
    onStartUnlink: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    var menuExpanded by remember { mutableStateOf(false) }
    val linked = row.linkId != null
    Surface(onClick = onOpen, color = MaterialTheme.colorScheme.surface) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = Height.listItemSmall + Spacing.xs)
                    .padding(start = Spacing.m, top = Spacing.xs, bottom = Spacing.xs, end = Spacing.xs),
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
                    // Method, saved count and the one status that matters, on a single compact line.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
                    ) {
                        Text(
                            text = contentSourceDetailText(
                                row = row,
                                activeTransportText = row.modeLabel ?: row.activeTransportText(i18n),
                                protocolText = row.protocolChoiceText(i18n),
                                countText = { i18n.t("content_sources.count", it) },
                                currentText = { i18n.t("content_sources.current_prefix", it) },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (row.historyIncomplete) {
                            Text(
                                text = "· " + i18n.t("content_sources.history_incomplete"),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
                // A source that simply works needs no second label; only a real anomaly is spelled out.
                if (row.statusKey !in ContentSourceRegistry.NORMAL_STATUSES) {
                    Text(
                        text = row.statusArg?.let { i18n.t(row.statusKey, it) } ?: i18n.t(row.statusKey),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (row.needsAttention) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (row.needsAttention) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = i18n.t("content_sources.menu_more"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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
                            row.linkedLabel?.takeIf { it.isNotBlank() }?.let { counterpart ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = i18n.t("content_sources.menu_linked_with", counterpart),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                    enabled = false,
                                    onClick = {},
                                )
                            }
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
                        DropdownMenuItem(
                            text = { Text(i18n.t("content_sources.menu_rename")) },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = { menuExpanded = false; onRename() },
                        )
                        DropdownMenuItem(
                            text = { Text(i18n.t("content_sources.menu_remove"), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            },
                            onClick = { menuExpanded = false; onRemove() },
                        )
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
                ContentSourceKind.NEWS_FEED, ContentSourceKind.PLATFORM_FEED -> Icon(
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
private fun ContentSourceManageSection(onOpenArticleAiTasks: (() -> Unit)?) {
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


/** The platform overflow menu: configure, enable/disable, test, rename and removal last. */
@Composable
private fun SourceRowMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    openLabelKey: String = "content_sources.menu_open",
    enabled: Boolean,
    testing: Boolean,
    toggling: Boolean,
    onToggleEnabled: () -> Unit,
    onTest: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text(i18n.t(openLabelKey)) },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
            onClick = { onDismiss(); onOpen() },
        )
        DropdownMenuItem(
            text = {
                Text(
                    i18n.t(
                        when {
                            toggling -> "content_sources.menu_updating"
                            enabled -> "content_sources.menu_disable"
                            else -> "content_sources.menu_enable"
                        },
                    ),
                )
            },
            leadingIcon = {
                Icon(
                    if (enabled) Icons.Default.Block else Icons.Default.Check,
                    contentDescription = null,
                )
            },
            enabled = !toggling && !testing,
            onClick = { onDismiss(); onToggleEnabled() },
        )
        DropdownMenuItem(
            text = { Text(i18n.t(if (testing) "content_sources.menu_testing" else "content_sources.menu_test")) },
            leadingIcon = { Icon(Icons.Outlined.PlayArrow, contentDescription = null) },
            enabled = !testing && !toggling,
            onClick = { onDismiss(); onTest() },
        )
        DropdownMenuItem(
            text = { Text(i18n.t("content_sources.menu_rename")) },
            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
            onClick = { onDismiss(); onRename() },
        )
        DropdownMenuItem(
            text = { Text(i18n.t("content_sources.menu_remove"), color = MaterialTheme.colorScheme.error) },
            leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            onClick = { onDismiss(); onRemove() },
        )
    }
}

/** Nothing added yet: the only useful action is the page action, so the card says exactly that. */
@Composable
private fun ContentSourcesEmptyCard(onAddSource: () -> Unit) {
    val i18n: I18nService = koinInject()
    SettingsCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(IconSize.m),
            )
            Text(
                i18n.t("content_sources.empty_list_title"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                i18n.t("content_sources.empty_list_body"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The name is only a label: this dialog never touches credentials or collected content. */
@Composable
private fun RenameSourceDialog(
    currentName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val i18n: I18nService = koinInject()
    var draft by rememberSaveable(currentName) { mutableStateOf(currentName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        title = { Text(i18n.t("content_sources.rename_title"), style = MaterialTheme.typography.titleMedium) },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(i18n.t("content_sources.rename_label")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(enabled = draft.isNotBlank(), onClick = { onConfirm(draft) }) {
                Text(i18n.t("content_sources.rename_confirm"))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(i18n.t("content_sources.cancel")) } },
    )
}

/**
 * Removal stops the sync and hides the row. The dialog states what stays, so nobody expects the saved
 * articles to disappear with it.
 */
@Composable
private fun ConfirmRemoveSourceDialog(
    title: String,
    body: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(i18n.t("content_sources.remove_confirm"), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(i18n.t("content_sources.cancel")) } },
    )
}

