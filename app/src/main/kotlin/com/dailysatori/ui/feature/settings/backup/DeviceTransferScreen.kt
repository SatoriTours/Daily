package com.dailysatori.ui.feature.settings.backup

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dailysatori.core.transfer.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.feature.settings.reminder.AndroidReminderDeliveryAccessChecker
import com.dailysatori.ui.theme.*
import com.dailysatori.data.repository.SettingRepository
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.*
import org.koin.compose.koinInject

private fun date(time: Long) = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

@Composable
internal fun TransferEntry(i18n: I18nService, enabled: Boolean, open: () -> Unit) {
    val controller = koinInject<TransferController>()
    val safety = controller.store.safetyDate
    Surface(shape = RoundedCornerShape(Radius.card), border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline)) {
        Column {
            BackupSettingRow(Icons.Default.Phonelink, i18n.t("transfer.title"),
                i18n.t("transfer.subtitle"), enabled, safety > 0, open)
            if (safety > 0) BackupSettingRow(Icons.Default.Lock, i18n.t("transfer.safety"),
                i18n.t("transfer.saved", date(safety)), enabled, onClick = open)
        }
    }
}

@Composable
internal fun DeviceTransferScreen(onBack: () -> Unit) {
    val controller = koinInject<TransferController>()
    val i18n = koinInject<I18nService>()
    val state by controller.state.collectAsState()
    val view = LocalView.current
    val activity = LocalContext.current as? Activity
    var scan by remember { mutableStateOf(false) }
    val committing = state.stage == Stage.COMMIT
    val back = {
        when {
            committing -> Unit
            scan -> scan = false
            state.stage != Stage.HOME -> controller.cancel()
            else -> onBack()
        }
    }
    BackHandler { back() }
    DisposableEffect(state.stage == Stage.QR || state.stage == Stage.APPROVE || state.stage == Stage.WAIT || scan) {
        val window = activity?.window
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val wasSecure = window?.attributes?.flags?.and(secure) == secure
        if (state.stage in setOf(Stage.QR, Stage.APPROVE, Stage.WAIT) || scan) window?.addFlags(secure)
        onDispose {
            if (!wasSecure) window?.clearFlags(secure)
        }
    }
    DisposableEffect(view) {
        val kept = view.keepScreenOn
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = kept
            if (activity?.isChangingConfigurations != true) controller.cancel()
        }
    }
    SettingsScaffold(i18n.t("transfer.title"), onBack = back, navigationBusy = committing, showAssistant = false) { modifier ->
        val scroll = rememberScrollState()
        LaunchedEffect(state.stage, scan) { scroll.scrollTo(0) }
        Column(modifier.fillMaxSize().verticalScroll(scroll).padding(Spacing.l),
            verticalArrangement = Arrangement.spacedBy(Spacing.m), horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                scan -> TransferScanner(i18n) { scan = false; controller.start(it) }
                state.stage == Stage.HOME -> TransferHome(i18n, controller) { scan = true }
                else -> TransferStatus(i18n, state, controller)
            }
            if (!committing && (scan || state.stage != Stage.HOME)) {
                TextButton(onClick = back) {
                    Text(i18n.t(if (state.stage in listOf(Stage.ERROR, Stage.SENT, Stage.PENDING)) "transfer.back" else "transfer.cancel"))
                }
            }
        }
    }
}

