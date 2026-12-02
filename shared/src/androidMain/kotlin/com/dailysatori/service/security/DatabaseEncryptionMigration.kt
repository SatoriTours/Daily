package com.dailysatori.service.security

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.platform.*
import com.dailysatori.service.backup.exportEncryptedDatabase
import com.dailysatori.service.diagnostics.PerformancePoint.*
import com.dailysatori.service.diagnostics.databasePhase
import com.dailysatori.service.security.PreparationStep.*
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal class DatabaseEncryptionMigration(private val context: PlatformContext) {
    private val factory = DatabaseDriverFactory(context)
    private val keys = DatabaseKeyStore(context)
    private val database get() = context.context.getDatabasePath("daily_satori.db")
    private val root get() = File(context.context.noBackupFilesDir, "database-install")
    internal fun transaction() = DatabaseInstallTransaction(root, database, File(keys.storagePath()),
        validateInstalled = {
            val key = keys.readExisting() ?: throw DatabaseSecurityException()
            factory.createBackupDriver(database.path, key).useDriver { validate(it) }
        })

    /** Only confirmed absence permits creation; a directory, symlink or unknown type is not absence. */
    fun checkedSourceExists(): Boolean {
        val path = database.toPath()
        if (Files.isRegularFile(path, NOFOLLOW_LINKS)) return true
        if (Files.notExists(path, NOFOLLOW_LINKS)) return false
        throw DatabaseSecurityException("数据库路径异常，原有数据已保留")
    }

    fun convertIfNeeded(progress: PreparationReporter = PreparationReporter(), beforeConversion: () -> Unit = {}) = databasePhase(DB_ENCRYPT) {
        val hasSource = checkedSourceExists() // Pending recovery may have replaced the original file.
        if (hasSource && !isPlaintextDatabase(database)) {
            // The very next bootstrap step authenticates this DB and reads setting under the same lock.
            if (!File(keys.storagePath()).isFile) throw DatabaseSecurityException()
            return@databasePhase
        }
        val existingKey = databasePhase(DB_KEY) { keys.readExisting() }
        val candidate = File(database.parentFile, "daily_satori.encrypted-candidate")
        if (!hasSource && (existingKey != null || candidate.exists()))
            throw DatabaseSecurityException("数据库文件缺失，密钥和待转换数据已保留")
        beforeConversion()
        val key = progress.run(CHECK_SOURCE) {
            candidate.parentFile?.mkdirs()
            cleanCandidate(candidate)
            existingKey ?: databasePhase(DB_KEY) { DatabaseKey.generate() }
        }
        try {
            if (hasSource) convertLegacy(database.path, candidate.path, key, progress)
            else progress.run(CREATE_ENCRYPTED) {
                factory.createEncryptedDriver(candidate.path, key).useDriver { fresh ->
                    // This candidate was created from scratch; run the normal fresh-schema transaction
                    // here, rather than installing an unversioned database and exporting it all again.
                    DatabaseMigration(fresh, SettingRepository(DailySatoriDatabase(fresh))).runMigrations()
                    validate(fresh)
                }
            }
            progress.run(VERIFY_COPY) { factory.createBackupDriver(candidate.path, key).useDriver { validate(it) } }
            progress.run(STAGE_INSTALL) { transaction().stage(candidate, databasePhase(DB_KEY) { keys.wrap(key) }) }
            transaction().applyPending(progress)
        } finally { cleanCandidate(candidate) }
    }

    fun convertLegacy(source: String, destination: String, key: DatabaseKey,
        progress: PreparationReporter = PreparationReporter()) = databasePhase(DB_ENCRYPT) {
        check(!File(destination).exists())
        val original = factory.createLegacyDriver(source)
        val before = try {
            val signature = progress.run(SNAPSHOT) { databasePhase(DB_SNAPSHOT) { schemaAndCounts(original) } }
            progress.run(ENCRYPT_COPY) { databasePhase(DB_COPY) { exportEncryptedDatabase(original, destination, key) } }
            signature
        } catch (_: Exception) { throw DatabaseSecurityException("历史数据库转换失败，原数据已保留") }
        finally { original.close() }
        factory.createBackupDriver(destination, key).useDriver { target ->
            progress.run(COMPARE_COPY) {
                databasePhase(DB_VALIDATE) { check(before == schemaAndCounts(target)) { "数据库转换校验失败" } }
            }
            progress.run(CONVERT_FIELDS) {
                databasePhase(DB_MIGRATE) { SecretFieldProcessor(target, SecretCipher(context)).decryptLegacyFields() }
            }
            progress.run(VERIFY_COPY) { validate(target) }
        }
    }

    private fun cleanCandidate(file: File) {
        listOf(file, File("${file.path}-wal"), File("${file.path}-shm"), File("${file.path}-journal")).forEach {
            if (it.exists()) check(it.delete())
        }
    }
}

internal inline fun <T> SqlDriver.useDriver(block: (SqlDriver) -> T): T = try { block(this) } finally { close() }

internal fun validate(driver: SqlDriver) = databasePhase(DB_VALIDATE) { checkIntegrity(driver) }

internal fun checkIntegrity(driver: SqlDriver) {
    check(sqlStrings(driver, "PRAGMA integrity_check") == listOf("ok")) { "数据库完整性检查失败" }
    check(sqlStrings(driver, "PRAGMA foreign_key_check").isEmpty()) { "数据库关联检查失败" }
    // No rows means all encrypted pages authenticated successfully.
    check(sqlStrings(driver, "PRAGMA cipher_integrity_check").isEmpty()) { "数据库加密完整性检查失败" }
}

private fun schemaAndCounts(driver: SqlDriver): Map<String, String> {
    val schema = sqlStrings(driver, "SELECT type || ':' || name || ':' || coalesce(sql,'') FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND name <> 'android_metadata' ORDER BY name")
    return schema.associateWith { record ->
        if (!record.startsWith("table:")) "" else {
            val name = record.substringAfter(':').substringBefore(':').replace("\"", "\"\"")
            sqlStrings(driver, "SELECT count(*) FROM \"$name\"").single()
        }
    }
}

internal fun sqlStrings(driver: SqlDriver, sql: String): List<String> = driver.executeQuery(null, sql, { cursor ->
    val rows = mutableListOf<String>()
    while (cursor.next().value) rows += cursor.getString(0).orEmpty()
    QueryResult.Value(rows)
}, 0).value
