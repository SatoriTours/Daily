package com.dailysatori.service.backup

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.config.SettingKeys
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.service.migration.DatabaseSchemaInventory
import com.dailysatori.service.diary.isLegacyNullImagePath
import com.dailysatori.service.security.SecretFieldProcessor
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.service.externalfavorites.*
import com.dailysatori.service.remotenews.isRemoteFeedHttpUrl

/** Operates only on the backup copy, never on the running app's database. */
internal class BackupDatabaseData(private val driver: SqlDriver) {
    private val vectorTables = listOf("assistant_vector_segment", "assistant_vector_record", "assistant_vector_owner")

    // SQLite may retain high-water marks or ANALYZE samples independently of the source rows.
    private fun derivedState(): List<String> {
        val stats = strings("SELECT name FROM sqlite_master WHERE type='table' AND name COLLATE NOCASE IN ('sqlite_stat1','sqlite_stat4')")
        val names = vectorTables.joinToString { "'$it'" }
        return vectorTables + "sqlite_sequence WHERE name COLLATE NOCASE IN ($names)" +
            stats.map { "$it WHERE tbl COLLATE NOCASE IN ($names)" }
    }

    fun hasVectorState() = derivedState().any { strings("SELECT 1 FROM $it LIMIT 1").isNotEmpty() }

    /** Only on a private, validated copy. Never execute additional application triggers while purging. */
    fun stripVectorState() {
        val triggers = strings("""SELECT sql FROM sqlite_master WHERE type='trigger'
            AND tbl_name COLLATE NOCASE IN ('assistant_vector_segment','assistant_vector_record','assistant_vector_owner')""")
        val expected = DatabaseSchemaInventory.objectStatements(driver).getValue("trigger:assistant_vector_purge")
        fun normalized(sql: String) = sql.trim().trimEnd(';').replace(Regex("\\s+"), " ")
        check(triggers.map(::normalized) == listOf(normalized(expected))) { "向量索引触发器异常" }
        check(strings("PRAGMA secure_delete=ON") == listOf("1"))
        DailySatoriDatabase(driver).dailySatoriQueries.transaction {
            // Delete the segments explicitly: there may be orphaned or incomplete records.
            for (target in derivedState()) driver.execute(null, "DELETE FROM $target", 0)
            check(!hasVectorState()) { "备份仍含本机向量索引" }
        }
    }

    fun checkBackupDatabase() {
        check(strings("PRAGMA quick_check") == listOf("ok")) { "数据库完整性检查失败" }
        check(strings("PRAGMA foreign_key_check").isEmpty()) { "数据库关联完整性检查失败" }
        val tables = schemaColumns().keys
        check(tables.containsAll(listOf("setting", "diary", "article", "book", "image"))) { "备份不是完整的应用数据库" }
        val version = SettingRepository(DailySatoriDatabase(driver)).get(SettingKeys.schemaVersion)
        check(version == null || version.toLongOrNull()?.let { it in 0..DatabaseConfig.currentSchemaVersion } == true) {
            "备份数据库版本无效或较新"
        }
    }

    fun hasTransferContent(): Boolean {
        val tables = listOf("article", "diary", "book", "book_viewpoint", "bookkeeping_entry", "phone_message",
            "reminder", "idea_topic", "memory_entry", "chat_conversation", "assistant_turn", "remote_news_source",
            "external_favorite_source", "mcp_server", "ai_config", "weekly_summary", "unified_news_source",
            "reminder_profile", "reminder_ai_batch", "sms_reminder_source", "tag", "unified_news_summary",
            "skill_config WHERE builtin=0 OR api_token<>''", "diary_tag_definition", "reminder_ai_draft",
            """setting WHERE key NOT IN ('schema_version','web_server_token','device_id','is_first_launch',
                'ai_model_catalog_cache','phone_assistant.notification_sessions') AND value<>''""")
        return tables.any { strings("SELECT 1 FROM $it LIMIT 1").isNotEmpty() }
    }

