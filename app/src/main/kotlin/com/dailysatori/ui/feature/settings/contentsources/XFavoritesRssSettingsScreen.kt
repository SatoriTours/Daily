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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.datetime.Clock
import org.koin.androidx.compose.koinViewModel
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

    LaunchedEffect(state.previewSummary?.expiresAt) {
        val expiresAt = state.previewSummary?.expiresAt ?: return@LaunchedEffect
        val remaining = expiresAt - Clock.System.now().toEpochMilliseconds()
        if (remaining > 0L) {
            delay(remaining)
        }
        viewModel.refreshExpiration()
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
    )
}

@Composable
internal fun XFavoritesRssSettingsContent(
    state: XFavoritesRssSettingsState,
    onBack: () -> Unit,
    onUrlChange: (String) -> Unit,
    onPrimaryAction: () -> Unit,
    onImeDone: () -> Unit,
) {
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

                Spacer(Modifier.height(Spacing.m))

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
                            text = if (state.isAlreadyRss) {
                                "已配置私有 RSS，输入新地址可测试并替换"
                            } else {
                                "粘贴私有 X 收藏 RSS 的 HTTPS 地址"
                            },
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

                Spacer(Modifier.height(Spacing.l))
            }
        }
    }
}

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
