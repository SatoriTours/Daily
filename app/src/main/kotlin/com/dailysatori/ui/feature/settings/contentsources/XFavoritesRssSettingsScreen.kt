package com.dailysatori.ui.feature.settings.contentsources

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.datetime.Clock
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

@Composable
fun XFavoritesRssSettingsScreen(
    sourceId: Long? = null,
    onBack: () -> Unit,
    onSwitched: (String) -> Unit,
    viewModel: XFavoritesRssSettingsViewModel = koinViewModel(
        parameters = { parametersOf(sourceId) },
    ),
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val i18n: I18nService = koinInject()

    LaunchedEffect(state.previewSummary?.expiresAt) {
        val expiresAt = state.previewSummary?.expiresAt ?: return@LaunchedEffect
        val remaining = expiresAt - Clock.System.now().toEpochMilliseconds()
        if (remaining > 0L) {
            delay(remaining)
        }
        viewModel.refreshExpiration()
    }

    LaunchedEffect(Unit) {
        com.dailysatori.core.auth.ExternalAuthEvents.completions.collect { event ->
            if (viewModel.onAuthCompleted(event.requestId)) {
                val message = when {
                    event.created -> "已通过 X 授权创建收藏来源"
                    event.transportChanged -> "已切换为 X 官方 API"
                    else -> "已更新 X 授权，接入方式未改变"
                }
                onSwitched(message)
            }
        }
    }

    LaunchedEffect(state.pendingCompletion) {
        val completion = state.pendingCompletion ?: return@LaunchedEffect
        viewModel.consumeCompletion(completion)
        onSwitched(completion.message)
    }

    XFavoritesRssSettingsContent(
        state = state,
        onBack = onBack,
        onUrlChange = viewModel::updateUrl,
        onPrimaryAction = viewModel::runPrimaryAction,
        onImeDone = {
            if (state.primaryActionEnabled && !state.canConfirmSwitch) {
                viewModel.testPreview()
            }
        },
        onSwitchToApi = viewModel::switchToApi,
        onAuthorizeApi = viewModel::startApiAuthorization,
        onClearDraft = viewModel::clearSession,
        onSync = viewModel::syncNow,
        onCancelSync = viewModel::cancelSync,
        syncStatusText = xFavoritesSyncStatusText(state, i18n::t),
    )
}

