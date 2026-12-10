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
    private const val catalogRows = """SELECT type,name,tbl_name,sql FROM main.sqlite_master
        WHERE NOT(type='table' AND name='android_metadata' AND sql='CREATE TABLE android_metadata (locale TEXT)')
        ORDER BY type COLLATE BINARY,name COLLATE BINARY"""

    /**
     * Columns added after V55 are ignored so a shipped V55 catalogue stays recognisable regardless of
     * how SQLite rewrote the text while the fixture removed them. Real V55 files contain neither.
     */
    private val POST_V55_COLUMN = Regex(
        """,\s*(?:--[^\n]*\n\s*)?(?:origin_cloud_denied|response_policy_version) INTEGER NOT NULL DEFAULT 0""",
    )

    fun matches(d: SqlDriver): Boolean {
        // Pinned per release: this shortcut is only used by the release that verified it.
        // V66 adds columns that cannot be reproduced byte-exactly in the frozen V55 catalogue, so this
        // release keeps the verified copy path (safe, slightly slower). Re-enable per release with a fixture.
        if (DatabaseConfig.currentSchemaVersion != 65L) return false
        if (sqlStrings(d, "PRAGMA main.user_version") != listOf("1") ||
            sqlStrings(d, "PRAGMA main.journal_mode").singleOrNull() !in setOf("delete","truncate","persist","wal") ||
            sqlStrings(d, "PRAGMA main.synchronous").singleOrNull() !in setOf("1","2","3") ||
            sqlStrings(d, "PRAGMA foreign_keys") != listOf("1") ||
            sqlStrings(d, "PRAGMA writable_schema") != listOf("0") ||
            sqlStrings(d, "PRAGMA ignore_check_constraints") != listOf("0") ||
            sqlStrings(d, "SELECT 1 FROM sqlite_temp_master LIMIT 1").isNotEmpty() ||
            sqlStrings(d, "SELECT name FROM pragma_database_list WHERE name NOT IN ('main','temp')").isNotEmpty()) return false
        val hash = MessageDigest.getInstance("SHA-256")
        d.executeQuery(null, catalogRows, { c ->
            while (c.next().value) {
                val sql = c.getString(3)?.let { POST_V55_COLUMN.replace(it, "") }
                val entry = hex(c.getString(0)) + ":" + hex(c.getString(1)) + ":" + hex(c.getString(2)) + ":" +
                    (sql?.let(::hex) ?: "-")
                hash.update(entry.toByteArray(Charsets.US_ASCII))
                hash.update(10.toByte())
            }
            QueryResult.Value(Unit)
        }, 0)
        if (hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } != V55) return false
        // V55 did not declare an FK for the job owner. Do not use the shortcut on an orphaned queue.
        return sqlStrings(d, """SELECT 1 FROM article_ai_job j LEFT JOIN article a ON a.id=j.article_id
            WHERE j.state='queued' AND a.id IS NULL LIMIT 1""").isEmpty()
    }

    /** SQLite's hex() output (uppercase), reproduced so the frozen catalogue hash stays comparable. */
    private fun hex(value: String?): String = value.orEmpty().toByteArray(Charsets.UTF_8)
        .joinToString("") { (it.toInt() and 255).toString(16).uppercase().padStart(2, '0') }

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
            migration.migrateV64ToV65()
            migration.migrateV65ToV66()
            // UPDATE, never REPLACE: do not delete/reinsert the metadata row.
            val target = DatabaseConfig.currentSchemaVersion.toString()
            d.execute(null, "UPDATE main.setting SET value=? WHERE key='schema_version' AND value='55'", 1) {
                bindString(0, target)
            }
            verify(d)
        }
    }
}
