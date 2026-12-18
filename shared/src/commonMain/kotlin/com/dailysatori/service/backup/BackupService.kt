package com.dailysatori.service.backup

import co.touchlab.kermit.Logger
import com.dailysatori.service.diagnostics.*
import com.dailysatori.config.BackupConfig
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.platform.DatabaseDriverFactory
import com.dailysatori.platform.FileManager
import com.dailysatori.service.security.DatabaseKey
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.service.security.SecretCipher
import com.dailysatori.service.security.SecretFieldProcessor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray

data class BackupEntry(
    val name: String,
    val timestamp: String,
    val path: String,
    val size: Long,
)

const val MinBackupPasswordLength = 10

internal val backupFileNamePattern = Regex(
    """^daily_satori_backup_(\d{4}-\d{2}-\d{2}-\d{2}-\d{2}-\d{2})(?:_hint_[^./]{3})?\.zip\.enc$""",
)

fun backupFileTimestamp(name: String): String? = backupFileNamePattern.matchEntire(name)?.groupValues?.get(1)

internal fun backupFileName(timestamp: String, password: String): String {
    return "daily_satori_backup_${timestamp}.zip.enc"
}

private fun localBackupTimestamp(time: Instant): String {
    val zone = TimeZone.currentSystemDefault()
    val local = time.toLocalDateTime(zone)
    val clock = listOf(local.hour, local.minute, local.second).joinToString("-") { it.toString().padStart(2, '0') }
    return "${local.date}-${clock}"
}

fun backupPasswordHint(name: String): String? {
    return Regex("""_hint_([^./]{3})\.zip\.enc$""").find(name)?.groupValues?.get(1)
}

enum class BackupOutcome { COMPLETED, NOT_CONFIGURED, NOT_DUE, FAILED }

