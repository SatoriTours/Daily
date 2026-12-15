package com.dailysatori.service.backup

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.platform.DatabaseDriverFactory
import com.dailysatori.platform.FileManager
import com.dailysatori.platform.PlatformContext
import com.dailysatori.service.migration.DatabaseSchemaInventory
import com.dailysatori.service.security.DatabaseKeyStore
import com.dailysatori.service.security.SecretCipher
import com.dailysatori.service.security.checkIntegrity
import com.dailysatori.service.security.transferKeyStore
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json

class LocalImpact(val hasData: Boolean, val localBytes: Long, val required: Long, val available: Long,
    internal val gaps: List<String>) {
    val missingImages get() = gaps.size
}
data class TransferSnapshot(val counts: Map<String, Long>, val manifestHash: String) {
    init {
        require(counts.keys == transferTables + setOf("life", "media", "missing", "unpacked"))
        require(counts.values.all { it >= 0 } && manifestHash.matches(Regex("[0-9a-f]{64}")))
    }
}
class DeviceTransferStore(private val context: Context, private val service: BackupService) {
    private val files = FileManager().apply { init(context) }
    private val platform = PlatformContext(context)
    private val archive = TransferArchive(files, transferKeyStore(platform))
    private val safety get() = context.noBackupFilesDir.resolve("transfer-safety")
    private val work get() = context.cacheDir.resolve("device-transfer")
    val payload get() = work.resolve("transfer.enc")
    val safetyDate get() = safety.resolve("data").lastModified()
    private val receipt get() = context.noBackupFilesDir.resolve("transfer-result")
    val result get() = receipt.takeIf { it.isFile }?.readText()?.substringBefore('\n')
    val verifiedCounts get() = receipt.takeIf { it.isFile }?.readText()?.substringAfter('\n', "")
        ?.takeIf { it.isNotEmpty() }?.let { Json.decodeFromString<Map<String, Long>>(it) }.orEmpty()
    fun dismissResult() { if (receipt.exists()) check(receipt.delete()) }

    fun resumeBackground() {
        val factory = DatabaseDriverFactory(platform)
        factory.createBackupDriver(DatabaseConfig.name, factory.readDatabaseKey()).use {
            SettingRepository(DailySatoriDatabase(it)).delete("transfer.background_hold")
        }
        files.restartApp()
    }

    fun deleteSafety() {
        check(!context.noBackupFilesDir.resolve("pending-restore").exists())
        check(safety.deleteRecursively())
    }

    fun begin() {
        check(!context.noBackupFilesDir.resolve("pending-restore").exists())
        clear()
        check(work.mkdirs())
    }

    fun clear() { check(work.deleteRecursively()) }

    fun impact(incoming: Long = 0): LocalImpact {
        require(incoming in 0..TransferArchive.MAX_BYTES)
        return inspectLocal(platform, files, incoming)
    }

    suspend fun export(key: String, progress: (Double) -> Unit): TransferSnapshot = try {
        transferStep(TransferExportStage.PREPARATION) { exportSnapshot(key, progress) }
    } catch (failure: TransferExportException) {
        if (isTransferDiskFull(failure)) throw TransferSpaceException(failure.stage)
        throw failure
    }

    private suspend fun exportSnapshot(key: String, progress: (Double) -> Unit): TransferSnapshot {
        val local = impact()
        if (local.required > local.available) throw TransferSpaceException()
        val content = work.resolve("export").apply { check(mkdir()) }
        val counts = service.exportTransfer(content.path).toMutableMap()
        val job = currentCoroutineContext()
        job.ensureActive()
        val paths = files.listFilesRecursively(content.path)
        val names = paths.map { File(it).relativeTo(content).invariantSeparatorsPath }.toSet()
        check(names.containsAll(transferMetadata) && names.all { it in transferMetadata || isTransferMedia(it) })
        counts["unpacked"] = paths.sumOf(files::fileSize)
        val snapshot = TransferSnapshot(counts.toMap(), files.sha256(content.resolve(BackupManifestName).path))
        archive.pack(content, payload, key) { job.ensureActive(); progress(it) }
        check(content.deleteRecursively())
        return snapshot
    }

