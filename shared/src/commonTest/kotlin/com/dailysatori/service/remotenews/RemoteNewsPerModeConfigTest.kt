package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.ContentType
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each news protocol owns its address and credential. A token is only ever sent to the protocol that
 * stored it, and the target protocol must answer before a switch is committed.
 */
class RemoteNewsPerModeConfigTest {

    @Test
    fun rssAndApiKeepSeparateAddressesAndCredentials() {
        withDb { db, repo ->
            val id = repo.saveMode(
                id = null,
                name = "远程新闻",
                mode = ContentTransportMode.RSS,
                address = "https://rss.example.com/feed",
                token = "rss-secret",
                enabled = true,
            )
            repo.saveMode(
                id = id,
                name = "远程新闻",
                mode = ContentTransportMode.API,
                address = "https://api.example.com",
                token = "api-secret",
                enabled = true,
            )
            assertEquals(ContentTransportMode.API, ContentTransportMode.valueOf(repo.getById(id)!!.transport.uppercase()))
            assertEquals("https://api.example.com", repo.modeConfig(id, ContentTransportMode.API).address)
            assertEquals("api-secret", repo.modeConfig(id, ContentTransportMode.API).token)
            assertEquals("https://rss.example.com/feed", repo.modeConfig(id, ContentTransportMode.RSS).address)
            assertEquals("rss-secret", repo.modeConfig(id, ContentTransportMode.RSS).token, "the RSS slot is not overwritten")

            // Switching back to RSS keeps the API credential for later but sends only the RSS token.
            repo.saveMode(
                id = id,
                name = "远程新闻",
                mode = ContentTransportMode.RSS,
                address = "https://rss.example.com/feed",
                token = "rss-secret",
                enabled = true,
            )
            val source = repo.getById(id)!!
            assertEquals("rss-secret", source.activeNewsConfig().token)
            assertEquals("https://rss.example.com/feed", source.activeNewsConfig().baseUrl)
            assertEquals("api-secret", repo.modeConfig(id, ContentTransportMode.API).token)
        }
    }

    @Test
    fun theActiveProtocolsCredentialIsTheOnlyOneSent() = runBlocking {
        withDb { db, repo ->
            val authorizations = mutableListOf<String?>()
            val urls = mutableListOf<String>()
            val engine = MockEngine { request ->
                authorizations += request.headers[HttpHeaders.Authorization]
                urls += request.url.toString()
                val body = if (request.url.toString().contains("/api/v1/")) {
                    """{"articles":[],"pagination":{"page":1,"per_page":1,"total":0,"total_pages":1}}"""
                } else {
                    """<?xml version="1.0"?><rss version="2.0"><channel><title>t</title></channel></rss>"""
                }
                respond(
                    content = body,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
            val service = RemoteNewsService(HttpClient(engine))
            val id = repo.saveMode(
                id = null,
                name = "n",
                mode = ContentTransportMode.RSS,
                address = "https://rss.example.com/feed",
                token = "rss-secret",
                enabled = true,
            )
            repo.saveMode(id, "n", ContentTransportMode.API, "https://api.example.com", "api-secret", true)
            repo.saveMode(id, "n", ContentTransportMode.RSS, "https://rss.example.com/feed", "rss-secret", true)

            service.fetchSourceArticles(repo.getById(id)!!.activeNewsConfig(), limit = 1)
            assertTrue(authorizations.last() == "Bearer rss-secret", "RSS must not send the API token")
            assertTrue(urls.last().startsWith("https://rss.example.com/feed"))

            repo.saveMode(id, "n", ContentTransportMode.API, "https://api.example.com", "api-secret", true)
            service.fetchArticles(repo.getById(id)!!.activeNewsConfig(), page = 1, perPage = 1)
            assertTrue(authorizations.last() == "Bearer api-secret")
            assertTrue(urls.last().startsWith("https://api.example.com/api/v1/"))
        }
    }

    @Test
    fun upgradeAssignsTheLegacyAddressOnlyToItsKnownActiveMode() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = RemoteNewsSourceRepository(db)
            val settings = SettingRepository(db)
            val now = 1_800_000_000_000L
            db.dailySatoriQueries.insertRemoteNewsSource("api", "https://api.example.com", "api-token", 1, now, now)
            db.dailySatoriQueries.updateRemoteNewsSourceTransport("api", now, repo.getAll().single().id)
            val apiId = repo.getAll().single().id
            db.dailySatoriQueries.insertRemoteNewsSource("rss", "https://rss.example.com/feed", "", 1, now, now)
            val rssId = repo.getAll().maxByOrNull { it.id }!!.id

            // Simulate the pre-V58 shape.
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN rss_url", 0)
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN rss_token", 0)
            driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN api_base_url", 0)
            settings.upsert(SettingKeys.schemaVersion, "57")

            val migration = DatabaseMigration(driver, settings)
            repeat(2) { migration.runMigrations() }

            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            val api = repo.getById(apiId)!!
            assertEquals("https://api.example.com", api.api_base_url)
            assertEquals("", api.rss_url)
            assertEquals("api-token", api.api_token)
            val rss = repo.getById(rssId)!!
            assertEquals("https://rss.example.com/feed", rss.rss_url)
            assertEquals("", rss.rss_token, "a legacy token is never copied into the RSS slot")
            assertEquals("https://rss.example.com/feed", rss.activeNewsConfig().baseUrl)
        } finally {
            driver.close()
        }
    }