class BackupService internal constructor(
    private val files: BackupFiles,
    private val settings: BackupSettings,
    private val passwords: BackupPasswords,
    private val secrets: BackupDatabaseAccess,
    private val clock: Clock = Clock.System,
    private val lifeArchive: LifeArchiveBackup,
) {
    constructor(
        fileManager: FileManager,
        settingRepo: SettingRepository,
        passwordStore: BackupPasswordStore,
        databaseDriverFactory: DatabaseDriverFactory,
        secretCipher: SecretCipher,
        lifeArchive: LifeArchiveBackup,
    ) : this(
        files = FileManagerBackupFiles(fileManager),
        settings = SettingRepositoryBackupSettings(settingRepo),
        passwords = BackupPasswordStorePasswords(passwordStore),
        secrets = DatabaseBackupAccess(databaseDriverFactory, secretCipher),
        lifeArchive = lifeArchive,
    )

    private val log = Logger.withTag("Backup")
    private val operationMutex = Mutex()
    private val _isBackingUp = MutableStateFlow(false)
    val isBackingUp: StateFlow<Boolean> = _isBackingUp
    private val _progress = MutableStateFlow(0.0)
    val progress: StateFlow<Double> = _progress
    private val _lastMessage = MutableStateFlow("")
    val lastMessage: StateFlow<String> = _lastMessage
    private val _missingAttachments = MutableStateFlow<List<BackupAttachmentReference>>(emptyList())
    val missingAttachments: StateFlow<List<BackupAttachmentReference>> = _missingAttachments

    private val _verificationStage = MutableStateFlow(BackupVerificationStage.SELECTING)
    val verificationStage: StateFlow<BackupVerificationStage> = _verificationStage
    private val _verificationFileName = MutableStateFlow<String?>(null)
    val verificationFileName: StateFlow<String?> = _verificationFileName

    suspend fun verifyLatestBackup(password: String? = null, expectedName: String? = null): BackupVerificationResult =
        DiagnosticLog.diagnostics.operation(DiagnosticSource.BACKUP, isFailure = {
            it.status == BackupVerificationStatus.FAILED || it.status == BackupVerificationStatus.INCOMPLETE
        }) { verifyRecorded(password, expectedName) }

    private suspend fun verifyRecorded(password: String?, expectedName: String?): BackupVerificationResult {
        val checkedAt = clock.now().toString()
        fun incomplete(issue: BackupVerificationIssue) = BackupVerificationResult(
            BackupVerificationStatus.INCOMPLETE, BackupVerificationStage.SELECTING, checkedAt, issue = issue)
        if (!operationMutex.tryLock()) return incomplete(BackupVerificationIssue.BUSY)
        _isBackingUp.value = true
        _progress.value = 0.0
        _verificationStage.value = BackupVerificationStage.SELECTING
        _verificationFileName.value = null
        var selected: Pair<String, Instant>? = null
        var temporary: String? = null
        var cleanupFailed = false
        val diagnostics = BackupVerificationLog()
        diagnostics.start("select_backup")
        val result = try {
            val directory = selectedBackupDir()
            selected = directory?.let { latestBackup(it) }
            _verificationFileName.value = selected?.first
            val effectivePassword = password // Verification must never read or change the saved password.
            val issue = when {
                directory == null -> BackupVerificationIssue.NO_DIRECTORY
                selected == null -> BackupVerificationIssue.NO_BACKUP
                expectedName != null && expectedName != selected.first -> BackupVerificationIssue.BACKUP_CHANGED
                effectivePassword.isNullOrBlank() -> BackupVerificationIssue.NO_PASSWORD
                else -> null
            }
            diagnostics.ok()
            if (issue != null) {
                diagnostics.note("INCOMPLETE $issue")
                incomplete(issue).copy(fileName = selected?.first, backupTime = selected?.second?.toString())
            } else {
                diagnostics.start("create_private_copy")
                val chosen = checkNotNull(selected)
                temporary = "${files.getCacheDir()}/verify_temp"
                files.deleteFile(temporary)
                check(!files.exists(temporary))
                check(files.createDirectory(temporary)) { "Cannot create private verification directory" }
                diagnostics.ok()
                verifyArchive(checkNotNull(directory), chosen, checkNotNull(effectivePassword), temporary, checkedAt, diagnostics)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            diagnostics.failure(failure)
            DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_FAILED, DiagnosticSource.BACKUP,
                DiagnosticLevel.ERROR, error = failure)
            BackupVerificationResult(BackupVerificationStatus.FAILED, _verificationStage.value, checkedAt,
                selected?.first, selected?.second?.toString(),
                if (failure is BackupMissingAttachmentsException) BackupVerificationIssue.MISSING_ATTACHMENTS else BackupVerificationIssue.CHECK_FAILED,
                summary = if (failure is BackupMissingAttachmentsException) mapOf("missing_files" to failure.missingFiles.toLong()) else emptyMap())
        } finally {
            temporary?.let { path ->
                diagnostics.start("cleanup")
                runCatching {
                    files.deleteFile(path)
                    check(!files.exists(path)) { "Private verification directory was not removed" }
                }.onSuccess { diagnostics.ok() }.onFailure {
                    cleanupFailed = true
                    diagnostics.failure(it)
                }
            }
            _isBackingUp.value = false
            operationMutex.unlock()
        }
        val finalResult = if (cleanupFailed) result.copy(status = BackupVerificationStatus.FAILED,
            stage = BackupVerificationStage.CLEANUP, issue = BackupVerificationIssue.CHECK_FAILED) else result
        return finalResult.copy(diagnosticLog = diagnostics.text())
    }

    private fun latestBackup(directory: String): Pair<String, Instant>? =
        files.listBackupFilesInDirectory(directory).mapNotNull { name -> backupInstant(name)?.let { name to it } }
            .maxByOrNull { it.second }

    private suspend fun verifyArchive(directory: String, selected: Pair<String, Instant>, password: String,
        temporary: String, checkedAt: String, diagnostics: BackupVerificationLog): BackupVerificationResult {
        val context = currentCoroutineContext()
        fun stage(value: BackupVerificationStage, progress: Double) {
            context.ensureActive()
            _verificationStage.value = value
            _progress.value = progress
        }
        fun progress(start: Double, range: Double): (Double) -> Unit = { fraction ->
            context.ensureActive(); _progress.value = start + fraction * range
        }
        val encrypted = "$temporary/source.enc"
        val zip = "$temporary/backup.zip"
        val content = "$temporary/content"
        stage(BackupVerificationStage.READING, 0.0)
        verificationStep(diagnostics, "read_archive") { check(files.readFileFromDirectory(directory, selected.first, encrypted)) }
        stage(BackupVerificationStage.DECRYPTING, 0.1)
        verificationStep(diagnostics, "decrypt_archive") { files.decryptFile(encrypted, zip, password, progress(0.1, 0.3)) }
        stage(BackupVerificationStage.EXTRACTING, 0.4)
        val actual = verificationStep(diagnostics, "extract_archive") {
            files.extractZip(zip, content, progress(0.4, 0.2))
            files.listFilesRecursively(content).map { it.removePrefix("$content/") }.toSet()
        }
        diagnostics.note("archiveFiles=${actual.size}")
        stage(BackupVerificationStage.FILES, 0.6)
        val manifest = verificationStep(diagnostics, "validate_manifest_and_hashes") {
            validateManifest(content, actual) { context.ensureActive() }
        }
        diagnostics.note("manifestSchemaVersion=${manifest?.schemaVersion ?: "legacy"}")
        stage(BackupVerificationStage.DATABASE, 0.7)
        val database = "$content/${DatabaseConfig.name}"
        val portableKey = readPortableKey(content, manifest, actual)
        verificationStep(diagnostics, "check_database_integrity") {
            check(files.exists(database)) { "备份中未找到数据库文件" }
            secrets.checkBackupDatabase(database, portableKey)
        }
        stage(BackupVerificationStage.PREPARING, 0.75)
        val key = verificationStep(diagnostics, "migrate_and_prepare_secrets") { secrets.prepareRestoredDatabase(database, portableKey) }
        verificationStep(diagnostics, "relocate_and_check_attachments") {
            secrets.relocateRestoredData(database, files.getAppDataDir(), directory, key)
        }
        val summary = verificationStep(diagnostics, "check_schema_and_read_counts") {
            secrets.backupDatabaseSummary(database, key).toMutableMap()
        }
        stage(BackupVerificationStage.LIFE_ARCHIVE, 0.9)
        if (LifeArchiveBackupName in actual) {
            verificationStep(diagnostics, "prepare_life_archive") {
                val snapshot = files.readFile("$content/$LifeArchiveBackupName").decodeToString()
                lifeArchive.prepareRestore(snapshot) // Validate and encrypt a copy, never commit it.
                summary["life_archive"] = Json.parseToJsonElement(snapshot).jsonObject["records"]?.jsonArray?.size?.toLong() ?: 0
            }
        }
        summary["files"] = actual.count(::isBackupUserFile).toLong()
        summary["images"] = actual.count { it.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png", "webp", "gif", "heic") }.toLong()
        summary["audio"] = actual.count { it.substringAfterLast('.').lowercase() in setOf("m4a", "mp3", "wav", "aac", "ogg", "opus") }.toLong()
        stage(BackupVerificationStage.COMPLETE, 1.0)
        return BackupVerificationResult(if (manifest == null) BackupVerificationStatus.LIMITED else BackupVerificationStatus.PASSED,
            BackupVerificationStage.COMPLETE, checkedAt, selected.first, selected.second.toString(), summary = summary)
    }

    private suspend fun <T> verificationStep(diagnostics: BackupVerificationLog, name: String, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        diagnostics.start(name)
        return block().also { diagnostics.ok() }
    }

    /** A scheduled run needs no retry until the user supplies both settings.
     * Skipping does not publish an archive or advance lastBackupTime.
     */
    suspend fun backupIfConfigured(onlyWhenDue: Boolean = false): BackupOutcome = runBackup(onlyWhenDue)

    fun isScheduledBackupDue(now: Long = clock.now().toEpochMilliseconds()): Boolean =
        selectedBackupDir() != null && currentBackupPassword() != null && !hasRecentBackup(now)

    private fun hasRecentBackup(now: Long): Boolean =
        settings.get(SettingKeys.lastBackupTime)?.toLongOrNull()?.let { now - it in 0 until 24 * 60 * 60_000L } == true

    suspend fun backupNow(): Boolean = runBackup() == BackupOutcome.COMPLETED

    private suspend fun runBackup(onlyWhenDue: Boolean = false) = DiagnosticLog.diagnostics.operation(
        DiagnosticSource.BACKUP, isFailure = { it == BackupOutcome.FAILED },
        isSkipped = { it == BackupOutcome.NOT_CONFIGURED || it == BackupOutcome.NOT_DUE },
    ) { backupRecorded(onlyWhenDue) }

    private suspend fun backupRecorded(onlyWhenDue: Boolean): BackupOutcome {
        if (!operationMutex.tryLock()) return BackupOutcome.FAILED
        var tempDirToClean: String? = null
        var cleanupSucceeded = true
        val result = try {
            if (onlyWhenDue && hasRecentBackup(clock.now().toEpochMilliseconds())) return BackupOutcome.NOT_DUE
            _missingAttachments.value = emptyList()
            _isBackingUp.value = true
            _progress.value = 0.0
            val backupDir = selectedBackupDir() ?: return failBackup("请先选择备份目录", BackupOutcome.NOT_CONFIGURED)
            val password = currentBackupPassword() ?: return failBackup("请先设置备份密码", BackupOutcome.NOT_CONFIGURED)
            if (!files.exists(files.getDatabasePath())) return failBackup("数据库文件不存在，无法创建完整备份")
            val backupTime = clock.now()
            val timestamp = localBackupTimestamp(backupTime)
            val tempDir = "${files.getCacheDir()}/temp_$timestamp"
            tempDirToClean = tempDir
            deleteRecursive(tempDir)
            files.createDirectory(tempDir)
            val content = prepareBackupContent(tempDir)
            val finalName = backupFileName(timestamp, password)
            publishBackup(tempDir, content, backupDir, finalName, password)
            // Commit success/retention only after both verified readback and private cleanup.
            deleteRecursive(tempDir)
            _progress.value = 0.9
            settings.upsert(SettingKeys.lastBackupTime, backupTime.toEpochMilliseconds().toString())
            cleanUpOldBackups(backupDir, finalName)
            _progress.value = 1.0
            _lastMessage.value = "Backup completed: $finalName"
            log.i { "Backup completed: $finalName" }
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            log.e(e) { "Backup failed" }
            _lastMessage.value = "Backup failed: ${e.message}"
            false
        } finally {
            cleanupSucceeded = tempDirToClean?.let(::cleanupTemporaryDirectory) ?: true
            _isBackingUp.value = false
            operationMutex.unlock()
        }
        return if (result && cleanupSucceeded) BackupOutcome.COMPLETED else BackupOutcome.FAILED
    }

    internal suspend fun exportTransfer(directory: String): Map<String, Long> = operationMutex.withLock {
        val counts = mutableMapOf<String, Long>()
        val before = transferStep(TransferExportStage.ATTACHMENTS) { lifeArchive.exportSnapshot() }
        prepareBackupContent(directory, counts)
        transferStep(TransferExportStage.ATTACHMENTS) {
            check(before == files.readFile("$directory/$LifeArchiveBackupName").decodeToString())
        }
        counts
    }

    internal suspend fun prepareTransfer(directory: String, counts: Map<String, Long>): String = operationMutex.withLock {
        prepareRestoreData(directory, selectedBackupDir().orEmpty(), null, counts)
    }

    internal suspend fun commitTransfer(prepared: String) = operationMutex.withLock {
        check(files.exists("$prepared/device-transfer"))
        files.stageRestore(prepared)
    }

    private suspend fun prepareBackupContent(directory: String, transfer: MutableMap<String, Long>? = null): List<String> {
        _progress.value = 0.05
        _lastMessage.value = "Preparing backup..."
        val database = "$directory/${DatabaseConfig.name}"
        val appDataDir = files.getAppDataDir()
        val before = if (transfer == null) emptySet() else transferStep(TransferExportStage.ATTACHMENTS) {
            transferMediaPaths(appDataDir)
        }
        val key = transferStep(TransferExportStage.DATABASE, transfer != null) {
            val snapshotKey = if (transfer == null) secrets.exportSnapshot(database)
            else secrets.exportTransferSnapshot(database) { cover ->
                transferStep(TransferExportStage.ATTACHMENTS) {
                    legacyCoverPath(cover)?.also { check(!files.exists("$appDataDir/$cover")) } ?: cover
                }
            }
            val counts = secrets.backupDatabaseSummary(database, snapshotKey)
            transfer?.putAll(counts.filterKeys { it in transferTables })
            snapshotKey
        }
        val keyPath = "$directory/$DatabaseKeyBackupName"
        transferStep(TransferExportStage.DATABASE, transfer != null) {
            files.writeFile(keyPath, key.portableJson().encodeToByteArray())
        }
        _progress.value = 0.1
        _lastMessage.value = "Collecting user files..."
        val userFiles = transferStep(TransferExportStage.ATTACHMENTS, transfer != null) {
            collectBackupFiles(directory, appDataDir, transfer != null)
        }
        val archive = "$directory/$LifeArchiveBackupName"
        transferStep(TransferExportStage.ATTACHMENTS, transfer != null) {
            val snapshot = lifeArchive.exportSnapshot()
            files.writeFile(archive, snapshot.encodeToByteArray())
            transfer?.put("life", lifeCount(snapshot))
            transfer?.put("media", userFiles.size.toLong())
        }
        val content = listOf(database, keyPath) + userFiles + archive
        _lastMessage.value = "Validating backup..."
        val entries = transferStep(TransferExportStage.PREPARATION, transfer != null) {
            content.mapIndexed { index, path ->
                currentCoroutineContext().ensureActive()
                val stage = if (path == database || path == keyPath) TransferExportStage.DATABASE else TransferExportStage.ATTACHMENTS
                transferStep(stage, transfer != null) {
                    BackupManifestFile(path.removePrefix("$directory/"), files.fileSize(path), files.sha256(path))
                }.also { _progress.value = 0.35 + 0.15 * (index + 1) / content.size }
            }
        }
        val available = entries.map { it.path }.toSet()
        val gaps = if (transfer == null) {
            checkRequiredAttachments(database, appDataDir, key, available)
            null
        } else {
            val references = transferStep(TransferExportStage.DATABASE) {
                secrets.attachmentReferences(database, appDataDir, key, forTransfer = true)
            }
            transferStep(TransferExportStage.ATTACHMENTS) {
                val missing = validateTransferMedia(appDataDir, before, references, entries)
                transfer["missing"] = missing.size.toLong()
                missing
            }
        }
        val manifest = BackupManifest(formatVersion = 2, schemaVersion = DatabaseConfig.currentSchemaVersion,
            sourceAppDataDir = appDataDir, files = entries, missingImages = gaps)
        val manifestPath = "$directory/$BackupManifestName"
        transferStep(TransferExportStage.PREPARATION, transfer != null) {
            files.writeFile(manifestPath, Json.encodeToString(manifest).encodeToByteArray())
        }
        _progress.value = 0.5
        return content + manifestPath
    }

    private suspend fun collectBackupFiles(directory: String, appDataDir: String, transfer: Boolean): List<String> {
        val userFiles = files.listFilesRecursively(appDataDir).filter {
            val relative = it.removePrefix("$appDataDir/")
            if (transfer) isTransferMedia(relative) else isBackupUserFile(relative)
        }
        return userFiles.mapIndexed { index, path ->
            currentCoroutineContext().ensureActive()
            val destination = "$directory/${path.removePrefix("$appDataDir/")}"
            files.copyFile(path, destination)
            _progress.value = 0.1 + 0.25 * (index + 1) / userFiles.size.coerceAtLeast(1)
            destination
        }
    }

    private fun transferMediaPaths(appDataDir: String) = files.listFilesRecursively(appDataDir)
        .map { it.removePrefix("$appDataDir/") }.filter(::isTransferMedia).toSet()

    private suspend fun validateTransferMedia(appDataDir: String, before: Set<String>,
        references: List<BackupAttachmentReference>, entries: List<BackupManifestFile>): List<String> {
        val media = entries.filter { isTransferMedia(it.path) }
        val available = media.map { it.path }.toSet()
        check(before == available)
        val missing = transferGaps(references, available)
        for (entry in media) {
            currentCoroutineContext().ensureActive()
            val source = "$appDataDir/${entry.path}"
            check(files.fileSize(source) == entry.size && files.sha256(source) == entry.sha256)
        }
        check(transferMediaPaths(appDataDir) == available && missing.none { files.exists("$appDataDir/$it") })
        return missing
    }

    private fun checkRequiredAttachments(database: String, appDataDir: String, key: DatabaseKey, available: Set<String>) {
        val missing = secrets.attachmentReferences(database, appDataDir, key).filter { it.relativePath !in available }
        _missingAttachments.value = missing
        missing.groupingBy { it.source }.eachCount().forEach { (source, count) ->
            DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.BACKUP,
                DiagnosticLevel.WARNING, fields = mapOf("backupAttachmentSource" to source.diagnosticName, "count" to count.toString()))
        }
        if (missing.isNotEmpty()) writeMissingAttachmentsLog(missing)
        val requiredMissing = missing.filterNot { it.isImage }
        check(requiredMissing.isEmpty()) { "存在缺失的附件，无法创建完整备份" }
    }

    private fun writeMissingAttachmentsLog(missing: List<BackupAttachmentReference>) {
        // Keep only the latest list in app-private storage, outside backups and diagnostic exports.
        runCatching {
            val report = buildString {
                appendLine("Daily Satori unmatched backup attachments")
                appendLine("checkedAt=${clock.now()} references=${missing.size}")
                missing.forEach {
                    appendLine("source=${it.source.diagnosticName} recordId=${it.recordId} rowId=${it.rowId}")
                    appendLine("originalPath=${it.originalPath}")
                    appendLine("expectedPath=${it.relativePath}")
                }
            }
            files.writeFile("${files.getAppDataDir()}/$BackupAttachmentLogDirectory/missing-attachments.log",
                report.encodeToByteArray())
        }.onFailure { log.w(it) { "Cannot write missing attachment log" } }
    }

    private fun publishBackup(directory: String, content: List<String>, backupDir: String, name: String, password: String) {
        // Keep every plaintext artifact under the same checked cleanup owner.
        val encrypted = "$directory/$name"
        val zip = "$directory/backup.zip"
        try {
            _lastMessage.value = "Creating ZIP archive (${content.size} files)..."
            files.createZip(directory, zip, content) { _progress.value = 0.5 + it * 0.2 }
            _progress.value = 0.7
            _lastMessage.value = "Encrypting backup..."
            files.encryptFile(zip, encrypted, password) { _progress.value = 0.7 + it * 0.15 }
            _lastMessage.value = "Saving backup..."
            val publishedName = files.writeFileToDirectory(backupDir, name, encrypted)
            check(publishedName == name) { "备份目录返回了非预期文件名" }
            _lastMessage.value = "Verifying saved backup..."
            val readback = "$directory/published.enc"
            check(files.readFileFromDirectory(backupDir, publishedName, readback)) { "写出的备份无法重新读取" }
            check(files.fileSize(readback) == files.fileSize(encrypted) &&
                files.sha256(readback) == files.sha256(encrypted)) { "写出的备份内容不完整或已损坏" }
        } finally {
            runCatching { files.deleteFile(zip) }
            runCatching { files.deleteFile(encrypted) }
        }
    }

    suspend fun restore(name: String, password: String): Boolean = DiagnosticLog.diagnostics.operation(
        DiagnosticSource.BACKUP, isFailure = { !it },
    ) { restoreRecorded(name, password) }

    suspend fun restoreFile(uri: String, password: String): Boolean = DiagnosticLog.diagnostics.operation(
        DiagnosticSource.BACKUP, isFailure = { !it },
    ) { restoreRecorded("selected-backup.enc", password, uri) }

    private suspend fun restoreRecorded(name: String, password: String, fileUri: String? = null): Boolean {
        if (!operationMutex.tryLock()) return false
        _isBackingUp.value = true
        _progress.value = 0.0
        var tempDirToClean: String? = null
        var cleanupSucceeded = true
        var restoreStaged = false
        var stagedWarning = "Restore ready; restart manually; 恢复已准备，请手动重启完成恢复；临时空目录待清理"
        val result = try {
            val backupDir = selectedBackupDir() ?: if (fileUri != null) "" else return failRestore("请先选择备份目录")
            if (password.isBlank()) return failRestore("请输入备份密码")
            require('/' !in name && '\\' !in name && name != "." && name != "..") { "无效的备份文件名" }

            val tempDir = "${files.getCacheDir()}/restore_temp"
            tempDirToClean = tempDir
            deleteRecursive(tempDir)
            files.createDirectory(tempDir)
            if (!extractRestore(backupDir, name, password, tempDir, fileUri)) return false
            val prepared = prepareRestoreData(tempDir, backupDir, password)
            // Remove plaintext sources before publishing the durable restore intent.
            files.listFilesRecursively(tempDir).filterNot { it.startsWith("$prepared/") }.forEach(::deleteRecursive)
            currentCoroutineContext().ensureActive()
            val preservesLifeArchive = files.exists("$prepared/preserve-life-archive")
            if (preservesLifeArchive) stagedWarning += "; legacy backup"
            _lastMessage.value = "Staging restore..."
            files.stageRestore(prepared)
            restoreStaged = true
            _progress.value = 0.95

            // Clean up temp
            deleteRecursive(tempDir)

            _lastMessage.value = if (preservesLifeArchive) "Restore ready: legacy backup" else "Restore ready"
            log.i { "Restore staged; restarting" }
            try {
                files.restartApp()
            } catch (failure: Exception) {
                log.e(failure) { "Restore is ready; automatic restart failed" }
                _lastMessage.value += if (preservesLifeArchive) "; restart manually" else ": restart manually"
            }
            true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            log.e(e) { if (restoreStaged) "Restore staged; source directory cleanup failed" else "Restore failed" }
            _lastMessage.value = if (restoreStaged) stagedWarning else "Restore failed: ${e.message}"
            restoreStaged
        } finally {
            cleanupSucceeded = tempDirToClean?.let(::cleanupTemporaryDirectory) ?: true
            if (restoreStaged && !cleanupSucceeded) _lastMessage.value = stagedWarning
            _isBackingUp.value = false
            operationMutex.unlock()
        }
        return result && (cleanupSucceeded || restoreStaged)
    }

    private fun extractRestore(backupDir: String, name: String, password: String, tempDir: String, fileUri: String?): Boolean {
        _lastMessage.value = "Reading backup..."
        val encrypted = "$tempDir/$name"
        val read = if (fileUri != null) files.readFileFromUri(fileUri, encrypted) else files.readFileFromDirectory(backupDir, name, encrypted)
        if (!read) return failRestore("备份文件无法读取，请重新选择文件")
        _progress.value = 0.1
        _lastMessage.value = "Decrypting backup..."
        val tempZip = "$tempDir/backup.zip"
        files.decryptFile(encrypted, tempZip, password) { _progress.value = 0.1 + it * 0.3 }
        deleteRecursive(encrypted)
        _progress.value = 0.4
        _lastMessage.value = "Extracting backup..."
        files.extractZip(tempZip, tempDir) { _progress.value = 0.4 + it * 0.2 }
        deleteRecursive(tempZip)
        _progress.value = 0.6
        return true
    }

    private suspend fun prepareRestoreData(tempDir: String, backupDir: String, password: String?,
        expected: Map<String, Long>? = null): String {
        val restoredFiles = files.listFilesRecursively(tempDir).map { it.removePrefix("$tempDir/") }.toSet()
        _lastMessage.value = "Validating backup..."
        val context = currentCoroutineContext()
        if (password == null) {
            require(files.fileSize("$tempDir/$BackupManifestName") in 1..(32L shl 20))
            require(files.fileSize("$tempDir/$LifeArchiveBackupName") in 1..(32L shl 20))
            require(restoredFiles.all { it in transferMetadata || isTransferMedia(it) })
        }
        val manifest = validateManifest(tempDir, restoredFiles) { context.ensureActive() }
        if (password == null) require(manifest?.formatVersion == 2 && manifest.schemaVersion == DatabaseConfig.currentSchemaVersion)
        val portableKey = readPortableKey(tempDir, manifest, restoredFiles)
        _lastMessage.value = "Preparing restore..."
        val database = "$tempDir/${DatabaseConfig.name}"
        check(files.exists(database)) { "备份中未找到数据库文件" }
        secrets.checkBackupDatabase(database, portableKey)
        val key = if (password != null) secrets.prepareRestoredDatabase(database, portableKey)
            else secrets.importTransferSnapshot(database, checkNotNull(portableKey))
        if (password == null) {
            val transfer = checkNotNull(manifest)
            val references = secrets.attachmentReferences(database, transfer.sourceAppDataDir, key, forTransfer = true)
            check(transferGaps(references, restoredFiles) == transfer.missingImages)
        }
        secrets.relocateRestoredData(database, files.getAppDataDir(), backupDir, key)
        val counts = secrets.backupDatabaseSummary(database, key)
        _progress.value = 0.7
        val prepared = "$tempDir/_restore"
        deleteRecursive(prepared)
        files.createDirectory("$prepared/app_data")
        files.writeFile("$prepared/database_key.sec", secrets.wrapRestoredKey(key))
        files.moveFile(database, "$prepared/database.db")
        restoredFiles.filter(::isBackupUserFile).forEach { relative ->
            files.moveFile("$tempDir/$relative", "$prepared/app_data/$relative")
        }
        _progress.value = 0.85
        val archive = "$tempDir/$LifeArchiveBackupName"
        if (files.exists(archive)) {
            val encrypted = lifeArchive.prepareRestore(files.readFile(archive).decodeToString())
            files.writeFile("$prepared/life_archive/archive.json.enc", encrypted)
        } else files.writeFile("$prepared/preserve-life-archive", byteArrayOf())
        if (password == null) {
            val gaps = checkNotNull(manifest?.missingImages)
            val actual = counts.filterKeys { it in transferTables } + mapOf(
                "missing" to gaps.size.toLong(), "media" to restoredFiles.count(::isTransferMedia).toLong(),
                "life" to lifeCount(files.readFile(archive).decodeToString()))
            check(expected == actual)
            files.writeFile("$prepared/$TransferGapsName", Json.encodeToString(gaps).encodeToByteArray())
            files.writeFile("$prepared/$TransferCountsName", Json.encodeToString(actual).encodeToByteArray())
            files.writeFile("$prepared/device-transfer", "receive".encodeToByteArray())
        }
        else {
            files.writeFile("$prepared/backup_password.sec", passwords.encryptedPassword(password))
            if (backupDir.isBlank()) files.writeFile("$prepared/needs-backup-directory", byteArrayOf())
        }
        return prepared
    }

    private fun validateManifest(directory: String, actualFiles: Set<String>, checkpoint: () -> Unit = {}): BackupManifest? {
        if (BackupManifestName !in actualFiles) return null // Legacy encrypted backups have no content manifest.
        val manifest = Json.decodeFromString<BackupManifest>(files.readFile("$directory/$BackupManifestName").decodeToString())
        require(manifest.formatVersion in 1..2 && manifest.schemaVersion in 0..DatabaseConfig.currentSchemaVersion) {
            "备份版本较新，请先升级应用"
        }
        val names = manifest.files.map { it.path }
        require(names.size == names.distinct().size && DatabaseConfig.name in names && LifeArchiveBackupName in names)
        require((DatabaseKeyBackupName in names) == (manifest.formatVersion == 2)) { "备份密钥描述缺失或格式不匹配" }
        require(actualFiles == names.toSet() + BackupManifestName) { "备份内容不完整或包含未登记文件" }
        manifest.files.forEachIndexed { index, entry ->
            checkpoint()
            require(entry.path == DatabaseConfig.name || entry.path == LifeArchiveBackupName ||
                (manifest.formatVersion == 2 && entry.path == DatabaseKeyBackupName) || isBackupUserFile(entry.path))
            val path = "$directory/${entry.path}"
            require(files.fileSize(path) == entry.size && files.sha256(path) == entry.sha256) { "备份文件校验失败" }
            _progress.value = 0.6 + 0.1 * (index + 1) / manifest.files.size
        }
        return manifest
    }

    private fun readPortableKey(directory: String, manifest: BackupManifest?, actual: Set<String>): DatabaseKey? {
        require(actual.all { it == DatabaseConfig.name || it == LifeArchiveBackupName || it == BackupManifestName ||
            (manifest?.formatVersion == 2 && it == DatabaseKeyBackupName) || isBackupUserFile(it) }) { "备份包含不允许恢复的文件" }
        if (manifest?.formatVersion != 2) return null
        val path = "$directory/$DatabaseKeyBackupName"
        require(DatabaseKeyBackupName in actual && files.fileSize(path) in 1..1024) { "无效数据库密钥描述" }
        return DatabaseKey.fromPortableJson(files.readFile(path).decodeToString()).also { deleteRecursive(path) }
    }

    fun listBackups(): List<BackupEntry> {
        return try {
            val backupDir = selectedBackupDir() ?: return emptyList()
            files.listBackupFilesInDirectory(backupDir)
                .filter { it.endsWith(BackupConfig.fileExtension) }
                .map { name ->
                    BackupEntry(
                        name = name,
                        timestamp = name.removePrefix("daily_satori_backup_").removeSuffix(BackupConfig.fileExtension),
                        path = name,
                        size = 0L,
                    )
                }
                .sortedByDescending { backupInstant(it.name) }
        } catch (e: Exception) {
            log.e(e) { "Failed to list backups" }
            emptyList()
        }
    }

    fun deleteBackup(name: String): Boolean {
        return try {
            val backupDir = selectedBackupDir() ?: return false
            if (files.deleteFileFromDirectory(backupDir, name)) {
                log.i { "Deleted backup: $name" }
            }
            true
        } catch (e: Exception) {
            log.e(e) { "Failed to delete backup: $name" }
            false
        }
    }

    private fun cleanUpOldBackups(backupDir: String, newBackupName: String) {
        try {
            val backupTime = backupInstant(newBackupName) ?: return
            val backups = files.listBackupFilesInDirectory(backupDir).mapNotNull { name ->
                backupInstant(name)?.let { name to it }
            }.sortedByDescending { it.second }
            // Only prune after the newly written backup is visible in the directory.
            if (backups.none { it.first == newBackupName }) return
            val previousTime = backups.firstOrNull { it.first != newBackupName }?.second ?: return
            val cutoff = backupTime - BackupConfig.retentionDays.days
            if (previousTime > backupTime || previousTime < cutoff) {
                log.w { "Skipping backup cleanup: device clock changed or backups are too far apart" }
                return
            }
            val protectedNames = backups.take(BackupConfig.minimumRetainedBackups).map { it.first }.toSet()
            backups.filter { it.second < cutoff && it.first !in protectedNames && it.first != newBackupName }
                .forEach { (name, _) ->
                    if (!files.deleteFileFromDirectory(backupDir, name)) {
                        log.w { "Could not delete expired backup" }
                    }
                }
        } catch (e: Exception) {
            log.w(e) { "Backup saved, but expired backups could not be cleaned up" }
        }
    }

    private fun backupInstant(name: String): Instant? {
        val timestamp = backupFileTimestamp(name) ?: return null
        return runCatching {
            LocalDateTime.parse("${timestamp.take(10)}T${timestamp.substring(11).replace('-', ':')}")
                .toInstant(TimeZone.currentSystemDefault())
        }.getOrNull()
    }

    private fun deleteRecursive(dir: String) {
        files.deleteFile(dir)
        check(!files.exists(dir)) { "临时文件清理失败" }
    }

    private fun cleanupTemporaryDirectory(dir: String): Boolean = try {
        deleteRecursive(dir)
        true
    } catch (failure: Exception) {
        log.e(failure) { "Private backup temporary files could not be removed" }
        _lastMessage.value = "临时文件清理失败，请重启 App 后重试"
        false
    }

    private fun selectedBackupDir(): String? = settings.get(SettingKeys.backupDir)?.takeIf { it.isNotBlank() }

    private fun currentBackupPassword(): String? {
        val password = passwords.get()?.takeIf { it.length >= MinBackupPasswordLength }
        return password
    }

    private fun failBackup(message: String, outcome: BackupOutcome = BackupOutcome.FAILED): BackupOutcome {
        _lastMessage.value = message
        return outcome
    }

    private fun failRestore(message: String): Boolean {
        _lastMessage.value = message
        _isBackingUp.value = false
        return false
    }
}