    suspend fun prepare(key: String?, expected: TransferSnapshot? = null, progress: (Double) -> Unit): File {
        val job = currentCoroutineContext()
        val checkpoint: (Double) -> Unit = { job.ensureActive(); progress(it) }
        val content = work.resolve("restore")
        val prepared = if (key == null) {
            val space = impact(safety.resolve("data").length())
            if (space.required > space.available) throw TransferSpaceException()
            archive.open(safety, content, checkpoint)
            content.resolve("app_data").mkdirs()
            content.resolve("life_archive").mkdirs()
            content.resolve("device-transfer").writeText("undo")
            inspectPrepared(platform, files, content, legacySafety = true)
            content
        } else {
            checkNotNull(expected)
            archive.unpack(payload, content, key, checkpoint)
            check(files.listFilesRecursively(content.path).sumOf(files::fileSize) == expected.counts["unpacked"])
            check(files.sha256(content.resolve(BackupManifestName).path) == expected.manifestHash)
            File(service.prepareTransfer(content.path, expected.counts - "unpacked"))
        }
        job.ensureActive()
        return prepared
    }

    fun preparedCounts(prepared: File) = Json.decodeFromString<Map<String, Long>>(prepared.resolve(TransferCountsName).readText())
    val safetyBytes get() = safety.resolve("data").length()

    suspend fun stage(prepared: File, confirmed: LocalImpact) {
        val local = impact()
        if ((!confirmed.hasData && local.hasData) || confirmed.gaps != local.gaps) throw TransferConflictException()
        if (confirmed.hasData) prepared.resolve("overwrite-confirmed").createNewFile()
        prepared.resolve(TransferLocalGapsName).writeText(Json.encodeToString(confirmed.gaps))
        prepared.resolve("transfer-hashes").writeText(transferHashes(files, prepared))
        service.commitTransfer(prepared.path)
    }

    fun restart() = files.restartApp()
}

private fun isTransferDiskFull(failure: Exception): Boolean =
    generateSequence<Throwable>(failure) { it.cause }.take(8).any {
        (it is ErrnoException && it.errno == OsConstants.ENOSPC) ||
            it is android.database.sqlite.SQLiteFullException
    }

private fun inspectLocal(platform: PlatformContext, files: FileManager, incoming: Long = 0): LocalImpact {
    val (hasRows, references) = transferStep(TransferExportStage.DATABASE) {
        val factory = DatabaseDriverFactory(platform)
        factory.createBackupDriver(DatabaseConfig.name, factory.readDatabaseKey()).use { driver ->
            val data = BackupDatabaseData(driver)
            data.hasTransferContent() to data.attachmentReferences(files.getAppDataDir(), forTransfer = true)
        }
    }
    val (media, gaps) = transferStep(TransferExportStage.ATTACHMENTS) {
        val media = mediaFiles(files)
        val app = File(files.getAppDataDir())
        val gaps = transferGaps(references, media.map { it.relativeTo(app).invariantSeparatorsPath }.toSet())
        check(gaps.none { app.resolve(it).exists() })
        val legacy = files.getLegacyFlutterDir()?.let(::File)
        // A file still in the retired import tree is not a missing image. Do not pack that tree.
        check(legacy == null || gaps.none { (it.startsWith("images/") || it.startsWith("diary_images/")) && legacy.resolve(it).exists() })
        check(references.none { it.source == BackupAttachmentSource.ARTICLE_COVER &&
            legacyCoverPath(it.originalPath) != null && app.resolve(it.originalPath).exists() })
        media to gaps
    }
    val life = platform.context.noBackupFilesDir.resolve("life_archive/archive.json.enc")
    val database = files.getDatabasePath()
    val bytes = media.sumOf { it.length() } + life.length() + File(database).length() + File("$database-wal").length()
    return LocalImpact(hasRows || media.isNotEmpty() || life.exists(), bytes, bytes * 4 + incoming * 4 +
        (96L shl 20), minOf(platform.context.filesDir.usableSpace, platform.context.cacheDir.usableSpace), gaps)
}

private fun mediaFiles(files: FileManager): List<File> {
    val dir = File(files.getAppDataDir())
    return files.listFilesRecursively(dir.path).map(::File).filter { isTransferMedia(it.relativeTo(dir).invariantSeparatorsPath) }
}

