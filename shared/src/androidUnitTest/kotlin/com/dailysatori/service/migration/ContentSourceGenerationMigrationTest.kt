package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * V62 -> V63 on a real file database: the generation column is added with default 0 and every stored
 * subscription, article mapping and credential is kept. A fixture error is a test bug, not a migration
 * failure; the migration itself must not rewrite data.
 */
class ContentSourceGenerationMigrationTest {

    @Test
    fun upgradingAFileDatabaseKeepsSourcesMappingsAndCredentials() {
        val dir = createTempDirectory().toFile()
        val file = File(dir, "daily.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val sources = RemoteNewsSourceRepository(db)
            val articles = ArticleRepository(db)
            val mappings = RemoteArticleSyncRepository(db)
            val now = 1_800_000_000_000L

            val timeline = sources.saveMode(
                id = null, name = "我的时间轴",
                mode = com.dailysatori.service.contentsource.ContentTransportMode.RSS,
                address = "https://feed.example/timeline", token = "fake-rss-token",
                enabled = true, purpose = com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            val articleId = articles.insert(
                title = "已经保存的文章", url = "https://feed.example/timeline/1", aiContent = "正文", status = "completed",
            )
            mappings.upsertMapping(
                remoteSourceId = timeline,
                remoteArticleId = 1L,
                articleId = articleId,
                url = "https://feed.example/timeline/1",
                sourceDate = "2026-12-06",
                now = now,
                aiAdmission = "historical",
            )

            // Simulate the V62 shape, then upgrade in place.
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN config_generation", 0)
            settings.upsert(SettingKeys.schemaVersion, "62")

            DatabaseMigration(driver, settings).runMigrations()

            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            val kept = assertNotNull(sources.getById(timeline))
            assertEquals("我的时间轴", kept.name)
            assertEquals(com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE, kept.purpose)
            assertEquals("fake-rss-token", kept.rss_token, "the stored credential is untouched")
            assertEquals(0L, kept.config_generation, "an existing source starts a fresh generation")
            assertEquals(1L, mappings.countBySource(timeline))
            assertEquals("已经保存的文章", articles.getById(articleId)?.title)
        } finally {
            driver.close()
            dir.deleteRecursively()
        }
    }
}
