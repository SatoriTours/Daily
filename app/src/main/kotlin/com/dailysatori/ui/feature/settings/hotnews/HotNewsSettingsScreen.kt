package com.dailysatori.ui.feature.settings.hotnews

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.hotnews.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.component.settings.SettingsTextField
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun HotNewsSettingsScreen(
    onBack: () -> Unit,
    /** The one platform this editor configures; there is no second full-list page. */
    initialPlatform: String,
    adding: Boolean = false,
    /** The add entry already chose the platform's official public ranking instead of a feed. */
    addingOfficial: Boolean = false,
    viewModel: HotNewsSettingsViewModel = koinViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val i18n: I18nService = koinInject()
    val platform = remember(initialPlatform) {
        HotNewsPlatform.entries.firstOrNull { it.key == initialPlatform }
    }
    LaunchedEffect(platform, adding, addingOfficial) {
        if (platform == null) {
            onBack()
            return@LaunchedEffect
        }
        val current = viewModel.state.value
        if (current.editor == platform || current.saveCompleted) return@LaunchedEffect
        if (adding) viewModel.add(platform, official = addingOfficial) else viewModel.edit(platform)
    }
    val finishedSaving = state.saveCompleted && !state.saving
    LaunchedEffect(finishedSaving) {
        if (finishedSaving) {
            viewModel.closeEditor()
            onBack()
        }
    }
    val cancel = {
        if (!viewModel.state.value.saving) {
            viewModel.closeEditor()
            onBack()
        }
    }
    BackHandler(onBack = cancel)
    val editing = state.editor ?: return
    if (editing != platform) return
    FeedEditor(editing, state, viewModel, i18n, cancel)
}

@Composable
private fun FeedEditor(
    platform: HotNewsPlatform,
    state: HotNewsSettingsState,
    viewModel: HotNewsSettingsViewModel,
    i18n: I18nService,
    onCancel: () -> Unit,
) {
    val official = state.modeDraft == HOT_NEWS_MODE_OFFICIAL && platform.supportsOfficialRanking
    SettingsScaffold(
        // The row and the editor agree: a default name still says what the source is.
        title = state.nameDraft.ifBlank { platform.hotListTitle },
        onBack = onCancel,
        navigationBusy = state.saving,
        showAssistant = false,
    ) { modifier ->
        Column(
            modifier = modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
                .padding(Spacing.l).performanceContent(),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            SettingsTextField(
                value = state.nameDraft,
                onValueChange = viewModel::updateName,
                label = { Text(i18n.t("content_sources.rename_label")) },
                placeholder = { Text(platform.hotListTitle) },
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
                SettingsTextField(
                    value = state.feedUrlDraft,
                    onValueChange = viewModel::updateFeedUrl,
                    label = { Text(i18n.t("news_sources.feed_address")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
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
