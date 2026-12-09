package com.dailysatori.ui.feature.settings.contentsources

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.SettingsActionRow
import com.dailysatori.ui.component.settings.SettingsCard
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.theme.*
import org.koin.compose.koinInject

/**
 * The sources a user can add. A platform is one choice; the protocol it is read with is a second,
 * inner choice, because a source is never "an RSS row" or "an API row" in the list.
 *
 * [transports] lists only the protocols that source really supports, so a custom address never offers
 * a native API it cannot have.
 */
internal enum class ContentSourcePreset(
    val titleKey: String,
    val detailKey: String,
    val transports: List<ContentTransportMode>,
    /**
     * Why this source has no public unauthenticated entry, so no such option is offered. Null when the
     * entry is a user-provided service or address, where the question does not apply.
     */
    val noPublicEntryReasonKey: String?,
) {
    X_FAVORITES(
        "content_sources.add_x",
        "content_sources.add_x_detail",
        listOf(ContentTransportMode.API, ContentTransportMode.RSS),
        "content_sources.type_reason_x",
    ),
    X_TIMELINE(
        "content_sources.add_timeline",
        "content_sources.add_timeline_detail",
        listOf(ContentTransportMode.API, ContentTransportMode.RSS),
        "content_sources.type_reason_x_timeline",
    ),
    GITHUB_STARS(
        "content_sources.add_github",
        "content_sources.add_github_detail",
        listOf(ContentTransportMode.API, ContentTransportMode.RSS),
        "content_sources.type_reason_github_stars",
    ),
    NEWS_SERVICE(
        "content_sources.add_news",
        "content_sources.add_news_detail",
        listOf(ContentTransportMode.API, ContentTransportMode.RSS),
        null,
    ),
    CUSTOM_FEED(
        "content_sources.add_custom",
        "content_sources.add_custom_detail",
        listOf(ContentTransportMode.RSS),
        null,
    ),
    ;

    val defaultTransport: ContentTransportMode get() = transports.first()
}

/** Translation key of one protocol inside a picker; the same wording is used in the details. */
internal val ContentTransportMode.choiceTitleKey: String
    get() = when (this) {
        ContentTransportMode.API -> "content_sources.transport_native_api"
        ContentTransportMode.RSS -> "content_sources.transport_rss"
    }

/**
 * The single "add source" entry: pick the source, then its protocol. Only the protocols that source
 * supports are offered, and the real validation happens in the source's own form before anything is
 * saved, so a failed check never replaces the current configuration.
 */
