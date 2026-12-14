package com.dailysatori.ui.feature.settings.backup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.theme.*
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.*
import kotlinx.coroutines.*
import kotlin.math.floor

@Composable
internal fun PairingImage(qr: String) {
    val matrix = remember(qr) { QRCodeWriter().encode(qr, BarcodeFormat.QR_CODE, 1, 1) }
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < colors.onSurface.luminance()
    val ink = if (dark) colors.surface else colors.onSurface
    val paper = if (dark) colors.onSurface else colors.surface
    Canvas(Modifier.fillMaxWidth(0.82f).aspectRatio(1f)) {
        drawRect(paper)
        val cell = floor(size.width / matrix.width)
        val inset = floor((size.width - cell * matrix.width) / 2)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            if (matrix[x, y]) drawRect(ink, Offset(inset + x * cell, inset + y * cell), Size(cell, cell))
        }
    }
}

private fun readAlbumCode(context: Context, uri: Uri): String {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth > 0 && options.outHeight > 0)
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 2048)
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    options.inJustDecodeBounds = false
    val bitmap = context.contentResolver.openInputStream(uri).use { checkNotNull(BitmapFactory.decodeStream(it, null, options)) }
    return try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } finally { bitmap.recycle() }
}

@Composable
internal fun TransferScanner(i18n: I18nService, onScan: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var permission by remember { mutableStateOf(ContextCompat.checkSelfPermission(context,
        Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permission = it }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            onScan(withContext(Dispatchers.Default) { runCatching { readAlbumCode(context, uri) }.getOrDefault("") })
        }
    }
    LaunchedEffect(Unit) { if (!permission) request.launch(Manifest.permission.CAMERA) }
    Text(i18n.t("transfer.scan"), style = MaterialTheme.typography.titleMedium)
    if (permission) {
        val owner = LocalLifecycleOwner.current
        val camera = remember { BarcodeView(context).apply {
            decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
            decodeSingle { result -> onScan(result.text.orEmpty()) }
        } }
        var torch by remember { mutableStateOf(false) }
        AndroidView(factory = { camera }, modifier = Modifier.fillMaxWidth().aspectRatio(1f))
        DisposableEffect(owner, camera) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> camera.resume()
                    Lifecycle.Event.ON_PAUSE -> camera.pause()
                    else -> Unit
                }
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer); camera.pause() }
        }
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            OutlinedButton(onClick = { torch = !torch; camera.setTorch(torch) }) {
                Text(i18n.t(if (torch) "transfer.flash_off" else "transfer.flash"))
            }
        }
    } else {
        Text(i18n.t("transfer.camera_help"), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = { request.launch(Manifest.permission.CAMERA) }) { Text(i18n.t("transfer.camera")) }
    }
    TextButton(onClick = { picker.launch("image/*") }) { Text(i18n.t("transfer.album")) }
}
