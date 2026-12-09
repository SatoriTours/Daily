package com.dailysatori.ui.feature.settings.hotnews

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RssFeed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun HotNewsSettingsScreen(
    onBack: () -> Unit,
    /** Opened from one platform row, or from the add entry when [adding] is true. */
    initialPlatform: String? = null,
    adding: Boolean = false,
    /** The add entry already chose the platform's official public ranking instead of a feed. */
    addingOfficial: Boolean = false,
    viewModel: HotNewsSettingsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val i18n: I18nService = koinInject()
    val uriHandler = LocalUriHandler.current
    var openedForPlatform by rememberSaveable(initialPlatform) { mutableStateOf(false) }
    LaunchedEffect(initialPlatform, adding, addingOfficial) {
        val platform = HotNewsPlatform.entries.firstOrNull { it.key == initialPlatform } ?: return@LaunchedEffect
        if (adding) viewModel.add(platform, official = addingOfficial) else viewModel.edit(platform)
    }
    // Opened for one platform: saving or cancelling goes straight back to the unified list instead of
    // falling back to the full platform list, which would bypass the single add entry.
    LaunchedEffect(state.editor) {
        if (initialPlatform == null) return@LaunchedEffect
        if (state.editor != null) openedForPlatform = true else if (openedForPlatform) onBack()
    }
    state.editor?.let { platform ->
        FeedEditor(platform, state, viewModel, i18n)
        return
    }
    SettingsScaffold(title = i18n.t("news_sources.title"), onBack = onBack) { modifier ->
        Column(
            modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing.m).performanceContent(),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            Text(
                i18n.t("news_sources.intro"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs),
            )
            state.message?.let { message ->
                Surface(
                    shape = RoundedCornerShape(Radius.m),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
                    )
                }
            }
            listOf(true, false).forEach { core ->
                val platforms = HotNewsPlatform.entries.filter { it.core == core }
                val enabledCount = platforms.count { state.preferences.source(it).enabled }
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xs),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            i18n.t(if (core) "news_sources.core" else "news_sources.supplemental"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "$enabledCount / ${platforms.size} 已启用",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(Radius.card),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            platforms.forEachIndexed { index, platform ->
                                SourceSettingRow(
                                    platform = platform,
                                    state = state,
                                    viewModel = viewModel,
                                    i18n = i18n,
                                )
                                if (index < platforms.lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = Spacing.m),
                                        thickness = BorderWidth.xs,
                                        color = MaterialTheme.colorScheme.outline,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier
                    .clickable { uriHandler.openUri("https://docs.rsshub.app/") }
                    .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.AutoMirrored.Outlined.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(IconSize.xs),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    i18n.t("news_sources.rsshub_docs"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(Spacing.s))
        }
    }
    state.editor?.let { platform -> FeedEditor(platform, state, viewModel, i18n) }
}

@Composable
private fun SourceSettingRow(
    platform: HotNewsPlatform,
    state: HotNewsSettingsState,
    viewModel: HotNewsSettingsViewModel,
    i18n: I18nService,
) {
    val config = state.preferences.source(platform)
    val actionsEnabled = !state.saving && state.testing == null
    val isTesting = state.testing == platform
    Column(
        modifier = Modifier.fillMaxWidth().testTag("hot-news-source-${platform.key}")
            .padding(horizontal = Spacing.m, vertical = Spacing.m),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            ) {
                Text(
                    platform.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (config.feedUrl.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(Radius.circular),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                    ) {
                        Text(
                            text = i18n.t("news_sources.rss_ready"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xxs),
                        )
                    }
                }
            }
            Switch(
                checked = config.enabled,
                enabled = actionsEnabled,
                onCheckedChange = { viewModel.setEnabled(platform, it) },
                modifier = Modifier.scale(0.84f),
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SourceActionPill(
                icon = Icons.Outlined.RssFeed,
                label = i18n.t(if (config.feedUrl.isBlank()) "news_sources.edit_feed" else "news_sources.configured"),
                enabled = actionsEnabled,
                onClick = { viewModel.edit(platform) },
            )
            SourceActionPill(
                icon = Icons.Outlined.PlayArrow,
                label = i18n.t(if (isTesting) "news_sources.testing" else "news_sources.test"),
                enabled = actionsEnabled,
                loading = isTesting,
                onClick = { viewModel.test(platform) },
            )
        }
    }
}

