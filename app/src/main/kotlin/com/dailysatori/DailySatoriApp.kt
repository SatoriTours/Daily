package com.dailysatori

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import android.view.ViewTreeObserver
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.compose.rememberNavController
import com.dailysatori.core.navigation.ArticleDetailRoute
import com.dailysatori.core.navigation.DailySatoriNavHost
import com.dailysatori.core.navigation.ReminderRoute
import com.dailysatori.core.navigation.ReminderAiBatchRoute
import com.dailysatori.core.reminder.ReminderOpenRequest
import com.dailysatori.core.reminder.ReminderAiBatchOpenRequest
import com.dailysatori.core.reminder.consumeReminderAiBatchOpenRequest
import com.dailysatori.ui.feature.settings.SettingsState
import com.dailysatori.ui.feature.settings.SettingsViewModel
import com.dailysatori.ui.feature.settings.UpdateDownloadPhase
import com.dailysatori.ui.feature.settings.UpdateDownloadProgress
import com.dailysatori.ui.theme.Radius
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.koin.androidx.compose.koinViewModel

@Composable
fun DailySatoriApp(
    sharedTextState: StateFlow<String?>? = null,
    launchedFromShareState: StateFlow<Boolean>? = null,
    onSharedTextHandled: () -> Unit = {},
    openArticleState: StateFlow<Long?>? = null,
    onOpenArticleConsumed: (Long) -> Unit = {},
) {
    val navController = rememberNavController()
    val viewModel: AppUrlIntakeViewModel = koinViewModel()
    val upgradeViewModel: SettingsViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val upgradeState by upgradeViewModel.state.collectAsState()
    val sharedText by sharedTextState?.collectAsState(initial = null) ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(null) }
    val launchedFromShare by launchedFromShareState?.collectAsState(initial = false) ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val snackbarHostState = remember { SnackbarHostState() }
    val smsNotice: com.dailysatori.ui.feature.settings.sms.SmsCreationNoticeViewModel = koinViewModel()
    val smsI18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
    LaunchedEffect(lifecycleOwner, smsNotice) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            smsNotice.pendingCount.collect { pending ->
                if (pending > 0) {
                    val count = smsNotice.takeCreatedCount()
                    if (count > 0) snackbarHostState.showSnackbar(smsI18n.t("sms.created_notice", count))
                }
            }
        }
    }
    val context = LocalContext.current
    val view = LocalView.current
    val reminderOpenId by ReminderOpenRequest.state.pending.collectAsState()
    val reminderAiBatchOpenId by ReminderAiBatchOpenRequest.state.pending.collectAsState()
    val smsOpen by com.dailysatori.core.sms.SmsOpenRequest.pending.collectAsState()
    LaunchedEffect(smsOpen) {
        if (smsOpen) {
            navController.navigate(com.dailysatori.core.navigation.SmsSettingsRoute) { launchSingleTop = true }
            com.dailysatori.core.sms.SmsOpenRequest.pending.value = false
        }
    }

    LaunchedEffect(Unit) {
        (context.applicationContext as? DailySatoriApplication)?.awaitForegroundContent()
        upgradeViewModel.checkUpdateAutomatically()
    }

    LaunchedEffect(sharedText) {
        if (sharedText != null) {
            viewModel.handleSharedText(sharedText)
            onSharedTextHandled()
        }
    }

    LaunchedEffect(reminderOpenId) {
        val id = reminderOpenId ?: return@LaunchedEffect
        navController.navigate(ReminderRoute(id)) { launchSingleTop = true }
        ReminderOpenRequest.state.consume(id)
    }

    LaunchedEffect(reminderAiBatchOpenId) {
        consumeReminderAiBatchOpenRequest(ReminderAiBatchOpenRequest.state) { batchId ->
            navController.navigate(ReminderAiBatchRoute(batchId)) { launchSingleTop = true }
        }
    }

    DisposableEffect(lifecycleOwner, launchedFromShare, view) {
        fun checkClipboardIfFocused() {
            if (view.hasWindowFocus() && lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                && shouldCheckClipboardOnForeground(launchedFromShare)) {
                viewModel.checkClipboard()
            }
        }
        val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) checkClipboardIfFocused()
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) checkClipboardIfFocused()
            if (event == Lifecycle.Event.ON_RESUME) {
                installPendingUpgradeIfAllowed(context, upgradeViewModel)
            }
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(state.duplicate, state.queuedUrl) {
        val duplicate = state.duplicate
        if (duplicate == null) {
            val queuedUrl = state.queuedUrl ?: return@LaunchedEffect
            snackbarHostState.showSnackbar(duplicateProcessingMessage(null))
            viewModel.dismissDuplicate()
            return@LaunchedEffect
        }
        val result = snackbarHostState.showSnackbar(
            message = duplicateIntakeMessage(duplicate.match),
            actionLabel = duplicateActionLabel(duplicate.match),
            withDismissAction = true,
        )
        if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
            if (duplicateOpensArticle(duplicate.match)) viewModel.openDuplicateArticle()
            else viewModel.saveDuplicateToMyArticles()
        } else {
            viewModel.dismissDuplicate()
        }
    }

    LaunchedEffect(state.openArticleId) {
        val articleId = state.openArticleId ?: return@LaunchedEffect
        navController.navigate(ArticleDetailRoute(articleId)) { launchSingleTop = true }
        viewModel.consumeOpenArticle()
    }

    val pendingSharedArticleId by openArticleState?.collectAsState()
        ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Long?>(null) }
    LaunchedEffect(pendingSharedArticleId) {
        val articleId = pendingSharedArticleId ?: return@LaunchedEffect
        // Single owner: wait for the graph to be ready, navigate once, then drop the request.
        navController.currentBackStackEntryFlow.first()
        navController.navigate(ArticleDetailRoute(articleId)) { launchSingleTop = true }
        onOpenArticleConsumed(articleId)
    }

    LaunchedEffect(state.saveMessage) {
        state.saveMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.dismissSaveMessage()
        }
    }

    LaunchedEffect(upgradeState.updateMessage) {
        upgradeState.updateMessage?.let {
            snackbarHostState.showSnackbar(it)
            upgradeViewModel.clearUpdateMessage()
        }
    }

    LaunchedEffect(upgradeState.installReadyFilePath) {
        val filePath = upgradeState.installReadyFilePath ?: return@LaunchedEffect
        val installIntent = upgradeViewModel.createInstallIntentForFilePath(context, filePath) ?: run {
            upgradeViewModel.notifyInstallFileUnavailable()
            return@LaunchedEffect
        }
        if (canInstallPackages(context)) {
            context.startActivity(installIntent)
            upgradeViewModel.markInstallLaunched()
        } else {
            upgradeViewModel.clearInstallReadyFilePath()
            context.startActivity(unknownAppSourcesIntent(context))
            upgradeViewModel.notifyInstallPermissionRequired()
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            DailySatoriNavHost(navController, upgradeViewModel)
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    state.clipboardUrl?.let { url ->
        AlertDialog(
            onDismissRequest = { if (!state.isSavingUrl) viewModel.dismissClipboardUrl() },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 0.dp,
            iconContentColor = MaterialTheme.colorScheme.primary,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(clipboardPromptTitle()) },
            text = { Text("是否保存为文章？\n$url") },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmClipboardUrl() },
                    enabled = !state.isSavingUrl,
                ) {
                    Text(if (state.isSavingUrl) "保存中..." else "保存")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissClipboardUrl() }, enabled = !state.isSavingUrl) {
                    Text("取消")
                }
            },
        )
    }

    UpgradeDialog(upgradeState, upgradeViewModel, context)

}

