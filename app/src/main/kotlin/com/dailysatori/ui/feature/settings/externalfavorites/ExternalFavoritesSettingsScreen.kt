package com.dailysatori.ui.feature.settings.externalfavorites

import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.ui.component.appbar.PageAction

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dailysatori.service.externalfavorites.ExternalSourceHealth
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.externalfavorites.usesGitHubPublicTransport
import com.dailysatori.service.externalfavorites.usesGitHubRssTransport
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.ui.feature.settings.contentsources.ContentTransportPicker
import com.dailysatori.ui.feature.settings.contentsources.choiceTitleKey
import com.dailysatori.ui.component.settings.SettingsScaffold as AppScaffold
import com.dailysatori.ui.component.settings.matchesSettingsQuery
import com.dailysatori.ui.component.settings.SettingsSearchEmptyState
import androidx.compose.runtime.saveable.rememberSaveable
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel

@Composable
fun ExternalFavoritesSettingsScreen(
    onBack: () -> Unit,
    initialOpenGitHub: Boolean = false,
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
    xRssSwitchedNotice: String? = null,
    onConsumeXRssSwitchedNotice: () -> Unit = {},
    /** One source opened from the content source list: operate it in place, not through the list. */
    focusSourceId: Long? = null,
    /** Which transport the add form starts in: "x", "github" or "github-rss". */
    initialAddPlatform: String? = null,
) {
    val viewModel: ExternalFavoritesSettingsViewModel = koinViewModel()
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val lifecycleOwner = LocalLifecycleOwner.current
    var showAddPage by rememberSaveable { mutableStateOf(initialOpenGitHub || initialAddPlatform != null) }
    val openAddPage = {
        viewModel.beginAdd(if (initialOpenGitHub) "github" else null)
        showAddPage = true
    }
    val closeFormPage = { viewModel.finishEditing(); showAddPage = false }

    LaunchedEffect(initialAddPlatform) {
        if (initialAddPlatform != null && state.editingSourceId == null && state.addPlatform == null) {
            viewModel.beginAdd(initialAddPlatform)
        }
    }

    val addIsRoot = state.editingSourceId == null && focusSourceId == null
    // The form closes on its own authorization completion, never on a row-count guess: a same-account
    // re-authorization inserts no row, and a cancelled or failed browser flow closes nothing.
    LaunchedEffect(Unit) {
        com.dailysatori.core.auth.ExternalAuthEvents.completions.collect { event ->
            val message = when {
                event.created -> "已通过 X 授权创建收藏来源"
                event.transportChanged -> "已切换为 X 官方 API"
                else -> "已更新 X 授权，接入方式未改变"
            }
            if (viewModel.onXAuthCompleted(event.requestId, message)) onBack()
        }
    }
    BackHandler(enabled = showAddPage) {
        if ((initialOpenGitHub || initialAddPlatform != null) && addIsRoot) onBack() else closeFormPage()
    }

    LaunchedEffect(xRssSwitchedNotice) {
        val notice = xRssSwitchedNotice ?: return@LaunchedEffect
        viewModel.load()
        viewModel.showMessage(notice)
        onConsumeXRssSwitchedNotice()
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.load()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    if (showAddPage) {
        ExternalFavoriteAddServicePage(
            state = state,
            viewModel = viewModel,
            onBack = { if ((initialOpenGitHub || initialAddPlatform != null) && addIsRoot) onBack() else closeFormPage() },
            onConnectGitHub = { intent, claim ->
                viewModel.connectGitHub(intent = intent, claimLocalAccount = claim) {
                    if ((initialOpenGitHub || initialAddPlatform != null) && addIsRoot) onBack() else showAddPage = false
                }
            },
            onGitHubRssConnected = {
                viewModel.finishEditing()
                if (focusSourceId != null || (initialAddPlatform != null && addIsRoot)) onBack() else showAddPage = false
            },
        )
    } else {
        ExternalFavoriteSourceListPage(
            state = state,
            viewModel = viewModel,
            onBack = onBack,
            openAddPage = openAddPage,
            focusSourceId = focusSourceId,
            canOpenXSettings = externalFavoriteCanOpenXSettingsAction(onOpenXFavoritesRss != null),
            openEditPage = { sourceId ->
                val target = state.sources.firstOrNull { it.id == sourceId }?.source
                if (target?.provider == ExternalFavoriteProvider.X.id) {
                    onOpenXFavoritesRss?.invoke(sourceId)
                } else {
                    viewModel.beginEdit(sourceId)
                    showAddPage = true
                }
            },
        )
    }
}

@Composable
private fun ExternalFavoriteSourceListPage(
    state: ExternalFavoritesSettingsState,
    viewModel: ExternalFavoritesSettingsViewModel,
    onBack: () -> Unit,
    openAddPage: () -> Unit,
    canOpenXSettings: Boolean,
    openEditPage: (Long) -> Unit,
    focusSourceId: Long? = null,
) {
    val focused = focusSourceId != null
    var query by rememberSaveable { mutableStateOf("") }
    val scopedSources = if (focusSourceId == null) state.sources else state.sources.filter { it.id == focusSourceId }
    val visibleSources = scopedSources.filter { matchesSettingsQuery(query, it.source.display_name, it.source.provider) }
    AppScaffold(
        useGroupNavigation = !focused,
        title = if (focused) {
            scopedSources.firstOrNull()?.source?.display_name?.ifBlank { "收藏来源" } ?: "收藏来源"
        } else {
            "外部收藏同步"
        },
        onBack = onBack,
        searchQuery = query, onSearchQueryChange = { query = it },
        pageActions = if (focused) emptyList() else listOf(PageAction(externalFavoriteAddServiceActionLabel(hasSources = state.sources.isNotEmpty()),
            Icons.Default.Add, onClick = openAddPage)),
    ) { modifier ->
        if (focused && visibleSources.isEmpty()) {
            LazyColumn(
                modifier = modifier.fillMaxSize().performanceContent(),
                contentPadding = PaddingValues(Spacing.m),
            ) {
                state.message?.takeIf { it.isNotBlank() }?.let { message ->
                    item { ExternalFavoriteMessage(message) }
                }
                item { ExternalFavoriteEmptyConnectionCard(message = "该来源已不存在，可能已被删除", onAction = onBack) }
            }
        } else if (query.isNotBlank() && visibleSources.isEmpty()) SettingsSearchEmptyState(modifier)
        else if (state.sources.isEmpty()) {
            LazyColumn(
                modifier = modifier.fillMaxSize().performanceContent(),
                contentPadding = PaddingValues(Spacing.m),
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
            ) {
                item { ExternalFavoriteManagementSummary(state) }
                state.message?.takeIf { it.isNotBlank() }?.let { message ->
                    item { ExternalFavoriteMessage(message) }
                }
                item {
                    ExternalFavoriteEmptyConnectionCard(
                        message = null,
                        onAction = openAddPage,
                    )
                }
                item { ExternalFavoriteConnectionSteps() }
            }
        } else {
            ExternalFavoriteSourceList(
                state = state.copy(sources = visibleSources),
                viewModel = viewModel,
                openAddPage = openAddPage,
                canOpenXSettings = canOpenXSettings,
                openEditPage = openEditPage,
                modifier = modifier,
                focused = focused,
            )
        }
    }
}

@Composable
private fun ExternalFavoriteAddServicePage(
    state: ExternalFavoritesSettingsState,
    viewModel: ExternalFavoritesSettingsViewModel,
    onBack: () -> Unit,
    onConnectGitHub: (com.dailysatori.service.externalfavorites.ExternalAuthIntent, Boolean) -> Unit,
    onGitHubRssConnected: () -> Unit,
) {
    val editingSource = state.editingSourceId?.let { id -> state.sources.firstOrNull { it.id == id }?.source }
    val platform = state.addPlatform
        ?: when (editingSource?.provider) {
            ExternalFavoriteProvider.X.id -> "x"
            ExternalFavoriteProvider.GITHUB.id -> "github"
            else -> "github"
        }
    val showX = platform == "x"
    val githubPublicMode = platform == "github-public"
    val githubRssMode = platform == "github-rss" ||
        (editingSource?.provider == ExternalFavoriteProvider.GITHUB.id && editingSource.usesGitHubRssTransport())
    val context = LocalContext.current
    AppScaffold(
        title = externalFavoriteFormPageTitle(editingSource != null),
        onBack = onBack,
    ) { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .imePadding()
                .padding(Spacing.m)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            ExternalFavoriteAddHelperCard(editing = editingSource != null)
            if (editingSource == null) {
                // The name is chosen before saving; it stays a label and never identifies the account.
                OutlinedTextField(
                    value = state.sourceName,
                    onValueChange = viewModel::updateSourceName,
                    label = { Text("显示名称（可选）") },
                    supportingText = { Text("留空时使用账号名；之后也能在内容管理里改名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (showX) {
                Text("X 收藏 · API", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = state.xOAuthClientId,
                    onValueChange = viewModel::updateXOAuthClientId,
                    label = { Text(externalFavoriteXClientIdLabel()) },
                    supportingText = { Text("授权成功后才会创建来源；已有收藏不会删除") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        if (viewModel.saveXOAuthClientIdForConnect()) {
                            val start = viewModel.startXAuthorization(
                                intent = com.dailysatori.service.externalfavorites.ExternalAuthIntent.create,
                                claimLocalAccount = false,
                            )
                            start?.let {
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it.url))) }
                                    .onFailure { viewModel.showMessage("无法打开授权页面，请确认设备已安装浏览器") }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Bookmark, contentDescription = null)
                    Text(if (editingSource != null) "重新授权并保存" else "使用 X API 授权并同步")
                }
            }
            if (githubPublicMode) {
                Text("GitHub Stars · 公开账号", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = state.gitHubPublicLogin,
                    onValueChange = viewModel::updateGitHubPublicLogin,
                    label = { Text("GitHub 用户名") },
                    supportingText = { Text("只读取该账号公开的 Star 仓库，不需要 Token，也不访问私有数据；受官方未认证频率限制") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { viewModel.connectGitHubPublic(onGitHubRssConnected) },
                    enabled = !state.connectingGitHubPublic,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Bookmark, contentDescription = null)
                    Text(if (state.connectingGitHubPublic) "正在读取…" else "读取公开 Stars")
                }
            } else if (githubRssMode) {
                Text("GitHub Stars · RSS", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                GitHubRssForm(
                    state = state,
                    viewModel = viewModel,
                    sourceId = state.editingSourceId,
                    onDone = onGitHubRssConnected,
                )
            } else if (!showX) {
                val publicSource = editingSource?.usesGitHubPublicTransport() == true
                Text(
                    if (publicSource) "GitHub Stars · 官方公开 · 无需 Token" else "GitHub Stars · API",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = state.gitHubToken,
                    onValueChange = viewModel::updateGitHubToken,
                    label = { Text("GitHub Personal Access Token") },
                    supportingText = { Text("验证成功后才会替换原 Token；已有收藏不会删除") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                val editingLocalRss = editingSource?.account_id?.startsWith("github-rss-local-") == true
                if (editingLocalRss) {
                    ClaimSameAccountRow(
                        checked = state.claimLocalAccount,
                        onCheckedChange = viewModel::updateClaimLocalAccount,
                        providerLabel = "GitHub",
                    )
                }
                Button(
                    onClick = {
                        onConnectGitHub(
                            if (editingSource == null) {
                                com.dailysatori.service.externalfavorites.ExternalAuthIntent.create
                            } else {
                                com.dailysatori.service.externalfavorites.ExternalAuthIntent.reauthorize
                            },
                            editingLocalRss && state.claimLocalAccount,
                        )
                    },
                    enabled = !state.connectingGitHub,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Bookmark, contentDescription = null)
                    Text(
                        if (state.connectingGitHub) "正在验证…"
                        else if (editingSource != null) "验证并保存授权"
                        else "连接 GitHub 并同步 Stars",
                    )
                }
            }
            state.message?.takeIf { it.isNotBlank() }?.let { ExternalFavoriteMessage(it) }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text("取消")
            }
        }
    }
}

/**
 * Shared RSS form for adding or switching a GitHub stars subscription. A preview is required before
 * any change, and the confirmed switch keeps every saved star and article.
 */
/** Explicit "this local subscription is the same account" confirmation; never pre-checked. */
@Composable
private fun ClaimSameAccountRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    providerLabel: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            "我确认这是同一个 " + providerLabel + " 收藏账号（订阅本身不能证明账号归属）",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun GitHubRssForm(
    state: ExternalFavoritesSettingsState,
    viewModel: ExternalFavoritesSettingsViewModel,
    /** The row this preview/confirmation belongs to; null only when a new subscription is created. */
    sourceId: Long? = null,
    onDone: () -> Unit,
) {
    val i18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
    OutlinedTextField(
        value = state.gitHubRssUrl,
        onValueChange = viewModel::updateGitHubRssUrl,
        label = { Text(i18n.t("content_sources.gh_rss_url_label")) },
        supportingText = { Text(i18n.t("content_sources.gh_rss_url_hint")) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.gitHubRssToken,
        onValueChange = viewModel::updateGitHubRssToken,
        label = { Text(i18n.t("content_sources.gh_rss_token_label")) },
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s), modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { viewModel.previewGitHubRss(sourceId) },
            enabled = !state.switchingTransport,
            modifier = Modifier.weight(1f),
        ) { Text(if (state.switchingTransport) i18n.t("content_sources.gh_rss_reading") else i18n.t("content_sources.gh_rss_preview")) }
        Button(
            onClick = { viewModel.confirmGitHubRss(sourceId, onDone) },
            enabled = state.gitHubRssPreview != null && !state.switchingTransport,
            modifier = Modifier.weight(1f),
        ) { Text(if (sourceId != null) i18n.t("content_sources.gh_rss_confirm_switch") else i18n.t("content_sources.gh_rss_confirm_create")) }
    }
    state.gitHubRssPreview?.let { preview ->
        ExternalFavoriteInlineNotice(
            text = i18n.t("content_sources.gh_rss_preview_passed", preview.newItems, preview.existingItems),
            warning = false,
        )
    }
}

/** One-source transport panel: the current pull protocol and the switch that can replace it. */
@Composable
private fun ExternalFavoriteTransportSection(
    state: ExternalFavoritesSettingsState,
    viewModel: ExternalFavoritesSettingsViewModel,
) {
    val source = state.sources.firstOrNull()?.source ?: return
    val i18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
    val isGitHub = source.provider == ExternalFavoriteProvider.GITHUB.id
    val isXRss = source.usesXRssTransport()
    val isGitHubRss = isGitHub && source.usesGitHubRssTransport()
    val isGitHubPublic = isGitHub && source.usesGitHubPublicTransport()
    val isLocalRssAccount = source.account_id.startsWith("github-rss-local-")
    var showRssForm by remember { mutableStateOf(false) }
    var confirmApi by remember { mutableStateOf(false) }
    val transportText = when {
        isGitHubPublic -> "当前接入：官方公开 · 无需 Token"
        isGitHubRss || isXRss -> "当前接入：RSS 订阅"
        else -> "当前接入：" + if (isGitHub) "GitHub API" else "X API"
    }
    if (confirmApi) {
        AlertDialog(
            onDismissRequest = { confirmApi = false },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            title = {
                Text(
                    if (isLocalRssAccount) "确认这是同一个 GitHub 账号？" else i18n.t("content_sources.gh_rss_confirm_api_title"),
                    style = MaterialTheme.typography.titleMedium.editorial(),
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text(
                        if (isLocalRssAccount) {
                            "这个本地 RSS 来源没有平台账号。订阅里的仓库不能证明订阅者是谁；只有你确认后，才会用本次 Token 验证到的账号认领这一行（保留全部 Star 与历史）并切换为 GitHub API，新协议的分页进度会重新开始。该账号若已属于另一个来源，本次不会修改任何内容。"
                        } else {
                            i18n.t("content_sources.gh_rss_confirm_api_body")
                        },
                    )
                    // An RSS subscription never stored a GitHub Token, so it is entered here and only a
                    // verified token may replace the current pull protocol.
                    OutlinedTextField(
                        value = state.gitHubToken,
                        onValueChange = viewModel::updateGitHubToken,
                        label = { Text("GitHub Personal Access Token") },
                        supportingText = { Text("先验证该 Token，通过后才切换；失败保留当前 RSS 接入") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !state.switchingTransport,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = state.gitHubToken.isNotBlank() && !state.switchingTransport,
                    onClick = {
                        confirmApi = false
                        viewModel.switchGitHubToApi(
                            source.id,
                            claimLocalAccount = isLocalRssAccount,
                            apiToken = state.gitHubToken.trim(),
                        )
                    },
                ) {
                    Text(if (isLocalRssAccount) "认领并切换" else i18n.t("content_sources.transport_switch"))
                }
            },
            dismissButton = { TextButton(onClick = { confirmApi = false }) { Text("取消") } },
        )
    }
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            // The same picker as the add flow. Only protocols this screen can really switch are offered,
            // and picking one starts its own verification instead of switching silently.
            ContentTransportPicker(
                transports = when {
                    isGitHub -> listOf(ContentTransportMode.API, ContentTransportMode.RSS)
                    // An X row cannot switch protocol here; the real X switch lives in its own detail.
                    isXRss -> listOf(ContentTransportMode.RSS)
                    else -> listOf(ContentTransportMode.API)
                },
                selected = if (isGitHubRss || isXRss) ContentTransportMode.RSS else ContentTransportMode.API,
                title = i18n.t("content_sources.transport_title"),
                label = { i18n.t(it.choiceTitleKey) },
                onSelect = { mode ->
                    when {
                        mode == ContentTransportMode.RSS && !(isGitHubRss || isXRss) -> {
                            showRssForm = true
                            viewModel.updateGitHubRssUrl("")
                        }
                        mode == ContentTransportMode.RSS -> showRssForm = true
                        else -> confirmApi = true
                    }
                },
                enabled = !state.switchingTransport,
            )
            Text(
                i18n.t("content_sources.transport_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!isGitHub) {
                Text(
                    "在下方卡片的「编辑连接」中切换为私有 RSS 或官方 API。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (showRssForm) {
                GitHubRssForm(
                    state = state,
                    viewModel = viewModel,
                    sourceId = source.id,
                    onDone = { showRssForm = false },
                )
            }
            Text(
                transportText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ExternalFavoriteAddHelperCard(editing: Boolean = false) {
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.Top,
        ) {
            ExternalFavoriteIconBox {
                Icon(Icons.Default.Link, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(
                    if (editing) "更新连接凭据" else externalFavoriteAddPageHelperTitle(),
                    style = MaterialTheme.typography.titleMedium.editorial(),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    if (editing) "验证成功后替换当前凭据，已有收藏和同步记录都会保留。" else externalFavoriteAddPageHelperText(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}

@Composable
private fun ExternalFavoriteAddNotes() {
    ExternalFavoriteStepList(
        steps = listOf(
            externalFavoriteReadOnlyStepLabel() to "Daily Satori 只请求读取收藏所需权限，不会修改或删除平台收藏。",
            externalFavoriteXOAuthRedirectUriLabel() to externalFavoriteXOAuthRedirectUri(),
            "同步" to externalFavoriteAddPageSyncNoteText(),
            "整理" to externalFavoriteAddPageOrganizeNoteText(),
        ),
    )
}

@Composable
private fun ExternalFavoriteManagementSummary(state: ExternalFavoritesSettingsState) {
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalAlignment = Alignment.Top) {
                ExternalFavoriteIconBox {
                    Icon(Icons.Default.Bookmark, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(
                        externalFavoriteManagementSummaryTitle(state.sources),
                        style = MaterialTheme.typography.titleMedium.editorial(),
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        externalFavoriteManagementSummarySubtitle(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            ExternalFavoriteSummaryMetrics(externalFavoriteSummaryMetrics(state))
            if (externalFavoriteShouldShowAuthCheckNotice(state.sources)) {
                ExternalFavoriteInlineNotice(
                    text = externalFavoriteAuthCheckNoticeText(),
                    warning = true,
                )
            }
        }
    }
}

@Composable
private fun ExternalFavoriteIconBox(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(Radius.l))
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun ExternalFavoriteSummaryMetrics(metrics: List<ExternalFavoriteSummaryMetric>) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s), modifier = Modifier.fillMaxWidth()) {
        metrics.forEach { metric ->
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(Radius.m),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
            ) {
                Column(modifier = Modifier.padding(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(
                        metric.value,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        metric.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun ExternalFavoriteSourceList(
    state: ExternalFavoritesSettingsState,
    viewModel: ExternalFavoritesSettingsViewModel,
    openAddPage: () -> Unit,
    canOpenXSettings: Boolean,
    openEditPage: (Long) -> Unit,
    modifier: Modifier = Modifier,
    focused: Boolean = false,
) {
    var pendingDeleteSourceId by remember { mutableStateOf<Long?>(null) }
    val pendingDeleteSource = externalFavoritePendingDeleteSource(pendingDeleteSourceId, state.sources)

    LaunchedEffect(pendingDeleteSourceId, pendingDeleteSource) {
        if (pendingDeleteSourceId != null && pendingDeleteSource == null) {
            pendingDeleteSourceId = null
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        if (!focused) item { ExternalFavoriteManagementSummary(state) }
        state.message?.let { message ->
            item { ExternalFavoriteMessage(message) }
        }
        if (!focused) item {
            ExternalFavoriteSourceSectionHeader(openAddPage = openAddPage, hasSources = state.sources.isNotEmpty())
        }
        if (focused) item { ExternalFavoriteTransportSection(state = state, viewModel = viewModel) }
        items(state.sources, key = { it.id }) { source ->
            ExternalFavoriteSourceCard(
                item = source,
                syncWork = state.syncWorkBySourceId[source.id],
                onSyncNow = { viewModel.syncNow(source.id) },
                onFullSync = { viewModel.fullSyncNow(source.id) },
                onCancelSync = { viewModel.cancelSync(source.id) },
                onToggleEnabled = { viewModel.toggleEnabled(source.id, it) },
                onReconnect = { openEditPage(source.id) },
                onEdit = { openEditPage(source.id) },
                canOpenXSettings = canOpenXSettings,
                onDelete = { pendingDeleteSourceId = source.id },
                showFullSync = !focused,
            )
        }
    }

    pendingDeleteSource?.let { pendingSource ->
        AlertDialog(
            onDismissRequest = { pendingDeleteSourceId = null },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            title = { Text(externalFavoriteDeleteDialogTitle(), style = MaterialTheme.typography.titleMedium.editorial()) },
            text = { Text(externalFavoriteDeleteDialogText()) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteSourceId = null
                        viewModel.deleteSource(pendingSource.id)
                    },
                ) {
                    Text(externalFavoriteDeleteConfirmLabel(), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteSourceId = null }) {
                    Text(externalFavoriteDeleteCancelLabel())
                }
            },
        )
    }
}

@Composable
private fun ExternalFavoriteSourceSectionHeader(openAddPage: () -> Unit, hasSources: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "同步来源",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = openAddPage) {
            Icon(Icons.Default.Add, contentDescription = null)
            Text(externalFavoriteAddServiceActionLabel(hasSources))
        }
    }
}

@Composable
private fun ExternalFavoriteSourceCard(
    item: ExternalFavoriteSourceUi,
    syncWork: ExternalFavoriteSyncWorkUi?,
    onSyncNow: () -> Unit,
    onFullSync: () -> Unit,
    onCancelSync: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    canOpenXSettings: Boolean = true,
    onDelete: () -> Unit,
    showFullSync: Boolean = true,
) {
    val source = item.source
    val isXSource = source.provider == ExternalFavoriteProvider.X.id
    val isXRss = source.usesXRssTransport()
    val needsXRss = isXSource && !isXRss
    val configureX = needsXRss || (isXSource && item.health == ExternalSourceHealth.needs_auth)
    var menuExpanded by remember { mutableStateOf(false) }
    var showProgress by remember { mutableStateOf(false) }
    var confirmRescan by remember { mutableStateOf(false) }
    val syncing = syncWork?.active == true

    if (showProgress && syncWork != null) {
        AlertDialog(
            onDismissRequest = { showProgress = false },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            title = { Text("同步进度", style = MaterialTheme.typography.titleMedium.editorial()) },
            text = { Text("${externalFavoriteSyncProgressTitle(syncWork)}\n${syncWork.resultMessage}\n${externalFavoriteSyncProgressPageText(syncWork)}\n历史补全与本次检查分别记录") },
            confirmButton = { TextButton(onClick = { showProgress = false }) { Text("关闭") } },
            dismissButton = { if (syncing) TextButton(onClick = { showProgress = false; onCancelSync() }) { Text("取消同步") } },
        )
    }
    if (confirmRescan) {
        AlertDialog(
            onDismissRequest = { confirmRescan = false },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            title = { Text("重新扫描收藏？", style = MaterialTheme.typography.titleMedium.editorial()) },
            text = { Text("这会重置扫描进度并重新检查全部收藏，增加接口请求。已保存内容会保留，日常更新只需点击同步。") },
            confirmButton = { TextButton(onClick = { confirmRescan = false; onFullSync() }) { Text("重新扫描") } },
            dismissButton = { TextButton(onClick = { confirmRescan = false }) { Text("取消") } },
        )
    }

    Card(
        shape = RoundedCornerShape(Radius.card),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ExternalFavoriteProviderBadge(source.provider)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(
                        source.display_name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        externalFavoriteSourceSubtitle(
                            identity = externalFavoriteAccountIdentity(source.account_name, source.account_id),
                            lastSuccessAt = if (syncing) null else source.last_success_at,
                            syncIntervalMinutes = source.sync_interval_minutes,
                            provider = source.provider,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                ExternalFavoriteHealthPill(item.health, syncWork, if (needsXRss) "待配置 RSS" else null)
            }

            if (syncWork != null && syncWork.active) {
                ExternalFavoriteSyncProgressBox(
                    work = syncWork,
                    historyComplete = source.config_json.contains(""""history_complete":true"""),
                )
            }
            ExternalFavoriteSourceDetails(item, syncWork)
            if (!syncing && syncWork?.resultMessage?.isNotBlank() == true) {
                Text(syncWork.resultMessage, style = MaterialTheme.typography.bodySmall)
            }

            if (item.health == ExternalSourceHealth.limited) {
                ExternalFavoriteInlineNotice(
                    text = "进度已保存，${externalFavoriteRateLimitText(source.rate_limit_reset_at)}",
                    warning = true,
                )
            }
            if (source.last_error_message.isNotBlank()) {
                ExternalFavoriteInlineNotice(
                    text = source.last_error_message,
                    error = true,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = if (syncing) {
                        { showProgress = true }
                    } else if (configureX) {
                        onEdit
                    } else when (item.health) {
                        ExternalSourceHealth.paused -> {
                            { onToggleEnabled(true) }
                        }
                        ExternalSourceHealth.needs_auth -> onReconnect
                        else -> onSyncNow
                    },
                    enabled = if (!syncing && configureX) {
                        canOpenXSettings
                    } else {
                        externalFavoriteSyncActionEnabled(item.health, item.enabled, syncWork)
                    },
                    colors = if (syncing) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        if (!syncing && (configureX || item.health == ExternalSourceHealth.needs_auth)) Icons.Default.Link else Icons.Default.Refresh,
                        contentDescription = null,
                    )
                    Text(
                        if (!syncing && configureX) {
                            if (isXRss) "配置私有 RSS" else "切换为私有 RSS"
                        } else {
                            externalFavoriteSyncActionLabel(item.health, syncWork)
                        },
                    )
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(MoreActionsIcon, contentDescription = "更多")
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        if (!isXSource || canOpenXSettings) {
                            DropdownMenuItem(
                                text = { Text(when {
                                    isXRss -> "配置私有 RSS"
                                    isXSource -> "切换为私有 RSS"
                                    else -> "编辑连接"
                                }) },
                                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                enabled = !syncing,
                                onClick = { menuExpanded = false; onEdit() },
                            )
                        }
                        if (!isXSource && showFullSync) {
                            DropdownMenuItem(
                                text = { Text(externalFavoriteFullSyncMenuLabel()) },
                                leadingIcon = {
                                    Icon(Icons.Default.Refresh, contentDescription = null)
                                },
                                enabled = externalFavoriteCanRunSyncAction(item.health, item.enabled) && !syncing,
                                onClick = {
                                    menuExpanded = false
                                    confirmRescan = true
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(externalFavoriteToggleSyncMenuLabel(item.enabled)) },
                            leadingIcon = {
                                Icon(
                                    if (item.enabled) Icons.Default.PauseCircle else Icons.Default.PlayCircle,
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onToggleEnabled(!item.enabled)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(externalFavoriteDeleteMenuLabel(), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExternalFavoriteProviderBadge(provider: String) {
    Surface(
        shape = RoundedCornerShape(Radius.l),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.size(44.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                externalFavoriteProviderBadge(provider),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.surface,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun ExternalFavoriteHealthPill(health: ExternalSourceHealth, syncWork: ExternalFavoriteSyncWorkUi? = null, label: String? = null) {
    val color = when {
        syncWork?.active == true -> MaterialTheme.colorScheme.primary
        label != null -> MaterialTheme.colorScheme.tertiary
        health == ExternalSourceHealth.healthy -> MaterialTheme.colorScheme.primary
        health == ExternalSourceHealth.never_synced || health == ExternalSourceHealth.limited -> MaterialTheme.colorScheme.tertiary
        health == ExternalSourceHealth.needs_auth || health == ExternalSourceHealth.failing -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(Radius.circular),
        color = color.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.22f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(IconSize.xs)
                    .clip(RoundedCornerShape(Radius.circular))
                    .background(color),
            )
            Text(label ?: externalFavoriteEffectiveHealthLabel(health, syncWork), style = MaterialTheme.typography.labelSmall, color = color)
        }
    }
}

@Composable
private fun ExternalFavoriteSyncProgressBox(work: ExternalFavoriteSyncWorkUi, historyComplete: Boolean) {
    Surface(
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    externalFavoriteSyncProgressTitle(work),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    externalFavoriteSyncProgressPageText(work),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s), modifier = Modifier.fillMaxWidth()) {
                externalFavoriteProgressMetrics(work, historyComplete).forEach { metric ->
                    Surface(
                        shape = RoundedCornerShape(Radius.s),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)),
                        modifier = Modifier.weight(1f),
                    ) {
                        Column(modifier = Modifier.padding(Spacing.s)) {
                            Text(metric.value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            Text(
                                metric.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExternalFavoriteSourceDetails(item: ExternalFavoriteSourceUi, syncWork: ExternalFavoriteSyncWorkUi?) {
    val detailLines = if (syncWork?.active == true) {
        externalFavoriteRunningDetailLines(syncWork)
    } else {
        externalFavoriteIdleDetailLines(item)
    }
    Surface(
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            detailLines.forEach { line ->
                ExternalFavoriteDetailRow(line.label, line.value)
            }
        }
    }
}

@Composable
private fun ExternalFavoriteDetailRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = Spacing.s),
        )
    }
}

@Composable
private fun ExternalFavoriteInlineNotice(
    text: String,
    warning: Boolean = false,
    error: Boolean = false,
) {
    val color = when {
        error -> MaterialTheme.colorScheme.error
        warning -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    Surface(
        shape = RoundedCornerShape(Radius.l),
        color = color.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.16f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(Spacing.s),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, tint = color)
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ExternalFavoriteEmptyConnectionCard(message: String?, onAction: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Spacing.l),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            ExternalFavoriteIconBox {
                Icon(Icons.Default.Bookmark, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
            Text(externalFavoriteEmptyStateTitle(), style = MaterialTheme.typography.titleMedium.editorial(), fontWeight = FontWeight.SemiBold)
            Text(
                externalFavoriteEmptyStateSubtitle(message),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onAction, modifier = Modifier.fillMaxWidth()) {
                Text(externalFavoriteAddServiceActionLabel(hasSources = false))
            }
        }
    }
}

@Composable
private fun ExternalFavoriteConnectionSteps() {
    ExternalFavoriteStepList(
        steps = listOf(
            "1" to "连接 GitHub Stars：填写只读 Personal Access Token，即可通过 GitHub API 同步 Star 列表。",
            "2" to "已有 X 收藏可在“内容来源”中切换为私有 RSS，旧收藏与文章完整保留。",
            "3" to "同步结果进入本地文章库，后续由 AI 整理标题、摘要和标签。",
        ),
    )
}

@Composable
private fun ExternalFavoriteStepList(steps: List<Pair<String, String>>) {
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            steps.forEach { (label, text) ->
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalAlignment = Alignment.Top) {
                    Surface(
                        shape = RoundedCornerShape(Radius.s),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

internal fun externalFavoriteCanOpenXSettingsAction(hasCallback: Boolean): Boolean = hasCallback

@Composable
private fun ExternalFavoriteMessage(message: String) {
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Text(
            text = message,
            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
