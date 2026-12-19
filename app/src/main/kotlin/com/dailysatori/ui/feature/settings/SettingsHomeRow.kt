package com.dailysatori.ui.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForwardIos
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.SettingsRow
import com.dailysatori.ui.feature.settings.backup.BackupSettingsState
import com.dailysatori.ui.feature.settings.diagnostics.DiagnosticExportAccess
import com.dailysatori.ui.feature.settings.reminder.ReminderDeliveryAccess
import com.dailysatori.ui.feature.settings.reminder.ReminderSettingsState
import com.dailysatori.ui.feature.settings.reminder.localizedName
import com.dailysatori.ui.theme.*

internal class SettingsHomeState(
    val app: SettingsState,
    val summary: HomeSummary,
    val reminders: ReminderSettingsState,
    val backup: BackupSettingsState,
    val diagnostics: DiagnosticExportAccess,
    val i18n: I18nService,
) {
    val access = reminders.deliveryAccess

    fun actionText(action: SettingsAction?): String? = when (action) {
        SettingsAction.REMINDER_ACCESS -> access.problem()?.let { i18n.t("settings_home.grant") }
        SettingsAction.ADD_SOURCE -> i18n.t("settings_home.add")
        SettingsAction.BACKUP -> when {
            backup.isBackingUp -> i18n.t("settings_home.backing_up")
            backup.backupDirectory.isBlank() || !backup.hasBackupPassword -> null
            else -> i18n.t("settings_design.backup_now")
        }
        SettingsAction.CHECK_UPDATE -> i18n.t(if (app.isCheckingUpdate) "settings_design.checking_update" else "settings_design.check_update")
        SettingsAction.EXPORT_LOGS -> i18n.t("settings_design.export_logs")
        null -> null
    }

    fun enabled(action: SettingsAction?) = when (action) {
        SettingsAction.BACKUP -> !backup.isBackingUp && !backup.isSavingDirectory && !backup.isVerifying
        SettingsAction.CHECK_UPDATE -> app.updateChannelLoaded && !app.isCheckingUpdate && !app.isDownloadingUpdate
        SettingsAction.EXPORT_LOGS -> !diagnostics.export.phase.isBusy()
        else -> true
    }

    @Composable
    fun subtitle(item: SettingsEntry): String {
        val page = item.destination.page
        if (item.destination.section == "access") {
            val count = permissionRows(summary, access).count { it.status == "denied" }
            return if (count > 0) i18n.t("settings_home.permission_count", count) else i18n.t(item.description)
        }
        if (item.destination.section != null && item.action == null) return i18n.t(item.description)
        return when (page) {
            SettingsPage.REMINDERS -> reminderSummary()
            SettingsPage.WEB_SERVICE -> listOf(i18n.t(if (app.webServerRunning) "settings_home.running" else "settings_home.off"),
                i18n.t("settings_home.local")).joinToString(" · ")
            SettingsPage.UPDATES -> if (item.action == null) "${app.updateChannel.label} · Daily Satori"
                else "${app.currentVersion} · ${app.updateChannel.label}"
            SettingsPage.DIAGNOSTICS -> exportLogSubtitle(diagnostics, i18n)
            SettingsPage.PRIVACY -> i18n.t("settings_home.privacy")
            SettingsPage.PLUGIN_CENTER, SettingsPage.BACKUP_RESTORE -> i18n.t(item.description)
            SettingsPage.BACKUP_SETTINGS -> when {
                backup.error != null -> i18n.t("settings_home.backup_error")
                backup.backupDirectory.isBlank() || !backup.hasBackupPassword -> i18n.t("settings_home.unconfigured")
                else -> summary.labels[page] ?: i18n.t("settings_home.loading")
            }
            else -> summary.labels[page] ?: i18n.t("settings_home.loading")
        }
    }

    @Composable
    private fun reminderSummary(): String {
        access.problem()?.let { return i18n.t("settings_home.$it") }
        val profile = reminders.profiles.firstOrNull { it.id == reminders.defaultProfileId }
        return listOfNotNull(
            profile?.localizedName(),
            i18n.t("settings_home.sound").takeIf { reminders.defaultSoundEnabled },
            i18n.t("settings_home.vibrate").takeIf { reminders.defaultVibrationEnabled },
            i18n.t("settings_home.silent").takeUnless { reminders.defaultSoundEnabled || reminders.defaultVibrationEnabled },
        ).joinToString(" · ")
    }
}

