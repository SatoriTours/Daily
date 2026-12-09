package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
import com.dailysatori.service.security.SecretFieldRegistry
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * V63 -> V64 adds the personal timeline's own protected credential table. The upgrade must keep every
 * existing subscription (including a timeline on the self-provided RSS transport) and start with no
 * credential for it; the new secret field is registered for backup/legacy conversion.
 */
class XTimelineCredentialMigrationTest {

    @Test
    fun upgradingAFileDatabaseKeepsSourcesAndStartsWithNoTimelineCredential() {
        val dir = createTempDirectory().toFile()
        val file = File(dir, "daily.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${file.path}")
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val sources = RemoteNewsSourceRepository(db)
            val now = 1_800_000_000_000L
            val timeline = sources.saveMode(
                id = null, name = "X 时间轴",
                mode = ContentTransportMode.RSS,
                address = "https://feed.example/timeline", token = "fake-rss-token",
                enabled = true, purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            val news = sources.saveMode(
                id = null, name = "新闻", mode = ContentTransportMode.RSS,
                address = "https://feed.example/news", token = "", enabled = true,
            )

            // Simulate the V63 shape: the credential table does not exist yet.
            driver.execute(null, "DROP TABLE x_timeline_credential", 0)
            settings.upsert(SettingKeys.schemaVersion, "63")

            DatabaseMigration(driver, settings).runMigrations()

            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            val kept = assertNotNull(sources.getById(timeline))
            assertEquals(REMOTE_SOURCE_PURPOSE_X_TIMELINE, kept.purpose)
            assertEquals("https://feed.example/timeline", kept.base_url, "the RSS address is untouched")
            assertEquals("fake-rss-token", kept.rss_token)
            assertNotNull(sources.getById(news), "other subscriptions are untouched")
            assertTrue(db.dailySatoriQueries.selectXTimelineCredential(timeline).executeAsOneOrNull() == null,
                "an existing timeline starts without an API credential")
        } finally {
            driver.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun theTimelineCredentialIsRegisteredForProtectedStorage() {
        val spec = SecretFieldRegistry.fields.single {
            it.table == "x_timeline_credential" && it.column == "auth_json"
        }
        assertTrue(spec.optionalTable, "an older database without the table must still verify")
    }
}