    @Test
    fun legacyRssCredentialMovesIntoTheRssSlotAndStaysUsable() {
        withV57Database { driver, repo, id ->
            DatabaseMigration(driver, SettingRepository(DailySatoriDatabase(driver))).runMigrations()
            val migrated = repo.getById(id)!!
            assertEquals("https://rss.example.com/feed", migrated.rss_url)
            assertEquals("rss-secret", migrated.rss_token, "the legacy token belonged to the RSS subscription")
            assertEquals("", migrated.api_token, "an unconfigured API slot must not keep the RSS secret")
            assertEquals("", migrated.api_base_url)
            assertEquals("rss-secret", migrated.activeNewsConfig().token)
        }
    }

    @Test
    fun legacyApiCredentialStaysInTheApiSlot() {
        withV57Database(transport = "api") { driver, repo, id ->
            DatabaseMigration(driver, SettingRepository(DailySatoriDatabase(driver))).runMigrations()
            val migrated = repo.getById(id)!!
            assertEquals("https://api.example.com", migrated.api_base_url)
            assertEquals("api-secret", migrated.api_token)
            assertEquals("", migrated.rss_url)
            assertEquals("", migrated.rss_token)
            assertEquals("api-secret", migrated.activeNewsConfig().token)
        }
    }

    @Test
    fun aBuggyIntermediateV58SnapshotIsRepairedWithoutTouchingAConfiguredSlot() {
        // The previous V58 line left the legacy RSS token in api_token with api_base_url empty.
        withDbDriver { driver, db, repo ->
            val now = 1_800_000_000_000L
            db.dailySatoriQueries.insertRemoteNewsSource("legacy", "https://rss.example.com/feed", "rss-secret", 1, now, now)
            val id = repo.getAll().single().id
            db.dailySatoriQueries.updateRemoteNewsSourceTransport("rss", now, id)
            // The buggy V58 snapshot: RSS address set, RSS token empty, legacy token still in api_token.
            db.dailySatoriQueries.updateRemoteNewsSourceMode(
                "legacy", "https://rss.example.com/feed", "rss-secret", 1, "rss",
                "https://rss.example.com/feed", "", "", 0L, now, id,
            )
            val settings = SettingRepository(db)
            settings.upsert(SettingKeys.schemaVersion, "58")
            DatabaseMigration(driver, settings).runMigrations()
            val repaired = repo.getById(id)!!
            assertEquals("rss-secret", repaired.rss_token)
            assertEquals("", repaired.api_token)

            // A genuinely configured API slot is data: neither moved nor cleared by the repair.
            db.dailySatoriQueries.updateRemoteNewsSourceMode(
                "legacy", "https://rss.example.com/feed", "real-api", 1, "rss",
                "https://rss.example.com/feed", "", "https://api.example.com", 0L, now, id,
            )
            settings.upsert(SettingKeys.schemaVersion, "58")
            DatabaseMigration(driver, settings).runMigrations()
            val kept = repo.getById(id)!!
            assertEquals("real-api", kept.api_token)
            assertEquals("https://api.example.com", kept.api_base_url)
        }
    }

    @Test
    fun storedCredentialsAreOnlyReusedInsideTheirOwnOrigin() {
        assertTrue(sameNewsCredentialOrigin("https://feeds.example.com/a", "https://feeds.example.com/b?x=1"))
        assertTrue(!sameNewsCredentialOrigin("https://feeds.example.com/a", "http://feeds.example.com/a"))
        assertTrue(!sameNewsCredentialOrigin("https://feeds.example.com/a", "https://other.example.com/a"))
        assertTrue(!sameNewsCredentialOrigin("https://feeds.example.com:8443/a", "https://feeds.example.com/a"))
        assertEquals("secret", newsTokenForAddress("https://feeds.example.com/a", "secret", "secret", "https://feeds.example.com/b"))
        assertEquals("", newsTokenForAddress("https://feeds.example.com/a", "secret", "secret", "https://other.example.com/a"))
        // A first-time configuration of that mode may carry a freshly typed secret.
        assertEquals("typed", newsTokenForAddress("", "", "typed", "https://api.example.com"))
        assertEquals("typed", newsTokenForAddress("https://api.example.com", "", "typed", "https://other.example.com"))
    }

    private fun withV57Database(
        transport: String = "rss",
        block: suspend (JdbcSqliteDriver, RemoteNewsSourceRepository, Long) -> Unit,
    ) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val repo = RemoteNewsSourceRepository(db)
        val now = 1_800_000_000_000L
        val address = if (transport == "api") "https://api.example.com" else "https://rss.example.com/feed"
        db.dailySatoriQueries.insertRemoteNewsSource("legacy", address, "rss-secret", 1, now, now)
        val id = repo.getAll().single().id
        db.dailySatoriQueries.updateRemoteNewsSourceTransport(transport, now, id)
        if (transport == "api") {
            driver.execute(null, "UPDATE remote_news_source SET api_token = 'api-secret' WHERE id = " + id, 0)
        }
        driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN rss_url", 0)
        driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN rss_token", 0)
        driver.execute(null, "ALTER TABLE remote_news_source DROP COLUMN api_base_url", 0)
        SettingRepository(db).upsert(SettingKeys.schemaVersion, "57")
        try {
            block(driver, repo, id)
        } finally {
            driver.close()
        }
    }

    private fun withDbDriver(
        block: suspend (JdbcSqliteDriver, DailySatoriDatabase, RemoteNewsSourceRepository) -> Unit,
    ) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val db = DailySatoriDatabase(driver)
            block(driver, db, RemoteNewsSourceRepository(db))
        } finally {
            driver.close()
        }
    }

    private fun withDb(block: suspend (DailySatoriDatabase, RemoteNewsSourceRepository) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val db = DailySatoriDatabase(driver)
            block(db, RemoteNewsSourceRepository(db))
        } finally {
            driver.close()
        }
    }
}