/** DatabaseBootstrap owns the process-wide lock. No business driver or worker exists yet. */
internal fun prepareTransferInstall(platform: PlatformContext, files: FileManager, incoming: File) {
    val safety = incoming.resolve("transfer-safety")
    val scratch = incoming.parentFile!!.resolve("safety-work")
    check(safety.deleteRecursively() && scratch.deleteRecursively())
    val live = inspectLocal(platform, files)
    if (live.hasData) check(incoming.resolve("overwrite-confirmed").exists())
    val confirmed = Json.decodeFromString<List<String>>(incoming.resolve(TransferLocalGapsName).readText())
    check(live.gaps == confirmed)
    val context = platform.context
    val keys = DatabaseKeyStore(platform)
    val factory = DatabaseDriverFactory(platform)
    val localKey = factory.readDatabaseKey()
    val localDir = factory.createBackupDriver(DatabaseConfig.name, localKey).use {
        SettingRepository(DailySatoriDatabase(it)).get(SettingKeys.backupDir).orEmpty()
    }
    inspectPrepared(platform, files, incoming) { data ->
        data.prepareRestore(files.getAppDataDir(), localDir, forTransfer = true)
        data.pauseTransferredTasks()
    }
    if (!live.hasData) return
    check(context.filesDir.usableSpace > live.localBytes * 4 + (64L shl 20))
    check(scratch.mkdirs())
    val db = scratch.resolve("database.db")
    files.createDatabaseSnapshot(db.path)
    scratch.resolve("database_key.sec").writeBytes(keys.wrap(localKey))
    scratch.resolve(TransferGapsName).writeText(Json.encodeToString(confirmed))
    val app = File(files.getAppDataDir())
    mediaFiles(files).forEach { it.copyTo(scratch.resolve("app_data").resolve(it.relativeTo(app))) }
    val archive = context.noBackupFilesDir.resolve("life_archive/archive.json.enc")
    if (archive.exists()) archive.copyTo(scratch.resolve("life_archive/archive.json.enc"))
    inspectPrepared(platform, files, scratch, creatingSafety = true)
    TransferArchive(files, transferKeyStore(platform)).protect(scratch, safety)
    check(scratch.deleteRecursively())
}

private fun inspectPrepared(platform: PlatformContext, files: FileManager, root: File,
    legacySafety: Boolean = false, creatingSafety: Boolean = false, update: (BackupDatabaseData) -> Unit = {}) {
    val app = root.resolve("app_data")
    val media = files.listFilesRecursively(app.path).map { File(it).relativeTo(app).invariantSeparatorsPath }.toSet()
    check(media.all(::isTransferMedia))
    val key = DatabaseKeyStore(platform).unwrap(root.resolve("database_key.sec").readBytes())
    val gaps = root.resolve(TransferGapsName)
    val counts = root.resolve(TransferCountsName)
    val legacy = legacySafety && !gaps.exists() && !counts.exists()
    if (legacy) gaps.writeText("[]") // First release only wrote complete safety archives.
    val missing = Json.decodeFromString<List<String>>(gaps.readText())
    val archive = root.resolve("life_archive/archive.json.enc")
    val life = if (archive.exists()) {
        val cipher = SecretCipher(platform)
        val value = archive.readText()
        check(cipher.isEncrypted(value))
        lifeCount(cipher.decrypt(value))
    } else 0L
    val actual = DatabaseDriverFactory(platform).createBackupDriver(root.resolve("database.db").path, key).use { driver ->
        checkIntegrity(driver)
        DatabaseSchemaInventory.validate(driver)
        val data = BackupDatabaseData(driver)
        update(data)
        check(transferGaps(data.attachmentReferences(files.getAppDataDir(), forTransfer = true), media) == missing)
        checkIntegrity(driver)
        data.transferCounts() + mapOf("life" to life, "media" to media.size.toLong(), "missing" to missing.size.toLong())
    }
    if (creatingSafety || legacy) counts.writeText(Json.encodeToString(actual))
    else check(Json.decodeFromString<Map<String, Long>>(counts.readText()) == actual)
}
