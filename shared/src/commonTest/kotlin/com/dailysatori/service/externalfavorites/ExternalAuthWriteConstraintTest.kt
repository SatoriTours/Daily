package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * One write constraint for every API credential writer: the stored row keeps its RSS subscription,
 * the API credential is replaced wholesale, and an unusable document writes nothing at all.
 */
class ExternalAuthWriteConstraintTest {

    @Test
    fun githubRefreshRotatesTheApiTokenAndKeepsTheRssSubscription() {
        withRepos { repo ->
            val id = repo.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "9001",
                accountName = "octocat",
                authJson = "{\"access_token\":\"old-api\",\"github_rss_url\":\"https://private.example.com/gh\",\"github_rss_token\":\"rss-secret\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            val ok = repo.applyAuthorization(
                id = id,
                accountId = "9001",
                accountName = "octocat",
                authJson = "{\"access_token\":\"rotated-api\"}",
                configJson = "{\"transport\":\"rss\"}",
            )
            assertTrue(ok)
            val source = repo.getById(id)!!
            assertEquals("rotated-api", jsonField(source.auth_json, "access_token"))
            assertFalse(source.auth_json.contains("old-api"))
            assertEquals("https://private.example.com/gh", jsonField(source.auth_json, "github_rss_url"))
            assertEquals("rss-secret", jsonField(source.auth_json, "github_rss_token"))

            // Refresh path (XBookmarksConnector / bookmark refresh) uses updateAuthJson: same constraint.
            repo.updateAuthJson(id, "{\"access_token\":\"refreshed-api\"}")
            val refreshed = repo.getById(id)!!
            assertEquals("refreshed-api", jsonField(refreshed.auth_json, "access_token"))
            assertEquals("rss-secret", jsonField(refreshed.auth_json, "github_rss_token"))
        }
    }

    @Test
    fun anXrssRowNeverGetsItsRssCredentialOverwrittenByARefresh() {
        withRepos { repo ->
            val id = repo.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "42",
                accountName = "@alice",
                authJson = "{\"access_token\":\"old-api\",\"rss_url\":\"https://private.example.com/x\",\"rss_token\":\"rss-secret\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            val before = repo.getById(id)!!.auth_json
            repo.updateAuthJson(id, "{\"access_token\":\"refreshed-api\"}")
            assertEquals(before, repo.getById(id)!!.auth_json, "an RSS row is not refreshed through the API writer")
        }
    }

    @Test
    fun anUnusableCredentialDocumentWritesNothing() {
        withRepos { repo ->
            val id = repo.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "9001",
                accountName = "octocat",
                authJson = "{\"access_token\":\"old\",\"github_rss_url\":\"https://private.example.com/gh\",\"github_rss_token\":\"rss-secret\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            val before = repo.getById(id)!!
            val applied = repo.applyAuthorization(
                id = id,
                accountId = "9001",
                accountName = "octocat",
                authJson = "not-json",
                configJson = "{\"transport\":\"api\"}",
            )
            assertFalse(applied)
            val after = repo.getById(id)!!
            assertEquals(before.auth_json, after.auth_json)
            assertEquals(before.config_json, after.config_json)
        }
    }

    private fun jsonField(authJson: String, key: String): String? = runCatching {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(authJson)
            as kotlinx.serialization.json.JsonObject
        (root[key] as? kotlinx.serialization.json.JsonPrimitive)?.content
    }.getOrNull()

    private fun withRepos(block: (ExternalFavoriteSourceRepository) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            block(ExternalFavoriteSourceRepository(DailySatoriDatabase(driver)))
        } finally {
            driver.close()
        }
    }
}