@Composable
private fun SourceActionPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    highlighted: Boolean = false,
    loading: Boolean = false,
    onClick: () -> Unit,
) {
    val contentColor = when {
        !enabled && !loading -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        highlighted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(Radius.circular),
        color = if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            BorderWidth.xs,
            if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.outline,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.s + Spacing.xxs, vertical = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(IconSize.xs),
                    strokeWidth = BorderWidth.m,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Icon(icon, contentDescription = null, modifier = Modifier.size(IconSize.xs), tint = contentColor)
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun FeedEditor(
    platform: HotNewsPlatform,
    state: HotNewsSettingsState,
    viewModel: HotNewsSettingsViewModel,
    i18n: I18nService,
) {
    BackHandler(onBack = viewModel::closeEditor)
    val official = state.modeDraft == HOT_NEWS_MODE_OFFICIAL && platform.supportsOfficialRanking
    SettingsScaffold(
        // The row and the editor agree: a default name still says what the source is.
        title = state.nameDraft.ifBlank { platform.hotListTitle },
        onBack = viewModel::closeEditor,
        navigationBusy = state.saving,
        showAssistant = false,
    ) { modifier ->
        Column(
            modifier = modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
                .padding(Spacing.l).performanceContent(),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            OutlinedTextField(
                value = state.nameDraft,
                onValueChange = viewModel::updateName,
                label = { Text(i18n.t("content_sources.rename_label")) },
                placeholder = { Text(platform.hotListTitle) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !state.saving,
            )
            if (platform.supportsOfficialRanking) {
                Text(
                    i18n.t("content_sources.type_title"),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    HotNewsModeRow(
                        title = i18n.t("content_sources.type_rss"),
                        detail = i18n.t("content_sources.type_rss_detail"),
                        selected = !official,
                        enabled = !state.saving,
                        onClick = { viewModel.updateMode(HOT_NEWS_MODE_RSS) },
                    )
                    HotNewsModeRow(
                        title = i18n.t("content_sources.type_official"),
                        detail = i18n.t("content_sources.type_official_github_detail"),
                        selected = official,
                        enabled = !state.saving,
                        onClick = { viewModel.updateMode(HOT_NEWS_MODE_OFFICIAL) },
                    )
                }
            }
            if (official) {
                Text(
                    i18n.t("content_sources.official_trending_hint"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.editorError?.let { error ->
                    Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            } else {
                OutlinedTextField(
                    value = state.feedUrlDraft,
                    onValueChange = viewModel::updateFeedUrl,
                    label = { Text(i18n.t("news_sources.feed_address")) },
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    enabled = !state.saving,
                    isError = state.editorError != null,
                    supportingText = state.editorError?.let { error -> { Text(error) } },
                )
                if (platform.defaultFeedUrl.isNotBlank() && state.feedUrlDraft != platform.defaultFeedUrl) {
                    TextButton(
                        onClick = { viewModel.updateFeedUrl(platform.defaultFeedUrl) },
                        enabled = !state.saving,
                    ) { Text(i18n.t("news_sources.defaults")) }
                }
            }
            Button(
                onClick = viewModel::saveFeedUrl,
                enabled = !state.saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = Height.touchTarget),
            ) { Text(i18n.t("button.save")) }
        }
    }
}

/** One way of reading this platform, with the reason it is the way it is. */
@Composable
private fun HotNewsModeRow(
    title: String,
    detail: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(Radius.m),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            BorderWidth.xs,
            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outline,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            )
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
