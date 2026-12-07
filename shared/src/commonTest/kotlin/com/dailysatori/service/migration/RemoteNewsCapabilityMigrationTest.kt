package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.RemoteNewsTransportCapability
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.data.repository.transportCapability
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A subscription stored by an older version never recorded which protocols it can use. After the upgrade
 * it must keep both: the new column is not a place to narrow existing data by guessing its address.
 */
class RemoteNewsCapabilityMigrationTest {
    @Test
    fun anUpgradedSubscriptionKeepsBothProtocolsAndStillStoresTheNewMarker() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "旧来源", "https://news.example.test/old", "tok", enabled = true,
                transport = REMOTE_NEWS_TRANSPORT_API)
            val legacyId = assertNotNull(sources.getAll().firstOrNull()).id

            // Simulate the schema shipped before v60: the capability column did not exist.
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN transport_capability", 0)
            settings.upsert(SettingKeys.schemaVersion, "59")

            val migration = DatabaseMigration(driver, settings)
            repeat(2) { migration.runMigrations() }

            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            val upgraded = assertNotNull(sources.getById(legacyId))
            assertEquals(REMOTE_NEWS_TRANSPORT_API, upgraded.transport, "the stored protocol is untouched")
            assertEquals(
                RemoteNewsTransportCapability.BOTH,
                upgraded.transportCapability(),
                "old data keeps both protocols instead of being narrowed",
            )

            // The marker is really written for a new custom feed after the upgrade.
            sources.save(null, "自定义", "https://feed.example.test/rss", "", enabled = true,
                capability = RemoteNewsTransportCapability.RSS_ONLY)
            val custom = sources.getAll().first { it.name == "自定义" }
            assertEquals(RemoteNewsTransportCapability.RSS_ONLY, custom.transportCapability())
            assertTrue(sources.getAll().size >= 2)
        } finally {
            driver.close()
        }
    }
}
