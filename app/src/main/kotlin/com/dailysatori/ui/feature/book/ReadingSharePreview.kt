package com.dailysatori.ui.feature.book

import android.Manifest
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.dailysatori.core.diagnostics.SafeAndroidLog
import com.dailysatori.ui.theme.Height
import com.dailysatori.ui.theme.Spacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

internal data class ReadingShareTarget(val reading: CalendarReading, val date: LocalDate)

@Composable
internal fun ReadingSharePreviewDialog(
    reading: CalendarReading,
    date: LocalDate,
    sourceIndex: DailyWisdomQuoteIndex,
    onClose: () -> Unit,
) {
    var showDate by remember(reading.key) { mutableStateOf(true) }
    var retryKey by remember(reading.key) { mutableIntStateOf(0) }
    var bitmap by remember(reading.key) { mutableStateOf<Bitmap?>(null) }
    var rendering by remember(reading.key) { mutableStateOf(true) }
    var failed by remember(reading.key) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(reading.key, date, showDate, retryKey, sourceIndex) {
        rendering = true
        failed = false
        bitmap = null
        status = null
        statusError = false
        val rendered = try {
            withContext(Dispatchers.Default) {
                if (!isActive) return@withContext null
                ReadingShareImage.render(context.resources, reading, date, sourceIndex, showDate)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            SafeAndroidLog.w("ReadingSharePreview", "Failed to render reading share card", e)
            null
        }
        if (!isActive) return@LaunchedEffect
        if (rendered == null) {
            failed = true
        } else {
            bitmap = rendered
        }
        rendering = false
    }

    fun beginSave(current: Bitmap) {
        if (saving) return
        saving = true
        status = null
        statusError = false
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) { saveReadingShareToGallery(context, current).getOrThrow() }
            }
            saving = false
            if (result.isSuccess) {
                status = "已保存到相册"
                statusError = false
            } else {
                status = "保存失败，请重试"
                statusError = true
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val current = bitmap
        if (granted && current != null) beginSave(current) else {
            status = "未授予存储权限，无法保存到相册"
            statusError = true
        }
    }

    fun requestSave() {
        val current = bitmap ?: return
        if (rendering || failed || saving || sharing) return
        if (needsLegacyStoragePermission(context)) {
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            beginSave(current)
        }
    }

    fun requestShare() {
        val current = bitmap ?: return
        if (rendering || failed || saving || sharing) return
        sharing = true
        status = null
        statusError = false
        scope.launch {
            val uri = runCatching {
                withContext(Dispatchers.IO) { prepareReadingShareUri(context, current) }
            }.getOrNull()
            if (uri == null) {
                sharing = false
                status = "分享失败，请重试"
                statusError = true
                return@launch
            }
            val launched = runCatching { startReadingShareChooser(context, uri) }
            sharing = false
            if (launched.isFailure) {
                SafeAndroidLog.w("ReadingSharePreview", "No activity handles share chooser", launched.exceptionOrNull())
                status = "未找到可用的分享应用"
                statusError = true
            }
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        BackHandler(onBack = onClose)
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val lightSystemBars = MaterialTheme.colorScheme.background.luminance() > 0.5f
        DisposableEffect(window, lightSystemBars) {
            if (window != null) {
                window.statusBarColor = Color.Transparent.toArgb()
                window.navigationBarColor = Color.Transparent.toArgb()
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = lightSystemBars
                    isAppearanceLightNavigationBars = lightSystemBars
                }
            }
            onDispose {}
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                PreviewTopBar(onClose)
                SharePreviewBody(
                    bitmap = bitmap, rendering = rendering, failed = failed,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    onRetry = { retryKey++ },
                )
                SharePreviewControls(
                    showDate = showDate,
                    onShowDateChange = { enabled -> if (!saving && !sharing) showDate = enabled },
                    toggleEnabled = !saving && !sharing,
                    canAct = bitmap != null && !rendering && !failed,
                    saving = saving, sharing = sharing,
                    status = status, statusError = statusError,
                    onSave = ::requestSave, onShare = ::requestShare,
                )
            }
        }
    }
}

@Composable
private fun PreviewTopBar(onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.s, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = "关闭预览")
        }
        Text(
            "日签预览", style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun SharePreviewBody(
    bitmap: Bitmap?, rendering: Boolean, failed: Boolean,
    modifier: Modifier = Modifier, onRetry: () -> Unit,
) {
    Box(modifier.padding(horizontal = Spacing.m, vertical = Spacing.s), contentAlignment = Alignment.Center) {
        when {
            rendering -> CircularProgressIndicator()
            failed || bitmap == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "无法生成日签，请重试",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(Spacing.s))
                TextButton(onClick = onRetry) { Text("重试") }
            }
            else -> BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val cardWidth = minOf(maxWidth, maxHeight * 0.75f)
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "读书日签预览",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.width(cardWidth).aspectRatio(3f / 4f),
                )
            }
        }
    }
}

@Composable
private fun SharePreviewControls(
    showDate: Boolean, onShowDateChange: (Boolean) -> Unit, toggleEnabled: Boolean,
    canAct: Boolean, saving: Boolean, sharing: Boolean,
    status: String?, statusError: Boolean,
    onSave: () -> Unit, onShare: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = Spacing.l).padding(bottom = Spacing.l),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.heightIn(min = Height.touchTarget).toggleable(
                enabled = toggleEnabled, value = showDate, role = Role.Checkbox, onValueChange = onShowDateChange,
            ),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = showDate, onCheckedChange = null, enabled = toggleEnabled)
            Text("显示日期", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        status?.let {
            Text(
                it, style = MaterialTheme.typography.bodySmall,
                color = if (statusError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = Spacing.xs, bottom = Spacing.s),
            )
        }
        Spacer(Modifier.height(if (status == null) Spacing.s else 0.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            OutlinedButton(
                onClick = onSave, enabled = canAct && !saving && !sharing,
                modifier = Modifier.weight(1f).heightIn(min = Height.touchTarget),
            ) { Text(if (saving) "保存中…" else "保存到相册") }
            Button(
                onClick = onShare, enabled = canAct && !saving && !sharing,
                modifier = Modifier.weight(1f).heightIn(min = Height.touchTarget),
            ) { Text(if (sharing) "准备中…" else "分享") }
        }
    }
}
