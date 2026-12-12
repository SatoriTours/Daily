package com.dailysatori.service.security

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.backup.exportEncryptedDatabase
import com.dailysatori.service.diagnostics.*
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.service.migration.OpportunityArchiveMigration
import com.dailysatori.service.opportunity.NewsOpportunityStore
import com.dailysatori.service.opportunity.OpportunityArchive
import com.dailysatori.service.opportunity.ReadNewsArticle
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import org.junit.Assume.assumeTrue

class DatabaseSchemaUpgradeTest {
    @Test fun currentOpenChecksShapeButDefersBothKindsOfRowChecks() {
        val root = createTempDirectory().toFile()
        val file = File(root, "current.db")
        val key = File(root, "wrapped").apply { writeText("fixture") }
        try {
            val reads = mutableListOf<String>()
            fun observed(file: File): SqlDriver {
                val db = jdbc(file)
                return object : SqlDriver by db {
                    override fun <R> executeQuery(identifier: Int?, sql: String,
                        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
                        parameters: Int, binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?):
                        app.cash.sqldelight.db.QueryResult<R> {
                        reads += sql
                        return db.executeQuery(identifier, sql, mapper, parameters, binders)
                    }
                }
            }
            val upgrade = DatabaseSchemaUpgrade(File(root, "install"), file, key, ::observed,
                export = { _, _ -> error("unexpected replacement") })
            jdbc(file).use { d ->
                DailySatoriDatabase.Schema.create(d)
                settings(d).upsert(SettingKeys.schemaVersion, DatabaseConfig.currentSchemaVersion.toString())
                assertEquals(listOf("0"), sqlStrings(d, DatabaseRelationAudit.QUERY))
                d.execute(null, "PRAGMA foreign_keys=OFF", 0)
                d.execute(null, "CREATE TABLE pragma_foreign_key_check(fake)", 0)
                d.execute(null, """CREATE TABLE "extra'child"(id REFERENCES diary(id))""", 0)
                d.execute(null, """INSERT INTO "extra'child" VALUES(99)""", 0)
                assertEquals(listOf("1"), sqlStrings(d, DatabaseRelationAudit.QUERY))
            }
            repeat(2) { upgrade.upgrade() }
            assertEquals(2, reads.count { it.contains("pragma_table_info") })
            assertFalse(reads.any { it.contains("foreign_key_check", true) || it.contains("FROM assistant_turn") })
            val abandoned = File(file.path + ".schema-candidate").apply { writeText("interrupted export") }
            upgrade.upgrade(PreparationReporter { error("compatible startup should not show migration") })
            assertTrue(abandoned.isFile)
            assertFails { upgrade.upgrade(fullCheck = true) }
            jdbc(file).use { d ->
                d.execute(null, """DELETE FROM "extra'child" """, 0)
                d.execute(null, "INSERT INTO assistant_session(id,created_at) VALUES('s',0)", 0)
                d.execute(null, "INSERT INTO async_task(id,type,status,payload_json,created_at,updated_at) VALUES(1,'t','done','',0,0)", 0)
                d.execute(null, "INSERT INTO assistant_memory_exclusion VALUES('chat','1',0)", 0)
                d.execute(null, "INSERT INTO assistant_turn(id,session_id,task_id,client_message_id,received_at,time_zone_id) VALUES(1,'s',1,'c',0,'UTC')", 0)
                d.execute(null, "DELETE FROM assistant_memory_exclusion", 0)
                assertTrue(sqlStrings(d, "PRAGMA foreign_key_check").isEmpty())
                assertEquals(listOf("1"), sqlStrings(d, DatabaseRelationAudit.QUERY))
            }
            upgrade.upgrade()
            assertFails { upgrade.upgrade(fullCheck = true) }
        } finally { root.deleteRecursively() }
    }