@Composable
private fun TransferHome(t: I18nService, controller: TransferController, scan: () -> Unit) {
    Text(t.t("transfer.intro"), style = MaterialTheme.typography.bodyLarge)
    Surface(shape = RoundedCornerShape(Radius.card), border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline)) {
        Column {
            BackupSettingRow(Icons.Default.Upload, t.t("transfer.old"), t.t("transfer.old_help"), true, true,
                onClick = { controller.start() })
            BackupSettingRow(Icons.Default.Download, t.t("transfer.new"), t.t("transfer.new_help"), true, onClick = scan)
        }
    }
    Text(t.t("transfer.help"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val store = controller.store
    if (koinInject<SettingRepository>().get("transfer.background_hold") == "true") {
        TransferAccess(t, controller)
    }
    var safety by remember { mutableLongStateOf(store.safetyDate) }
    if (safety > 0) {
        var action by remember { mutableStateOf("") }
        Text(t.t("transfer.safety"), style = MaterialTheme.typography.titleMedium)
        Text(t.t("transfer.saved", date(safety)), style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
            OutlinedButton(onClick = { action = "restore" }) { Text(t.t("transfer.restore")) }
            TextButton(onClick = { action = "delete" }) { Text(t.t("transfer.delete"), color = MaterialTheme.colorScheme.error) }
        }
        if (action.isNotEmpty()) AlertDialog(onDismissRequest = { action = "" },
            title = { Text(t.t("transfer.$action")) },
            text = { Text(t.t("transfer.${action}_confirm")) },
            confirmButton = { TextButton(onClick = {
                if (action == "restore") controller.start(undo = true)
                else if (runCatching { store.deleteSafety() }.isSuccess) safety = 0
                action = ""
            }) { Text(t.t("transfer.$action")) } },
            dismissButton = { TextButton(onClick = { action = "" }) { Text(t.t("transfer.cancel")) } })
    }
}

@Composable
internal fun TransferResultDialog() {
    val context = LocalContext.current
    if (!remember { context.noBackupFilesDir.resolve("transfer-result").isFile }) return
    val controller = koinInject<TransferController>()
    val store = controller.store
    var receipt by remember { mutableStateOf(store.result) }
    val result = receipt ?: return
    val t = koinInject<I18nService>()
    val success = result.endsWith(":success")
    val counts = remember(result) { store.verifiedCounts }
    val close = { store.dismissResult(); receipt = null }
    AlertDialog(onDismissRequest = close,
        title = { Text(t.t(when (result) {
            "receive:success" -> "transfer.completed"
            "undo:success" -> "transfer.undo_completed"
            else -> "transfer.not_restored"
        })) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
                if (success) {
                    if (counts.isNotEmpty()) TransferCounts(t, counts)
                    TransferAccess(t, controller, close)
                } else Text(t.t("transfer.failed"))
                if (store.safetyDate > 0) Text(t.t("transfer.safety_path", date(store.safetyDate)))
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(t.t("transfer.close")) } })
}

@Composable
private fun TransferAccess(t: I18nService, controller: TransferController, dismiss: () -> Unit = {}) {
    val context = LocalContext.current
    val checker = remember(context) { AndroidReminderDeliveryAccessChecker(context) }
    var access by remember(checker) { mutableStateOf(checker.current()) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, checker) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) access = checker.current()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    Text(t.t("transfer.details"), style = MaterialTheme.typography.bodyMedium)
    if (!access.notificationsAllowed || access.disabledChannelIds.isNotEmpty() || !access.exactAlarmsAllowed) {
        val exact = access.notificationsAllowed && !access.exactAlarmsAllowed
        OutlinedButton(onClick = {
            val uri = Uri.parse("package:${context.packageName}")
            val intent = Intent(if (exact) Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM else Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
            runCatching { context.startActivity(intent) }
        }) { Text(t.t(if (exact) "transfer.alarm" else "transfer.notification")) }
    }
    val settings = koinInject<SettingRepository>()
    val scope = rememberCoroutineScope()
    if (settings.get("transfer.background_hold") == "true") {
        Text(t.t("transfer.paused"), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = { dismiss(); scope.launch(Dispatchers.IO) { controller.store.resumeBackground() } }) {
            Text(t.t("transfer.resume"))
        }
    }
}