@Composable
internal fun ContentSourceAddScreen(
    onBack: () -> Unit,
    onConfirm: (ContentSourcePreset, ContentTransportMode) -> Unit,
    /** Platforms the user does not have yet; each one opens its own way of reading. */
    platformsToAdd: List<HotNewsPlatform> = emptyList(),
    onPickPlatform: (String, Boolean) -> Unit = { _, _ -> },
    /** Reads a public GitHub account's stars through the official endpoint without any credential. */
    onAddPublicGithub: (() -> Unit)? = null,
) {
    val i18n: I18nService = koinInject()
    var preset by rememberSaveable { mutableStateOf<ContentSourcePreset?>(null) }
    var transport by rememberSaveable { mutableStateOf(ContentTransportMode.API) }
    /** Platform whose way of reading is being chosen; null keeps the source list. */
    var platformKey by rememberSaveable { mutableStateOf<String?>(null) }
    val stepBack: () -> Unit = {
        when {
            platformKey != null -> platformKey = null
            preset != null -> preset = null
            else -> onBack()
        }
    }

    BackHandler(enabled = preset != null || platformKey != null) {
        if (platformKey != null) platformKey = null else preset = null
    }

    SettingsScaffold(title = i18n.t("content_sources.add"), onBack = stepBack) { modifier ->
        Column(
            modifier = modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.m, vertical = Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.l),
        ) {
            val selected = preset
            val choosingPlatform = platformKey?.let { key -> platformsToAdd.firstOrNull { it.key == key } }
            if (choosingPlatform != null) {
                // A platform that publishes a readable official ranking offers exactly two ways, and the
                // user's tap picks one: nothing is substituted behind their back.
                Text(
                    i18n.t("content_sources.type_title"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.xs),
                )
                SettingsCard {
                    SettingsActionRow(
                        title = i18n.t("content_sources.type_official"),
                        description = i18n.t("content_sources.type_official_github_detail"),
                        onClick = { onPickPlatform(choosingPlatform.key, true) },
                    )
                    SettingsActionRow(
                        title = i18n.t("content_sources.type_rss"),
                        description = i18n.t("content_sources.type_rss_detail"),
                        onClick = { onPickPlatform(choosingPlatform.key, false) },
                        showDivider = false,
                    )
                }
            } else if (selected == null) {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text(
                        i18n.t("content_sources.add_pick_source"),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.xs),
                    )
                    SettingsCard {
                        ContentSourcePreset.entries.forEachIndexed { index, entry ->
                            SettingsActionRow(
                                title = i18n.t(entry.titleKey),
                                description = i18n.t(entry.detailKey),
                                onClick = {
                                    preset = entry
                                    transport = entry.defaultTransport
                                },
                                showDivider = index < ContentSourcePreset.entries.lastIndex,
                            )
                        }
                    }
                    if (platformsToAdd.isNotEmpty()) {
                        Text(
                            i18n.t("content_sources.add_platforms"),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = Spacing.xs),
                        )
                        SettingsCard {
                            // A platform feed only reads RSS, so it goes straight to configuring its address.
                            platformsToAdd.forEachIndexed { index, platform ->
                                SettingsActionRow(
                                    title = platform.displayName,
                                    description = if (platform.supportsOfficialRanking) {
                                        i18n.t("content_sources.add_platform_official_detail")
                                    } else {
                                        i18n.t("content_sources.add_platform_detail")
                                    },
                                    onClick = {
                                        if (platform.supportsOfficialRanking) platformKey = platform.key
                                        else onPickPlatform(platform.key, false)
                                    },
                                    showDivider = index < platformsToAdd.lastIndex,
                                )
                            }
                        }
                    }
                }
            } else {
                ContentTransportPicker(
                    transports = selected.transports,
                    selected = transport,
                    onSelect = { transport = it },
                    title = i18n.t("content_sources.transport_title"),
                    label = { i18n.t(it.choiceTitleKey) },
                )
                Text(
                    i18n.t(selected.detailKey),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Spacing.xs),
                )
                if (selected == ContentSourcePreset.GITHUB_STARS && onAddPublicGithub != null) {
                    SettingsCard {
                        SettingsActionRow(
                            title = i18n.t("content_sources.type_github_public"),
                            description = i18n.t("content_sources.type_github_public_detail"),
                            onClick = onAddPublicGithub,
                            showDivider = false,
                        )
                    }
                } else selected.noPublicEntryReasonKey?.let { reasonKey ->
                    Text(
                        i18n.t("content_sources.type_official_unavailable", i18n.t(reasonKey)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = Spacing.xs),
                    )
                }
                Button(
                    onClick = { onConfirm(selected, transport) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(i18n.t("content_sources.add_next"))
                }
            }
            Text(
                i18n.t("content_sources.add_name_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs),
            )
            Text(
                i18n.t("content_sources.add_hint"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.xs),
            )
        }
    }
}

/**
 * One protocol per source, chosen inside a segmented row. A source that supports a single protocol
 * gets its name only, so no choice is offered where there is nothing to choose.
 */
@Composable
internal fun ContentTransportPicker(
    transports: List<ContentTransportMode>,
    selected: ContentTransportMode,
    onSelect: (ContentTransportMode) -> Unit,
    /** Caller-supplied wording, so this控件 never needs a container that the hosting screen lacks. */
    title: String,
    label: (ContentTransportMode) -> String,
    enabled: Boolean = true,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.xs),
        )
        if (transports.size > 1) {
            ContentTransportSegment(
                transports = transports,
                selected = selected,
                onSelect = onSelect,
                label = label,
                enabled = enabled,
            )
        } else {
            Text(
                transports.singleOrNull()?.let(label).orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = Spacing.xs),
            )
        }
    }
}

@Composable
private fun ContentTransportSegment(
    transports: List<ContentTransportMode>,
    selected: ContentTransportMode,
    onSelect: (ContentTransportMode) -> Unit,
    label: (ContentTransportMode) -> String,
    enabled: Boolean = true,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Row(modifier = Modifier.padding(Spacing.xxs), horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            transports.forEach { mode ->
                val isSelected = mode == selected
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .testTag("content-transport-" + mode.name.lowercase())
                        .selectable(selected = isSelected, enabled = enabled, role = Role.Tab) { onSelect(mode) },
                    shape = RoundedCornerShape(Radius.s),
                    color = if (isSelected) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.surfaceContainer,
                    border = if (isSelected) {
                        BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline)
                    } else {
                        null
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.s + Spacing.xxs),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = label(mode),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}