@Composable
private fun UpgradeDialog(
    state: SettingsState,
    viewModel: SettingsViewModel,
    context: Context,
) {
    val release = state.availableRelease ?: return
    if (!state.showUpdateDialog) return
    val i18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
    AlertDialog(
        onDismissRequest = { viewModel.dismissUpdateDialog() },
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
        iconContentColor = MaterialTheme.colorScheme.primary,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Text(when {
                state.updateDownloadPhase == UpdateDownloadPhase.VERIFYING ->
                    i18n.t("settings_design.update_dialog_verifying")
                state.isDownloadingUpdate -> i18n.t("settings_design.update_dialog_downloading")
                else -> "发现新版本"
            })
        },
        text = {
            if (state.isDownloadingUpdate) UpdateDownloadProgress(state)
            else Text("当前：${state.installedChannel.label} ${state.currentVersion}\n可安装：${release.channel.label} ${release.version}\n是否立即更新？")
        },
        dismissButton = {
            if (!state.isDownloadingUpdate) TextButton(onClick = { viewModel.dismissUpdateDialog() }) { Text("稍后") }
        },
        confirmButton = {
            if (!state.isDownloadingUpdate) TextButton(onClick = { viewModel.startUpdateDownload(context) }) { Text("立即更新") }
        },
    )
}

private fun installPendingUpgradeIfAllowed(context: Context, viewModel: SettingsViewModel) {
    if (!canInstallPackages(context)) return
    val installIntent = viewModel.createPendingInstallIntent(context) ?: return
    context.startActivity(installIntent)
    viewModel.markInstallLaunched()
}

private fun canInstallPackages(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

private fun unknownAppSourcesIntent(context: Context): Intent =
    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