@Composable
private fun TransferStatus(t: I18nService, state: TransferState, controller: TransferController) {
    val context = LocalContext.current
    val stage = state.stage
    val title = if (stage == Stage.ERROR) state.error else stage.name.lowercase()
    Text(t.t("transfer.$title"), style = MaterialTheme.typography.titleMedium)
    when (stage) {
        Stage.QR -> {
            PairingImage(state.qr)
            var left by remember(state.expires) { mutableLongStateOf(180) }
            LaunchedEffect(state.expires) {
                while (left > 0) {
                    left = ((state.expires - android.os.SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
                    delay(1000)
                }
            }
            Text(t.t("transfer.expires", left), style = MaterialTheme.typography.labelLarge)
            Text(t.t("transfer.help"), style = MaterialTheme.typography.bodyMedium)
        }
        Stage.APPROVE, Stage.WAIT -> {
            Text(state.code, style = MaterialTheme.typography.displayMedium, color = MaterialTheme.colorScheme.primary)
            Text(t.t("transfer.sensitive"), style = MaterialTheme.typography.bodyMedium)
            if (stage == Stage.APPROVE) Button(onClick = controller::approve, modifier = Modifier.fillMaxWidth()) {
                Text(t.t("transfer.allow"))
            }
        }
        Stage.PREVIEW -> TransferPreview(t, state, controller)
        Stage.TRANSFER -> {
            LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
            val total = checkNotNull(state.preview).bytes
            Text(t.t("transfer.rate", Formatter.formatFileSize(context, state.sent), Formatter.formatFileSize(context, total),
                Formatter.formatFileSize(context, state.speed), (total - state.sent) / state.speed.coerceAtLeast(1)))
            if (state.sent == total) Text(t.t("transfer.ack"))
        }
        Stage.CONNECT, Stage.PREPARING, Stage.PREPARE, Stage.VERIFY, Stage.COMMIT -> {
            if (state.fraction in 0.001f..0.999f)
                LinearProgressIndicator(progress = { state.fraction }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Stage.ERROR -> if (hasTransferNetworkHelp(state.error)) Text(t.t("transfer.help"))
        else -> Unit
    }
}

@Composable
private fun TransferPreview(t: I18nService, state: TransferState, controller: TransferController) {
    val preview = checkNotNull(state.preview)
    val local = state.local
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    Text(t.t("transfer.from", preview.source, date(preview.timestamp), size(preview.bytes)))
    TransferCounts(t, preview.counts)
    val missing = preview.counts.getValue("missing")
    if (local == null) {
        Text(t.t("transfer.wait_receive"))
        return
    }
    Text(t.t("transfer.storage", size(local.required), size(local.available)))
    if (local.required > local.available) {
        Text(t.t("transfer.space"), color = MaterialTheme.colorScheme.error)
        return
    }
    var checked by remember { mutableStateOf(false) }
    val needsConfirmation = local.hasData || missing > 0 || local.missingImages > 0
    if (needsConfirmation) {
        if (local.hasData) Text(t.t("transfer.impact", size(local.localBytes)), style = MaterialTheme.typography.bodyMedium)
        if (local.missingImages > 0) Text(t.t("transfer.local_missing", local.missingImages), color = MaterialTheme.colorScheme.error)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked, { checked = it })
            Text(t.t(if (missing > 0 || local.missingImages > 0) "transfer.confirm_missing" else "transfer.overwrite"))
        }
    }
    Button(onClick = controller::approve, enabled = !needsConfirmation || checked, modifier = Modifier.fillMaxWidth()) {
        Text(t.t(if (state.undo) "transfer.restore" else "transfer.receive"))
    }
}

@Composable
private fun TransferCounts(t: I18nService, counts: Map<String, Long>) {
    Text(listOf("article", "diary", "book", "book_viewpoint", "bookkeeping_entry", "reminder", "idea_topic",
        "remote_news_source", "chat_conversation", "life", "media")
        .joinToString("  ·  ") { t.t("transfer.$it", counts.getValue(it)) }, style = MaterialTheme.typography.bodyMedium)
    val missing = counts.getValue("missing")
    if (missing > 0) Text(t.t("transfer.missing", missing), color = MaterialTheme.colorScheme.error)
}
