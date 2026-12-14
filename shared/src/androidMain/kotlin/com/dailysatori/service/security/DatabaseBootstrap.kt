package com.dailysatori.service.security

import com.dailysatori.platform.FileManager
import com.dailysatori.platform.PlatformContext
import com.dailysatori.service.diagnostics.PerformancePoint.*
import com.dailysatori.service.diagnostics.databasePhase
import java.io.File
import java.io.RandomAccessFile

/** Sole initialization owner, before DI, repositories and workers. */
object DatabaseBootstrap {
    fun prepare(context: PlatformContext, onProgress: (PreparationProgress) -> Unit = {}): String? = databasePhase(DB_PREPARE) {
        val progress = PreparationReporter(onProgress)
        val directory = context.context.noBackupFilesDir
        directory.mkdirs()
        RandomAccessFile(File(directory, "database-init.lock"), "rw").use { file ->
            databasePhase(DB_LOCK) { file.channel.lock() }.use {
                val migration = DatabaseEncryptionMigration(context)
                databasePhase(DB_RECOVER) {
                    migration.checkedSourceExists() // Do not apply or retire any recovery material on an invalid path.
                    requireSinglePendingOperation(directory)
                }
                val schema = DatabaseSchemaUpgrade.forContext(context)
                // Retiring a restore/rollback journal and checking the installed file are separate
                // steps. Persist this obligation BEFORE recovery, even across process death.
                val obligation = RelationCheckObligation(directory)
                val names = listOf("database-install", "database-schema-install", "pending-restore")
                val retired = directory.listFiles().orEmpty().filter { entry ->
                    names.any { entry.name.startsWith("$it.finished-") }
                }
                if (retired.isNotEmpty() || names.any { File(directory, it).exists() }) obligation.requireCheck()
                val message = databasePhase(DB_RECOVER) {
                    migration.transaction().applyPending(progress)
                    schema.recoverPending(progress)
                    // BackupRestoreTransaction owns its retired payloads. Never broaden cleanup
                    // to backup files merely because their presence requested a full check.
                    retired.filterNot { it.name.startsWith("pending-restore.finished-") }
                        .forEach { check(it.deleteRecursively()) }
                    cleanBackupTemporaries(context.context.cacheDir)
                    FileManager().apply { init(context.context) }.applyPendingRestore(progress)
                }
                migration.convertIfNeeded(progress, obligation::requireCheck)
                schema.upgrade(progress, fullCheck = obligation.required)
                obligation.verified()
                if (progress.started) progress.start(PreparationStep.OPEN_APP)
                message
            }
        }
    }
}

/** Multiple live install intents cannot be ordered safely: keep all inputs and stop. */
private fun requireSinglePendingOperation(directory: File) {
    val pending = listOf("database-install", "database-schema-install", "pending-restore").count { name ->
        val root = File(directory, name)
        !File(root, "committed").exists() && !File(root, "rolled-back").exists() &&
            listOf("ready", "transaction.json", "journal.json").any { File(root, it).exists() }
    }
    check(pending <= 1) { "存在多个待处理数据库操作，原有数据已保留" }
}

/** Interrupted private plaintext archives/key descriptors must not survive a new business startup. */
internal fun cleanBackupTemporaries(cache: File) {
    val timestamp = "\\d{4}-\\d{2}-\\d{2}-\\d{2}-\\d{2}-\\d{2}"
    val temporaryDirectory = Regex("temp_$timestamp")
    val temporaryArchive = Regex("daily_satori_backup_$timestamp(?:_hint_[^./]{3})?\\.zip(?:\\.enc)?")
    cache.listFiles().orEmpty().filter { file ->
        file.name in setOf("verify_temp", "restore_temp", "device-transfer") ||
            temporaryDirectory.matches(file.name) || temporaryArchive.matches(file.name)
    }.forEach { file ->
        // Files.walk does not follow links, unlike recursive java.io.File traversal.
        java.nio.file.Files.walk(file.toPath()).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.delete(it) }
        }
    }
}