@Composable
internal fun XFavoritesRssSettingsContent(
    state: XFavoritesRssSettingsState,
    onBack: () -> Unit,
    onUrlChange: (String) -> Unit,
    onPrimaryAction: () -> Unit,
    onImeDone: () -> Unit,
    onSwitchToApi: () -> Unit = {},
    onAuthorizeApi: (Boolean) -> com.dailysatori.service.externalfavorites.XOAuthStart? = { null },
    /** Drops the unconfirmed RSS draft (address, preview, errors) without touching stored configuration. */
    onClearDraft: () -> Unit = {},
    onSync: () -> Unit = {},
    onCancelSync: () -> Unit = {},
    syncStatusText: String = xFavoritesSyncStatusText(state),
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var confirmApiSwitch by remember { mutableStateOf(false) }
    // A stored API source shows no RSS form until the user asks for that draft; a local draft keeps the
    // page honest about what is stored versus what is only being configured.
    var rssDraft by remember(state.sourceId) { mutableStateOf(false) }
    val showRssForm = state.isAlreadyRss || state.sourceId == null || rssDraft
    val draftOnly = rssDraft && !state.isAlreadyRss && state.sourceId != null
    var claimSameAccount by remember { mutableStateOf(false) }
    if (confirmApiSwitch) {
        AlertDialog(
            onDismissRequest = { confirmApiSwitch = false },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            title = {
                Text(
                    if (claimSameAccount) "确认这是同一个 X 收藏账号？" else "改用 X 官方 API？",
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    if (claimSameAccount) {
                        "这个本地 RSS 来源没有平台账号。确认后会用本次授权的账号认领它：同一行保留全部收藏与历史，再切换为 X API；新协议的分页进度会重新开始，不会沿用旧协议的游标。若该账号已属于另一个来源，本次不会做任何修改。"
                    } else {
                        "同步将改用已保存的 X 授权凭据；已保存的收藏与文章都会保留，订阅地址继续保存备用。"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmApiSwitch = false
                        if (claimSameAccount) {
                            val start = onAuthorizeApi(true)
                            start?.let { s ->
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(s.url)),
                                    )
                                }
                            }
                        } else if (state.hasApiCredential) {
                            onSwitchToApi()
                        } else {
                            val start = onAuthorizeApi(false)
                            start?.let { s ->
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(s.url)),
                                    )
                                }
                            }
                        }
                    },
                ) { Text(if (claimSameAccount || !state.hasApiCredential) "授权" else "切换") }
            },
            dismissButton = { TextButton(onClick = { confirmApiSwitch = false }) { Text("取消") } },
        )
    }
    BackHandler(enabled = state.isBackBlocked) {
        // Block system back while a confirmed save/switch or completion handoff is in progress.
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .performanceContent(),
        ) {
            XSettingsTopNav(
                enabled = !state.isBackBlocked,
                onBack = { if (!state.isBackBlocked) onBack() },
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Spacing.l),
            ) {
                XSettingsHero(title = state.displayName.ifBlank { "X 收藏" })

                Spacer(Modifier.height(Spacing.l))

                // A saved account syncs here, before anything about its configuration. Only an existing
                // source can be synced: there is nothing stored to sync while this page creates one.
                if (state.sourceId != null) {
                    XFavoritesSyncSection(
                        state = state,
                        statusText = syncStatusText,
                        onSync = onSync,
                        onCancelSync = onCancelSync,
                    )
                    Spacer(Modifier.height(Spacing.l))
                }

                // The same protocol picker as the add flow and the news detail. Nothing switches by itself:
                // the API option opens its authorization/confirm step and the RSS option keeps this form.
                ContentTransportPicker(
                    // Without a stored source there is nothing to switch: creating an RSS account and
                    // creating an API account are different entries, so no dead choice is offered here.
                    transports = if (state.sourceId == null) {
                        listOf(ContentTransportMode.RSS)
                    } else {
                        listOf(ContentTransportMode.API, ContentTransportMode.RSS)
                    },
                    // The current protocol is what the source really stores; the other one is an action.
                    selected = if (state.isAlreadyRss) ContentTransportMode.RSS else ContentTransportMode.API,
                    // This screen has its own copy and no container of its own, so the labels stay local.
                    title = "接入方式",
                    label = { if (it == ContentTransportMode.API) "原生 API" else "RSS" },
                    onSelect = { mode ->
                        val current = if (state.isAlreadyRss) ContentTransportMode.RSS else ContentTransportMode.API
                        when {
                            // Tapping the protocol that is already stored drops an unconfirmed draft.
                            mode == current -> if (draftOnly) {
                                rssDraft = false
                                onClearDraft()
                            }
                            // A stored API source really opens the RSS draft on this page.
                            mode == ContentTransportMode.RSS && state.sourceId != null &&
                                !state.isSwitching && !state.isTesting -> rssDraft = true
                            mode == ContentTransportMode.API && !state.isSwitching && !state.isTesting -> {
                                claimSameAccount = state.isLocalRssAccount
                                confirmApiSwitch = true
                            }
                        }
                    },
                    enabled = !state.isSwitching && !state.isTesting && !state.sourceMissing,
                )

                Spacer(Modifier.height(Spacing.l))

                if (!showRssForm) {
                    Text(
                        "当前接入：X 官方 API。选择 RSS 可先配置并试读订阅地址，确认前不会切换，也不会写入任何配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showRssForm) {
                if (draftOnly) {
                    // The draft is clearly separate from the stored protocol, and it can be dropped again.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "配置 RSS 草稿 · 当前接入仍是 X 官方 API",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            onClick = {
                                rssDraft = false
                                onClearDraft()
                            },
                            enabled = !state.isTesting && !state.isSwitching,
                        ) { Text("取消") }
                    }
                    Spacer(Modifier.height(Spacing.xs))
                }
                Text(
                    text = "收藏 RSS 地址",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                Spacer(Modifier.height(Spacing.s))

                OutlinedTextField(
                    value = state.urlInput,
                    onValueChange = onUrlChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = Height.input),
                    singleLine = true,
                    enabled = !state.isTesting && !state.isSwitching && !state.sourceMissing,
                    shape = RoundedCornerShape(Radius.m),
                    textStyle = MaterialTheme.typography.bodyMedium,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Link,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(IconSize.m),
                        )
                    },
                    trailingIcon = if (state.urlInput.isNotEmpty() && !state.isTesting && !state.isSwitching) {
                        {
                            IconButton(onClick = { onUrlChange("") }) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "清空地址",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(IconSize.s),
                                )
                            }
                        }
                    } else null,
                    placeholder = {
                        Text(
                            text = "粘贴私有 X 收藏 RSS 的 HTTPS 地址",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                    ),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { onImeDone() }),
                )

                state.previewSummary?.let { summary ->
                    Spacer(Modifier.height(Spacing.m))
                    XPreviewSuccessRow(
                        summary = summary,
                        isCreateMode = state.isCreateMode,
                    )
                } ?: state.errorMessage?.let { error ->
                    Spacer(Modifier.height(Spacing.m))
                    XPreviewErrorRow(message = error)
                }

                Spacer(Modifier.height(Spacing.l))

                XPrimaryActionButton(
                    state = state,
                    onClick = onPrimaryAction,
                )
                }

                Spacer(Modifier.height(Spacing.l))
            }
        }
    }
}

/**
 * Direct sync of the saved account. It shows the real task row of the shared sync queue, so a run in
 * progress, its last result and a failure are all readable here without another screen.
 */