internal interface BackupFiles {
    fun getAppDataDir(): String
    fun getDatabasePath(): String
    fun getImagesDir(): String
    fun getDiaryImagesDir(): String
    fun getCacheDir(): String
    fun createDatabaseSnapshot(destination: String)
    fun listFilesRecursively(path: String): List<String>
    fun readFile(path: String): ByteArray
    fun writeFile(path: String, bytes: ByteArray)
    fun fileSize(path: String): Long
    fun sha256(path: String): String
    fun stageRestore(directory: String)
    fun deleteFile(path: String): Boolean
    fun exists(path: String): Boolean
    fun listFiles(path: String): List<String>
    fun copyFile(src: String, dest: String)
    fun moveFile(src: String, dest: String)
    fun createDirectory(path: String): Boolean
    fun extractZip(zipPath: String, destDir: String)
    fun createZip(sourceDir: String, zipPath: String, files: List<String>)
    fun encryptFile(inputPath: String, outputPath: String, password: String)
    fun decryptFile(inputPath: String, outputPath: String, password: String)
    fun createZip(sourceDir: String, zipPath: String, files: List<String>, progress: (Double) -> Unit) { createZip(sourceDir, zipPath, files); progress(1.0) }
    fun extractZip(zipPath: String, destDir: String, progress: (Double) -> Unit) { extractZip(zipPath, destDir); progress(1.0) }
    fun encryptFile(inputPath: String, outputPath: String, password: String, progress: (Double) -> Unit) { encryptFile(inputPath, outputPath, password); progress(1.0) }
    fun decryptFile(inputPath: String, outputPath: String, password: String, progress: (Double) -> Unit) { decryptFile(inputPath, outputPath, password); progress(1.0) }
    fun readFileFromUri(uri: String, destPath: String): Boolean
    fun listBackupFilesInDirectory(uri: String): List<String>
    fun writeFileToDirectory(uri: String, name: String, sourcePath: String): String
    fun readFileFromDirectory(uri: String, name: String, destPath: String): Boolean
    fun deleteFileFromDirectory(uri: String, name: String): Boolean
    fun restartApp()
}