    fun transferCopy(cipher: SecretValueCipher, receiving: Boolean, normalizeCover: (String) -> String = { it }) {
        DatabaseSchemaInventory.validate(driver)
        val settings = SettingRepository(DailySatoriDatabase(driver))
        check(settings.get(SettingKeys.schemaVersion) == DatabaseConfig.currentSchemaVersion.toString())
        val excluded = listOf(SettingKeys.backupDir, SettingKeys.backupPassword, SettingKeys.lastBackupTime,
            SettingKeys.deviceId, SettingKeys.webServerPassword, "web_server_token", SettingKeys.aiModelCatalogCache,
            "phone_assistant.notification_sessions", "phone_assistant.sms", "phone_assistant.notification",
            "sms_reminder.enabled", "sms_reminder.cloud_allowed", "bookkeeping.enabled")
        val hidden = excluded.joinToString { "'$it'" }
        if (receiving) {
            check(strings("SELECT 1 FROM session LIMIT 1").isEmpty())
            check(strings("SELECT 1 FROM setting WHERE key IN ($hidden) LIMIT 1").isEmpty())
            check(strings("SELECT 1 FROM x_timeline_credential LIMIT 1").isEmpty())
            check(!hasVectorState())
        } else {
            driver.execute(null, "DELETE FROM session", 0)
            driver.execute(null, "DELETE FROM setting WHERE key IN ($hidden)", 0)
            driver.execute(null, "DELETE FROM x_timeline_credential", 0)
            normalizeTransferCovers(normalizeCover)
        }
        // Current values live inside SQLCipher. A leftover legacy envelope must be
        // readable here, never silently cleared on the receiving device.
        SecretFieldProcessor(driver, cipher).decryptLegacyFields()
        transferFavorites(receiving)
    }

    private fun normalizeTransferCovers(normalize: (String) -> String) {
        val edits = pathRows(listOf(BackupAttachmentSource.ARTICLE_COVER)).mapNotNull { row ->
            val updated = normalize(row.value)
            if (updated != row.value) row.id to updated else null
        }
        if (edits.isEmpty()) return
        DailySatoriDatabase(driver).transaction {
            for ((id, path) in edits) driver.execute(null, "UPDATE article SET cover_image=? WHERE id=?", 2) {
                bindString(0, path); bindLong(1, id)
            }
        }
    }

    private fun transferFavorites(receiving: Boolean) {
        val q = DailySatoriDatabase(driver).dailySatoriQueries
        // Include removed rows too: selectExternalFavoriteSources omits them.
        for (id in strings("SELECT id FROM external_favorite_source")) {
            val source = q.selectExternalFavoriteSourceById(id.toLong()).executeAsOne()
            val rss = when (source.provider) {
                ExternalFavoriteProvider.X.id -> xFavoritesRssSubscription(source.auth_json)?.takeIf { isRemoteFeedHttpUrl(it.url) }?.let {
                    xFavoritesRssAuthJson("", it.url, it.token)
                }
                ExternalFavoriteProvider.GITHUB.id -> gitHubStarsRssSubscription(source.auth_json)?.takeIf { isRemoteFeedHttpUrl(it.url) }?.let {
                    gitHubStarsRssAuthJson("", it.url, it.token)
                }
                else -> null
            }.orEmpty()
            val usable = ((source.usesXRssTransport() || source.usesGitHubRssTransport()) && rss.isNotEmpty()) ||
                (source.usesGitHubPublicTransport() && githubPublicLogin(source.config_json) != null)
            val enabled = if (usable) source.enabled else 0L
            if (receiving) {
                check(source.auth_json == rss && source.enabled == enabled && enabled in 0L..1L)
            } else {
                driver.execute(null, "UPDATE external_favorite_source SET auth_json=?,enabled=? WHERE id=?", 3) {
                    bindString(0, rss); bindLong(1, enabled); bindLong(2, source.id)
                }
            }
        }
    }

