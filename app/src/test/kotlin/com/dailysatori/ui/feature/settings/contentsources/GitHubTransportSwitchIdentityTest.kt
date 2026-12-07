package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.ExternalAccountAuthService
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.GitHubRssPreviewResult
import com.dailysatori.service.externalfavorites.GitHubStarsRssReader
import com.dailysatori.service.externalfavorites.GitHubStarsRssSwitchService
import com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult
import com.dailysatori.service.externalfavorites.usesGitHubRssTransport
import com.dailysatori.service.remotenews.RemoteFeedPreview
import com.dailysatori.service.remotenews.RemoteFeedPreviewEntry
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Switching protocol must stay on the row the user opened. A focused source passes its own id into the
 * preview/confirmation, so RSS<->API never creates a second subscription, and an RSS subscription can
 * switch back to the API with a token typed for that switch.
 */
class GitHubTransportSwitchIdentityTest {
    private val feedUrl = "https://rss.example.test/private/stars?token=secret"

    @Test
    fun aFocusedGithubSourceSwitchesToRssOnTheSameRow() = runBlocking {
        withDb { sources, items ->
            val sourceId = apiGitHubSource(sources)
            val service = switchService(sources, items) { _, _ -> RemoteNewsResult.Success(preview(3)) }

            val preview = service.preview(sourceId, feedUrl)
            assertTrue(preview is GitHubRssPreviewResult.Success, "a bound preview is produced: " + preview)
            val switched = service.switchToRss(
                sourceId,
                feedUrl,
                confirmed = true,
                previewToken = (preview as GitHubRssPreviewResult.Success).confirmationToken,
            )

            assertTrue(switched is GitHubTransportSwitchResult.Success, "the same row switches: " + switched)
            assertEquals(1, sources.getAll().size, "the source is switched, not duplicated")
            val stored = sources.getById(sourceId)!!
            assertTrue(stored.usesGitHubRssTransport(), "the requested protocol became current")
        }
    }

    @Test
    fun anRssSourceSwitchesBackToApiWithTheTokenTypedForThatSwitch() = runBlocking {
        withDb { sources, items ->
            val sourceId = rssGitHubSource(sources)
            var verifiedToken: String? = null
            val service = GitHubStarsRssSwitchService(
                sources,
                items,
                GitHubStarsRssReader(readPreview = { _, _ -> RemoteNewsResult.Success(preview(3)) }),
                verifyApiCredential = { token -> verifiedToken = token; "42" },
                authService = ExternalAccountAuthService(sources),
            )

            // A local RSS row has no platform account, so the confirm dialog claims it explicitly.
            val switched = service.switchToApi(
                sourceId,
                confirmed = true,
                claimLocalAccount = true,
                apiToken = "typed-token",
            )

            assertTrue(switched is GitHubTransportSwitchResult.Success, "the typed token is accepted: " + switched)
            assertEquals("typed-token", verifiedToken, "the typed token is the one verified")
            assertFalse(sources.getById(sourceId)!!.usesGitHubRssTransport(), "the row now pulls the API")
            assertEquals(1, sources.getAll().size)
        }
    }

    @Test
    fun aRejectedTokenKeepsTheCurrentRssProtocol() = runBlocking {
        withDb { sources, items ->
            val sourceId = rssGitHubSource(sources)
            val service = GitHubStarsRssSwitchService(
                sources,
                items,
                GitHubStarsRssReader(readPreview = { _, _ -> RemoteNewsResult.Success(preview(3)) }),
                verifyApiCredential = { throw IllegalStateException("401") },
                authService = ExternalAccountAuthService(sources),
            )

            val switched = service.switchToApi(
                sourceId,
                confirmed = true,
                claimLocalAccount = true,
                apiToken = "bad-token",
            )

            assertTrue(switched is GitHubTransportSwitchResult.Failure, "an invalid token cannot switch")
            assertTrue(sources.getById(sourceId)!!.usesGitHubRssTransport(), "the RSS pull stays in place")
            assertEquals(1, sources.getAll().size)
        }
    }

    private fun preview(entries: Int): RemoteFeedPreview = RemoteFeedPreview(
        entries = (1..entries).map { RemoteFeedPreviewEntry(link = "https://github.com/owner/repo" + it, article = null) },
        entryCount = entries,
    )

    private fun switchService(
        sources: ExternalFavoriteSourceRepository,
        items: ExternalFavoriteItemRepository,
        preview: suspend (com.dailysatori.service.remotenews.RemoteNewsConfigValues, Int) -> RemoteNewsResult<RemoteFeedPreview>,
    ): GitHubStarsRssSwitchService = GitHubStarsRssSwitchService(
        sources,
        items,
        GitHubStarsRssReader(readPreview = preview),
        verifyApiCredential = { "42" },
        authService = ExternalAccountAuthService(sources),
    )

    private fun apiGitHubSource(sources: ExternalFavoriteSourceRepository): Long = sources.save(
        provider = ExternalFavoriteProvider.GITHUB.id,
        displayName = "GitHub Stars",
        accountId = "gh-42",
        accountName = "octocat",
        authJson = """{"access_token":"stored-token"}""",
        configJson = """{"transport":"api"}""",
    )

    private fun rssGitHubSource(sources: ExternalFavoriteSourceRepository): Long {
        val id = sources.save(
            provider = ExternalFavoriteProvider.GITHUB.id,
            displayName = "GitHub Stars",
            accountId = "github-rss-local-1",
            accountName = "RSS",
            authJson = "{}",
            configJson = """{"transport":"api"}""",
        )
        sources.switchToRssTransport(
            id = id,
            authJson = """{"rss_url":"$feedUrl"}""",
            configJson = """{"transport":"rss","github_rss_generation":1}""",
        )
        return id
    }

    private fun withDb(block: suspend (ExternalFavoriteSourceRepository, ExternalFavoriteItemRepository) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val db = DailySatoriDatabase(driver)
            block(ExternalFavoriteSourceRepository(db), ExternalFavoriteItemRepository(db))
        } finally {
            driver.close()
        }
    }
}
