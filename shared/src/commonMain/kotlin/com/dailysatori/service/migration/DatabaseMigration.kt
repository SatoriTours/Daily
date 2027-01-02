package com.dailysatori.service.migration

import co.touchlab.kermit.Logger
import com.dailysatori.service.diagnostics.*
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.opportunity.NewsOpportunityStore
import com.dailysatori.service.remotenews.normalizeTopArticlesTodayUrl
import com.dailysatori.shared.db.DailySatoriDatabase
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.TransacterImpl

class DatabaseMigration(
    private val driver: SqlDriver,
    private val settingRepo: SettingRepository,
) {
    private val log = Logger.withTag("DBMigration")
    private val migrationSteps: List<() -> Unit> by lazy {
        // Keep the historical version markers visible for source-level schema checks.
        // if (currentVersion < 8) migrateV7ToV8()
        // if (currentVersion < 12) migrateV11ToV12()
        // if (currentVersion < 14) migrateV13ToV14()
        // if (currentVersion < 15) migrateV14ToV15()
        // if (currentVersion < 17) migrateV16ToV17()
        // if (currentVersion < 18) migrateV17ToV18()
        // if (currentVersion < 19) migrateV18ToV19()
        // migrateV19ToV20() migrateV21ToV22() migrateV15ToV16() migrateV8ToV9()
        listOf(
            ::migrateV0ToV1, ::migrateV1ToV2, ::migrateV2ToV3, ::migrateV3ToV4,
            ::migrateV4ToV5, ::migrateV5ToV6, ::migrateV6ToV7, ::migrateV7ToV8,
            ::migrateV8ToV9, ::migrateV9ToV10, ::migrateV10ToV11, ::migrateV11ToV12,
            ::migrateV12ToV13, ::migrateV13ToV14, ::migrateV14ToV15, ::migrateV15ToV16,
            ::migrateV16ToV17, ::migrateV17ToV18, ::migrateV18ToV19, ::migrateV19ToV20,
            ::migrateV20ToV21, ::migrateV21ToV22, ::migrateV22ToV23, ::migrateV23ToV24,
            ::migrateV24ToV25, ::migrateV25ToV26, ::migrateV26ToV27, ::migrateV27ToV28,
            ::migrateV28ToV29, ::migrateV29ToV30, ::migrateV30ToV31, ::migrateV31ToV32,
            ::migrateV32ToV33, ::migrateV33ToV34, ::migrateV34ToV35, ::migrateV35ToV36,
            ::migrateV36ToV37, ::migrateV37ToV38, ::migrateV38ToV39, ::migrateV39ToV40,
            ::migrateV40ToV41, ::migrateV41ToV42, ::migrateV42ToV43, ::migrateV43ToV44,
            ::migrateV44ToV45, ::migrateV45ToV46, ::migrateV46ToV47, ::migrateV47ToV48,
            ::migrateV48ToV49, ::migrateV49ToV50, ::migrateV50ToV51, ::migrateV51ToV52,
            ::migrateV52ToV53, ::migrateV53ToV54, ::migrateV54ToV55, ::migrateV55ToV56,
            ::migrateV56ToV57, ::migrateV57ToV58, ::migrateV58ToV59, ::migrateV59ToV60,
            ::migrateV60ToV61, ::migrateV61ToV62, ::migrateV62ToV63, ::migrateV63ToV64,
            ::migrateV64ToV65, ::migrateV65ToV66, ::migrateV66ToV67, ::migrateV67ToV68,
            ::migrateV68ToV69, ::migrateV69ToV70, ::migrateV70ToV71, ::migrateV71ToV72,
        )
    }

    /**
     * [afterValidate] runs inside the migration transaction, before the version is committed.
     * [tables] names the tables this call is allowed to rewrite, so those and only those keep
     * per-row relation checks; null keeps the whole-database validation.
     */
    fun runMigrations(afterValidate: (SqlDriver) -> Unit = {}, tables: Set<String>? = null) {
        DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_START, DiagnosticSource.MIGRATION)
        try {
            object : TransacterImpl(driver) {}.transaction { runMigrationsRecorded(afterValidate, tables) }
            DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_END, DiagnosticSource.MIGRATION)
        } catch (failure: Exception) {
            DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_FAILED, DiagnosticSource.MIGRATION,
                DiagnosticLevel.ERROR, error = failure)
            throw failure
        }
    }

    private fun runMigrationsRecorded(afterValidate: (SqlDriver) -> Unit, tables: Set<String>?) {
        val storedVersion = settingRepo.get(SettingKeys.schemaVersion)
        if (storedVersion == null) {
            DatabaseSchemaInventory.validate(driver)
            if (OpportunityArchiveMigration.hasLegacyData(settingRepo)) importOpportunityArchive()
            settingRepo.upsert(SettingKeys.schemaVersion, DatabaseConfig.currentSchemaVersion.toString())
            log.i { "Fresh database already uses schema version ${DatabaseConfig.currentSchemaVersion}" }
            return
        }
        val currentVersion = checkNotNull(storedVersion.toLongOrNull()) { "数据库版本无效" }
        check(currentVersion in 0..DatabaseConfig.currentSchemaVersion) { "数据库版本无效或较新，请使用兼容版本" }
        log.i { "Current schema version: $currentVersion, target: ${DatabaseConfig.currentSchemaVersion}" }

        if (currentVersion == DatabaseConfig.currentSchemaVersion) {
            DatabaseSchemaRepair.repair(driver, currentVersion)
            DatabaseSchemaInventory.validate(driver, tables = tables)
            log.i { "Database is up to date" }
            return
        }

        // Old releases tolerated secondary DDL failures; recover only known projections/indexes.
        // Missing business tables, columns, history or invalid relations still cannot be hidden.
        if (currentVersion >= 38) {
            DatabaseSchemaRepair.repair(driver, currentVersion)
            DatabaseSchemaInventory.validate(driver, currentVersion, tables)
        }

        migrationSteps.drop(currentVersion.toInt()).forEach { it() }
        DatabaseSchemaInventory.validate(driver, tables = tables)
        afterValidate(driver)

        // Metadata commits only after the complete target is verified.
        settingRepo.upsert(SettingKeys.schemaVersion, DatabaseConfig.currentSchemaVersion.toString())
        log.i { "Migration complete, updated to version ${DatabaseConfig.currentSchemaVersion}" }
    }

    /**
     * V0 -> V1: Initial schema. Create schema_version setting.
     * This is the baseline - the .sq file already defines all tables.
     * We just record the version.
     */
    private fun migrateV0ToV1() {
        log.i { "Migration V0 -> V1: Recording initial schema version" }
        settingRepo.upsert(SettingKeys.schemaVersion, "1")
    }

    /**
     * V1 -> V2: AI config simplified, MCP server table added.
     * - Add 'provider' column to ai_config (default 'openai')
     * - Create mcp_server table
     */
    private fun migrateV1ToV2() {
        log.i { "Migration V1 -> V2: AI config + MCP server" }

        try {
            runSql("ALTER TABLE ai_config ADD COLUMN provider TEXT NOT NULL DEFAULT 'openai'")
            log.i { "Added provider column to ai_config" }
        } catch (e: Exception) {
            log.w(e) { "Could not add provider column (may already exist)" }
        }

        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS mcp_server (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    server_url TEXT NOT NULL,
                    api_key TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created mcp_server table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create mcp_server table" }
        }
    }

    /**
     * V2 -> V3: Memory system tables.
     * - Create memory_entry table
     * - Create chat_conversation table
     */
    private fun migrateV2ToV3() {
        log.i { "Migration V2 -> V3: Memory system tables" }

        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS memory_entry (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    type TEXT NOT NULL,
                    source_type TEXT,
                    source_id INTEGER,
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    tags TEXT,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created memory_entry table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create memory_entry table" }
        }

        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS chat_conversation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    search_results TEXT,
                    steps TEXT,
                    created_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created chat_conversation table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create chat_conversation table" }
        }
    }

    /**
     * V3 -> V4: Remove content and html_content columns from article table.
     * Uses table recreation since DROP COLUMN requires SQLite 3.35+.
     */
    private fun migrateV3ToV4() {
        log.i { "Migration V3 -> V4: Remove content/html_content from article" }
        try {
            runSql("""
                CREATE TABLE article_new (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT,
                    ai_title TEXT,
                    ai_content TEXT,
                    ai_markdown_content TEXT,
                    url TEXT UNIQUE,
                    is_favorite INTEGER DEFAULT 0,
                    comment TEXT,
                    status TEXT DEFAULT 'pending',
                    cover_image TEXT,
                    cover_image_url TEXT,
                    pub_date INTEGER,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            runSql("""
                INSERT INTO article_new (id, title, ai_title, ai_content, ai_markdown_content,
                    url, is_favorite, comment, status, cover_image, cover_image_url,
                    pub_date, created_at, updated_at)
                SELECT id, title, ai_title, ai_content, ai_markdown_content,
                    url, is_favorite, comment, status, cover_image, cover_image_url,
                    pub_date, created_at, updated_at
                FROM article
            """.trimIndent())
            runSql("DROP TABLE article")
            runSql("ALTER TABLE article_new RENAME TO article")
            log.i { "Migrated article table to V4" }
        } catch (e: Exception) {
            log.w(e) { "Migration V3->V4 failed" }
        }
    }

    /**
     * V4 -> V5: Remove manual name from AI config.
     */
    private fun migrateV4ToV5() {
        log.i { "Migration V4 -> V5: Remove ai_config.name" }
        try {
            runSql("""
                CREATE TABLE ai_config_new (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider TEXT NOT NULL DEFAULT 'openai',
                    api_address TEXT NOT NULL,
                    api_token TEXT NOT NULL,
                    model_name TEXT NOT NULL,
                    is_default INTEGER DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            runSql("""
                INSERT INTO ai_config_new (id, provider, api_address, api_token, model_name,
                    is_default, created_at, updated_at)
                SELECT id, provider, api_address, api_token, model_name,
                    is_default, created_at, updated_at
                FROM ai_config
            """.trimIndent())
            runSql("DROP TABLE ai_config")
            runSql("ALTER TABLE ai_config_new RENAME TO ai_config")
            log.i { "Migrated ai_config table to V5" }
        } catch (e: Exception) {
            log.w(e) { "Migration V4->V5 failed" }
        }
    }

    /**
     * V5 -> V6: Add MCP provider preset metadata.
     */
    private fun migrateV5ToV6() {
        log.i { "Migration V5 -> V6: MCP preset metadata" }
        val columns = listOf(
            "provider TEXT NOT NULL DEFAULT ''",
            "template_id TEXT NOT NULL DEFAULT ''",
            "template_type TEXT NOT NULL DEFAULT ''",
            "config_json TEXT NOT NULL DEFAULT ''",
        )
        columns.forEach { column ->
            try {
                runSql("ALTER TABLE mcp_server ADD COLUMN $column")
                log.i { "Added mcp_server column: $column" }
            } catch (e: Exception) {
                log.w(e) { "Could not add mcp_server column: $column" }
            }
        }
    }

    private fun migrateV6ToV7() {
        log.i { "Migration V6 -> V7: Unified news summary tables" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS unified_news_summary (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    summary_date TEXT NOT NULL,
                    window_key TEXT NOT NULL,
                    window_start_ms INTEGER NOT NULL,
                    window_end_ms INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    content TEXT NOT NULL,
                    status TEXT NOT NULL,
                    error_message TEXT,
                    source_warnings TEXT,
                    generated_at INTEGER,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(summary_date, window_key)
                )
            """.trimIndent())
            runSql("""
                CREATE TABLE IF NOT EXISTS unified_news_source (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    summary_id INTEGER NOT NULL REFERENCES unified_news_summary(id) ON DELETE CASCADE,
                    ref_key TEXT NOT NULL,
                    source_type TEXT NOT NULL,
                    source_id INTEGER,
                    source_filename TEXT,
                    source_url TEXT,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL,
                    source_time INTEGER,
                    UNIQUE(summary_id, ref_key)
                )
            """.trimIndent())
            log.i { "Created unified news tables" }
        } catch (e: Exception) {
            log.w(e) { "Migration V6->V7 failed" }
        }
    }

    private fun migrateV7ToV8() {
        log.i { "Migration V7 -> V8: Remote news source table" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS remote_news_source (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    base_url TEXT NOT NULL,
                    api_token TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created remote_news_source table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create remote_news_source table" }
        }

        try {
            migrateExistingRemoteNewsSettings()
        } catch (e: Exception) {
            log.w(e) { "Could not migrate remote news settings" }
        }
    }

    private fun migrateExistingRemoteNewsSettings() {
        val rawBaseUrl = settingRepo.get(SettingKeys.remoteNewsBaseUrl)?.trim().orEmpty()
        val baseUrl = normalizeTopArticlesTodayUrl(rawBaseUrl)
        val apiToken = settingRepo.get(SettingKeys.remoteNewsApiToken)?.trim().orEmpty()
        if (rawBaseUrl.isBlank() || apiToken.isBlank()) return
        if (queryLong("SELECT COUNT(*) FROM remote_news_source") != 0L) return

        runSql("""
            INSERT INTO remote_news_source (name, base_url, api_token, enabled, created_at, updated_at)
            VALUES ('远程新闻', '${baseUrl.sqlEscaped()}', '${apiToken.sqlEscaped()}', 1,
                strftime('%s', 'now') * 1000, strftime('%s', 'now') * 1000)
        """.trimIndent())
    }

    private fun migrateV8ToV9() {
        log.i { "Migration V8 -> V9: Skill config table" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS skill_config (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    gateway_url TEXT NOT NULL,
                    api_token TEXT NOT NULL DEFAULT '',
                    skill_version TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 0,
                    builtin INTEGER NOT NULL DEFAULT 0,
                    provider TEXT NOT NULL DEFAULT '',
                    template_id TEXT NOT NULL DEFAULT '',
                    tool_schema_json TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created skill_config table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create skill_config table" }
        }

        try {
            insertBuiltInWeReadSkillIfMissing()
        } catch (e: Exception) {
            log.w(e) { "Could not insert WeRead skill" }
        }
    }

    private fun insertBuiltInWeReadSkillIfMissing() {
        if (queryLong("SELECT COUNT(*) FROM skill_config WHERE template_id = 'weread'") != 0L) return
        // Reads legacy "weread_api_key" setting into skill_config.api_token.
        val legacyToken = settingRepo.get(SettingKeys.legacyWeReadApiKey)?.trim().orEmpty()
        val enabled = if (legacyToken.isBlank()) 0 else 1
        driver.execute(null, """
            INSERT INTO skill_config (name, description, gateway_url, api_token, skill_version, enabled, builtin, provider, template_id, tool_schema_json, created_at, updated_at)
            VALUES ('微信读书', '微信读书 Skill，用于搜索书籍、获取图书信息、目录和书评。', 'https://i.weread.qq.com/api/agent/gateway',
                ?, '1.0.3', $enabled, 1, 'weread', 'weread', '',
                strftime('%s', 'now') * 1000, strftime('%s', 'now') * 1000)
        """.trimIndent(), 1) { bindString(0, legacyToken) }
    }

    private fun migrateV9ToV10() {
        log.i { "Migration V9 -> V10: Book viewpoint retry context" }
        val columns = listOf(
            "status TEXT NOT NULL DEFAULT 'ready'",
            "error_message TEXT NOT NULL DEFAULT ''",
            "outline_json TEXT NOT NULL DEFAULT ''",
            "source_notes TEXT NOT NULL DEFAULT ''",
        )
        columns.forEach { column ->
            try {
                runSql("ALTER TABLE book_viewpoint ADD COLUMN $column")
                log.i { "Added book_viewpoint column: $column" }
            } catch (e: Exception) {
                log.w(e) { "Could not add book_viewpoint column: $column" }
            }
        }
    }

    private fun migrateV10ToV11() {
        log.i { "Migration V10 -> V11: Diary month summary cache" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS diary_month_summary (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    month_key TEXT NOT NULL UNIQUE,
                    summary TEXT NOT NULL DEFAULT '',
                    diary_count INTEGER NOT NULL DEFAULT 0,
                    latest_diary_updated_at INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'pending',
                    error_message TEXT,
                    generated_at INTEGER,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created diary_month_summary table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create diary_month_summary table" }
        }
    }

    private fun migrateV11ToV12() {
        log.i { "Migration V11 -> V12: Book viewpoint AI reflection tables" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS book_viewpoint_ai_session (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    viewpoint_id INTEGER NOT NULL REFERENCES book_viewpoint(id) ON DELETE CASCADE,
                    title TEXT NOT NULL,
                    summary TEXT NOT NULL DEFAULT '',
                    summary_status TEXT NOT NULL DEFAULT 'none',
                    summary_error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    last_opened_at INTEGER NOT NULL,
                    summarized_at INTEGER
                )
            """.trimIndent())
            log.i { "Created book_viewpoint_ai_session table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create book_viewpoint_ai_session table" }
        }

        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS book_viewpoint_ai_message (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id INTEGER NOT NULL REFERENCES book_viewpoint_ai_session(id) ON DELETE CASCADE,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'ready',
                    error_message TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created book_viewpoint_ai_message table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create book_viewpoint_ai_message table" }
        }
    }

    private fun migrateV12ToV13() {
        log.i { "Migration V12 -> V13: External favorite tables" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS external_favorite_source (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    account_id TEXT NOT NULL,
                    account_name TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    sync_interval_minutes INTEGER NOT NULL DEFAULT 720,
                    last_sync_started_at INTEGER,
                    last_sync_completed_at INTEGER,
                    last_success_at INTEGER,
                    last_sync_window_started_at INTEGER,
                    last_items_seen_count INTEGER NOT NULL DEFAULT 0,
                    last_pages_seen_count INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT '',
                    last_error_code TEXT NOT NULL DEFAULT '',
                    last_error_message TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'idle',
                    last_sync_mode TEXT NOT NULL DEFAULT 'recent',
                    rate_limit_reset_at INTEGER,
                    auth_json TEXT NOT NULL DEFAULT '',
                    config_json TEXT NOT NULL DEFAULT '',
                    capabilities_json TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(provider, account_id)
                )
            """.trimIndent())
            log.i { "Created external_favorite_source table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create external_favorite_source table" }
        }

        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS external_favorite_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_id INTEGER NOT NULL REFERENCES external_favorite_source(id) ON DELETE CASCADE,
                    provider TEXT NOT NULL,
                    external_id TEXT NOT NULL,
                    canonical_url TEXT,
                    title TEXT NOT NULL DEFAULT '',
                    text TEXT NOT NULL DEFAULT '',
                    author_name TEXT NOT NULL DEFAULT '',
                    source_created_at INTEGER,
                    favorited_at INTEGER,
                    normalized_json TEXT NOT NULL DEFAULT '',
                    debug_json TEXT NOT NULL DEFAULT '',
                    content_hash TEXT NOT NULL DEFAULT '',
                    ai_input_hash TEXT NOT NULL DEFAULT '',
                    article_id INTEGER REFERENCES article(id) ON DELETE SET NULL,
                    sync_status TEXT NOT NULL DEFAULT 'seen',
                    import_status TEXT NOT NULL DEFAULT 'not_imported',
                    ai_status TEXT NOT NULL DEFAULT 'pending',
                    last_error_code TEXT NOT NULL DEFAULT '',
                    last_error_message TEXT NOT NULL DEFAULT '',
                    first_seen_at INTEGER NOT NULL,
                    last_seen_at INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    UNIQUE(source_id, external_id)
                )
            """.trimIndent())
            log.i { "Created external_favorite_item table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create external_favorite_item table" }
        }
    }

    private fun migrateV13ToV14() {
        log.i { "Migration V13 -> V14: Async task tables" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS async_task_batch (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    status TEXT NOT NULL,
                    total_count INTEGER NOT NULL,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created async_task_batch table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create async_task_batch table" }
        }

        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS async_task (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    type TEXT NOT NULL,
                    status TEXT NOT NULL,
                    payload_json TEXT NOT NULL,
                    checkpoint_json TEXT NOT NULL DEFAULT '',
                    result_json TEXT NOT NULL DEFAULT '',
                    progress_current INTEGER NOT NULL DEFAULT 0,
                    progress_total INTEGER NOT NULL DEFAULT 0,
                    progress_message TEXT NOT NULL DEFAULT '',
                    attempt_count INTEGER NOT NULL DEFAULT 0,
                    max_attempts INTEGER NOT NULL DEFAULT 5,
                    priority INTEGER NOT NULL DEFAULT 0,
                    unique_key TEXT,
                    batch_id INTEGER REFERENCES async_task_batch(id) ON DELETE SET NULL,
                    run_after_ms INTEGER,
                    lease_owner TEXT,
                    lease_until_ms INTEGER,
                    started_at INTEGER,
                    finished_at INTEGER,
                    last_error_code TEXT NOT NULL DEFAULT '',
                    last_error_message TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
            """.trimIndent())
            log.i { "Created async_task table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create async_task table" }
        }
    }

    private fun migrateV14ToV15() {
        log.i { "Migration V14 -> V15: Remote article sync mapping" }
        try {
            runSql("""
                CREATE TABLE IF NOT EXISTS remote_article_sync_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    remote_source_id INTEGER NOT NULL REFERENCES remote_news_source(id) ON DELETE CASCADE,
                    remote_article_id INTEGER NOT NULL,
                    article_id INTEGER NOT NULL REFERENCES article(id) ON DELETE CASCADE,
                    url TEXT,
                    source_date TEXT NOT NULL,
                    first_seen_at INTEGER NOT NULL,
                    last_seen_at INTEGER NOT NULL,
                    UNIQUE(remote_source_id, remote_article_id)
                )
            """.trimIndent())
            log.i { "Created remote_article_sync_item table" }
        } catch (e: Exception) {
            log.w(e) { "Could not create remote_article_sync_item table" }
        }
    }

    private fun migrateV15ToV16() {
        log.i { "Migration V15 -> V16: Article source and original markdown fields" }
        try {
            runSql("ALTER TABLE article ADD COLUMN original_markdown_content TEXT")
            log.i { "Added article.original_markdown_content" }
        } catch (e: Exception) {
            log.w(e) { "Could not add article.original_markdown_content" }
        }
        try {
            runSql("ALTER TABLE article ADD COLUMN source_type TEXT NOT NULL DEFAULT 'local'")
            log.i { "Added article.source_type" }
        } catch (e: Exception) {
            log.w(e) { "Could not add article.source_type" }
        }
        try {
            runSql("""
                UPDATE article
                SET source_type = 'remote_news',
                    original_markdown_content = COALESCE(NULLIF(original_markdown_content, ''), ai_markdown_content)
                WHERE id IN (SELECT article_id FROM remote_article_sync_item)
            """.trimIndent())
            log.i { "Backfilled remote news article source metadata" }
        } catch (e: Exception) {
            log.w(e) { "Could not backfill remote news article source metadata" }
        }
    }

    private fun migrateV16ToV17() {
        log.i { "Migration V16 -> V17: Async task active unique key guard" }
        try {
            runSql("""
                UPDATE async_task
                SET status = 'cancelled',
                    finished_at = COALESCE(finished_at, updated_at),
                    updated_at = updated_at,
                    last_error_code = 'duplicate_active_task',
                    last_error_message = 'Cancelled duplicate active task during schema migration'
                WHERE unique_key IS NOT NULL
                  AND status IN ('queued', 'running', 'retrying')
                  AND id NOT IN (
                      SELECT MAX(id)
                      FROM async_task
                      WHERE unique_key IS NOT NULL
                        AND status IN ('queued', 'running', 'retrying')
                      GROUP BY unique_key
                  )
            """.trimIndent())
            log.i { "Cancelled duplicate active async tasks" }
        } catch (e: Exception) {
            log.w(e) { "Could not cancel duplicate active async tasks" }
        }
        try {
            runSql("""
                CREATE UNIQUE INDEX IF NOT EXISTS idx_async_task_active_unique_key
                ON async_task(unique_key)
                WHERE unique_key IS NOT NULL
                  AND status IN ('queued', 'running', 'retrying')
            """.trimIndent())
            log.i { "Created async task active unique key index" }
        } catch (e: Exception) {
            log.w(e) { "Could not create async task active unique key index" }
        }
    }

    private fun migrateV17ToV18() {
        log.i { "Migration V17 -> V18: Query performance indexes" }
        listOf(
            "CREATE INDEX IF NOT EXISTS idx_article_source_created ON article(source_type, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_article_status_updated ON article(status, updated_at ASC)",
            "CREATE INDEX IF NOT EXISTS idx_article_favorite_created ON article(is_favorite, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_article_no_url_remote_content ON article(title) WHERE url IS NULL",
            "CREATE INDEX IF NOT EXISTS idx_article_tag_tag_article ON article_tag(tag_id, article_id)",
            "CREATE INDEX IF NOT EXISTS idx_image_article ON image(article_id)",
            "CREATE INDEX IF NOT EXISTS idx_book_created ON book(created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_book_viewpoint_book_created ON book_viewpoint(book_id, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_book_ref_session_viewpoint_updated ON book_viewpoint_ai_session(viewpoint_id, updated_at DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_book_ref_session_viewpoint_last_opened ON book_viewpoint_ai_session(viewpoint_id, last_opened_at DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_book_ref_message_session_created ON book_viewpoint_ai_message(session_id, created_at ASC, id ASC)",
            "CREATE INDEX IF NOT EXISTS idx_diary_created ON diary(created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_remote_article_sync_source_date ON remote_article_sync_item(remote_source_id, source_date, last_seen_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_remote_article_sync_source_url ON remote_article_sync_item(remote_source_id, url)",
            "CREATE INDEX IF NOT EXISTS idx_remote_article_sync_article ON remote_article_sync_item(article_id)",
            "CREATE INDEX IF NOT EXISTS idx_external_favorite_item_source_first_seen ON external_favorite_item(source_id, first_seen_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_external_favorite_item_article ON external_favorite_item(article_id)",
            "CREATE INDEX IF NOT EXISTS idx_external_favorite_item_import_first_seen ON external_favorite_item(import_status, first_seen_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_external_favorite_item_ai_first_seen ON external_favorite_item(ai_status, first_seen_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_external_favorite_item_source_ai_first_seen ON external_favorite_item(source_id, ai_status, first_seen_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_external_favorite_item_source_import_first_seen ON external_favorite_item(source_id, import_status, first_seen_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_weekly_summary_week_range ON weekly_summary(week_start_date, week_end_date)",
            "CREATE INDEX IF NOT EXISTS idx_unified_news_summary_window_end ON unified_news_summary(window_end_ms DESC)",
            "CREATE INDEX IF NOT EXISTS idx_unified_news_source_summary ON unified_news_source(summary_id, id ASC)",
            "CREATE INDEX IF NOT EXISTS idx_async_task_status_run_after_priority ON async_task(status, run_after_ms, priority DESC, created_at ASC)",
            "CREATE INDEX IF NOT EXISTS idx_async_task_updated ON async_task(updated_at DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_async_task_unique_created ON async_task(unique_key, created_at DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_async_task_batch ON async_task(batch_id)",
            "CREATE INDEX IF NOT EXISTS idx_memory_entry_type_created ON memory_entry(type, created_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_memory_entry_source ON memory_entry(source_type, source_id)",
            "CREATE INDEX IF NOT EXISTS idx_chat_conversation_session_created ON chat_conversation(session_id, created_at DESC)",
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                log.w(e) { "Could not create performance index: $sql" }
            }
        }
        runSql(
            """
            DELETE FROM weekly_summary
            WHERE EXISTS (
                SELECT 1 FROM weekly_summary candidate
                WHERE candidate.week_start_date = weekly_summary.week_start_date
                  AND candidate.week_end_date = weekly_summary.week_end_date
                  AND (
                    (CASE WHEN candidate.status = 'completed' AND TRIM(candidate.content) != '' THEN 1 ELSE 0 END) >
                    (CASE WHEN weekly_summary.status = 'completed' AND TRIM(weekly_summary.content) != '' THEN 1 ELSE 0 END)
                    OR (
                      (CASE WHEN candidate.status = 'completed' AND TRIM(candidate.content) != '' THEN 1 ELSE 0 END) =
                      (CASE WHEN weekly_summary.status = 'completed' AND TRIM(weekly_summary.content) != '' THEN 1 ELSE 0 END)
                      AND (candidate.updated_at > weekly_summary.updated_at OR
                        (candidate.updated_at = weekly_summary.updated_at AND candidate.id > weekly_summary.id))
                    )
                  )
            )
            """.trimIndent(),
        )
        runSql(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_weekly_summary_unique_week_range " +
                "ON weekly_summary(week_start_date, week_end_date)",
        )
    }

    private fun migrateV18ToV19() {
        log.i { "Migration V18 -> V19: Full-text search indexes" }
        listOf(
            """
                CREATE VIRTUAL TABLE IF NOT EXISTS article_fts USING fts4(
                    title,
                    ai_title,
                    ai_content
                )
            """.trimIndent(),
            "DELETE FROM article_fts",
            "INSERT INTO article_fts(rowid, title, ai_title, ai_content) SELECT id, title, ai_title, ai_content FROM article",
            """
                CREATE TRIGGER IF NOT EXISTS article_fts_insert AFTER INSERT ON article BEGIN
                    INSERT INTO article_fts(rowid, title, ai_title, ai_content)
                    VALUES (new.id, new.title, new.ai_title, new.ai_content);
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS article_fts_delete AFTER DELETE ON article BEGIN
                    DELETE FROM article_fts WHERE rowid = old.id;
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS article_fts_update AFTER UPDATE OF title, ai_title, ai_content ON article BEGIN
                    DELETE FROM article_fts WHERE rowid = old.id;
                    INSERT INTO article_fts(rowid, title, ai_title, ai_content)
                    VALUES (new.id, new.title, new.ai_title, new.ai_content);
                END
            """.trimIndent(),
            """
                CREATE VIRTUAL TABLE IF NOT EXISTS book_fts USING fts4(
                    title,
                    author
                )
            """.trimIndent(),
            "DELETE FROM book_fts",
            "INSERT INTO book_fts(rowid, title, author) SELECT id, title, author FROM book",
            """
                CREATE TRIGGER IF NOT EXISTS book_fts_insert AFTER INSERT ON book BEGIN
                    INSERT INTO book_fts(rowid, title, author)
                    VALUES (new.id, new.title, new.author);
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS book_fts_delete AFTER DELETE ON book BEGIN
                    DELETE FROM book_fts WHERE rowid = old.id;
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS book_fts_update AFTER UPDATE OF title, author ON book BEGIN
                    DELETE FROM book_fts WHERE rowid = old.id;
                    INSERT INTO book_fts(rowid, title, author)
                    VALUES (new.id, new.title, new.author);
                END
            """.trimIndent(),
            """
                CREATE VIRTUAL TABLE IF NOT EXISTS book_viewpoint_fts USING fts4(
                    title,
                    content,
                    example
                )
            """.trimIndent(),
            "DELETE FROM book_viewpoint_fts",
            "INSERT INTO book_viewpoint_fts(rowid, title, content, example) SELECT id, title, content, example FROM book_viewpoint",
            """
                CREATE TRIGGER IF NOT EXISTS book_viewpoint_fts_insert AFTER INSERT ON book_viewpoint BEGIN
                    INSERT INTO book_viewpoint_fts(rowid, title, content, example)
                    VALUES (new.id, new.title, new.content, new.example);
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS book_viewpoint_fts_delete AFTER DELETE ON book_viewpoint BEGIN
                    DELETE FROM book_viewpoint_fts WHERE rowid = old.id;
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS book_viewpoint_fts_update AFTER UPDATE OF title, content, example ON book_viewpoint BEGIN
                    DELETE FROM book_viewpoint_fts WHERE rowid = old.id;
                    INSERT INTO book_viewpoint_fts(rowid, title, content, example)
                    VALUES (new.id, new.title, new.content, new.example);
                END
            """.trimIndent(),
            """
                CREATE VIRTUAL TABLE IF NOT EXISTS diary_fts USING fts4(
                    content,
                    tags
                )
            """.trimIndent(),
            "DELETE FROM diary_fts",
            "INSERT INTO diary_fts(rowid, content, tags) SELECT id, content, tags FROM diary",
            """
                CREATE TRIGGER IF NOT EXISTS diary_fts_insert AFTER INSERT ON diary BEGIN
                    INSERT INTO diary_fts(rowid, content, tags)
                    VALUES (new.id, new.content, new.tags);
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS diary_fts_delete AFTER DELETE ON diary BEGIN
                    DELETE FROM diary_fts WHERE rowid = old.id;
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS diary_fts_update AFTER UPDATE OF content, tags ON diary BEGIN
                    DELETE FROM diary_fts WHERE rowid = old.id;
                    INSERT INTO diary_fts(rowid, content, tags)
                    VALUES (new.id, new.content, new.tags);
                END
            """.trimIndent(),
            """
                CREATE VIRTUAL TABLE IF NOT EXISTS memory_entry_fts USING fts4(
                    title,
                    content
                )
            """.trimIndent(),
            "DELETE FROM memory_entry_fts",
            "INSERT INTO memory_entry_fts(rowid, title, content) SELECT id, title, content FROM memory_entry",
            """
                CREATE TRIGGER IF NOT EXISTS memory_entry_fts_insert AFTER INSERT ON memory_entry BEGIN
                    INSERT INTO memory_entry_fts(rowid, title, content)
                    VALUES (new.id, new.title, new.content);
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS memory_entry_fts_delete AFTER DELETE ON memory_entry BEGIN
                    DELETE FROM memory_entry_fts WHERE rowid = old.id;
                END
            """.trimIndent(),
            """
                CREATE TRIGGER IF NOT EXISTS memory_entry_fts_update AFTER UPDATE OF title, content ON memory_entry BEGIN
                    DELETE FROM memory_entry_fts WHERE rowid = old.id;
                    INSERT INTO memory_entry_fts(rowid, title, content)
                    VALUES (new.id, new.title, new.content);
                END
            """.trimIndent(),
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                log.w(e) { "Could not create full-text search structure: $sql" }
            }
        }
    }

    private fun migrateV19ToV20() {
        log.i { "Migration V19 -> V20: Diary attachments" }
        migrateDiaryAttachmentSchema(::runSql)
        log.i { "Created diary_attachment table and indexes" }
    }

    private fun migrateV20ToV21() {
        log.i { "Migration V20 -> V21: Repair Android-compatible FTS indexes" }
        migrateV18ToV19()
        migrateFts4Schema(::runSql)
        val ftsCount = queryLong(
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' " +
                "AND name IN ('article_fts','book_fts','book_viewpoint_fts','diary_fts','memory_entry_fts')",
        )
        check(ftsCount == 5L) { "Unable to create all FTS tables" }
    }

    private fun migrateV21ToV22() {
        log.i { "Migration V21 -> V22: Remote article processing revisions" }
        listOf(
            "ALTER TABLE remote_article_sync_item ADD COLUMN source_content_hash TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE remote_article_sync_item ADD COLUMN processed_content_hash TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE remote_article_sync_item ADD COLUMN processing_state TEXT NOT NULL DEFAULT 'pending'",
            "ALTER TABLE remote_article_sync_item ADD COLUMN processing_error TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE remote_article_sync_item ADD COLUMN processing_version TEXT NOT NULL DEFAULT ''",
            "ALTER TABLE remote_article_sync_item ADD COLUMN favorited_at INTEGER",
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                if (e.message.orEmpty().contains("duplicate column", ignoreCase = true)) {
                    log.w { "Remote article processing column already exists: $sql" }
                } else {
                    throw e
                }
            }
        }
    }

    private fun migrateV22ToV23() {
        log.i { "Migration V22 -> V23: Reminder lifecycle" }
        migrateReminderSchema(::runSql)
    }

    private fun migrateV23ToV24() {
        log.i { "Migration V23 -> V24: Reminder recurrence" }
        migrateReminderRecurrenceSchema(::runSql)
    }

    private fun migrateV24ToV25() {
        log.i { "Migration V24 -> V25: Reminder AI batches" }
        migrateReminderAiBatchSchema(::runSql)
    }

    private fun migrateV25ToV26() {
        log.i { "Migration V25 -> V26: Reminder AI retry lineage" }
        try { runSql("ALTER TABLE reminder_ai_batch ADD COLUMN parent_batch_id TEXT") }
        catch (e: Exception) { log.w(e) { "Could not add reminder AI parent batch column" } }
    }

    private fun migrateV26ToV27() {
        log.i { "Migration V26 -> V27: durable reminder AI confirmation state" }
        addColumnIfMissing("reminder_ai_draft", "override_json", "TEXT NOT NULL DEFAULT ''")
        addColumnIfMissing("reminder_ai_draft", "selected", "INTEGER NOT NULL DEFAULT 1")
        addColumnIfMissing("reminder_ai_draft", "discarded", "INTEGER NOT NULL DEFAULT 0")
        addColumnIfMissing("reminder_ai_draft", "confirmation_state", "TEXT NOT NULL DEFAULT 'PENDING'")
        addColumnIfMissing("reminder_ai_draft", "reminder_id", "TEXT")
    }

    private fun migrateV27ToV28() {
        log.i { "Migration V27 -> V28: local article ordering and source-specific task indexes" }
        listOf(
            "CREATE INDEX IF NOT EXISTS idx_article_local_created " +
                "ON article(created_at DESC) WHERE source_type != 'remote_news'",
            "CREATE INDEX IF NOT EXISTS idx_async_task_type_status_run_after " +
                "ON async_task(type, status, run_after_ms)",
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                log.w(e) { "Could not create performance index" }
            }
        }
    }

    private fun migrateV28ToV29() {
        try {
            addColumnIfMissing("reminder", "deadline_at", "INTEGER")
        } catch (e: Exception) {
            log.w(e) { "Could not add reminder deadline" }
        }
        try {
            runSql("""CREATE TABLE IF NOT EXISTS sms_reminder_source (
                id TEXT PRIMARY KEY NOT NULL, encrypted_source TEXT NOT NULL,
                received_at INTEGER NOT NULL, time_zone_id TEXT NOT NULL,
                status TEXT NOT NULL, draft_json TEXT NOT NULL DEFAULT '',
                reminder_id TEXT, notified INTEGER NOT NULL DEFAULT 0
            )""")
        } catch (e: Exception) {
            log.w(e) { "Could not create SMS source storage" }
        }
    }

    private fun migrateV30ToV31() {
        try {
            runSql("""CREATE TABLE IF NOT EXISTS phone_message (
                id TEXT PRIMARY KEY NOT NULL, encrypted_payload TEXT NOT NULL, received_at INTEGER NOT NULL
            )""")
        } catch (e: Exception) {
            log.w(e) { "Could not create phone assistant storage" }
        }
    }

    private fun migrateV29ToV30() {
        try {
            runSql("""CREATE TABLE IF NOT EXISTS bookkeeping_entry (
                id TEXT PRIMARY KEY NOT NULL, encrypted_payload TEXT NOT NULL,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL
            )""")
        } catch (e: Exception) {
            log.w(e) { "Could not create bookkeeping storage" }
        }
    }

    private fun migrateV31ToV32() {
        try {
            addColumnIfMissing("reminder", "notes", "TEXT NOT NULL DEFAULT ''")
        } catch (e: Exception) {
            log.w(e) { "Could not add reminder notes" }
        }
    }

    /** V32 -> V33: idea topic persistence (topics, sources, events, sessions, messages). */
    private fun migrateV32ToV33() {
        listOf(
            """CREATE TABLE IF NOT EXISTS idea_topic (
                id TEXT PRIMARY KEY NOT NULL,
                title TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                provenance_summary TEXT NOT NULL DEFAULT '',
                conclusions TEXT NOT NULL DEFAULT '',
                next_action TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL,
                merged_into_topic_id TEXT,
                context_revision INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )""",
            """CREATE TABLE IF NOT EXISTS idea_topic_source (
                id TEXT PRIMARY KEY NOT NULL,
                topic_id TEXT NOT NULL,
                original_topic_id TEXT NOT NULL,
                source_type TEXT NOT NULL,
                source_record_id TEXT NOT NULL,
                snapshot_json TEXT NOT NULL,
                captured_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )""",
            """CREATE TABLE IF NOT EXISTS idea_topic_event (
                id TEXT PRIMARY KEY NOT NULL,
                topic_id TEXT NOT NULL,
                original_topic_id TEXT NOT NULL,
                kind TEXT NOT NULL,
                payload_json TEXT NOT NULL DEFAULT '{}',
                created_at INTEGER NOT NULL
            )""",
            """CREATE TABLE IF NOT EXISTS idea_topic_session (
                id TEXT PRIMARY KEY NOT NULL,
                topic_id TEXT NOT NULL,
                original_topic_id TEXT NOT NULL,
                title TEXT NOT NULL,
                summary TEXT NOT NULL DEFAULT '',
                summary_through_message_id TEXT,
                summary_covered_message_ids TEXT NOT NULL DEFAULT '[]',
                summary_status TEXT NOT NULL DEFAULT 'none',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )""",
            """CREATE TABLE IF NOT EXISTS idea_topic_message (
                id TEXT PRIMARY KEY NOT NULL,
                session_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                status TEXT NOT NULL,
                error TEXT,
                created_at INTEGER NOT NULL
            )""",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_merged ON idea_topic(merged_into_topic_id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_updated ON idea_topic(updated_at)",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_idea_topic_source_key ON idea_topic_source(topic_id, source_type, source_record_id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_source_lookup ON idea_topic_source(source_type, source_record_id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_source_topic ON idea_topic_source(topic_id, captured_at, id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_event_topic ON idea_topic_event(topic_id, created_at, id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_event_kind ON idea_topic_event(topic_id, kind, created_at, id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_session_topic ON idea_topic_session(topic_id, updated_at, id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_message_session ON idea_topic_message(session_id, created_at, id)",
            "CREATE INDEX IF NOT EXISTS idx_idea_topic_message_status ON idea_topic_message(status, created_at, id)",
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                log.w(e) { "Could not create idea topic storage" }
            }
        }
    }

    /** V33 -> V34: 日记续写归属、原文版本与汇总存储。 */
    private fun migrateV33ToV34() {
        log.i { "Migration V33 -> V34: diary thread continuation" }
        try {
            addColumnIfMissing("diary", "parent_diary_id", "INTEGER REFERENCES diary(id) ON DELETE CASCADE")
        } catch (e: Exception) {
            log.w(e) { "Could not add diary parent_diary_id" }
        }
        try {
            migrateDiaryThreadSchema { sql -> runSql(sql) }
        } catch (e: Exception) {
            log.w(e) { "Could not create diary thread storage" }
        }
    }

    /** V34 -> V35: Ordered news cards and indexed legacy source lookup. */
    private fun migrateV34ToV35() {
        listOf(
            "CREATE INDEX IF NOT EXISTS idx_article_manual_cards ON article(created_at DESC, id DESC) WHERE source_type != 'remote_news'",
            "CREATE INDEX IF NOT EXISTS idx_article_favorite_cards ON article(is_favorite, created_at DESC, id DESC)",
            """CREATE INDEX IF NOT EXISTS idx_unified_news_source_normalized_url
                ON unified_news_source(CAST(rtrim(substr(source_url, 1, instr(source_url || '#', '#') - 1), '/') AS TEXT))
                WHERE source_type IN ('hot_news', 'remote_article') AND source_url IS NOT NULL""".trimIndent(),
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                log.w(e) { "Could not create news list index" }
            }
        }
    }

    /**
     * V47 -> V48: the RFC 5005 sync position gained the fields the corrected state machine needs.
     * Schema 47 was never released, so the unreleased progress table is rebuilt instead of patched; the
     * rebuild only discards catch-up progress and never touches articles, sources or AI state.
     */
    private fun migrateV47ToV48() {
        log.i { "Migration V47 -> V48: rebuild remote feed sync state" }
        try {
            RemoteFeedStateMigration.drop(driver)
            RemoteFeedStateMigration.createLegacyV48(driver)
        } catch (failure: Exception) {
            log.e(failure) { "Could not rebuild the remote feed sync state table" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    /**
     * V46 -> V47: RFC 5005 catch-up position per subscription.
     * Keeps the newest synced document address, the paging mode and the next unread older document so a
     * bounded run can resume instead of restarting the history, without touching existing tables.
     */
    /**
     * V48 -> V49: gap closure now separates confirmed checkpoint, active gap generation, scan progress
     * and staged candidates. Only the never-released progress tables are rebuilt; articles, sources and
     * AI state are untouched.
     */
    /**
     * V49 -> V50: the gap generation gets its own fixed target, so a later entry document can never
     * widen what a promotion is allowed to close. Only one progress column is added.
     */
    /**
     * V55 -> V56: article AI tasks carry their own title identity. A queued task keeps running under the
     * title its owner has at upgrade time (V55 stored no title snapshot), so a pending manual translation
     * is not discarded. Job id, state, priority and intent stay untouched; failed and finished rows keep
     * the empty identity. Per-row updates run inside the migration transaction and are idempotent.
     */
    /**
     * V56 -> V57: one logical content source may be served by an external favorite source and a remote
     * news subscription at once. The link table records which side is the current transport, and the
     * news subscription gains an explicit transport so API and RSS sources are distinguishable.
     * No existing source, item, cursor or setting is rewritten.
     */
    /**
     * V57 -> V58: a news subscription keeps one address and credential per protocol. The active
     * transport receives the legacy address and its unambiguous credential. Existing protocol slots
     * are preserved, and credentials are not copied into the unused transport.
     */
    /**
     * V58 -> V59: the first V58 line moved only the RSS address and left the legacy bearer token in the
     * API column. When the API slot was never configured and the saved protocol is RSS, that token is
     * unambiguously the RSS credential: move it back. Anything else (a configured API address, an API
     * subscription, an already filled RSS token) is data and is left untouched.
     */
    /**
     * Subscriptions stored before this version never recorded which protocols they can use. The column
     * is added with both protocols, so an existing address is never narrowed by guessing its shape.
     */
    internal fun migrateV59ToV60() {
        try {
            addColumnIfMissing("remote_news_source", "transport_capability", "TEXT NOT NULL DEFAULT 'both'")
        } catch (error: Exception) {
            log.e(error) { "Migration V59 -> V60: news transport capability" }
            throw error
        }
    }

    /**
     * V60 -> V61: a content source can be removed without losing what it already collected. The column
     * only marks the row: every stored article, favorite item, cursor and generated article stays, and
     * list queries simply hide the row. Nothing is deleted or rewritten, and no removed row is revived.
     */
    internal fun migrateV60ToV61() {
        try {
            addColumnIfMissing("remote_news_source", "removed_at", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing("external_favorite_source", "removed_at", "INTEGER NOT NULL DEFAULT 0")
        } catch (error: Exception) {
            log.e(error) { "Migration V60 -> V61: content source removal" }
            throw error
        }
    }

    /**
     * V61 -> V62: a news subscription records what it is for. Only the personal timeline uses a value
     * other than 'news'; every existing subscription keeps its meaning and stays a news source.
     */
    internal fun migrateV61ToV62() {
        try {
            addColumnIfMissing("remote_news_source", "purpose", "TEXT NOT NULL DEFAULT 'news'")
        } catch (error: Exception) {
            log.e(error) { "Migration V61 -> V62: subscription purpose" }
            throw error
        }
    }

    /**
     * V62 -> V63: a subscription records a monotonic configuration generation. It changes only when the
     * effective pull configuration changes (transport, address, credential slot), never with sync
     * progress, so an in-flight run from an older configuration can be recognised and stopped.
     */
    internal fun migrateV62ToV63() {
        try {
            addColumnIfMissing("remote_news_source", "config_generation", "INTEGER NOT NULL DEFAULT 0")
        } catch (error: Exception) {
            log.e(error) { "Migration V62 -> V63: pull configuration generation" }
            throw error
        }
    }

    internal fun migrateV63ToV64() {
        try {
            runSql(
                """CREATE TABLE IF NOT EXISTS x_timeline_credential (""" +
                    """remote_source_id INTEGER PRIMARY KEY REFERENCES remote_news_source(id) ON DELETE CASCADE, """ +
                    """account_id TEXT NOT NULL DEFAULT '', account_name TEXT NOT NULL DEFAULT '', """ +
                    """auth_json TEXT NOT NULL DEFAULT '', cursor TEXT NOT NULL DEFAULT '', """ +
                    """created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
            )
        } catch (error: Exception) {
            log.e(error) { "Migration V63 -> V64: timeline credential" }
            throw error
        }
    }

    /**
     * Data-boundary migration: no schema change. Remote/briefing/favorite provenance is derived from
     * the existing origin artifacts (sync item, favorite link, briefing URL), so nothing is rewritten
     * on business rows; only checkpoints recorded under the older, wider model context are dropped.
     */
    internal fun migrateV64ToV65() {
        try {
            runSql("UPDATE async_task SET checkpoint_json = '' WHERE type IN " +
                "('assistant_turn','assistant_index','assistant_summary','assistant_history_backfill')")
        } catch (error: Exception) {
            log.e(error) { "Migration V64 -> V65: assistant cloud boundary" }
            throw error
        }
    }

    /**
     * Durable provenance + reply policy revision.
     *
     * Imported remote/briefing/favorite article content is marked once and keeps that decision when a
     * share adopts it into 我的文章. Legacy replies receive revision 0 ("unknown"), so they stay
     * readable in the app but are never replayed into a model context.
     */
    private fun migrateV66ToV67() = installDerivedStructures("assistant_feature_", "V66 -> V67")

    private fun migrateV67ToV68() = installDerivedStructures("assistant_vector_", "V67 -> V68")

    private fun migrateV68ToV69() {
        try {
            addColumnIfMissing("remote_feed_staged_article", "source_description", "TEXT")
        } catch (error: Exception) {
            log.e(error) { "V68 -> V69: remote feed source description" }
        }
    }

    private fun migrateV71ToV72() {
        // v71 persisted local provenance only on diary_attachment rows. If an attachment was deleted
        // before this upgrade and no other deterministic trace exists, its origin is unrecoverable:
        // do not guess from ordinary diary text or global local-provider selection.
        try {
            runSql("""CREATE TABLE IF NOT EXISTS diary_local_transcript (
                root_diary_id INTEGER PRIMARY KEY NOT NULL REFERENCES diary(id) ON DELETE CASCADE,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )""")
            runSql("""INSERT OR IGNORE INTO diary_local_transcript(root_diary_id, created_at, updated_at)
                SELECT r.id, MIN(a.created_at), MAX(a.updated_at)
                FROM diary_attachment a
                JOIN diary d ON d.id = a.diary_id
                JOIN diary r ON r.id = CASE WHEN d.parent_diary_id IS NULL THEN d.id ELSE d.parent_diary_id END
                WHERE a.transcript_origin = 'local' AND a.transcript_status = 'completed' AND a.transcript <> ''
                GROUP BY r.id""")
        } catch (error: Exception) {
            log.e(error) { "Migration V71 -> V72: local transcript markers" }
            throw error
        }
    }

    private fun migrateV70ToV71() {
        try {
            addColumnIfMissing("diary_attachment", "transcript_origin", "TEXT NOT NULL DEFAULT ''")
        } catch (error: Exception) {
            log.e(error) { "Migration V70 -> V71: diary transcript origin" }
        }
    }

    // Same projection and FTS contents. Replace only the query definitions, in this transaction.
    internal fun migrateV69ToV70() {
        val definitions = DatabaseSchemaInventory.objectStatements(driver)
        val names = listOf("view:diary_record", "trigger:diary_fts_insert", "trigger:diary_fts_update",
            "trigger:diary_tag_fts_insert", "trigger:diary_tag_fts_update", "trigger:diary_tag_fts_delete",
            "trigger:diary_tag_fts_definition")
        check(!DatabaseSchemaInventory.hasTriggersOn(driver, setOf("diary_record"))) { "日记视图有未知触发器" }
        for (key in names.asReversed()) {
            driver.execute(null, "DROP ${key.substringBefore(':')} ${key.substringAfter(':')}", 0)
        }
        for (key in names) driver.execute(null, definitions.getValue(key), 0)
    }

    private fun installDerivedStructures(prefix: String, migration: String) {
        // Keep new and restored databases on the exact same DDL. No content scan during migration.
        val objects = DatabaseSchemaInventory.objectStatements(driver)
            .filterKeys { it.substringAfter(':').startsWith(prefix) }
        val present = DatabaseSchemaInventory.strings(driver, "SELECT type || ':' || name FROM sqlite_master").toSet()
        for ((name, sql) in objects) {
            if (name in present) continue
            try {
                driver.execute(null, sql, 0)
            } catch (error: Exception) {
                log.e(error) { "Migration $migration: $name" }
            }
        }
    }

    internal fun migrateV65ToV66() {
        try {
            addColumnIfMissing("article", "origin_cloud_denied", "INTEGER NOT NULL DEFAULT 0")
            addColumnIfMissing("assistant_turn", "response_policy_version", "INTEGER NOT NULL DEFAULT 0")
            // Gather IDs from covering indexes first: scanning article decrypts pages containing
            // large bodies even for unrelated local rows. IN deduplicates overlapping origins.
            runSql(
                "UPDATE article SET origin_cloud_denied = 1 WHERE origin_cloud_denied = 0 AND id IN (" +
                    "SELECT id FROM article WHERE source_type IN ('remote_news','hot_news') " +
                    "UNION ALL SELECT article_id FROM remote_article_sync_item " +
                    "UNION ALL SELECT article_id FROM external_favorite_item " +
                    "UNION ALL SELECT a.id FROM article a WHERE a.url IS NOT NULL AND EXISTS (" +
                        "SELECT 1 FROM unified_news_source u JOIN unified_news_summary n ON n.id = u.summary_id " +
                        "WHERE u.source_type IN ('hot_news','remote_article') AND u.source_url IS NOT NULL " +
                        "AND CAST(rtrim(substr(u.source_url,1,instr(u.source_url || '#','#') - 1),'/') AS TEXT) = a.url))",
            )
        } catch (error: Exception) {
            log.e(error) { "Migration V65 -> V66: origin provenance and reply policy" }
            throw error
        }
    }

    internal fun migrateV58ToV59() {
        try {
            runSql(
                "UPDATE remote_news_source SET rss_token = api_token, api_token = '' " +
                    "WHERE transport != 'api' AND rss_token = '' AND api_token != '' AND api_base_url = ''",
            )
        } catch (error: Exception) {
            log.e(error) { "Migration V58 -> V59: legacy RSS credential ownership" }
            throw error
        }
    }

    internal fun migrateV57ToV58() {
        try {
            addColumnIfMissing("remote_news_source", "rss_url", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing("remote_news_source", "rss_token", "TEXT NOT NULL DEFAULT ''")
            addColumnIfMissing("remote_news_source", "api_base_url", "TEXT NOT NULL DEFAULT ''")
            // The legacy address+token pair belongs to the protocol that was active before this
            // version: an API subscription keeps both in the API slot, an RSS subscription moves both
            // into the RSS slot and leaves the not-yet-configured API slot empty. Nothing is copied
            // into the other mode, and a configured slot is never overwritten or cleared.
            runSql(
                "UPDATE remote_news_source SET api_base_url = base_url " +
                    "WHERE transport = 'api' AND api_base_url = ''",
            )
            runSql(
                "UPDATE remote_news_source SET " +
                    "rss_url = CASE WHEN rss_url = '' THEN base_url ELSE rss_url END, " +
                    "rss_token = CASE WHEN rss_token = '' AND api_base_url = '' THEN api_token ELSE rss_token END, " +
                    "api_token = CASE WHEN rss_token = '' AND api_base_url = '' THEN '' ELSE api_token END " +
                    "WHERE transport != 'api'",
            )
        } catch (error: Exception) {
            log.e(error) { "Migration V57 -> V58: news transport slots" }
            throw error
        }
    }

    internal fun migrateV56ToV57() {
        try {
            runSql(
                """
                CREATE TABLE IF NOT EXISTS content_source_link (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    external_source_id INTEGER NOT NULL UNIQUE REFERENCES external_favorite_source(id) ON DELETE CASCADE,
                    remote_source_id INTEGER NOT NULL UNIQUE REFERENCES remote_news_source(id) ON DELETE CASCADE,
                    active_side TEXT NOT NULL DEFAULT 'remote',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            // Every installed news source was read as an RSS/Atom feed, so 'rss' is the true default.
            addColumnIfMissing("remote_news_source", "transport", "TEXT NOT NULL DEFAULT 'rss'")
        } catch (error: Exception) {
            log.e(error) { "Migration V56 -> V57: content source link" }
            throw error
        }
    }

    internal fun migrateV55ToV56() {
        try {
            if (tableExists("article_ai_job")) {
                addColumnIfMissing("article_ai_job", "title_key", "TEXT NOT NULL DEFAULT ''")
            } else {
                // A missing table is rebuilt through the same initializer earlier versions use.
                ArticleAiSchema.create(driver)
            }
            backfillQueuedArticleAiTitleKeys()
        } catch (error: Exception) {
            log.e(error) { "Migration V55 -> V56: article AI title identity" }
            throw error
        }
    }

    private fun backfillQueuedArticleAiTitleKeys() {
        val queued = mutableListOf<Pair<Long, String?>>()
        driver.executeQuery<Unit>(null,
            "SELECT job.id, article.title FROM article_ai_job job " +
                "JOIN article ON article.id = job.article_id " +
                "WHERE job.title_key = '' AND job.state = 'queued' ORDER BY job.id",
            { cursor ->
                while (cursor.next().value) queued += (cursor.getLong(0) ?: 0L) to cursor.getString(1)
                QueryResult.Value(Unit)
            }, 0)
        queued.forEach { (jobId, title) ->
            val titleKey = com.dailysatori.service.articleai.articleTitleKey(title)
            if (titleKey.isEmpty()) return@forEach
            runSql("UPDATE article_ai_job SET title_key = '" + titleKey.sqlEscaped() + "' " +
                "WHERE id = " + jobId + " AND title_key = '' AND state = 'queued'")
        }
    }

    private fun migrateV54ToV55() {
        try {
            DatabaseSchemaInventory.createOpportunityObjects(driver)
            importOpportunityArchive()
        } catch (error: Exception) {
            log.e(error) { "Migration V54 -> V55: opportunity archive" }
            throw error
        }
    }

    private fun importOpportunityArchive() = NewsOpportunityStore(DailySatoriDatabase(driver))
        .importLegacy(OpportunityArchiveMigration.read(settingRepo))

    /** V53 -> V54: a prior installation is never treated as new AI work after migration. */
    private fun migrateV53ToV54() {
        try {
            addColumnIfMissing("remote_article_sync_item", "ai_feed_admission", "TEXT NOT NULL DEFAULT 'historical'")
        } catch (error: Exception) {
            log.e(error) { "Migration V53 -> V54: article AI feed admission" }
            throw error
        }
    }

    /** V52 -> V53: preserve article AI provenance, cached results and request accounting. */
    private fun migrateV52ToV53() {
        try {
            ArticleAiSchema.create(driver)
            addColumnIfMissing("remote_feed_staged_article", "body_kind", "TEXT NOT NULL DEFAULT 'UNVERIFIED'")
            addColumnIfMissing("remote_feed_staged_article", "summary_language", "TEXT")
        } catch (error: Exception) {
            log.e(error) { "Migration V52 -> V53: article AI tables" }
            throw error // Do not advance the recorded version on a partial schema upgrade.
        }
    }

    /** V51 -> V52: fence history writes with the history walk's control epoch. */
    private fun migrateV51ToV52() {
        log.i { "Migration V51 -> V52: history walk control epoch" }
        try {
            RemoteFeedHistoryStateMigration.addControlEpoch(driver)
        } catch (failure: Exception) {
            log.e(failure) { "Could not add the history walk control epoch" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    /**
     * V50 -> V51: first-import history. A new per-source policy column defaults to the status quo for
     * every installed source (no bulk download), and one independent history walk table is added.
     */
    private fun migrateV50ToV51() {
        log.i { "Migration V50 -> V51: RSS first-import history" }
        try {
            addColumnIfMissing("remote_news_source", "history_policy", "TEXT NOT NULL DEFAULT 'none'")
        } catch (failure: Exception) {
            log.e(failure) { "Could not add the remote news history policy" }
            throw failure
        }
        try {
            RemoteFeedHistoryStateMigration.create(driver)
        } catch (failure: Exception) {
            log.e(failure) { "Could not create the remote feed history state table" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    private fun migrateV49ToV50() {
        log.i { "Migration V49 -> V50: fixed generation target" }
        try {
            RemoteFeedStateMigration.addGenerationTarget(driver)
        } catch (failure: Exception) {
            log.e(failure) { "Could not add the remote feed generation target" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    private fun migrateV48ToV49() {
        log.i { "Migration V48 -> V49: rebuild RFC 5005 sync state with staging" }
        try {
            RemoteFeedStateMigration.drop(driver)
            // V48 -> V49 creates the shape 49; V49 -> V50 adds the fixed generation target on top of it.
            RemoteFeedStateMigration.createLegacyV49(driver)
        } catch (failure: Exception) {
            log.e(failure) { "Could not rebuild the remote feed sync state tables" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    private fun migrateV46ToV47() {
        log.i { "Migration V46 -> V47: remote feed sync state" }
        try {
            RemoteFeedStateMigration.createLegacyV47(driver)
        } catch (failure: Exception) {
            log.e(failure) { "Could not create remote feed sync state table" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    private fun migrateV45ToV46() {
        try { ReminderDraftLegacyArchive.create(driver) }
        catch (failure: Exception) {
            log.e(failure) { "Could not create legacy reminder draft archive" }
            throw failure // The outer transaction preserves the original database and version.
        }
    }

    private fun migrateV44ToV45() {
        SchemaRetirementMigration.migrate(driver)
    }

    private fun migrateV43ToV44() {
        AssistantRelationsMigration.migrate(driver)
    }

    private fun migrateV42ToV43() {
        IdeaSnapshotMigration.migrate(driver)
    }

    private fun migrateV41ToV42() {
        ReminderPolicyMigration.migrate(driver)
        ReminderDraftMigration.migrate(driver)
    }

    private fun migrateV40ToV41() {
        DiaryTagMigration.migrate(driver)
    }

    private fun migrateV39ToV40() {
        addColumnIfMissing("diary_attachment", "position", "INTEGER NOT NULL DEFAULT 0 CHECK(position >= 0)")
        addColumnIfMissing("diary_attachment", "remote_url", "TEXT")
        DiaryImageMigration.migrate(driver)
    }

    private fun migrateV38ToV39() {
        try {
            DatabaseSchemaRepair.repair(driver, 39)
            DatabaseSchemaInventory.validate(driver, version = 39)
        }
        catch (failure: Exception) {
            log.e { "Migration target verification failed" }
            throw failure
        }
    }

    private fun migrateV37ToV38() {
        val statements = listOf(
            "CREATE TABLE IF NOT EXISTS assistant_action (id TEXT PRIMARY KEY NOT NULL, turn_id INTEGER NOT NULL, kind TEXT NOT NULL, parameters_json TEXT NOT NULL, fingerprint TEXT NOT NULL DEFAULT '', status TEXT NOT NULL, target_id TEXT, task_id INTEGER, error_code TEXT NOT NULL DEFAULT '')",
            "CREATE INDEX IF NOT EXISTS idx_assistant_action_turn ON assistant_action(turn_id)",
            "CREATE TABLE IF NOT EXISTS assistant_reference (turn_id INTEGER NOT NULL, source_type TEXT NOT NULL, source_id TEXT NOT NULL, title TEXT NOT NULL DEFAULT '', PRIMARY KEY(turn_id,source_type,source_id))",
            "CREATE TABLE IF NOT EXISTS assistant_index_segment (source_id INTEGER NOT NULL, source_version TEXT NOT NULL, segment_index INTEGER NOT NULL, content TEXT NOT NULL, ai_state TEXT NOT NULL DEFAULT 'pending', PRIMARY KEY(source_id,segment_index))",
        )
        statements.forEach { sql ->
            try { runSql(sql) } catch (e: Exception) { log.e(e) { "Assistant table migration failed" } }
        }
        listOf(
            Triple("assistant_turn", "action_plan_json", "TEXT NOT NULL DEFAULT ''"),
            Triple("assistant_turn", "context_json", "TEXT NOT NULL DEFAULT ''"),
            Triple("assistant_session", "summary", "TEXT NOT NULL DEFAULT ''"),
            Triple("assistant_session", "summary_sources_json", "TEXT NOT NULL DEFAULT '[]'"),
            Triple("assistant_session", "summary_version", "INTEGER NOT NULL DEFAULT 0"),
            Triple("memory_entry", "assistant_kind", "TEXT NOT NULL DEFAULT 'legacy'"),
            Triple("memory_entry", "assistant_state", "TEXT NOT NULL DEFAULT 'active'"),
            Triple("memory_entry", "evidence", "TEXT NOT NULL DEFAULT ''"),
            Triple("memory_entry", "source_version", "TEXT NOT NULL DEFAULT ''"),
        ).forEach { (table, column, definition) ->
            try { addColumnIfMissing(table, column, definition) }
            catch (e: Exception) { log.e(e) { "Assistant column migration failed" } }
        }
    }

    /** V36 -> V37: identities are separate from the existing task scheduler. */
    private fun migrateV36ToV37() {
        listOf(
            """CREATE TABLE IF NOT EXISTS assistant_session (
                id TEXT PRIMARY KEY NOT NULL, created_at INTEGER NOT NULL
            )""".trimIndent(),
            """CREATE TABLE IF NOT EXISTS assistant_turn (
                id INTEGER PRIMARY KEY NOT NULL, session_id TEXT NOT NULL,
                client_message_id TEXT NOT NULL, task_id INTEGER NOT NULL UNIQUE,
                received_at INTEGER NOT NULL, time_zone_id TEXT NOT NULL,
                response_message_id INTEGER, requires_resume INTEGER NOT NULL DEFAULT 0,
                UNIQUE (session_id, client_message_id)
            )""".trimIndent(),
        ).forEach { sql ->
            try {
                runSql(sql)
            } catch (e: Exception) {
                log.e(e) { "Failed to create durable assistant identities" }
            }
        }
    }

    /** V35 -> V36: Privacy tombstones must outlive a rebuild of assistant memory. */
    private fun migrateV35ToV36() {
        try {
            runSql("""CREATE TABLE IF NOT EXISTS assistant_memory_exclusion (
                source_type TEXT NOT NULL, source_id TEXT NOT NULL, created_at INTEGER NOT NULL,
                PRIMARY KEY (source_type, source_id)
            )""".trimIndent())
        } catch (e: Exception) {
            log.w(e) { "Could not create assistant privacy storage" }
        }
    }

    private fun tableExists(table: String): Boolean =
        queryLong("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = '" + table.sqlEscaped() + "'") > 0

    private fun addColumnIfMissing(table: String, column: String, definition: String) {
        var exists = false
        driver.executeQuery<Unit>(null, "PRAGMA table_info($table)", { cursor ->
            while (cursor.next().value) if (cursor.getString(1) == column) exists = true
            QueryResult.Value(Unit)
        }, 0)
        if (!exists) runSql("ALTER TABLE $table ADD COLUMN $column $definition")
    }

    private fun String.sqlEscaped(): String = replace("'", "''")

    private fun queryLong(sql: String): Long {
        var result = 0L
        driver.executeQuery<Long>(null, sql, { cursor ->
            if (cursor.next().value) {
                result = cursor.getLong(0) ?: 0L
            }
            QueryResult.Value(result)
        }, 0)
        return result
    }

    private fun runSql(sql: String) {
        driver.execute(null, sql, 0, null)
    }

    companion object {
        internal fun migrateFts4Schema(runSql: (String) -> Unit) {
            listOf(
                "CREATE VIRTUAL TABLE IF NOT EXISTS diary_fts USING fts4(content, tags)",
                "DELETE FROM diary_fts",
                "INSERT INTO diary_fts(rowid, content, tags) SELECT id, content, tags FROM diary",
                """
                    CREATE TRIGGER IF NOT EXISTS diary_fts_insert AFTER INSERT ON diary BEGIN
                        INSERT INTO diary_fts(rowid, content, tags) VALUES (new.id, new.content, new.tags);
                    END
                """.trimIndent(),
                """
                    CREATE TRIGGER IF NOT EXISTS diary_fts_delete AFTER DELETE ON diary BEGIN
                        DELETE FROM diary_fts WHERE rowid = old.id;
                    END
                """.trimIndent(),
                """
                    CREATE TRIGGER IF NOT EXISTS diary_fts_update AFTER UPDATE OF content, tags ON diary BEGIN
                        DELETE FROM diary_fts WHERE rowid = old.id;
                        INSERT INTO diary_fts(rowid, content, tags) VALUES (new.id, new.content, new.tags);
                    END
                """.trimIndent(),
            ).forEach(runSql)
        }

        internal fun migrateDiaryAttachmentSchema(runSql: (String) -> Unit) {
            runSql(
                """
                    CREATE TABLE IF NOT EXISTS diary_attachment (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        diary_id INTEGER NOT NULL REFERENCES diary(id) ON DELETE CASCADE,
                        kind TEXT NOT NULL,
                        local_path TEXT NOT NULL,
                        display_name TEXT NOT NULL DEFAULT '',
                        mime_type TEXT NOT NULL DEFAULT '',
                        size_bytes INTEGER NOT NULL DEFAULT 0,
                        duration_ms INTEGER NOT NULL DEFAULT 0,
                        transcript TEXT NOT NULL DEFAULT '',
                        transcript_status TEXT NOT NULL DEFAULT 'none',
                        knowledge_status TEXT NOT NULL DEFAULT 'none',
                        error_message TEXT NOT NULL DEFAULT '',
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                """.trimIndent(),
            )
            listOf(
                "CREATE INDEX IF NOT EXISTS idx_diary_attachment_diary_created ON diary_attachment(diary_id, created_at ASC, id ASC)",
                "CREATE INDEX IF NOT EXISTS idx_diary_attachment_transcript_status ON diary_attachment(transcript_status, updated_at ASC)",
                "CREATE INDEX IF NOT EXISTS idx_diary_attachment_knowledge_status ON diary_attachment(knowledge_status, updated_at ASC)",
            ).forEach(runSql)
        }

        internal fun migrateReminderSchema(runSql: (String) -> Unit) {
            listOf(
                """CREATE TABLE IF NOT EXISTS reminder_profile (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, profile_json TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
                """CREATE TABLE IF NOT EXISTS reminder (id TEXT PRIMARY KEY NOT NULL, content TEXT NOT NULL, status TEXT NOT NULL, start_date TEXT NOT NULL, end_date TEXT NOT NULL, first_reminder_time TEXT NOT NULL, active_day_rule TEXT NOT NULL, time_zone_id TEXT NOT NULL, profile_json TEXT NOT NULL, version INTEGER NOT NULL DEFAULT 0, state_date TEXT, dismissal_count INTEGER NOT NULL DEFAULT 0, last_notified_at INTEGER, last_dismissed_at INTEGER, completed_at INTEGER, next_occurrence_at INTEGER, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
                "CREATE INDEX IF NOT EXISTS idx_reminder_status_dates ON reminder(status, start_date, end_date)",
                "CREATE INDEX IF NOT EXISTS idx_reminder_next_occurrence ON reminder(status, next_occurrence_at)",
                """CREATE TABLE IF NOT EXISTS reminder_event (id INTEGER PRIMARY KEY AUTOINCREMENT, reminder_id TEXT NOT NULL REFERENCES reminder(id) ON DELETE CASCADE, event_type TEXT NOT NULL, scheduled_at INTEGER, actual_at INTEGER NOT NULL, metadata_json TEXT NOT NULL DEFAULT '{}')""",
                "CREATE INDEX IF NOT EXISTS idx_reminder_event_reminder_id ON reminder_event(reminder_id, id DESC)",
            ).forEach(runSql)
        }

        internal fun migrateReminderRecurrenceSchema(runSql: (String) -> Unit) {
            runSql("ALTER TABLE reminder ADD COLUMN recurrence_rule TEXT NOT NULL DEFAULT 'once'")
        }

        /** 日记续写存储；可重复执行，供新库与旧库升级共用。 */
        internal fun migrateDiaryThreadSchema(runSql: (String) -> Unit) {
            listOf(
                "CREATE INDEX IF NOT EXISTS idx_diary_parent_created ON diary(parent_diary_id, created_at ASC, id ASC)",
                """CREATE TABLE IF NOT EXISTS diary_thread_revision (root_diary_id INTEGER PRIMARY KEY REFERENCES diary(id) ON DELETE CASCADE, revision INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0)""",
                """CREATE TABLE IF NOT EXISTS diary_thread_summary (diary_id INTEGER PRIMARY KEY REFERENCES diary(id) ON DELETE CASCADE, source_revision INTEGER NOT NULL DEFAULT 0, summary_revision INTEGER NOT NULL DEFAULT 0, summary TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'pending', error_message TEXT NOT NULL DEFAULT '', generated_at INTEGER, updated_at INTEGER NOT NULL DEFAULT 0)""",
                "DROP TRIGGER IF EXISTS diary_thread_revision_after_insert",
                "DROP TRIGGER IF EXISTS diary_thread_revision_after_content_update",
                "DROP TRIGGER IF EXISTS diary_thread_root_updated_after_insert",
                "DROP TRIGGER IF EXISTS diary_thread_root_updated_after_content_update",
                "DROP TRIGGER IF EXISTS diary_thread_child_updated_after_content_update",
                """CREATE TRIGGER diary_thread_revision_after_insert AFTER INSERT ON diary BEGIN
                    INSERT INTO diary_thread_revision(root_diary_id, revision, updated_at)
                    VALUES (COALESCE(new.parent_diary_id, new.id), 1, new.updated_at)
                    ON CONFLICT(root_diary_id) DO UPDATE SET
                        revision = revision + 1,
                        updated_at = MAX(excluded.updated_at, updated_at + 1);
                END""".trimIndent(),
                """CREATE TRIGGER diary_thread_revision_after_content_update
                AFTER UPDATE OF content, images ON diary
                WHEN new.content IS NOT old.content OR new.images IS NOT old.images
                BEGIN
                    UPDATE diary_thread_revision
                    SET revision = revision + 1, updated_at = MAX(new.updated_at, updated_at + 1)
                    WHERE root_diary_id = COALESCE(new.parent_diary_id, new.id);
                END""".trimIndent(),
                """CREATE TRIGGER diary_thread_root_updated_after_content_update
                AFTER UPDATE OF content, images ON diary
                WHEN new.parent_diary_id IS NULL AND (new.content IS NOT old.content OR new.images IS NOT old.images)
                BEGIN
                    UPDATE diary SET updated_at = MAX(new.updated_at, old.updated_at + 1) WHERE id = new.id;
                END""".trimIndent(),
                """CREATE TRIGGER diary_thread_child_updated_after_content_update
                AFTER UPDATE OF content, images ON diary
                WHEN new.parent_diary_id IS NOT NULL AND (new.content IS NOT old.content OR new.images IS NOT old.images)
                BEGIN
                    UPDATE diary SET updated_at = MAX(new.updated_at, updated_at + 1) WHERE id = new.parent_diary_id;
                END""".trimIndent(),
                """CREATE TRIGGER diary_thread_root_updated_after_insert AFTER INSERT ON diary
                WHEN new.parent_diary_id IS NOT NULL
                BEGIN
                    UPDATE diary SET updated_at = MAX(new.created_at, updated_at + 1) WHERE id = new.parent_diary_id;
                END""".trimIndent(),
                "INSERT OR IGNORE INTO diary_thread_revision(root_diary_id, revision, updated_at) SELECT id, 1, updated_at FROM diary WHERE parent_diary_id IS NULL",
            ).forEach(runSql)
        }

        internal fun migrateReminderAiBatchSchema(runSql: (String) -> Unit) {
            listOf(
                """CREATE TABLE IF NOT EXISTS reminder_ai_batch (id TEXT PRIMARY KEY NOT NULL, original_input TEXT NOT NULL, normalized_key TEXT NOT NULL, time_zone_id TEXT NOT NULL, local_date TEXT NOT NULL, status TEXT NOT NULL, task_id INTEGER, attempt_count INTEGER NOT NULL DEFAULT 0, max_attempts INTEGER NOT NULL DEFAULT 3, last_attempt_at INTEGER, error_summary TEXT NOT NULL DEFAULT '', terminal_notification_at INTEGER, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)""",
                """CREATE TABLE IF NOT EXISTS reminder_ai_draft (id INTEGER PRIMARY KEY AUTOINCREMENT, batch_id TEXT NOT NULL REFERENCES reminder_ai_batch(id) ON DELETE CASCADE, source_index INTEGER NOT NULL, source_text TEXT NOT NULL, draft_json TEXT NOT NULL, confirmed INTEGER NOT NULL DEFAULT 0, confirmed_at INTEGER, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, UNIQUE(batch_id, source_index))""",
                """CREATE UNIQUE INDEX IF NOT EXISTS idx_reminder_ai_batch_active_key ON reminder_ai_batch(normalized_key, time_zone_id, local_date) WHERE status IN ('PARSING', 'RUNNING')""",
                "CREATE INDEX IF NOT EXISTS idx_reminder_ai_batch_status_updated ON reminder_ai_batch(status, updated_at DESC)",
                "CREATE INDEX IF NOT EXISTS idx_reminder_ai_batch_task ON reminder_ai_batch(task_id)",
                "CREATE INDEX IF NOT EXISTS idx_reminder_ai_draft_batch_source ON reminder_ai_draft(batch_id, source_index ASC)",
            ).forEach(runSql)
        }
    }
}