@Composable
internal fun SettingsHomeEntryRow(
    item: SettingsEntry, home: SettingsHomeState, divider: Boolean, open: () -> Unit, action: () -> Unit,
) {
    val label = home.actionText(item.action)
    val enabled = home.enabled(item.action)
    val check = item.action == SettingsAction.CHECK_UPDATE
    val warning = item.action == SettingsAction.REMINDER_ACCESS && label != null ||
        item.action == SettingsAction.BACKUP && home.backup.error != null
    Row(Modifier.fillMaxWidth().heightIn(min = Height.touchTarget + Spacing.xl),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clickable(enabled = !check || enabled, role = Role.Button, onClick = if (check) action else open)
            .heightIn(min = Height.touchTarget + Spacing.xl).padding(start = Spacing.m, end = Spacing.s, top = Spacing.s, bottom = Spacing.s),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m - Spacing.xxs)) {
            HomeIcon(item.destination)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(home.i18n.t(item.homeTitle()), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                Text(home.subtitle(item), style = MaterialTheme.typography.bodyMedium,
                    color = if (warning) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (label == null) Icon(Icons.AutoMirrored.Outlined.ArrowForwardIos, null,
                Modifier.padding(end = Spacing.s).size(IconSize.xs), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (label != null) {
            Box(Modifier.padding(end = Spacing.s).clip(RoundedCornerShape(Radius.l))
                .clickable(enabled = enabled, role = Role.Button, onClick = action)
                .sizeIn(minWidth = Height.touchTarget, minHeight = Height.touchTarget)
                .padding(horizontal = Spacing.xs), contentAlignment = Alignment.Center) {
                Text(label, Modifier.background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Radius.l))
                    .padding(horizontal = Spacing.s + Spacing.xs, vertical = Spacing.s),
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
    if (divider) HorizontalDivider(Modifier.padding(start = Spacing.xxl + Spacing.m + Spacing.xs),
        thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
}

@Composable
private fun HomeIcon(destination: SettingsDestination) {
    val page = destination.page
    val colors = MaterialTheme.colorScheme
    val (background, tint) = when (page) {
        SettingsPage.AUTHORIZATION, SettingsPage.SKILLS, SettingsPage.DIAGNOSTICS -> colors.secondaryContainer to colors.secondary
        SettingsPage.DIARY_TAGS, SettingsPage.SPEECH -> colors.tertiaryContainer to colors.tertiary
        SettingsPage.MCP_SERVER, SettingsPage.PRIVACY -> colors.surfaceVariant to colors.onSurfaceVariant
        else -> colors.primaryContainer to colors.primary
    }
    val icon = when (page) {
        SettingsPage.REMINDERS -> Icons.Outlined.Notifications
        SettingsPage.AUTHORIZATION -> if (destination.section == "access") Icons.Outlined.Shield else Icons.Outlined.ReceiptLong
        SettingsPage.DIARY_TAGS -> Icons.Outlined.Sell
        SettingsPage.AI_CONFIG -> Icons.Outlined.ViewInAr
        SettingsPage.SPEECH -> Icons.Outlined.Mic
        SettingsPage.SKILLS, SettingsPage.PLUGIN_CENTER -> Icons.Outlined.AutoAwesome
        SettingsPage.MCP_SERVER -> Icons.Outlined.WorkOutline
        SettingsPage.WEB_SERVICE -> Icons.Outlined.DesktopWindows
        SettingsPage.CONTENT_SOURCES -> Icons.Outlined.Article
        SettingsPage.BACKUP_SETTINGS -> if (destination.section == "transfer") Icons.Outlined.PhoneAndroid else Icons.Outlined.CloudUpload
        SettingsPage.BACKUP_RESTORE -> Icons.Outlined.Restore
        SettingsPage.PRIVACY -> Icons.Outlined.Lock
        SettingsPage.UPDATES -> if (destination.section == "check") Icons.Outlined.Refresh else Icons.Outlined.Info
        else -> Icons.Outlined.MonitorHeart
    }
    Box(Modifier.size(Height.touchTarget - Spacing.s).background(background, RoundedCornerShape(Radius.m)),
        contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(IconSize.l), tint = tint) }
}

internal data class PermissionRow(val key: String, val status: String, val target: SettingsDestination)

internal fun permissionRows(summary: HomeSummary, access: ReminderDeliveryAccess): List<PermissionRow> = buildList {
    fun status(granted: Boolean?, required: Boolean = true): String = when {
        granted == null -> "loading"
        granted -> "allow"
        !required -> "optional"
        else -> "denied"
    }
    val reminder = SettingsDestination(SettingsPage.REMINDERS, "permissions")
    add(PermissionRow("notify", status(access.notificationsAllowed), reminder))
    add(PermissionRow("timing", status(access.exactAlarmsAllowed), reminder))
    if (access.disabledChannelIds.isNotEmpty()) add(PermissionRow("channel", "denied", reminder))
    add(PermissionRow("read_sms", status(summary.smsGranted, summary.smsEnabled),
        SettingsDestination(SettingsPage.AUTHORIZATION, "sms")))
    add(PermissionRow("read_notifications", status(summary.notificationGranted, summary.notificationEnabled),
        SettingsDestination(SettingsPage.AUTHORIZATION, "notification")))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PermissionSummarySheet(
    summary: HomeSummary, access: ReminderDeliveryAccess, i18n: I18nService, dismiss: () -> Unit,
    open: (SettingsDestination) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Text(i18n.t("settings_design.permissions"), Modifier.padding(horizontal = Spacing.m).semantics { heading() },
            style = MaterialTheme.typography.titleLarge)
        permissionRows(summary, access).forEach { row ->
            SettingsRow(if (row.status == "allow") Icons.Outlined.CheckCircle else Icons.Outlined.Info,
                i18n.t("settings_home.${row.key}"), i18n.t("settings_home.${row.status}"), { open(row.target) })
        }
        Spacer(Modifier.height(Spacing.m))
    }
}