internal interface BackupSettings {
    fun get(key: String): String?
    fun upsert(key: String, value: String)
}

internal interface BackupPasswords {
    fun get(): String?
    fun encryptedPassword(password: String): ByteArray
}

internal interface BackupDatabaseAccess {
    fun exportSnapshot(databasePath: String): DatabaseKey
    fun exportTransferSnapshot(databasePath: String, normalizeCover: (String) -> String): DatabaseKey = error("Unsupported")
    fun importTransferSnapshot(databasePath: String, key: DatabaseKey): DatabaseKey = error("Unsupported")
    fun prepareRestoredDatabase(databasePath: String, key: DatabaseKey?): DatabaseKey
    fun wrapRestoredKey(key: DatabaseKey): ByteArray
    fun attachmentReferences(databasePath: String, appDataDir: String, key: DatabaseKey,
        forTransfer: Boolean = false): List<BackupAttachmentReference>
    fun checkBackupDatabase(databasePath: String, key: DatabaseKey?)
    fun backupDatabaseSummary(databasePath: String, key: DatabaseKey): Map<String, Long>
    fun relocateRestoredData(databasePath: String, appDataDir: String, backupDirectory: String, key: DatabaseKey)
}

private class FileManagerBackupFiles(private val fileManager: FileManager) : BackupFiles {
    override fun getAppDataDir(): String = fileManager.getAppDataDir()
    override fun getDatabasePath(): String = fileManager.getDatabasePath()
    override fun getImagesDir(): String = fileManager.getImagesDir()
    override fun getDiaryImagesDir(): String = fileManager.getDiaryImagesDir()
    override fun getCacheDir(): String = fileManager.getCacheDir()
    override fun createDatabaseSnapshot(destination: String) = fileManager.createDatabaseSnapshot(destination)
    override fun listFilesRecursively(path: String): List<String> = fileManager.listFilesRecursively(path)
    override fun readFile(path: String): ByteArray = fileManager.readFile(path)
    override fun writeFile(path: String, bytes: ByteArray) = fileManager.writeFile(path, bytes)
    override fun fileSize(path: String): Long = fileManager.fileSize(path)
    override fun sha256(path: String): String = fileManager.sha256(path)
    override fun stageRestore(directory: String) = fileManager.stageRestore(directory)
    override fun deleteFile(path: String): Boolean = fileManager.deleteFile(path)
    override fun exists(path: String): Boolean = fileManager.exists(path)
    override fun listFiles(path: String): List<String> = fileManager.listFiles(path)
    override fun copyFile(src: String, dest: String) = fileManager.copyFile(src, dest)
    override fun moveFile(src: String, dest: String) = fileManager.moveFile(src, dest)
    override fun readFileFromUri(uri: String, destPath: String) = fileManager.readFileFromUri(uri, destPath)
    override fun createZip(sourceDir: String, zipPath: String, files: List<String>, progress: (Double) -> Unit) = fileManager.createZip(sourceDir, zipPath, files, progress)
    override fun extractZip(zipPath: String, destDir: String, progress: (Double) -> Unit) = fileManager.extractZip(zipPath, destDir, progress)
    override fun encryptFile(inputPath: String, outputPath: String, password: String, progress: (Double) -> Unit) = fileManager.encryptFile(inputPath, outputPath, password, progress)
    override fun decryptFile(inputPath: String, outputPath: String, password: String, progress: (Double) -> Unit) = fileManager.decryptFile(inputPath, outputPath, password, progress)
    override fun createDirectory(path: String): Boolean = fileManager.createDirectory(path)
    override fun extractZip(zipPath: String, destDir: String) = fileManager.extractZip(zipPath, destDir)
    override fun createZip(sourceDir: String, zipPath: String, files: List<String>) =
        fileManager.createZip(sourceDir, zipPath, files)
    override fun encryptFile(inputPath: String, outputPath: String, password: String) =
        fileManager.encryptFile(inputPath, outputPath, password)
    override fun decryptFile(inputPath: String, outputPath: String, password: String) =
        fileManager.decryptFile(inputPath, outputPath, password)
    override fun listBackupFilesInDirectory(uri: String): List<String> = fileManager.listBackupFilesInDirectory(uri)
    override fun writeFileToDirectory(uri: String, name: String, sourcePath: String): String =
        fileManager.writeFileToDirectory(uri, name, sourcePath)
    override fun readFileFromDirectory(uri: String, name: String, destPath: String): Boolean =
        fileManager.readFileFromDirectory(uri, name, destPath)
    override fun deleteFileFromDirectory(uri: String, name: String): Boolean =
        fileManager.deleteFileFromDirectory(uri, name)
    override fun restartApp() = fileManager.restartApp()
}

