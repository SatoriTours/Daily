package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V60 -> V61 adds the removal mark to both content source tables. The upgrade keeps every source, its
 * credentials and its collected content, is safe to run twice, and never revives a removed source.
 */
class ContentSourceRemovalMigrationTest {

    @Test
    fun upgradeAddsTheRemovalMarkWithoutTouchingStoredSources() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val now = 1_800_000_000_000L
            db.dailySatoriQueries.insertRemoteNewsSource("我的订阅", "https://feed.example.com/x?token=secret", "", 1, now, now)
            val remoteId = db.dailySatoriQueries.selectRemoteNewsSources().executeAsList().single().id
            val sources = ExternalFavoriteSourceRepository(db)
            val externalId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "@jimxl",
                accountName = "@jimxl",
                authJson = """{"access_token":"kept"}""",
                enabled = true,
                configJson = """{"transport":"api"}""",
            )

            // Simulate the schema as it shipped before this version.
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN removed_at", 0)
            driver.execute(null, "ALTER TABLE external_favorite_source DROP COLUMN removed_at", 0)
            settings.upsert(SettingKeys.schemaVersion, "60")

            val migration = DatabaseMigration(driver, settings)
            repeat(2) {
                migration.runMigrations()
                assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            }

            val news = RemoteNewsSourceRepository(db)
            val remote = assertNotNull(news.getById(remoteId))
            assertEquals("我的订阅", remote.name)
            assertEquals(1L, remote.enabled)
            assertEquals(0L, remote.removed_at, "an existing source is visible after the upgrade")
            assertEquals(listOf(remoteId), news.getAll().map { it.id })
            val keptExternal = assertNotNull(sources.getById(externalId))
            assertEquals("X 收藏", keptExternal.display_name)
            assertEquals("""{"access_token":"kept"}""", keptExternal.auth_json)
            assertEquals(0L, keptExternal.removed_at)
            assertTrue(keptExternal.enabled == 1L, "the user's enabled intent is preserved")
        } finally {
            driver.close()
        }
    }

    @Test
    fun removingASourceHidesItStopsSyncAndKeepsTheStoredRow() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val news = RemoteNewsSourceRepository(db)
            news.save(null, "我的订阅", "https://feed.example.com/feed", "", enabled = true)
            val id = news.getAll().single().id
            val sources = ExternalFavoriteSourceRepository(db)
            val accountId = sources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "gh-1",
                accountName = "octocat",
                authJson = """{"token":"kept"}""",
                enabled = true,
            )

            news.remove(id)
            sources.remove(accountId)

            assertTrue(news.getAll().isEmpty(), "a removed subscription is not listed")
            assertTrue(news.getEnabled().isEmpty(), "a removed subscription is not synced")
            assertTrue(sources.getAll().isEmpty())
            assertTrue(sources.getEnabled().isEmpty())
            assertNotNull(news.getById(id), "the stored row stays for the articles it already collected")
            assertNotNull(sources.getById(accountId))
            assertEquals("""{"token":"kept"}""", sources.getById(accountId)?.auth_json)
        } finally {
            driver.close()
        }
    }

    @Test
    fun renamingChangesOnlyTheLabel() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val news = RemoteNewsSourceRepository(db)
            news.save(null, "旧名称", "https://feed.example.com/feed", "", enabled = true)
            val id = news.getAll().single().id

            news.rename(id, "我的订阅")
            news.rename(id, "   ")

            val stored = assertNotNull(news.getById(id))
            assertEquals("我的订阅", stored.name, "a blank rename is ignored instead of erasing the label")
            assertEquals("https://feed.example.com/feed", stored.base_url)
            assertFalse(stored.removed_at != 0L)
        } finally {
            driver.close()
        }
    }
}
