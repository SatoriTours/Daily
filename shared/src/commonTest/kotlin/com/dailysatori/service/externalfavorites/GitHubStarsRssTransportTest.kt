package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteFeedPreview
import com.dailysatori.service.remotenews.RemoteFeedPreviewEntry
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GitHubStarsRssTransportTest {

    @Test
    fun feedEntriesBecomeStarDraftsWithoutInventingTheAccount() = runBlocking {
        val reader = readerOf { preview(listOf("https://github.com/o/r", "https://github.com/o/two")) }
        val result = reader.read(GitHubStarsRssSubscription("https://feed.example.com/gh", ""))
        assertTrue(result is GitHubStarsRssReadResult.Success)
        result as GitHubStarsRssReadResult.Success
        assertEquals(2, result.entries.size)
        val draft = result.entries.first().toDraft()
        assertEquals(ExternalFavoriteProvider.GITHUB.id, draft.provider)
        assertEquals("https://github.com/o/r", draft.externalId)
        assertEquals("https://github.com/o/r", draft.canonicalUrl)
        assertEquals("", draft.authorName, "a repository owner is never the stars account")
        assertEquals(null, draft.favoritedAt, "a feed cannot prove when the star happened")
        assertFalse(draft.normalizedJson.contains("access_token"))
    }

    @Test
    fun xFeedIsRefusedInsteadOfBeingRelabelledAsStars() = runBlocking {
        val reader = readerOf { preview(listOf("https://x.com/someone/status/1")) }
        val result = reader.read(GitHubStarsRssSubscription("https://feed.example.com/gh", ""))
        assertEquals(GitHubStarsRssErrorCode.not_github_feed, (result as GitHubStarsRssReadResult.Failure).code)
    }

    @Test
    fun activityCommitsAndProfilesAreNotAcceptedAsStars() = runBlocking {
        val commitFeed = readerOf { preview(listOf("https://github.com/torvalds/linux/commit/abc123")) }
        assertEquals(
            GitHubStarsRssErrorCode.not_github_feed,
            (commitFeed.read(GitHubStarsRssSubscription("https://feed.example.com/gh", "")) as GitHubStarsRssReadResult.Failure).code,
        )
        val profileFeed = readerOf { preview(listOf("https://github.com/torvalds")) }
        assertEquals(
            GitHubStarsRssErrorCode.not_github_feed,
            (profileFeed.read(GitHubStarsRssSubscription("https://feed.example.com/gh", "")) as GitHubStarsRssReadResult.Failure).code,
        )
        val blogFeed = readerOf { preview(listOf("https://blog.example.com/post")) }
        assertEquals(
            GitHubStarsRssErrorCode.not_github_feed,
            (blogFeed.read(GitHubStarsRssSubscription("https://feed.example.com/gh", "")) as GitHubStarsRssReadResult.Failure).code,
        )
        val issueFeed = readerOf { preview(listOf("https://github.com/o/r/issues/12")) }
        assertEquals(
            GitHubStarsRssErrorCode.not_github_feed,
            (issueFeed.read(GitHubStarsRssSubscription("https://feed.example.com/gh", "")) as GitHubStarsRssReadResult.Failure).code,
        )
    }

    @Test
    fun aStarAlreadySavedByTheApiIsNotDuplicatedByTheFeed() = runBlocking {
        withEnvironment { env ->
            val sourceId = env.sources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "gh-1",
                accountName = "octocat",
                authJson = githubAuthJson("ghp_token"),
                enabled = true,
                configJson = """{"transport":"api"}""",
            )
            // Stored by the official API: numeric repository id, canonical html URL.
            env.items.upsertDraft(sourceId, starDraft(externalId = "4242", url = "https://github.com/o/r"))
            val service = FavoriteSyncService(
                env.sources,
                env.items,
                FavoriteConnectorRegistry(listOf(FeedConnector(starDraft(externalId = "https://github.com/o/r", url = "https://github.com/o/r")))),
            )
            service.syncSource(sourceId, FavoriteSyncMode.sync)

            assertEquals(1L, env.items.countBySource(sourceId), "the same star must stay one saved item")
            assertNotNull(env.items.getBySourceExternalId(sourceId, "4242"), "the API identity is reused, not replaced")
        }
    }

    private fun starDraft(externalId: String, url: String) = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.GITHUB.id,
        externalId = externalId,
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

    private class FeedConnector(private val draft: ExternalFavoriteItemDraft) : FavoriteConnector {
        override val provider = ExternalFavoriteProvider.GITHUB.id
        override val capabilities = FavoriteConnectorCapabilities(
            maxPageSize = 100, defaultBackoffMinutes = 15, maxPagesPerRun = 50,
            maxItemsPerRun = 1000, supportsFolders = false, supportsFavoritedAt = true,
            supportsWriteBack = false, supportsRefreshToken = false,
        )

        override suspend fun fetchPage(
            source: External_favorite_source,
            cursor: String?,
            pageSize: Int,
            httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?,
            shouldFetchDetail: FavoriteFetchDetailPolicy,
            sinceExternalId: String?,
        ): FavoriteFetchPage = FavoriteFetchPage(listOf(draft), null)
    }

    @Test
    fun entriesWithoutHttpLinksAreUnverified() = runBlocking {
        val reader = readerOf {
            RemoteNewsResult.Success(RemoteFeedPreview(listOf(RemoteFeedPreviewEntry(null, null)), 1))
        }
        val result = reader.read(GitHubStarsRssSubscription("https://feed.example.com/gh", ""))
        result as GitHubStarsRssReadResult.Success
        assertEquals(1, result.unverifiedEntries)
        assertTrue(result.entries.isEmpty())
    }

    @Test
    fun createKeepsLocalAccountIdentityAndRollsBackAFailedApiSwitch() = runBlocking {
        withEnvironment { env ->
            val preview = env.switchService.previewNew("https://feed.example.com/gh") as GitHubRssPreviewResult.Success
            val created = env.switchService.createFromPreview(preview.confirmationToken, "https://feed.example.com/gh", confirmed = true)
            assertTrue(created is GitHubRssCreateResult.Created)
            val sourceId = (created as GitHubRssCreateResult.Created).sourceId
            val source = assertNotNull(env.sources.getById(sourceId))
            assertEquals("RSS", source.account_name)
            assertTrue(source.usesGitHubRssTransport())
            assertTrue(source.account_id.startsWith("github-rss-local-"))

            // No GitHub token is stored, so switching back to the API must fail and change nothing.
            val failed = env.switchService.switchToApi(sourceId, confirmed = true)
            assertTrue(failed is GitHubTransportSwitchResult.Failure)
            assertEquals(GitHubStarsRssErrorCode.credential_missing, (failed as GitHubTransportSwitchResult.Failure).code)
            assertTrue(assertNotNull(env.sources.getById(sourceId)).usesGitHubRssTransport())
        }
    }

    @Test
    fun switchToRssKeepsTokenAndItemsAndRejectsAChangedFeed() = runBlocking {
        withEnvironment { env ->
            env.feed.clear()
            env.feed.addAll(listOf("https://github.com/o/one", "https://github.com/o/r"))
            val sourceId = env.sources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "gh-1",
                accountName = "octocat",
                authJson = githubAuthJson("ghp_token"),
                enabled = true,
                configJson = "{}",
            )
            env.seedItem(sourceId, "https://github.com/o/existing")
            val preview = env.switchService.preview(sourceId, "https://feed.example.com/gh") as GitHubRssPreviewResult.Success
            val switched = env.switchService.switchToRss(
                sourceId,
                "https://feed.example.com/gh",
                confirmed = true,
                previewToken = preview.confirmationToken,
            )
            assertTrue(switched is GitHubTransportSwitchResult.Success)
            val after = assertNotNull(env.sources.getById(sourceId))
            assertTrue(after.usesGitHubRssTransport())
            assertTrue(after.auth_json.contains("ghp_token"), "the API token must survive a transport switch")
            assertEquals("octocat", after.account_name, "the account identity never moves to a feed entry")
            assertEquals(1, env.items.countBySource(sourceId))

            // A second preview whose feed changed is refused and the stored transport stays.
            val changed = env.switchService.preview(sourceId, "https://feed.example.com/other") as GitHubRssPreviewResult.Success
            env.feed.clear()
            env.feed.addAll(listOf("https://github.com/o/one", "https://github.com/o/three"))
            val rejected = env.switchService.switchToRss(
                sourceId,
                "https://feed.example.com/other",
                confirmed = true,
                previewToken = changed.confirmationToken,
            )
            assertEquals(GitHubStarsRssErrorCode.feed_changed, (rejected as GitHubTransportSwitchResult.Failure).code)
            val unchanged = assertNotNull(env.sources.getById(sourceId))
            assertEquals("https://feed.example.com/gh", gitHubStarsRssSubscription(unchanged.auth_json)?.url)
        }
    }

    private fun readerOf(read: suspend () -> RemoteNewsResult<RemoteFeedPreview>): GitHubStarsRssReader =
        GitHubStarsRssReader(readPreview = { _, _ -> read() })

    private fun previewOf(links: List<String>) = RemoteNewsResult.Success(
        RemoteFeedPreview(
            entries = links.mapIndexed { index, link ->
                RemoteFeedPreviewEntry(link, RemoteArticle(id = index + 1L, title = link, url = link, summary = "s", content = "c"))
            },
            entryCount = links.size,
        ),
    )

    private fun preview(links: List<String>) = previewOf(links)

    private class Env(
        val driver: JdbcSqliteDriver,
        val db: DailySatoriDatabase,
        val sources: ExternalFavoriteSourceRepository,
        val items: ExternalFavoriteItemRepository,
        val switchService: GitHubStarsRssSwitchService,
        val feed: MutableList<String>,
    ) {
        fun seedItem(sourceId: Long, url: String) {
            items.upsertDraft(
                sourceId,
                ExternalFavoriteItemDraft(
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
                ),
            )
        }
    }

    private fun withEnvironment(block: suspend (Env) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val sources = ExternalFavoriteSourceRepository(db)
        val items = ExternalFavoriteItemRepository(db)
        val feed = mutableListOf("https://github.com/o/r")
        val service = GitHubStarsRssSwitchService(
            sources,
            items,
            GitHubStarsRssReader(readPreview = { _, _ -> previewOf(feed.toList()) }),
        )
        val env = Env(driver, db, sources, items, service, feed)
        try {
            block(env)
        } finally {
            driver.close()
        }
    }
}