@Composable
private fun XFavoritesSyncSection(
    state: XFavoritesRssSettingsState,
    statusText: String,
    onSync: () -> Unit,
    onCancelSync: () -> Unit,
) {
    val active = state.isSyncActive
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "同步收藏",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            // Only a run the queue already reports as active can be cancelled; a submission cannot.
            if (active) {
                TextButton(
                    onClick = onCancelSync,
                    enabled = state.canCancelSync,
                    modifier = Modifier.heightIn(min = Height.touchTarget),
                ) { Text(if (state.cancelRequested) "取消中…" else "取消同步") }
            }
        }
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            color = if (state.syncErrorMessage != null || state.cancelError != null) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        // The draft address is never synced, so say it plainly instead of letting the button imply it.
        if (!active && state.isUrlDraft && state.previewSummary == null) {
            Text(
                text = "未测试的新地址不会参与同步，同步仍使用已保存的订阅",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = onSync,
            enabled = state.canSync,
            shape = RoundedCornerShape(Radius.m),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = Height.touchTarget)
                .testTag(SYNC_ACTION_TAG),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                if (active) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(IconSize.xs),
                        strokeWidth = BorderWidth.m,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = if (active) "同步中…" else "立即同步",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

internal const val SYNC_ACTION_TAG = "x-favorites-sync-action"

@Composable
private fun XSettingsTopNav(
    enabled: Boolean,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Height.appBar)
            .padding(horizontal = Spacing.s, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = Height.touchTarget)
                .clip(RoundedCornerShape(Radius.s))
                .alpha(if (enabled) 1f else 0.45f)
                .clickable(enabled = enabled, role = Role.Button, onClick = onBack)
                .padding(horizontal = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "返回内容来源",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(IconSize.m),
            )
            Text(
                text = "内容来源",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun XSettingsHero(title: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Spacing.xs, bottom = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Surface(
            modifier = Modifier.size(IconSize.xxl),
            shape = RoundedCornerShape(Radius.m),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Box(contentAlignment = Alignment.Center) {
                XBrandMark(
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.l),
                )
            }
        }
    }
}

@Composable
private fun XPreviewSuccessRow(
    summary: XFavoritesRssPreviewSummary,
    isCreateMode: Boolean = false,
) {
    val isExistingDuplicate = isCreateMode && summary.existingSourceId != null
    val titleText = if (isExistingDuplicate) {
        "可用 · 该订阅已添加"
    } else {
        "可用 · ${summary.newItems} 条新收藏"
    }
    val detailText = when {
        isExistingDuplicate -> "将保留原来源与历史，不做修改"
        isCreateMode -> "不补历史 · 仅当前窗口"
        else -> "不补历史 · 旧收藏保留"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = Icons.Default.Check,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier
                .padding(top = Spacing.xxs)
                .size(IconSize.s),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.tertiary,
            )
            Text(
                text = detailText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun XPreviewErrorRow(message: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            imageVector = Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .padding(top = Spacing.xxs)
                .size(IconSize.s),
        )
        Text(
            text = message,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun XPrimaryActionButton(
    state: XFavoritesRssSettingsState,
    onClick: () -> Unit,
) {
    val label = xRssPrimaryActionLabel(state)
    val busy = state.isTesting || state.isSwitching
    Button(
        onClick = onClick,
        enabled = state.primaryActionEnabled,
        shape = RoundedCornerShape(Radius.m),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = Height.touchTarget),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = Spacing.xs),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(IconSize.xs),
                        strokeWidth = BorderWidth.m,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (!busy) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .size(IconSize.s),
                )
            }
        }
    }
}

internal fun xRssPrimaryActionLabel(state: XFavoritesRssSettingsState): String = when {
    state.isSwitching -> when {
        state.isCreateMode -> "保存中…"
        state.isAlreadyRss -> "更新中…"
        else -> "切换中…"
    }
    state.isTesting -> "测试中…"
    state.canConfirmSwitch -> when {
        state.isCreateMode && state.previewSummary?.existingSourceId != null -> "确认并保留原来源"
        state.isCreateMode -> "确认为收藏并保存"
        state.isAlreadyRss -> "确认为收藏并更新"
        else -> "确认为收藏并切换"
    }
    state.errorMessage != null -> "重新测试"
    else -> "测试订阅"
}

@Composable
internal fun XBrandMark(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.08f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val ribbon = Path().apply {
            moveTo(w * 0.21f, h * 0.17f)
            lineTo(w * 0.71f, h * 0.83f)
            lineTo(w * 0.83f, h * 0.83f)
            lineTo(w * 0.33f, h * 0.17f)
            close()
        }
        drawPath(path = ribbon, color = tint, style = stroke)
        drawLine(
            color = tint,
            start = Offset(w * 0.79f, h * 0.17f),
            end = Offset(w * 0.54f, h * 0.46f),
            strokeWidth = stroke.width,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.46f, h * 0.54f),
            end = Offset(w * 0.21f, h * 0.83f),
            strokeWidth = stroke.width,
            cap = StrokeCap.Round,
        )
    }
}
