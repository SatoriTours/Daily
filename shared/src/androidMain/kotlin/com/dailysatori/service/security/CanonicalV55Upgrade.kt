package com.dailysatori.service.security

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.diagnostics.PerformancePoint.DB_MIGRATE
import com.dailysatori.service.diagnostics.databasePhase
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.shared.db.DailySatoriDatabase
import java.security.MessageDigest

/** No file replacement. Even the version update rolls back if target verification fails. */
internal object CanonicalV55Upgrade {
    // Frozen 0a443e42^ generated V55 schema (269 objects incl. FTS shadow tables/autoindexes).
    // Hash all four fields, not rootpage: it is the DDL, including triggers/FKs, that bounds the write set.
    private const val V55 = "871d5a63e5e9a5ab54c7fc87760ea62d814881eb01f0d1ac322a7bd3416fa957"
    private const val catalog = """SELECT hex(type)||':'||hex(name)||':'||hex(tbl_name)||':'||
        CASE WHEN sql IS NULL THEN '-' ELSE hex(sql) END FROM main.sqlite_master
        WHERE NOT(type='table' AND name='android_metadata' AND sql='CREATE TABLE android_metadata (locale TEXT)')
        ORDER BY type COLLATE BINARY,name COLLATE BINARY"""

    fun matches(d: SqlDriver): Boolean {
        if (DatabaseConfig.currentSchemaVersion != 64L) return false
        if (sqlStrings(d, "PRAGMA main.user_version") != listOf("1") ||
            sqlStrings(d, "PRAGMA main.journal_mode").singleOrNull() !in setOf("delete","truncate","persist","wal") ||
            sqlStrings(d, "PRAGMA main.synchronous").singleOrNull() !in setOf("1","2","3") ||
            sqlStrings(d, "PRAGMA foreign_keys") != listOf("1") ||
            sqlStrings(d, "PRAGMA writable_schema") != listOf("0") ||
            sqlStrings(d, "PRAGMA ignore_check_constraints") != listOf("0") ||
            sqlStrings(d, "SELECT 1 FROM sqlite_temp_master LIMIT 1").isNotEmpty() ||
            sqlStrings(d, "SELECT name FROM pragma_database_list WHERE name NOT IN ('main','temp')").isNotEmpty()) return false
        val hash = MessageDigest.getInstance("SHA-256")
        d.executeQuery(null, catalog, { c ->
            while (c.next().value) {
                hash.update(checkNotNull(c.getString(0)).toByteArray(Charsets.US_ASCII))
                hash.update(10.toByte())
            }
            QueryResult.Value(Unit)
        }, 0)
        if (hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } != V55) return false
        // V55 did not declare an FK for the job owner. Do not use the shortcut on an orphaned queue.
        return sqlStrings(d, """SELECT 1 FROM article_ai_job j LEFT JOIN article a ON a.id=j.article_id
            WHERE j.state='queued' AND a.id IS NULL LIMIT 1""").isEmpty()
    }

    fun apply(d: SqlDriver, verify: (SqlDriver) -> Unit) = databasePhase(DB_MIGRATE) {
        // This private bootstrap connection is closed immediately after migration.
        if (sqlStrings(d, "PRAGMA main.synchronous") == listOf("1"))
            d.execute(null, "PRAGMA main.synchronous=FULL", 0)
        object : TransacterImpl(d) {}.transaction {
            check(sqlStrings(d, "PRAGMA main.synchronous").singleOrNull() in setOf("2","3"))
            // Hold SQLite's transaction from the second eligibility check through verify and commit.
            check(matches(d) && sqlStrings(d, "SELECT value FROM main.setting WHERE key='schema_version'") == listOf("55"))
            val migration = DatabaseMigration(d, SettingRepository(DailySatoriDatabase(d)))
            migration.migrateV55ToV56()
            migration.migrateV56ToV57()
            migration.migrateV57ToV58()
            migration.migrateV58ToV59()
            migration.migrateV59ToV60()
            migration.migrateV60ToV61()
            migration.migrateV61ToV62()
            migration.migrateV62ToV63()
            migration.migrateV63ToV64()
            // UPDATE, never REPLACE: do not delete/reinsert the metadata row.
            d.execute(null, "UPDATE main.setting SET value='64' WHERE key='schema_version' AND value='55'", 0)
            verify(d)
        }
    }
}