private class SettingRepositoryBackupSettings(private val settingRepo: SettingRepository) : BackupSettings {
    override fun get(key: String): String? = settingRepo.get(key)
    override fun upsert(key: String, value: String) = settingRepo.upsert(key, value)
}

private class BackupPasswordStorePasswords(private val passwordStore: BackupPasswordStore) : BackupPasswords {
    override fun get(): String? = passwordStore.get()
    override fun encryptedPassword(password: String): ByteArray = passwordStore.encryptedPassword(password)
}

private class DatabaseBackupAccess(
    private val factory: DatabaseDriverFactory,
    private val legacyCipher: SecretValueCipher,
) : BackupDatabaseAccess {
    override fun exportTransferSnapshot(databasePath: String, normalizeCover: (String) -> String): DatabaseKey {
        val key = DatabaseKey.generate()
        withDatabase(DatabaseConfig.name, factory.readDatabaseKey()) {
            prepareVectorFreeSnapshot(databasePath, key, it, factory::createBackupDriver)
        }
        return cleanTransferCopy(databasePath, key, false, normalizeCover)
    }

    override fun importTransferSnapshot(databasePath: String, key: DatabaseKey) = cleanTransferCopy(databasePath, key, true)

    private fun cleanTransferCopy(path: String, key: DatabaseKey, receiving: Boolean, normalizeCover: (String) -> String = { it }): DatabaseKey {
        checkBackupDatabase(path, key)
        withDatabase(path, key) { BackupDatabaseData(it).transferCopy(legacyCipher, receiving, normalizeCover) }
        // Export live rows only. Neither free pages containing revoked credentials
        // nor the sender's key are retained by the destination.
        if (!receiving) {
            prepareVectorFreeSnapshot(path, key, null, factory::createBackupDriver)
            return key
        }
        val local = DatabaseKey.generate()
        val target = "$path.local"
        withDatabase(path, key) { exportEncryptedDatabase(it, target, local) }
        installTransferCopy(target, path)
        checkBackupDatabase(path, local)
        return local
    }

    override fun exportSnapshot(databasePath: String): DatabaseKey {
        val key = factory.readDatabaseKey()
        withDatabase(DatabaseConfig.name, key) { prepareVectorFreeSnapshot(databasePath, key, it, factory::createBackupDriver) }
        checkBackupDatabase(databasePath, key)
        return key
    }

    override fun prepareRestoredDatabase(databasePath: String, key: DatabaseKey?): DatabaseKey {
        val restoredKey = key ?: DatabaseKey.generate().also { factory.encryptLegacyDatabase(databasePath, it) }
        withDatabase(databasePath, restoredKey) { BackupDatabaseData(it).prepareSecrets(legacyCipher, legacyFields = false) }
        prepareVectorFreeSnapshot(databasePath, restoredKey, null, factory::createBackupDriver)
        checkBackupDatabase(databasePath, restoredKey)
        return restoredKey
    }

    override fun wrapRestoredKey(key: DatabaseKey): ByteArray = factory.wrapDatabaseKey(key)
    override fun attachmentReferences(databasePath: String, appDataDir: String, key: DatabaseKey,
        forTransfer: Boolean): List<BackupAttachmentReference> =
        withDatabase(databasePath, key) { BackupDatabaseData(it).attachmentReferences(appDataDir, forTransfer) }

    override fun checkBackupDatabase(databasePath: String, key: DatabaseKey?) {
        withDatabase(databasePath, key) { driver ->
            BackupDatabaseData(driver).checkBackupDatabase()
            if (key != null) check(driver.executeQuery(null, "PRAGMA cipher_integrity_check", { cursor ->
                app.cash.sqldelight.db.QueryResult.Value(!cursor.next().value)
            }, 0).value) { "数据库加密完整性检查失败" }
        }
    }

    override fun backupDatabaseSummary(databasePath: String, key: DatabaseKey): Map<String, Long> {
        val reference = factory.createInMemoryDriver()
        return try {
            val schema = BackupDatabaseData(reference).schemaColumns()
            withDatabase(databasePath, key) { BackupDatabaseData(it).verifiedSummary(schema) }
        } finally { reference.close() }
    }

    override fun relocateRestoredData(databasePath: String, appDataDir: String, backupDirectory: String, key: DatabaseKey) {
        withDatabase(databasePath, key) { BackupDatabaseData(it).prepareRestore(appDataDir, backupDirectory) }
    }

    private fun <T> withDatabase(path: String, key: DatabaseKey?, block: (app.cash.sqldelight.db.SqlDriver) -> T): T {
        val driver = factory.createBackupDriver(path, key)
        return try { block(driver) } finally { driver.close() }
    }
}
