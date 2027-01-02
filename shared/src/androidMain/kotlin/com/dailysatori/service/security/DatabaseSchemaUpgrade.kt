package com.dailysatori.service.security

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.service.migration.DatabaseSchemaInventory
import com.dailysatori.service.migration.OpportunityArchiveMigration
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.service.diagnostics.PerformancePoint.*
import com.dailysatori.service.diagnostics.databasePhase
import com.dailysatori.service.security.PreparationStep.*
import java.io.File
import com.dailysatori.platform.DatabaseDriverFactory
import com.dailysatori.platform.PlatformContext
import com.dailysatori.service.backup.exportEncryptedDatabase

/** Sole owner: the bootstrap initialization lock, before any business readers or writers. */
internal class DatabaseSchemaUpgrade(
    private val root: File,
    private val database: File,
    private val keyFile: File,
    private val open: (File) -> SqlDriver,
    private val export: (SqlDriver, File) -> Unit,
    private val migrate: (SqlDriver) -> Unit = { driver -> runDatabaseMigration(driver) },
    private val availableBytes: () -> Long = { database.parentFile!!.usableSpace },
    private val checkDatabase: (SqlDriver) -> Unit = ::checkIntegrity,
    private val migrateInPlace: (SqlDriver, Set<String>, (SqlDriver) -> Unit) -> Unit =
        { driver, tables, after -> runDatabaseMigration(driver, tables, after) },
) {
    private val candidate get() = File(database.path + ".schema-candidate")
    private fun transaction() = DatabaseInstallTransaction(root, database, keyFile,
        validateInstalled = { open(database).useDriver(::verifyInstalled) })

    fun recoverPending(progress: PreparationReporter = PreparationReporter()) = transaction().applyPending(progress)

    fun upgrade(progress: PreparationReporter = PreparationReporter(), fullCheck: Boolean = root.exists()) {
        recoverPending(progress)
        check(database.isFile && keyFile.isFile) { "数据库或密钥缺失，待升级数据已保留" }
        var before: MigrationContentSnapshot? = null
        var sourceVersion: String? = null
        var sourceSchema: Long? = null
        var migratingOpportunities = false
        try {
            open(database).useDriver { source ->
                sourceVersion = version(source)
                sourceSchema = sourceVersion?.toLongOrNull()
                if (sourceSchema == DatabaseConfig.currentSchemaVersion &&
                    DatabaseSchemaInventory.missingObjects(source).isEmpty()) {
                    // An uninstalled candidate is not a recovery journal and cannot have changed this DB.
                    if (fullCheck || progress.started ||
                        sourceVersion != DatabaseConfig.currentSchemaVersion.toString()) verifyInstalled(source)
                    else databasePhase(DB_VALIDATE) {
                        DatabaseSchemaInventory.validateColumns(source, DatabaseConfig.currentSchemaVersion)
                    }
                    return
                }
                requireSupportedVersion(sourceVersion)
                if (sourceVersion == "55" && !root.exists() &&
                    listOf("", "-wal", "-shm", "-journal").none { File(candidate.path + it).exists() } &&
                    CanonicalV55Upgrade.matches(source)) {
                    progress.run(CHECK_SOURCE) { requireSpace() }
                    progress.run(MIGRATE) { CanonicalV55Upgrade.apply(source, ::verifyInstalled) }
                    return
                }
                // Known releases can upgrade in place. This can still take time, e.g. the v66
                // article provenance backfill. Unknown shapes and forced checks keep the copy path.
                val localVersion = sourceSchema
                if (localVersion != null && !fullCheck && !progress.started && knownLocalUpgrade(source, localVersion)) {
                    progress.run(MIGRATE) { upgradeInPlace(source, localVersion) }
                    return
                }
                progress.run(CHECK_SOURCE) {
                    if (sourceVersion == null) databasePhase(DB_VALIDATE) { DatabaseSchemaInventory.validate(source) }
                    requireSpace()
                    cleanCandidate()
                }
                before = progress.run(SNAPSHOT) { databasePhase(DB_SNAPSHOT) {
                    val settings = SettingRepository(DailySatoriDatabase(source))
                    migratingOpportunities = sourceSchema?.let { it < 55 }
                        ?: OpportunityArchiveMigration.hasLegacyData(settings)
                    val opportunities = if (migratingOpportunities) OpportunityArchiveMigration.read(settings) else null
                    MigrationContentSnapshot.capture(source, opportunities, sourceSchema)
                } }
                progress.run(COPY) { databasePhase(DB_COPY) { export(source, candidate) } }
            }
            val expected = checkNotNull(before)
            open(candidate).useDriver { target ->
                progress.run(MIGRATE) { databasePhase(DB_MIGRATE) { migrate(target) } }
                progress.run(VERIFY_COPY) { verifyInstalled(target) }
                progress.run(COMPARE_COPY) { databasePhase(DB_VALIDATE) {
                    expected.requirePreserved(target, legacy = (sourceSchema ?: 38) < 38,
                        migratedImages = sourceSchema?.let { it < 40 } == true,
                        migratedTags = sourceSchema?.let { it < 41 } == true,
                        migratedReminders = sourceSchema?.let { it < 42 } == true,
                        migratedIdeas = sourceSchema?.let { it < 43 } == true,
                        migratedAssistant = sourceSchema?.let { it < 44 } == true,
                        migratedRetirement = sourceSchema?.let { it < 45 } == true,
                        migratedOpportunities = migratingOpportunities,
                        migratedNewsSources = sourceSchema?.let { it < 59 } == true)
                } }
            }
            progress.run(COMPARE_SOURCE) {
                open(database).useDriver { source ->
                    check(version(source) == sourceVersion) { "升级期间原数据库版本发生变化" }
                    databasePhase(DB_VALIDATE) { expected.requirePreserved(source) }
                }
            }
            progress.run(STAGE_INSTALL) { transaction().stage(candidate, keyFile.readBytes()) }
            transaction().applyPending(progress)
        } finally {
            // Missing source can mean this is the only recoverable copy: do not erase it.
            if (before != null && database.isFile) cleanCandidate()
        }
    }

    /** Only shapes the installed releases are known to produce qualify; anything else keeps the copy path. */
    private fun knownLocalUpgrade(driver: SqlDriver, sourceSchema: Long): Boolean =
        DatabaseConfig.currentSchemaVersion in NEWS_ONLY_TARGETS && sourceSchema in NEWS_ONLY_SOURCES && runCatching {
            check(DatabaseSchemaInventory.missingObjects(driver, sourceSchema).isEmpty())
            DatabaseSchemaInventory.validateColumns(driver, sourceSchema)
            // Existing objects do not prove the writes stay local: a trigger on a write target can
            // rewrite unrelated rows. Released schemas define none there, so refuse and fall back.
            check(!DatabaseSchemaInventory.hasTriggersOn(driver, IN_PLACE_WRITE_TABLES))
        }.isSuccess

    /**
     * No whole-database snapshot, export or digest: the affected table is hashed before and verified
     * inside the migration transaction, so a failed check rolls data and schema version back together.
     */
    private fun upgradeInPlace(driver: SqlDriver, sourceSchema: Long) {
        val expected = MigrationContentSnapshot.captureNewsForUpgrade(driver, sourceSchema)
        // Scoped: only these tables keep row-level relation and data checks; unrelated business rows
        // are not scanned on a routine update. The captured digest proves the rewritten rows keep
        // their identity, so no child row outside the scope can be orphaned.
        databasePhase(DB_MIGRATE) {
            migrateInPlace(driver, NEWS_TABLES) { target ->
                MigrationContentSnapshot.requireNewsUpgraded(target, expected)
            }
        }
        check(version(driver) == DatabaseConfig.currentSchemaVersion.toString()) { "数据库升级未完成" }
    }

    private fun verifyInstalled(driver: SqlDriver) = databasePhase(DB_VALIDATE) {
        checkDatabase(driver)
        DatabaseSchemaInventory.validate(driver)
        check(version(driver) == DatabaseConfig.currentSchemaVersion.toString()) { "数据库升级未完成" }
    }

    private fun version(driver: SqlDriver): String? =
        SettingRepository(DailySatoriDatabase(driver)).get(SettingKeys.schemaVersion)

    private fun requireSupportedVersion(value: String?) {
        check(value == null || value.toLongOrNull()?.let { it in 0..DatabaseConfig.currentSchemaVersion } == true) {
            "数据库版本无效或较新，原有数据已保留"
        }
    }

    private fun requireSpace() {
        val size = database.length() + File(database.path + "-wal").length()
        check(size <= (Long.MAX_VALUE - SPACE_RESERVE) / 3 && availableBytes() >= size * 3 + SPACE_RESERVE) {
            "数据库升级空间不足，原有数据已保留"
        }
    }

    private fun cleanCandidate() {
        listOf("", "-wal", "-shm", "-journal").forEach { suffix ->
            val file = File(candidate.path + suffix)
            if (file.exists()) check(file.delete()) { "数据库升级临时文件清理失败" }
        }
    }

    companion object {
        private const val SPACE_RESERVE = 16L * 1024 * 1024
        // V56-V64 rewrote the news transport slots (including the added capability column); V65 adds
        // one article column plus bounded, idempotent backfills. Keep this opt-in per target: a later
        // schema must not inherit the shortcut for migrations that rewrite or discard other tables.
        // V67 adds only empty derived structures and mutation triggers, after all earlier writes.
        // V68 only installs empty, explicitly populated vector tables and delete triggers.
        // V69 adds a nullable RSS staging column; it does not rewrite rows or fire triggers.
        // V70 replaces a view and its FTS triggers. It writes no diary or search rows.
        // V71 adds the attachment transcript origin column; V72 creates the diary local marker table
        // and backfills it without rewriting news rows or existing diary content.
        private val NEWS_ONLY_TARGETS = 70L..72L
        private val NEWS_ONLY_SOURCES = 56L..69L
        /**
         * The only tables V56-V62 touch; their constraints, references and rows are still verified.
         * V61 and V62 add one column each without rewriting any row.
         */
        private val NEWS_TABLES = setOf("remote_news_source", "content_source_link", "external_favorite_source",
            "remote_feed_staged_article")
        /**
         * Tables whose row writes the in-place path depends on: the news subscription and the
         * schema_version setting. V65 clears checkpoints (an UPDATE that cannot fire the DELETE-only
         * history guard). V66 backfills article provenance through columns no FTS trigger watches
         * (they fire on title/ai_title/ai_content only), so it stays a bounded local write.
         * content_source_link is only created, which fires no trigger.
         */
        private val IN_PLACE_WRITE_TABLES = setOf("remote_news_source", "external_favorite_source", "setting")

        fun forContext(context: PlatformContext): DatabaseSchemaUpgrade {
            val factory = DatabaseDriverFactory(context)
            val keys = DatabaseKeyStore(context)
            fun key() = databasePhase(DB_KEY) { keys.readExisting() ?: throw DatabaseSecurityException() }
            return DatabaseSchemaUpgrade(
                File(context.context.noBackupFilesDir, "database-schema-install"),
                context.context.getDatabasePath("daily_satori.db"), File(keys.storagePath()),
                open = { factory.createBackupDriver(it.path, key()) },
                export = { driver, target -> exportEncryptedDatabase(driver, target.path, key()) },
            )
        }
    }
}

/** The copy path and the in-place path run exactly the same migration statements. */
private fun runDatabaseMigration(
    driver: SqlDriver,
    tables: Set<String>? = null,
    afterValidate: (SqlDriver) -> Unit = {},
) = DatabaseMigration(driver, SettingRepository(DailySatoriDatabase(driver))).runMigrations(afterValidate, tables)
