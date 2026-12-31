package com.dailysatori.ui.feature.book

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

internal const val READING_SHARE_AUTHORITY_SUFFIX = ".fileprovider"
internal const val READING_SHARE_CACHE_DIR = "reading_share"

internal fun needsLegacyStoragePermission(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
        PackageManager.PERMISSION_GRANTED

/** Writes the exact preview bitmap to the app-only cache path exposed by FileProvider. */
internal fun prepareReadingShareUri(context: Context, bitmap: Bitmap): Uri {
    val dir = File(context.cacheDir, READING_SHARE_CACHE_DIR).apply { mkdirs() }
    pruneReadingShareCache(dir)
    val file = File(dir, "reading_card_" + System.currentTimeMillis() + "_" + kotlin.random.Random.nextInt(1000) + ".png")
    try {
        FileOutputStream(file).use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) error("PNG encode failed")
        }
        if (file.length() <= 0L) error("Empty share file")
    } catch (e: Throwable) {
        file.delete()
        throw e
    }
    val authority = context.packageName + READING_SHARE_AUTHORITY_SUFFIX
    return FileProvider.getUriForFile(context, authority, file)
}

internal fun pruneReadingShareCache(dir: File) {
    val now = System.currentTimeMillis()
    val files = dir.listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.lastModified() }
    files.forEach { file ->
        if (now - file.lastModified() > 24 * 60 * 60 * 1000L) file.delete()
    }
    val remaining = dir.listFiles()?.filter { it.isFile }.orEmpty().sortedBy { it.lastModified() }
    if (remaining.size > 16) remaining.dropLast(16).forEach { it.delete() }
}

internal fun startReadingShareChooser(context: Context, uri: Uri) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("reading_share", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(send, "分享日签").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(chooser)
}

/** Saves the exact preview bitmap to the system gallery, supporting API 26+ project versions. */
internal fun saveReadingShareToGallery(
    context: Context, bitmap: Bitmap,
    displayName: String = "daily_satori_reading_" + System.currentTimeMillis() + ".png",
): Result<Unit> = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        saveToMediaStore(context, bitmap, displayName)
    } else {
        saveLegacy(context, bitmap, displayName)
    }
}

private fun saveToMediaStore(context: Context, bitmap: Bitmap, displayName: String) {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DailySatori")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val uri = resolver.insert(collection, values) ?: error("Gallery insert failed")
    try {
        resolver.openOutputStream(uri)?.use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) error("PNG encode failed")
        } ?: error("Gallery output stream missing")
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    } catch (e: Throwable) {
        resolver.delete(uri, null, null)
        throw e
    }
}

@Suppress("DEPRECATION")
private fun saveLegacy(context: Context, bitmap: Bitmap, displayName: String) {
    val directory = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "DailySatori",
    ).apply { if (!exists() && !mkdirs()) error("Gallery directory unavailable") }
    var file = File(directory, displayName)
    var suffix = 1
    while (file.exists()) {
        file = File(directory, displayName.removeSuffix(".png") + "_" + suffix++ + ".png")
    }
    try {
        FileOutputStream(file).use { output ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) error("PNG encode failed")
        }
    } catch (e: Throwable) {
        file.delete()
        throw e
    }
    MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/png"), null)
}