    @Test fun physical56MovesRssCredentialWithoutBlockingStartup() = newsFixture(56) { root, db, key ->
        upgrade(root, db, key).upgrade()
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("rss|https://rss.example/feed|legacy-rss||", "rss|https://open.example/feed|||"),
                newsSlots(driver))
            assertEquals(listOf("kept"), sqlStrings(driver, "SELECT content FROM diary"))
        }
        upgrade(root, db, key, export = { _, _ -> error("already compatible") }).upgrade()
    }

    @Test fun physical58MovesOnlyUnambiguousRssCredentials() = newsFixture(58) { root, db, key ->
        jdbc(db).use { driver ->
            driver.execute(null, """
                INSERT INTO remote_news_source
                    (name,base_url,transport,rss_url,rss_token,api_base_url,api_token,created_at,updated_at)
                VALUES ('Configured RSS','https://rss.example/feed','rss','https://rss.example/feed','rss-key',
                        'https://api.example','api-key',1,2),
                       ('API','https://api.example','api','','','https://api.example','api-key',1,2),
                       ('Distinct tokens','https://other.example/feed','rss','https://other.example/feed',
                        'rss-key','','keep-unassigned',1,2)
            """.trimIndent(), 0)
        }
        upgrade(root, db, key).upgrade()
        jdbc(db).use { driver ->
            assertEquals(listOf("rss|https://rss.example/feed|legacy-rss||", "rss|https://open.example/feed|||",
                "rss|https://rss.example/feed|rss-key|https://api.example|api-key",
                "api|||https://api.example|api-key",
                "rss|https://other.example/feed|rss-key||keep-unassigned"), newsSlots(driver))
        }
    }

    @Test fun oldVersionWithExistingRssSlotDoesNotDiscardDistinctToken() = newsFixture(57) { root, db, key ->
        jdbc(db).use { it.execute(null, "UPDATE remote_news_source SET rss_token='different-rss' WHERE id=1", 0) }
        upgrade(root, db, key).upgrade()
        jdbc(db).use {
            assertEquals("rss|https://rss.example/feed|different-rss||legacy-rss", newsSlots(it).first())
        }
    }

    @Test fun missingMovedCredentialOrChangedNewsSourceRollsBackAndCanRetry() =
        newsFixture(56) { root, db, key ->
            for (edit in listOf("rss_token=''", "rss_url='https://wrong.example'", "name='wrong'")) {
                val failure = assertFailsWith<IllegalStateException> {
                    upgrade(root, db, key, migrateInPlace = { driver, tables, after ->
                        DatabaseMigration(driver, settings(driver)).runMigrations({ target ->
                            target.execute(null, "UPDATE remote_news_source SET $edit WHERE id=1", 0)
                            after(target)
                        }, tables)
                    }).upgrade()
                }
                assertEquals("迁移新闻来源核对失败", failure.message)
                jdbc(db).use { original ->
                    assertEquals("56", settings(original).get(SettingKeys.schemaVersion))
                    assertEquals(listOf("legacy-rss", ""), sqlStrings(original, "SELECT api_token FROM remote_news_source ORDER BY id"))
                }
                assertEquals("wrapped-original-key", key.readText())
            }
            upgrade(root, db, key).upgrade()
            jdbc(db).use { assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(it).get(SettingKeys.schemaVersion)) }
        }

    @Test fun knownV57UpgradeRunsInPlaceWithoutCopyOrPreparationPage() = newsFixture(57) { root, db, key ->
        upgrade(root, db, key, export = { _, _ -> error("local upgrade must not copy the database") })
            .upgrade(PreparationReporter { assertTrue(it.inPlaceUpgrade, "Do not force a preparation page") })
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("rss|https://rss.example/feed|legacy-rss||", "rss|https://open.example/feed|||"),
                newsSlots(driver))
            assertEquals(listOf("kept"), sqlStrings(driver, "SELECT content FROM diary"))
        }
        assertFalse(File(db.path + ".schema-candidate").exists())
    }

    @Test fun knownV58UpgradeRunsInPlaceWithoutCopyOrPreparationPage() = newsFixture(58) { root, db, key ->
        upgrade(root, db, key, export = { _, _ -> error("local upgrade must not copy the database") })
            .upgrade(PreparationReporter { assertTrue(it.inPlaceUpgrade, "Do not force a preparation page") })
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("rss|https://rss.example/feed|legacy-rss||", "rss|https://open.example/feed|||"),
                newsSlots(driver))
        }
    }

    @Test fun unusualStructureKeepsTheVerifiedCopyPath() = newsFixture(58) { root, db, key ->
        jdbc(db).use { it.execute(null, "DROP INDEX idx_external_favorite_item_ai_first_seen", 0) }
        var exports = 0
        val steps = mutableListOf<PreparationProgress>()
        upgrade(root, db, key, export = { source, target ->
            exports++
            source.execute(null, "VACUUM INTO '${target.path.replace("'", "''")}'", 0)
        }).upgrade(PreparationReporter(steps::add))
        assertEquals(1, exports)
        assertTrue(steps.isNotEmpty())
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
            assertEquals("1", sqlStrings(driver,
                "SELECT COUNT(*) FROM sqlite_master WHERE name='idx_external_favorite_item_ai_first_seen'").single())
        }
    }

    @Test fun fullCheckStillCopiesKnownLocalVersion() = newsFixture(58) { root, db, key ->
        var exports = 0
        upgrade(root, db, key, export = { source, target ->
            exports++
            source.execute(null, "VACUUM INTO '${target.path.replace("'", "''")}'", 0)
        }).upgrade(fullCheck = true)
        assertEquals(1, exports)
        jdbc(db).use { assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(it).get(SettingKeys.schemaVersion)) }
    }

    @Test fun inPlaceUpgradeChecksOnlyAffectedTablesRelations() = newsFixture(57) { root, db, key ->
        val queries = mutableListOf<String>()
        fun observed(file: File): SqlDriver {
            val driver = jdbc(file)
            return object : SqlDriver by driver {
                override fun <R> executeQuery(identifier: Int?, sql: String,
                    mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
                    parameters: Int, binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?):
                    app.cash.sqldelight.db.QueryResult<R> {
                    queries += sql
                    return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
        }
        DatabaseSchemaUpgrade(File(root, "schema-install"), db, key, ::observed,
            export = { _, _ -> error("in-place upgrade must not copy") },
            migrate = { error("copy path must not run") },
        ).upgrade()
        assertFalse(queries.any { it.trim().equals("PRAGMA foreign_key_check", ignoreCase = true) })
        assertTrue(queries.any { it.contains("foreign_key_check(\"remote_news_source\")") })
        val columnScans = queries.count { "UNION ALL" in it && "pragma_table_info" in it }
        assertEquals(3, columnScans, "Only eligibility, transactional source and target need a full column scan")
        val touched = Regex("FROM\\s+\"?([A-Za-z_][A-Za-z0-9_]*)\"?").findAll(queries.joinToString(" ; "))
            .map { it.groupValues[1] }.toSet()
        assertEquals(setOf("remote_news_source", "setting", "sqlite_master", "pragma_table_info"), touched)
    }

    @Test fun brokenReferenceInAffectedTableStillBlocksAndRollsBack() = newsFixture(57) { root, db, key ->
        jdbc(db).use { driver ->
            driver.execute(null, "PRAGMA foreign_keys=OFF", 0)
            driver.execute(null, "INSERT INTO content_source_link(external_source_id,remote_source_id,created_at,updated_at) " +
                "VALUES(9001,9002,1,2)", 0)
        }
        val failure = assertFailsWith<IllegalStateException> { upgrade(root, db, key).upgrade() }
        assertEquals("数据库关联完整性检查失败: content_source_link", failure.message)
        jdbc(db).use { driver ->
            assertEquals("57", settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("1"), sqlStrings(driver, "SELECT COUNT(*) FROM content_source_link"))
            assertEquals(listOf("legacy-rss", ""), sqlStrings(driver, "SELECT api_token FROM remote_news_source ORDER BY id"))
        }
    }

    @Test fun standardSchemaDefinesNoTriggerOnInPlaceWriteTargets() {
        val root = createTempDirectory().toFile()
        try {
            jdbc(File(root, "current.db")).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                assertEquals(emptyList(), sqlStrings(driver,
                    "SELECT name FROM sqlite_master WHERE type='trigger' " +
                        "AND tbl_name IN ('remote_news_source','setting','content_source_link')"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun nonStandardTriggerOnWriteTargetUsesTheCopyPathAndLeavesTheOriginal() = newsFixture(57) { root, db, key ->
        jdbc(db).use { driver ->
            driver.execute(null, "CREATE TRIGGER news_noop AFTER UPDATE ON remote_news_source BEGIN SELECT 1; END", 0)
        }
        var exports = 0
        upgrade(root, db, key, export = { source, target ->
            // Export precedes any migration: the installed file must still hold the old rows.
            assertEquals("57", settings(source).get(SettingKeys.schemaVersion))
            assertEquals(listOf("legacy-rss", ""),
                sqlStrings(source, "SELECT api_token FROM remote_news_source ORDER BY id"))
            exports++
            source.execute(null, "VACUUM INTO '${target.path.replace("'", "''")}'", 0)
        }).upgrade()
        assertEquals(1, exports)
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("rss|https://rss.example/feed|legacy-rss||", "rss|https://open.example/feed|||"),
                newsSlots(driver))
        }
    }

    @Test fun nonStandardTriggerOnEitherWriteTargetFallsBackBeforeAnyWrite() {
        for ((writeTarget, spelling) in listOf("remote_news_source" to "REMOTE_NEWS_SOURCE", "setting" to "Setting")) {
            newsFixture(57) { root, db, key ->
                jdbc(db).use { driver ->
                    driver.execute(null, "CREATE TRIGGER ${writeTarget}_guard AFTER UPDATE ON $spelling " +
                        "BEGIN SELECT 1; END", 0)
                    assertEquals(listOf(spelling), sqlStrings(driver,
                        "SELECT tbl_name FROM sqlite_master WHERE type='trigger' AND name='${writeTarget}_guard'"))
                }
                var exports = 0
                upgrade(root, db, key, export = { source, copy ->
                    // Export precedes any migration: the installed file must still hold the old rows.
                    assertEquals("57", settings(source).get(SettingKeys.schemaVersion))
                    assertEquals(listOf("legacy-rss", ""),
                        sqlStrings(source, "SELECT api_token FROM remote_news_source ORDER BY id"))
                    exports++
                    source.execute(null, "VACUUM INTO '${copy.path.replace("'", "''")}'", 0)
                }).upgrade()
                assertEquals(1, exports)
                jdbc(db).use { assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(it).get(SettingKeys.schemaVersion)) }
            }
        }
    }

    @Test fun writeTargetTriggerSideEffectCannotSilentlyRewriteOtherData() = newsFixture(57) { root, db, key ->
        jdbc(db).use { driver ->
            driver.execute(null, "CREATE TRIGGER news_wipe AFTER UPDATE ON remote_news_source " +
                "BEGIN DELETE FROM diary; END", 0)
        }
        val failure = assertFailsWith<IllegalStateException> {
            upgrade(root, db, key, export = { source, target ->
                source.execute(null, "VACUUM INTO '${target.path.replace("'", "''")}'", 0)
            }).upgrade()
        }
        assertTrue(failure.message in setOf("迁移数据核对失败: diary", "数据库关联完整性检查失败"),
            "copy path guard must reject the trigger side effect: ${failure.message}")
        jdbc(db).use { driver ->
            assertEquals("57", settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("kept"), sqlStrings(driver, "SELECT content FROM diary"))
            assertEquals(listOf("legacy-rss", ""), sqlStrings(driver, "SELECT api_token FROM remote_news_source ORDER BY id"))
        }
    }

    private fun newsSlots(driver: SqlDriver) = sqlStrings(driver, """
        SELECT transport||'|'||rss_url||'|'||rss_token||'|'||api_base_url||'|'||api_token
        FROM remote_news_source ORDER BY id
    """.trimIndent())

    private fun newsFixture(version: Int, block: (File, File, File) -> Unit) {
        val root = createTempDirectory().toFile()
        try {
            val db = File(root, "source.db")
            jdbc(db).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                if (version == 56) {
                    driver.execute(null, "DROP TABLE content_source_link", 0)
                    for (column in listOf("transport", "rss_url", "rss_token", "api_base_url")) {
                        driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN $column", 0)
                    }
                }
                settings(driver).upsert(SettingKeys.schemaVersion, version.toString())
                driver.execute(null, """
                    INSERT INTO remote_news_source(name,base_url,api_token,created_at,updated_at)
                    VALUES ('Subscribed','https://rss.example/feed','legacy-rss',1,2),
                           ('Public','https://open.example/feed','',3,4)
                """.trimIndent(), 0)
                if (version == 58) {
                    driver.execute(null, "UPDATE remote_news_source SET transport='rss',rss_url=base_url", 0)
                }
                DailySatoriDatabase(driver).dailySatoriQueries.insertDiary("kept", null, 1, 2)
            }
            block(root, db, File(root, "key.sec").apply { writeText("wrapped-original-key") })
        } finally { root.deleteRecursively() }
    }

    @Test fun modernDiarySnapshotReadsEachProtectedProjectionOnlyOnce() {
        val root = createTempDirectory().toFile()
        try {
            jdbc(File(root, "source.db")).use { d ->
                DailySatoriDatabase.Schema.create(d)
                DailySatoriDatabase(d).dailySatoriQueries.insertDiary("modern entry", null, 1, 2)
                var scans = 0
                val observed = object : SqlDriver by d {
                    override fun <R> executeQuery(identifier: Int?, sql: String,
                        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
                        parameters: Int, binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?):
                        app.cash.sqldelight.db.QueryResult<R> {
                        if (sql.contains("FROM \"diary\" ORDER BY rowid")) scans++
                        return d.executeQuery(identifier, sql, mapper, parameters, binders)
                    }
                }
                val before = MigrationContentSnapshot.capture(observed)
                assertEquals(1, scans)
                d.execute(null, "UPDATE diary SET content='changed'", 0)
                assertFails { before.requirePreserved(d, migratedRetirement = true) }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun oldFixtureUpgradeReportsProtectedPhasesWithoutExposingData() = fixture { root, db, key ->
        val events = mutableListOf<SafeDiagnosticEvent>()
        val original = DiagnosticLog.diagnostics
        val trace = DiagnosticTrace(DiagnosticLog.newId())
        try {
            DiagnosticLog.diagnostics = Diagnostics(DiagnosticSink { if (it.traceId == trace.id) events.add(it); true })
            DiagnosticLog.withTrace(trace) { upgrade(root, db, key).upgrade() }
        } finally {
            DiagnosticLog.diagnostics = original
        }
        val phases = events.filter { it.attributes["perfResult"] == "OK" }.map { it.attributes["perfPoint"] }
        val ordered = listOf("DB_SNAPSHOT", "DB_COPY", "DB_MIGRATE", "DB_VALIDATE", "DB_INSTALL_STAGE", "DB_INSTALL")
        var last = -1
        for (phase in ordered) {
            val next = phases.indexOf(phase)
            assertTrue(next > last, "$phase: $phases")
            last = next
        }
        assertTrue(events.none { it.attributes.values.any { field -> field.contains("private-original") } })
        jdbc(db).use {
            assertOriginal(it)
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(it).get(SettingKeys.schemaVersion))
        }
        assertEquals("wrapped-original-key", key.readText())
    }

    @Test fun conflictingLegacyDraftIsRetainedThroughVerifiedCandidateInstallation() = fixture { root, db, key ->
        val expected=jdbc(db).use { driver ->
            com.dailysatori.service.migration.ReminderLegacyFixture.seed(driver)
            driver.execute(null,"UPDATE reminder_ai_draft SET confirmed=1,confirmation_state='CONFIRMED',reminder_id='deleted-reminder',confirmed_at=99",0)
            com.dailysatori.service.migration.ReminderDraftMigration.read(driver,"reminder_ai_draft",
                com.dailysatori.service.migration.ReminderDraftMigration.legacyColumns)
        }
        upgrade(root,db,key).upgrade()
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(),settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(expected,com.dailysatori.service.migration.ReminderDraftMigration.read(driver,"reminder_ai_draft_legacy",
                com.dailysatori.service.migration.ReminderDraftMigration.legacyColumns))
            assertEquals(listOf("0"),sqlStrings(driver,"SELECT COUNT(*) FROM reminder_ai_draft"))
            assertEquals(listOf("2"),sqlStrings(driver,"SELECT COUNT(*) FROM reminder"))
            assertTrue(com.dailysatori.data.repository.ReminderAiBatchRepository(DailySatoriDatabase(driver)).reconcileScheduleIntents().isEmpty())
            assertOriginal(driver)
        }
        assertEquals("wrapped-original-key",key.readText())
    }

    @Test fun physical45ReceivesArchiveWithoutChangingExistingContent() = fixture { root, db, key ->
        jdbc(db).use { driver ->
            migrate(driver)
            driver.execute(null,"DROP TABLE reminder_ai_draft_legacy",0)
            settings(driver).upsert(SettingKeys.schemaVersion,"45")
        }
        upgrade(root,db,key).upgrade()
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(),settings(driver).get(SettingKeys.schemaVersion))
            assertEquals(listOf("0"),sqlStrings(driver,"SELECT COUNT(*) FROM reminder_ai_draft_legacy"))
            assertOriginal(driver)
        }
    }

    @Test fun version38IsUpgradedOnCopyAndOriginalInputsAndWrappedKeySurvive() = fixture { root, db, key ->
        val envelope = key.readBytes()
        val events = mutableListOf<PreparationProgress>()
        upgrade(root, db, key).upgrade(PreparationReporter(events::add))
        assertEquals(listOf("CHECK_SOURCE", "SNAPSHOT", "COPY", "MIGRATE", "VERIFY_COPY",
            "COMPARE_COPY", "COMPARE_SOURCE", "STAGE_INSTALL", "INSTALL_FILES", "VERIFY_INSTALLED"),
            events.map { it.current?.name })
        events.forEachIndexed { i, event -> assertEquals(events.take(i).map { it.current }, event.completed) }
        jdbc(db).use { driver ->
            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
            assertOriginal(driver)
        }
        assertContentEquals(envelope, key.readBytes())
        assertFalse(File(db.path + ".schema-candidate").exists())
        upgrade(root, db, key, export = { _, _ -> error("must not export current schema") }).upgrade(PreparationReporter {
            error("Completed migration must not show the preparation page on subsequent launches")
        })
        jdbc(db).use(::assertOriginal)
    }

    @Test fun migratedLegacyImageOccurrencesAreVerifiedBeforeInstalling() = fixture { root, db, key ->
        for(change in listOf("path","missing","extra")) {
            val before=db.readBytes()
            assertFails {
                upgrade(root,db,key,migrate={ driver ->
                    migrate(driver)
                    when(change) {
                        "path" -> driver.execute(null,"UPDATE diary_attachment SET local_path='wrong.png' WHERE kind='image'",0)
                        "missing" -> driver.execute(null,"DELETE FROM diary_attachment WHERE kind='image'",0)
                        else -> driver.execute(null,"INSERT INTO diary_attachment(diary_id,kind,local_path,position,created_at,updated_at) VALUES(1,'image','extra.png',1,1,2)",0)
                    }
                }).upgrade()
            }
            assertContentEquals(before,db.readBytes())
        }
    }

    @Test fun failedMigrationNeverTouchesActiveDatabaseOrWrappedKey() = fixture { root, db, key ->
        val before = db.readBytes()
        assertFails {
            upgrade(root, db, key, migrate = { driver ->
                driver.execute(null, "UPDATE diary SET content='wrong text'", 0)
                error("injected migration failure")
            }).upgrade()
        }
        assertContentEquals(before, db.readBytes())
        assertEquals("wrapped-original-key", key.readText())
        assertFalse(File(db.path + ".schema-candidate").exists())
    }

    @Test fun migrationThatSilentlyChangesOriginalInputCannotBeInstalled() = fixture { root, db, key ->
        val before = db.readBytes()
        assertFails {
            upgrade(root, db, key, migrate = { driver ->
                migrate(driver)
                driver.execute(null, "UPDATE diary SET content=content || 'unexpected suffix'", 0)
            }).upgrade()
        }
        assertContentEquals(before, db.readBytes())
        jdbc(db).use { assertEquals("38", settings(it).get(SettingKeys.schemaVersion)); assertOriginal(it) }
    }

    @Test fun insufficientSpaceStopsBeforeExportAndKeepsOriginal() = fixture { root, db, key ->
        val before = db.readBytes()
        var exports = 0
        assertFails {
            upgrade(root, db, key, export = { _, _ -> exports++ }, availableBytes = { 0 }).upgrade()
        }
        assertEquals(0, exports)
        assertContentEquals(before, db.readBytes())
    }

    @Test fun missingOriginalDoesNotEraseRecoverableCandidateOrKey() = fixture { root, db, key ->
        assertTrue(db.delete())
        val candidate = File(db.path + ".schema-candidate").apply { writeText("recoverable") }
        assertFails { upgrade(root, db, key).upgrade() }
        assertEquals("recoverable", candidate.readText())
        assertEquals("wrapped-original-key", key.readText())
        assertFalse(db.exists())
    }

    @Test fun incompleteUnversionedDatabaseCannotBePromotedToLatest() = fixture { root, db, key ->
        jdbc(db).use {
            settings(it).delete(SettingKeys.schemaVersion)
            it.execute(null, "DROP TABLE assistant_action", 0)
        }
        val before = db.readBytes()
        assertFails { upgrade(root, db, key).upgrade() }
        assertContentEquals(before, db.readBytes())
    }

    @Test fun interveningWriteToOriginalIsNotOverwrittenByOlderCandidate() = fixture { root, db, key ->
        assertFails {
            upgrade(root, db, key, export = { source, target ->
                source.execute(null, "VACUUM INTO '${target.path.replace("'", "''")}'", 0)
                source.execute(null, "UPDATE diary SET content='new live input'", 0)
            }).upgrade()
        }
        jdbc(db).use { driver ->
            assertEquals("new live input", com.dailysatori.service.migration.DiaryLegacyFieldsFixture.readDiary(driver,1).content)
            assertEquals("38", settings(driver).get(SettingKeys.schemaVersion))
        }
    }

    @Test fun originalTextAfterEmbeddedNullAndNullVersusEmptyRemainProtected() {
        for (change in listOf("nul", "empty")) fixture { root, db, key ->
            val original = "prefix\u0000original-suffix"
            jdbc(db).use { driver ->
                driver.execute(null, "UPDATE diary SET content=?,mood=NULL", 1) { bindString(0, original) }
            }
            assertFails {
                upgrade(root, db, key, migrate = { driver ->
                    migrate(driver)
                    if (change == "nul") driver.execute(null, "UPDATE diary SET content=?", 1) {
                        bindString(0, "prefix\u0000changed-suffix")
                    } else driver.execute(null, "UPDATE diary SET mood=''", 0)
                }).upgrade()
            }
            jdbc(db).use { driver ->
                val row = com.dailysatori.service.migration.DiaryLegacyFieldsFixture.readDiary(driver,1)
                assertEquals(original, row.content)
                assertNull(row.mood)
                assertEquals("38", settings(driver).get(SettingKeys.schemaVersion))
            }
        }
    }

    @Test fun snapshotDetectsStorageClassAndBinaryTailAcrossChunkBoundaries() = fixture { _, db, _ ->
        jdbc(db).use { d ->
            for (size in listOf(0, 32768, 32769, 65537)) {
                val sql = "UPDATE setting SET value=%s WHERE key='probe'"
                settings(d).upsert("probe", "")
                val blob = if (size == 0) "X''" else "CAST(zeroblob(${size - 1})||X'FF' AS BLOB)"
                d.execute(null, sql.format(blob), 0)
                val captured = MigrationContentSnapshot.capture(d)
                captured.requirePreserved(d)
                d.execute(null, sql.format("CAST($blob AS TEXT)"), 0)
                assertFails { captured.requirePreserved(d) }
                if (size > 0) {
                    d.execute(null, sql.format("CAST(zeroblob(${size - 1})||X'FE' AS BLOB)"), 0)
                    assertFails { captured.requirePreserved(d) }
                }
            }
        }
    }

    @Test fun hostSqlCipherCursorDistinguishesNullFromEmptyString() {
        val binary=System.getenv("SQLCIPHER_BIN")
        assumeTrue("Requires real host SQLCipher",binary!=null && File(binary).canExecute())
        val root=createTempDirectory().toFile()
        try {
            HostSqlCipherDriver(binary!!,File(root,"nulls.db")).use { driver ->
                driver.executeQuery(null,"SELECT NULL,''", { c ->
                    c.next()
                    assertNull(c.getString(0))
                    assertEquals("",c.getString(1))
                    app.cash.sqldelight.db.QueryResult.Value(Unit)
                },0)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun realSqlCipherUpgradeUsesSameKeyAndNeverWritesAPlaintextCandidate() {
        val binary = System.getenv("SQLCIPHER_BIN")
        assumeTrue("Requires real host SQLCipher", binary != null && File(binary).canExecute())
        val root = createTempDirectory().toFile()
        try {
            val db = File(root, "encrypted.db")
            val keyFile = File(root, "key.sec").apply { writeText("same-wrapped-key") }
            val key = DatabaseKey.generate()
            val opportunities = OpportunityArchive(focus = "业务归档迁移", articles = listOf(
                ReadNewsArticle("legacy", "新闻", "正文🙂", source = "来源", readAt = 31, localArticleId = 91),
            ))
            val open: (File) -> SqlDriver = { file ->
                HostSqlCipherDriver(binary!!, file).also {
                    it.run("PRAGMA key = \"${key.sqlCipherPassword().decodeToString()}\"; PRAGMA foreign_keys=ON;")
                }
            }
            open(db).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                com.dailysatori.service.migration.AssistantLegacyFixture.seed(driver)
                seed(driver)
                settings(driver).upsert(OpportunityArchiveMigration.KEY, Json.encodeToString(opportunities))
                driver.execute(null,"INSERT INTO diary_attachment(id,diary_id,kind,local_path,transcript,created_at,updated_at) VALUES(7,1,'audio','diary/audio/kept.m4a','原始转写',3,4)",0)
                com.dailysatori.service.migration.ReminderLegacyFixture.seed(driver)
                driver.execute(null,"""INSERT INTO reminder_ai_draft(id,batch_id,source_index,source_text,draft_json,
                    confirmed,confirmation_state,reminder_id,confirmed_at,created_at,updated_at)
                    VALUES(8,'policy-batch',1,'retained source','opaque retained draft',1,'CONFIRMED','deleted-reminder',99,10,20)""",0)
                com.dailysatori.service.migration.IdeaLegacyFixture.seed(driver)
                // A physical pre-40 attachment table, not only a historical version marker.
                driver.execute(null,"DROP INDEX idx_diary_attachment_position",0)
                driver.execute(null,"ALTER TABLE diary_attachment DROP COLUMN position",0)
                driver.execute(null,"ALTER TABLE diary_attachment DROP COLUMN remote_url",0)
                driver.execute(null, """INSERT INTO chat_conversation(id,session_id,role,content,created_at)
                    VALUES(100,'deleted-session','user','deleted input',1)""", 0)
                driver.execute(null, "DELETE FROM chat_conversation WHERE id=100", 0)
                driver.execute(null, "PRAGMA journal_mode=WAL", 0)
            }
            DatabaseSchemaUpgrade(File(root, "schema-install"), db, keyFile, open,
                export = { driver, target ->
                    exportEncryptedDatabase(driver, target.path, key)
                    assertFalse(com.dailysatori.platform.isPlaintextDatabase(target))
                }, migrate = ::migrate).upgrade()
            open(db).use { driver ->
                assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings(driver).get(SettingKeys.schemaVersion))
                assertOriginal(driver)
                assertEquals(opportunities, NewsOpportunityStore(DailySatoriDatabase(driver)).load())
                validate(driver)
                val retained=DailySatoriDatabase(driver).dailySatoriQueries.selectDiaryAttachmentById(7).executeAsOne()
                assertEquals("diary/audio/kept.m4a",retained.local_path)
                assertEquals("原始转写",retained.transcript)
                com.dailysatori.service.migration.ReminderLegacyFixture.assertMigrated(driver)
                assertEquals(listOf("1|CONFIRMED|deleted-reminder|99|opaque retained draft"),sqlStrings(driver,
                    "SELECT confirmed||'|'||confirmation_state||'|'||reminder_id||'|'||confirmed_at||'|'||draft_json FROM reminder_ai_draft_legacy"))
                assertEquals(com.dailysatori.service.migration.IdeaLegacyFixture.raw,
                    DailySatoriDatabase(driver).dailySatoriQueries.selectIdeaTopicSourceById("legacy-source").executeAsOne().snapshot_json)
                assertEquals(listOf("unknown\u0000tail"),sqlStrings(driver,"SELECT payload_json FROM idea_topic_event WHERE id='legacy-opaque'"))
                val idea=com.dailysatori.data.repository.IdeaTopicRepository(DailySatoriDatabase(driver)).getDetailSync("legacy-idea")!!
                assertEquals(2,idea.events.size)
                assertTrue(idea.events.single { it.id=="legacy-captured" }.payload.contains("retained"))
                assertEquals(listOf("3"),sqlStrings(driver,"SELECT created_at FROM assistant_session WHERE id='missing-session'"))
                assertEquals(listOf("legacy_unknown"),sqlStrings(driver,"SELECT content_origin FROM memory_entry"))
                assertEquals("原话\u0000tail",DailySatoriDatabase(driver).dailySatoriQueries.selectChatById(71).executeAsOne().content)
                assertEquals(4L,retained.updated_at)
                assertEquals(listOf("100"), sqlStrings(driver,
                    "SELECT seq FROM sqlite_sequence WHERE name='chat_conversation'"))
            }
            assertEquals("same-wrapped-key", keyFile.readText())
            assertFalse(db.readBytes().toString(Charsets.UTF_8).contains("private-original-893771"))
        } finally { root.deleteRecursively() }
    }

    private fun upgrade(
        root: File, db: File, key: File,
        export: (SqlDriver, File) -> Unit = { source, target ->
            source.execute(null, "VACUUM INTO '${target.path.replace("'", "''")}'", 0)
        },
        migrate: (SqlDriver) -> Unit = ::migrate,
        availableBytes: () -> Long = { Long.MAX_VALUE },
        migrateInPlace: (SqlDriver, Set<String>, (SqlDriver) -> Unit) -> Unit =
            { driver, tables, after -> runMigration(driver, tables, after) },
    ) = DatabaseSchemaUpgrade(File(root, "schema-install"), db, key, ::jdbc, export, migrate, availableBytes,
        checkDatabase = { assertEquals(listOf("ok"), sqlStrings(it, "PRAGMA integrity_check")) },
        migrateInPlace = migrateInPlace)

    private fun fixture(block: (File, File, File) -> Unit) {
        val root = createTempDirectory().toFile()
        try {
            val db = File(root, "source.db")
            jdbc(db).use { DailySatoriDatabase.Schema.create(it); seed(it) }
            val key = File(root, "key.sec").apply { writeText("wrapped-original-key") }
            block(root, db, key)
        } finally { root.deleteRecursively() }
    }

    private fun seed(driver: SqlDriver) {
        com.dailysatori.service.migration.DiaryLegacyFieldsFixture.install(driver)
        settings(driver).upsert(SettingKeys.schemaVersion, "38")
        DailySatoriDatabase(driver).dailySatoriQueries.insertDiary("private-original-893771", "平静", 1, 2)
        driver.execute(null,"UPDATE diary SET tags='标签',images='diary_images/missing.png' WHERE id=1",0)
        driver.execute(null,"UPDATE diary SET updated_at=2 WHERE id=1",0)
        settings(driver).upsert("diary_tag_state_v1_1",kotlinx.serialization.json.Json.encodeToString(
            com.dailysatori.service.diary.DiaryTagState(automatic=listOf("标签"),suppressed=listOf("旧抑制"),
                contentFingerprint="legacy-fingerprint-\u0000-tail",revision=3)))
    }

    private fun assertOriginal(driver: SqlDriver) {
        val row = com.dailysatori.service.migration.DiaryLegacyFieldsFixture.readDiary(driver,1)
        assertEquals("private-original-893771", row.content)
        assertEquals("标签", row.tags)
        assertEquals("diary_images/missing.png", row.images)
        assertEquals(1, row.created_at)
        assertEquals(2, row.updated_at)
    }

    private fun jdbc(file: File): SqlDriver = JdbcSqliteDriver("jdbc:sqlite:${file.path}").also {
        it.execute(null, "PRAGMA foreign_keys=ON", 0)
    }
    private fun settings(driver: SqlDriver) = SettingRepository(DailySatoriDatabase(driver))
    private fun migrate(driver: SqlDriver) = runMigration(driver) {}
    private fun runMigration(driver: SqlDriver, tables: Set<String>? = null, after: (SqlDriver) -> Unit = {}) =
        DatabaseMigration(driver, settings(driver)).runMigrations(after, tables)
}