    fun pauseTransferredTasks() {
        SettingRepository(DailySatoriDatabase(driver)).upsert("transfer.background_hold", "true")
        driver.execute(null, """UPDATE reminder_ai_batch SET status='PARSE_FAILED',error_summary='换机后请手动重试'
            WHERE status IN ('PARSING','RUNNING')""", 0)
        driver.execute(null, """UPDATE article SET status='error' WHERE status IN
            ('pending','webContentFetched','aiProcessing','retrying')""", 0)
        driver.execute(null, """UPDATE async_task SET status='failed',lease_owner=NULL,lease_until_ms=NULL,
            run_after_ms=NULL,checkpoint_json='',last_error_code='restore_requires_resume',
            last_error_message='换机后请核对并手动继续'
            WHERE status IN ('queued','running','retrying')""", 0)
    }

    fun schemaColumns(): Map<String, Set<String>> =
        strings("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> 'android_metadata'")
            .associateWith { table -> strings("SELECT name FROM pragma_table_info('${table.replace("'", "''")}')").toSet() }

    fun verifiedSummary(expectedSchema: Map<String, Set<String>>): Map<String, Long> {
        val actual = schemaColumns()
        expectedSchema.forEach { (table, columns) ->
            val found = actual[table] ?: throw BackupValidationException("Missing required table: $table")
            val missing = columns - found
            if (missing.isNotEmpty()) throw BackupValidationException("Missing required columns: $table.${missing.sorted().joinToString(",")}")
        }
        checkBackupDatabase()
        check(!hasVectorState()) { "备份仍含本机向量索引" }
        // Validate structure from metadata and read only aggregate counts used by the summary.
        val summaryTables = transferTables + setOf("setting", "opportunity_item")
        return counts(expectedSchema.keys.intersect(summaryTables))
    }

    fun transferCounts() = counts(transferTables)

    private fun counts(tables: Set<String>) = tables.associateWith { table ->
        driver.executeQuery(null, "SELECT COUNT(*) FROM \"$table\"", { cursor ->
            check(cursor.next().value)
            QueryResult.Value(checkNotNull(cursor.getLong(0)))
        }, 0).value
    }

    fun prepareSecrets(cipher: SecretValueCipher, legacyFields: Boolean = true) {
        val settings = SettingRepository(DailySatoriDatabase(driver))
        val version = settings.get(SettingKeys.schemaVersion)?.toLongOrNull() ?: 0
        check(version <= DatabaseConfig.currentSchemaVersion) { "备份版本较新，请先升级应用" }
        if (legacyFields) SecretFieldProcessor(driver, cipher).decryptLegacyFields()
        DatabaseMigration(driver, settings).runMigrations()
    }

    fun userFiles(appDataDir: String): List<String> = attachmentReferences(appDataDir).map { it.relativePath }.distinct()

    fun attachmentReferences(appDataDir: String, forTransfer: Boolean = false): List<BackupAttachmentReference> {
        check(strings("PRAGMA quick_check") == listOf("ok")) { "数据库完整性检查失败" }
        check(strings("PRAGMA foreign_key_check").isEmpty()) { "数据库关联完整性检查失败" }
        if ("error_message" in strings("SELECT name FROM pragma_table_info('diary_attachment')")) {
            val recording = strings("SELECT 1 FROM diary_attachment WHERE error_message = 'recording_active' LIMIT 1").isNotEmpty()
            if (recording && forTransfer) throw TransferConflictException()
            check(!recording) {
                "正在录音，请结束录音后再备份或恢复"
            }
        }
        return pathRows().flatMap { row ->
            row.paths(forTransfer).mapNotNull { path ->
                val relative = if (forTransfer) transferPath(path, appDataDir, row.source, row.isImage) else portablePath(path, appDataDir)
                relative?.let {
                    BackupAttachmentReference(row.source, row.id, row.recordId, path, it, row.isImage)
                }
            }
        }
    }

    fun prepareRestore(appDataDir: String, backupDirectory: String, forTransfer: Boolean = false) {
        val rows = pathRows()
        // Relocate references without requiring every historical attachment to exist in the archive.
        rows.forEach { row ->
            val paths = row.paths().map { path ->
                val relative = if (forTransfer) transferPath(path, appDataDir, row.source, row.isImage) else portablePath(path, appDataDir)
                if (relative == null) path else {
                    if (row.table == "diary_attachment") "$appDataDir/$relative" else relative
                }
            }
            val updated = if (row.table == "diary") paths.joinToString(",") else paths.singleOrNull().orEmpty()
            driver.execute(null, "UPDATE ${row.table} SET ${row.column} = ? WHERE rowid = ?", 2) {
                bindString(0, updated)
                bindLong(1, row.id)
            }
        }
        SettingRepository(DailySatoriDatabase(driver)).upsert(SettingKeys.backupDir, backupDirectory)
        holdRestoredAssistantWork()
    }

    private fun holdRestoredAssistantWork() {
        SettingRepository(DailySatoriDatabase(driver)).upsert("assistant.history.restore_hold", "true")
        driver.execute(null, "UPDATE async_task SET checkpoint_json=\'\' WHERE type=\'assistant_turn\'", 0)
        // Only the staged restore copy is changed. Normal app restart keeps automatic recovery.
        driver.execute(null, """UPDATE assistant_turn SET requires_resume=1 WHERE id IN (
            SELECT a.turn_id FROM assistant_action a JOIN async_task t ON t.id=a.task_id
            WHERE t.status IN ('queued','running','retrying')
        )""".trimIndent(), 0)
        driver.execute(null, """UPDATE async_task SET status='failed',lease_owner=NULL,lease_until_ms=NULL,
            last_error_code='restore_requires_resume',last_error_message='备份中的助手动作等待明确继续'
            WHERE status IN ('queued','running','retrying') AND id IN (SELECT task_id FROM assistant_action)
        """.trimIndent(), 0)
        driver.execute(null, """UPDATE assistant_turn SET requires_resume = 1
            WHERE response_message_id IS NULL AND task_id IN (
                SELECT id FROM async_task WHERE type = 'assistant_turn'
                AND status IN ('queued', 'running', 'retrying')
            )""".trimIndent(), 0)
        driver.execute(null, """UPDATE async_task SET status = 'failed',
            lease_owner = NULL, lease_until_ms = NULL, run_after_ms = NULL,
            last_error_code = 'restore_requires_resume',
            last_error_message = '备份已恢复，请核对后手动继续助手任务'
            WHERE type = 'assistant_turn'
            AND id IN (SELECT task_id FROM assistant_turn WHERE requires_resume = 1)""".trimIndent(), 0)
        driver.execute(null, """UPDATE async_task SET status='failed',lease_owner=NULL,lease_until_ms=NULL,run_after_ms=NULL,
            last_error_code='restore_requires_resume',last_error_message='备份中的记忆索引等待明确继续'
            WHERE type IN ('assistant_index','assistant_summary','assistant_history_backfill') AND status IN ('queued','running','retrying')""".trimIndent(),0)
    }

    private fun pathRows(sources: List<BackupAttachmentSource> = BackupAttachmentSource.entries): List<PathRow> = sources.flatMap { source ->
        val table = source.table
        val column = source.column
        // The retained legacy field is not an active file association after schema 40.
        if (source == BackupAttachmentSource.DIARY_IMAGE && (SettingRepository(DailySatoriDatabase(driver)).get(SettingKeys.schemaVersion)?.toLongOrNull() ?: 0) >= 40) return@flatMap emptyList()
        val columns = strings("SELECT name FROM pragma_table_info('$table')")
        if (column !in columns) emptyList() else {
            val owner = source.ownerColumn?.takeIf { it in columns } ?: "rowid"
            val kind = if (source == BackupAttachmentSource.DIARY_ATTACHMENT && "kind" in columns) "kind" else "NULL"
            driver.executeQuery(null, "SELECT rowid, $column, $owner, $kind FROM $table WHERE $column IS NOT NULL AND $column <> ''", { cursor ->
                val result = mutableListOf<PathRow>()
                while (cursor.next().value) result += PathRow(source, cursor.getLong(0)!!, cursor.getString(1)!!,
                    cursor.getLong(2), source != BackupAttachmentSource.DIARY_ATTACHMENT || cursor.getString(3) == "image")
                QueryResult.Value(result)
            }, 0).value
        }
    }

    private fun strings(sql: String): List<String> = driver.executeQuery(null, sql, { cursor ->
        val values = mutableListOf<String>()
        while (cursor.next().value) values += cursor.getString(0).orEmpty()
        QueryResult.Value(values)
    }, 0).value

    private data class PathRow(val source: BackupAttachmentSource, val id: Long, val value: String,
        val recordId: Long?, val isImage: Boolean) {
        val table: String get() = source.table
        val column: String get() = source.column
        fun paths(forTransfer: Boolean = false): List<String> {
            val paths = if (table == "diary") value.split(',').map(String::trim).filter(String::isNotEmpty) else listOf(value)
            // Old JSON imports turned absent images into these literal values. They are not files.
            return if (forTransfer) paths else paths.filterNot { table != "diary_attachment" && isLegacyNullImagePath(it) }
        }
    }
}

// The legacy article web view looked up bare cover names under images/. Never use a basename
// extracted from an arbitrary absolute path, and never add a media directory to the archive.
private val legacyCoverName = Regex("""(?:[A-Za-z0-9_-]+\.(?i:jpe?g|png|webp|gif)|[0-9]{8}_[0-9]{6}-[0-9]+)""")
internal fun legacyCoverPath(path: String): String? = path.takeIf(legacyCoverName::matches)?.let { "images/$it" }

private val legacyMediaRoot = Regex("""/data/(?:user/[0-9]+|data)/[A-Za-z0-9_.]+/(?:files/DailySatori|app_flutter)/""")

internal fun transferPath(path: String, appDataDir: String, source: BackupAttachmentSource, isImage: Boolean): String? =
    transferStep(TransferExportStage.ATTACHMENTS) {
        if (isImage && (path.isBlank() || path.startsWith("http://") || path.startsWith("https://"))) return@transferStep null
        require(path.none { it == '\\' || it == ':' || it.isISOControl() })
        require(path.removePrefix("/").split('/').none { it.isBlank() || it == "." || it == ".." })
        val relative = when {
            path.startsWith("$appDataDir/") -> path.removePrefix("$appDataDir/")
            path.startsWith('/') -> legacyMediaRoot.find(path)?.takeIf { it.range.first == 0 }
                ?.let { path.substring(it.range.last + 1) } ?: error("Unknown media root")
            source == BackupAttachmentSource.ARTICLE_COVER -> legacyCoverPath(path) ?: path
            else -> path
        }
        if (isImage && source != BackupAttachmentSource.DIARY_ATTACHMENT && isLegacyNullImagePath(relative)) return@transferStep null
        require(isTransferMedia(relative))
        relative
    }

internal fun portablePath(path: String, appDataDir: String): String? {
    if (path.isBlank() || path.startsWith("http://") || path.startsWith("https://")) return null
    val relative = when {
        path.startsWith("$appDataDir/") -> path.removePrefix("$appDataDir/")
        path.startsWith('/') && "/DailySatori/" in path -> path.substringAfter("/DailySatori/")
        path.startsWith('/') && "/app_flutter/" in path -> path.substringAfter("/app_flutter/")
        else -> path
    }
    require(isBackupUserFile(relative)) { "附件路径不属于应用数据，无法完整迁移" }
    return relative
}
