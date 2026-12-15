package com.dailysatori.service.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal fun lifeCount(data: String) = Json.parseToJsonElement(data).jsonObject["records"]?.jsonArray?.size?.toLong() ?: 0

/** Plaintext only inside the password-encrypted backup or its private temporary directory. */
interface LifeArchiveBackup {
    suspend fun exportSnapshot(): String
    suspend fun prepareRestore(snapshot: String): ByteArray
}

@Serializable
internal data class BackupManifest(
    val formatVersion: Int = 1,
    val schemaVersion: Long,
    val sourceAppDataDir: String,
    val files: List<BackupManifestFile>,
    val missingImages: List<String>? = null,
)

internal val transferTables = setOf("article", "diary", "book", "book_viewpoint", "bookkeeping_entry",
    "reminder", "idea_topic", "remote_news_source", "chat_conversation")

/** Only absent image references already absent at snapshot time are portable exceptions.
 * Never accept unreferenced exceptions, duplicates, a missing recording or a path outside media. */
internal fun transferGaps(refs: List<BackupAttachmentReference>, available: Set<String>): List<String> {
    val missing = mutableSetOf<String>()
    for (ref in refs) {
        require(isTransferMedia(ref.relativePath))
        if (ref.relativePath !in available) {
            check(ref.isImage)
            missing.add(ref.relativePath)
        }
    }
    return missing.sorted()
}

internal const val TransferGapsName = "transfer-gaps.json"
internal const val TransferCountsName = "transfer-counts.json"
internal const val TransferLocalGapsName = "transfer-local-gaps.json"

@Serializable
internal data class BackupManifestFile(val path: String, val size: Long, val sha256: String)

internal const val BackupManifestName = "manifest.json"
internal const val LifeArchiveBackupName = "life_archive.json"
internal const val DatabaseKeyBackupName = "database_key.json"

internal val transferMetadata = setOf(com.dailysatori.config.DatabaseConfig.name, DatabaseKeyBackupName,
    BackupManifestName, LifeArchiveBackupName)

private val transferMediaRoots = setOf("images", "diary_images", "diary", "book_covers", "audio", "attachments")

internal fun isTransferMedia(path: String): Boolean = isBackupUserFile(path) && '/' in path &&
    path.substringBefore('/') in transferMediaRoots

internal fun isBackupUserFile(path: String): Boolean =
    path.isNotBlank() && !path.startsWith('/') && '\\' !in path &&
        path.split('/').none { it.isBlank() || it == "." || it == ".." ||
            it in setOf(DatabaseKeyBackupName, "database_key.sec", "backup_password.sec") } &&
        path.substringBefore('/') !in setOf("backups", "restore_temp", BackupAttachmentLogDirectory, BackupManifestName,
            LifeArchiveBackupName, DatabaseKeyBackupName, "database_key.sec", "backup_password.sec", "database-install",
            "pending-restore", "database-init.lock", "daily_satori.db", "_restore")
