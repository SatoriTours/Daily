package com.dailysatori.service.backup

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.migration.DatabaseSchemaInventory
import com.dailysatori.service.security.DatabaseKey
import com.dailysatori.service.security.checkIntegrity
import com.dailysatori.service.security.sqlStrings
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** An OPEN_READWRITE (no CREATE) source also prevents ATTACH from creating missing files. */
internal actual fun prepareEncryptedSnapshotFile(path: String) {
    val file = File(path)
    check(listOf(file, File("$path-wal"), File("$path-shm"), File("$path-journal")).none { it.exists() }) {
        "导出目标已存在，不能覆盖"
    }
    file.parentFile?.let { check(it.isDirectory) { "导出目录不存在" } }
    check(file.createNewFile()) { "不能创建加密导出目标" }
}

/**
 * SQLCipher exports live rows to a newly keyed file. A dirty intermediate is never the
 * published database, even after secure deletion: discard its free pages and journal too.
 */
internal actual fun prepareVectorFreeSnapshot(
    path: String, key: DatabaseKey, source: SqlDriver?, open: (String, DatabaseKey) -> SqlDriver,
) {
    val destination = File(path).absoluteFile
    val parent = checkNotNull(destination.parentFile)
    if (source != null) check(!destination.exists() && standalone(destination))
    else check(destination.isFile)
    val work = Files.createTempDirectory(parent.toPath(), ".snapshot-").toFile()
    try {
        val copy = if (source == null) destination else File(work, "source.db").also {
            exportEncryptedDatabase(source, it.path, key)
        }
        val clean = File(work, "clean.db")
        val changed = open(copy.path, key).use { driver ->
            val data = BackupDatabaseData(driver)
            // A new export from an empty source already omits deleted pages. Incoming files
            // have no such provenance: even an empty table may leave recoverable overflow pages.
            val populated = data.hasVectorState()
            if (!populated && source != null) return@use false
            checkIntegrity(driver)
            DatabaseSchemaInventory.validate(driver)
            // Finish any private WAL before replacing the file. Never checkpoint the live driver.
            check(sqlStrings(driver, "PRAGMA journal_mode=DELETE") == listOf("delete"))
            if (populated) data.stripVectorState()
            exportEncryptedDatabase(driver, clean.path, key)
            true
        }
        if (changed) open(clean.path, key).use { driver ->
            checkIntegrity(driver)
            DatabaseSchemaInventory.validate(driver)
            check(!BackupDatabaseData(driver).hasVectorState())
        }
        val ready = if (changed) clean else copy
        check(standalone(ready) && standalone(destination)) { "备份数据库仍有未合并日志" }
        if (ready != destination) {
            Files.move(ready.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        check(work.deleteRecursively()) { "无法清理加密备份临时文件" }
    }
}

private fun standalone(file: File) = listOf("-wal", "-shm", "-journal").none { File(file.path + it).exists() }

internal actual fun installTransferCopy(source: String, destination: String) {
    check(standalone(File(source)) && standalone(File(destination)))
    Files.move(File(source).toPath(), File(destination).toPath(), StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING)
}
