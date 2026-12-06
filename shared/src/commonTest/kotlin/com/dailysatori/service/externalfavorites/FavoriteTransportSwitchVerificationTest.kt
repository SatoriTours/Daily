package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adopting an official transport is accepted only when the stored credential answers for the very
 * account on the source row. A stale, foreign or unverifiable credential leaves the current
 * transport, its items and its credentials untouched.
 */
class FavoriteTransportSwitchVerificationTest {

    @Test
    fun xSwitchToApiRequiresAMatchingVerifiedAccount() = withRepos { sources, items, reader ->
        val sourceId = sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X 收藏",
            accountId = "42",
            accountName = "@alice",
            authJson = xFavoritesRssAuthJson("{\"access_token\":\"oauth-token\"}", "https://feed.example.com/x", ""),
            enabled = true,
            configJson = xFavoritesRssConfigJson("{}", 1),
        )
        items.upsertDraft(sourceId, draft("111", "https://x.com/alice/status/111"))

        // A credential that belongs to another account is refused, and nothing changes.
        val mismatch = XFavoritesRssSourceService(sources, items, reader, verifyApiCredential = { "99" })
            .switchToApi(sourceId, confirmed = true)
        assertEquals(XFavoritesRssErrorCode.account_mismatch, (mismatch as XFavoritesRssSwitchResult.Failure).code)
        assertRssWithCredential(sources, sourceId)
        assertEquals(1, items.countBySource(sourceId))

        // An unverifiable credential is refused too.
        val failed = XFavoritesRssSourceService(sources, items, reader, verifyApiCredential = { error("401") })
            .switchToApi(sourceId, confirmed = true)
        assertEquals(XFavoritesRssErrorCode.auth_failed, (failed as XFavoritesRssSwitchResult.Failure).code)
        assertRssWithCredential(sources, sourceId)

        // No verifier at all means the switch cannot be proven and must not be reported as done.
        val unproven = XFavoritesRssSourceService(sources, items, reader).switchToApi(sourceId, confirmed = true)
        assertEquals(XFavoritesRssErrorCode.credential_missing, (unproven as XFavoritesRssSwitchResult.Failure).code)
        assertRssWithCredential(sources, sourceId)

        // The verified account switches the same row: same id, same items, token kept.
        val ok = XFavoritesRssSourceService(sources, items, reader, verifyApiCredential = { "42" })
            .switchToApi(sourceId, confirmed = true)
        assertTrue(ok is XFavoritesRssSwitchResult.Success)
        val switched = sources.getById(sourceId)!!
        assertEquals(ExternalFavoriteProvider.X.id, switched.provider)
        assertEquals("42", switched.account_id)
        assertEquals(1L, items.countBySource(sourceId))
        assertTrue(switched.auth_json.contains("oauth-token"))
        assertTrue(!switched.usesXRssTransport())
        assertEquals("api", xFavoriteTransport(switched.config_json))
    }

    @Test
    fun githubSwitchToApiRequiresAMatchingVerifiedAccount() = withRepos { sources, items, _ ->
        val sourceId = sources.save(
            provider = ExternalFavoriteProvider.GITHUB.id,
            displayName = "GitHub Stars",
            accountId = "gh-1",
            accountName = "octocat",
            authJson = gitHubStarsRssAuthJson(githubAuthJson("ghp_token"), "https://feed.example.com/gh", ""),
            enabled = true,
            configJson = gitHubStarsRssConfigJson("{}", 1),
        )
        items.upsertDraft(sourceId, githubDraft("https://github.com/o/r"))

        val mismatch = GitHubStarsRssSwitchService(
            sources, items, GitHubStarsRssReader(),
            verifyApiCredential = { "gh-other" },
        ).switchToApi(sourceId, confirmed = true)
        assertTrue(mismatch is GitHubTransportSwitchResult.Failure)
        assertTrue(sources.getById(sourceId)!!.usesGitHubRssTransport())
        assertEquals(1L, items.countBySource(sourceId))

        val ok = GitHubStarsRssSwitchService(
            sources, items, GitHubStarsRssReader(),
            verifyApiCredential = { "gh-1" },
        ).switchToApi(sourceId, confirmed = true)
        assertTrue(ok is GitHubTransportSwitchResult.Success)
        val switched = sources.getById(sourceId)!!
        assertEquals("gh-1", switched.account_id)
        assertEquals("ghp_token", githubAccessToken(switched.auth_json))
        assertTrue(!switched.usesGitHubRssTransport())
        assertEquals(1L, items.countBySource(sourceId))
    }

    private fun assertRssWithCredential(sources: ExternalFavoriteSourceRepository, sourceId: Long) {
        val source = sources.getById(sourceId)!!
        assertTrue(source.usesXRssTransport(), "a failed switch must keep the RSS transport")
        assertTrue(source.auth_json.contains("oauth-token"))
        assertEquals("42", source.account_id)
    }

    private fun draft(id: String, url: String) = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.X.id,
        externalId = id,
        canonicalUrl = url,
        title = url,
        text = "",
        authorName = "",
        sourceCreatedAt = null,
        favoritedAt = null,
        normalizedJson = "{}",
        contentHash = sha256Hex(url),
        aiInputHash = sha256Hex("ai" + url),
    )

    private fun githubDraft(url: String) = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.GITHUB.id,
        externalId = url,
        canonicalUrl = url,
        title = url,
        text = "",
        authorName = "",
        sourceCreatedAt = null,
        favoritedAt = null,
        normalizedJson = "{}",
        contentHash = sha256Hex(url),
        aiInputHash = sha256Hex("ai" + url),
    )

    private fun withRepos(block: suspend (ExternalFavoriteSourceRepository, ExternalFavoriteItemRepository, XFavoritesRssReader) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val db = DailySatoriDatabase(driver)
            val reader = XFavoritesRssReader(RemoteNewsService(HttpClient(MockEngine { respond("") })))
            block(ExternalFavoriteSourceRepository(db), ExternalFavoriteItemRepository(db), reader)
        } finally {
            driver.close()
        }
    }
}
