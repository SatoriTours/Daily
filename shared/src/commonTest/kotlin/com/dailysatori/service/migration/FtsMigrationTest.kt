package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.cash.sqldelight.db.QueryResult
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FtsMigrationTest {
    @Test
    fun dynamicMigrationQueriesDoNotReuseAStatementIdentifier() {
        val migration = File("src/commonMain/kotlin/com/dailysatori/service/migration/DatabaseMigration.kt").readText()

        assertFalse(migration.contains("executeQuery<Long>(0, sql"))
        assertFalse(migration.contains("executeQuery<Unit>(0, \"PRAGMA table_info"))
    }

    @Test
    fun v21RepairReindexesLegacyRowsAndKeepsTriggersInSync() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            DiaryLegacyFieldsFixture.install(driver)
            val db = DailySatoriDatabase(driver)
            // Legacy rows exist already; then the FTS index and every trigger that writes it are gone
            // (the V21 repair has to rebuild both and reindex what the user already wrote).
            db.dailySatoriQueries.insertDiary("旧日记 阿尔法标记", null, 1, 1)
            db.dailySatoriQueries.insertDiary("旧日记 贝塔标记", null, 2, 2)
            assertEquals(2L, countDiary(driver))
            driver.execute(null, "DROP TABLE IF EXISTS diary_fts", 0)
            triggersWritingFts(driver).forEach { trigger ->
                driver.execute(null, "DROP TRIGGER IF EXISTS " + trigger, 0)
            }
            DatabaseMigration.migrateFts4Schema { sql -> driver.execute(null, sql, 0) }

            // Fixed expected ids, and the LIKE fallback is a token that cannot match, so hits come from FTS.
            assertEquals(listOf(1L), searchIds(db, """"阿尔法标记""""))
            assertEquals(listOf(2L), searchIds(db, """"贝塔标记""""))
            // Raw index probe: the application query selects through diary, the MATCH probe does not.
            assertEquals(listOf(1L), ftsRowIds(driver, """"阿尔法标记""""))
            assertEquals(listOf(2L), ftsRowIds(driver, """"贝塔标记""""))
            assertEquals(2L, countDiary(driver), "the repair keeps every legacy row")

            db.dailySatoriQueries.updateDiary("旧日记 伽马标记", null, 3, 1)
            assertEquals(listOf(1L), searchIds(db, """"伽马标记""""))
            assertEquals(listOf(1L), ftsRowIds(driver, """"伽马标记""""))
            assertTrue(searchIds(db, """"阿尔法标记"""").isEmpty(), "the old token leaves the index after an update")
            assertTrue(ftsRowIds(driver, """"阿尔法标记"""").isEmpty(), "the update trigger drops the old token")

            db.dailySatoriQueries.insertDiary("新日记 德尔塔标记", null, 4, 4)
            assertEquals(listOf(3L), searchIds(db, """"德尔塔标记""""))
            assertEquals(listOf(2L), ftsRowIds(driver, """"贝塔标记""""), "the old row id is still indexed before the delete")
            db.dailySatoriQueries.deleteDiary(2)
            assertTrue(ftsRowIds(driver, """"贝塔标记"""").isEmpty(), "the delete trigger drops the row from the index")
            assertTrue(searchIds(db, """"贝塔标记"""").isEmpty(), "the application query no longer finds it")
            assertEquals(2L, countDiary(driver))

            // Reproduce the blind spot this probe exists for: without the delete trigger the application query
            // still looks empty (it selects through diary) while the raw index keeps the stale rowid.
            driver.execute(null, "DROP TRIGGER IF EXISTS diary_fts_delete", 0)
            db.dailySatoriQueries.insertDiary("待删除 艾普西隆标记", null, 5, 5)
            assertEquals(listOf(4L), ftsRowIds(driver, """"艾普西隆标记""""))
            db.dailySatoriQueries.deleteDiary(4)
            assertTrue(searchIds(db, """"艾普西隆标记"""").isEmpty(), "the application query cannot see the stale index row")
            assertEquals(listOf(4L), ftsRowIds(driver, """"艾普西隆标记""""), "the raw index still holds the deleted rowid")
        } finally {
            driver.close()
        }
    }

    /** Raw FTS index probe: bypasses the diary outer select, so a missing delete trigger cannot hide a leak. */
    private fun ftsRowIds(driver: JdbcSqliteDriver, phrase: String): List<Long> = driver.executeQuery(
        null,
        "SELECT rowid FROM diary_fts WHERE diary_fts MATCH ?",
        { cursor ->
            val ids = mutableListOf<Long>()
            while (cursor.next().value) ids += requireNotNull(cursor.getLong(0))
            QueryResult.Value(ids)
        },
        1,
    ) { bindString(0, phrase) }.value

    private fun triggersWritingFts(driver: JdbcSqliteDriver): List<String> = driver.executeQuery(
        null,
        "SELECT name FROM sqlite_master WHERE type = 'trigger' AND sql LIKE '%diary_fts%'",
        { cursor ->
            val names = mutableListOf<String>()
            while (cursor.next().value) names += requireNotNull(cursor.getString(0))
            QueryResult.Value(names)
        },
        0,
    ).value

    private fun searchIds(db: DailySatoriDatabase, token: String): List<Long> =
        db.dailySatoriQueries.searchDiariesFts(token, "no-such-fallback-token").executeAsList().map { it.id }

    private fun countDiary(driver: JdbcSqliteDriver): Long = driver.executeQuery(
        null,
        "SELECT count(*) FROM diary",
        { cursor ->
            check(cursor.next().value)
            QueryResult.Value(cursor.getLong(0) ?: 0L)
        },
        0,
    ).value

    @Test
    fun v21RepairsMissingFtsTablesBeforeDiaryTriggersCanRun() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            com.dailysatori.service.migration.DiaryLegacyFieldsFixture.install(driver)
            driver.execute(null, "DROP TABLE diary_fts", 0)

            DatabaseMigration.migrateFts4Schema { sql -> driver.execute(null, sql, 0) }

            com.dailysatori.service.migration.DiaryLegacyFieldsFixture.readProjection(driver)
            val db = DailySatoriDatabase(driver)
            db.dailySatoriQueries.insertDiary("修复后的语音日记", null, 1, 1)
            assertEquals(1, db.dailySatoriQueries.searchDiariesFts("\"语音日记\"", "语音日记").executeAsList().size)
            val module = driver.executeQuery(
                null,
                "SELECT count(*) FROM sqlite_master WHERE name = 'diary_fts' AND sql LIKE '%fts4%'",
                { cursor ->
                    check(cursor.next().value)
                    QueryResult.Value(cursor.getLong(0) ?: 0)
                },
                0,
            ).value
            assertEquals(1, module)
        } finally {
            driver.close()
        }
    }
}
