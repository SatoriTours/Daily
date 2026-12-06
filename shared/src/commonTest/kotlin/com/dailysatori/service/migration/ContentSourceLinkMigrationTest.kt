package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V56 -> V57 introduces the logical content source link and the news transport flag. The upgrade must
 * keep every stored source, credential, item and cursor, and must be safe to run again.
 */
class ContentSourceLinkMigrationTest {

    @Test
    fun upgradeAddsLinkAndTransportWithoutTouchingExistingSources() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val now = 1_800_000_000_000L
            db.dailySatoriQueries.insertRemoteNewsSource("x收藏", "https://feed.example.com/x?token=secret", "", 1, now, now)
            val remoteId = db.dailySatoriQueries.selectRemoteNewsSources().executeAsList().single().id
            val sources = ExternalFavoriteSourceRepository(db)
            val externalId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "@jimxl",
                accountName = "@jimxl",
                authJson = """{"access_token":"kept"}""",
                enabled = true,
                configJson = """{"history_complete":true}""",
            )
            com.dailysatori.data.repository.ExternalFavoriteItemRepository(db).upsertDraft(
                externalId,
                com.dailysatori.service.externalfavorites.ExternalFavoriteItemDraft(
                    provider = "x",
                    externalId = "1",
                    canonicalUrl = "https://x.com/jimxl/status/1",
                    title = "t",
                    text = "",
                    authorName = "",
                    sourceCreatedAt = null,
                    favoritedAt = null,
                    normalizedJson = "{}",
                    contentHash = "h",
                    aiInputHash = "a",
                ),
            )

            // Simulate the schema as it shipped before this version.
            driver.execute(null, "DROP TABLE IF EXISTS content_source_link", 0)
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN transport", 0)
            settings.upsert(SettingKeys.schemaVersion, "56")

            val migration = DatabaseMigration(driver, settings)
            repeat(2) {
                migration.runMigrations()
                assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            }

            val remote = assertNotNull(RemoteNewsSourceRepository(db).getById(remoteId))
            assertEquals("rss", remote.transport, "every pre-existing subscription was read as RSS")
            assertEquals("x收藏", remote.name)
            val keptExternal = assertNotNull(sources.getById(externalId))
            assertEquals("@jimxl", keptExternal.account_name)
            assertEquals("""{"access_token":"kept"}""", keptExternal.auth_json)
            assertEquals("""{"history_complete":true}""", keptExternal.config_json)
            assertEquals(1, db.dailySatoriQueries.countExternalFavoriteItemsBySource(externalId).executeAsOne())

            // The new association works after the upgrade and keeps both sides.
            val links = ContentSourceLinkRepository(db)
            val service = ContentSourceLinkService(links)
            val linked = service.link(externalId, remoteId, ContentSourceLinkSide.REMOTE)
            assertTrue(linked is com.dailysatori.data.repository.ContentSourceLinkResult.Linked)
            assertEquals(remoteId, links.byExternal(externalId)?.remote_source_id)
            assertTrue(service.suppressesExternalSync(externalId))
            assertEquals(1, links.all().size)
        } finally {
            driver.close()
        }
    }
}
