package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteFeedPreview
import com.dailysatori.service.remotenews.RemoteFeedPreviewEntry
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Access intents travel from the real creation / re-authorization entry through the OAuth callback
 * into one row write and the next sync. These tests never call the low-level switch helper only.
 */
class ContentAuthIntentRedTest {

    @Test
    fun newXApiSourceFromTheOAuthCallbackKeepsApiTransportAndCanSync() = runBlocking {
        withEnvironment { env ->
            val coordinator = env.xCoordinator()
            // Entry: "+ -> X 收藏 -> 使用 X API" for a brand-new source.
            val start = coordinator.startAuthorization(sourceId = null, intent = ExternalAuthIntent.create, transport = ContentTransportMode.API)
            val sourceId = coordinator.handleCallbackUrl(callbackUrl(start.requestId))

            val source = assertNotNull(env.sources.getById(sourceId))
            assertEquals(ExternalFavoriteProvider.X.id, source.provider)
            assertEquals("api", xFavoriteTransport(source.config_json), "the chosen API transport must be persisted")
            assertTrue(!source.usesXRssTransport())

            val connector = RecordingConnector()
            FavoriteSyncService(env.sources, env.items, FavoriteConnectorRegistry(listOf(connector)))
                .syncSource(sourceId, FavoriteSyncMode.sync)
            assertEquals(1, connector.calls, "a newly created API source must reach the connector")
        }
    }

    @Test
    fun reauthorizingAnExistingAccountNeverChangesItsActiveTransport() = runBlocking {
        withEnvironment { env ->
            val rssId = env.sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "42",
                accountName = "@alice",
                authJson = "{\"rss_url\":\"https://feed.example.com/x\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            val coordinator = env.xCoordinator()
            val start = coordinator.startAuthorization(sourceId = rssId, intent = ExternalAuthIntent.reauthorize, transport = null)
            coordinator.handleCallbackUrl(callbackUrl(start.requestId))

            val source = assertNotNull(env.sources.getById(rssId))
            assertTrue(source.usesXRssTransport(), "re-authorization must not switch the active transport")
            assertEquals("42", source.account_id)
            assertTrue(source.auth_json.contains("access-token"))
        }
    }

    @Test
    fun rssLocalSourceCanClaimTheVerifiedAccountOnlyWithExplicitConfirmation() = runBlocking {
        withEnvironment { env ->
            val localId = env.sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-rss-local-abc",
                accountName = "RSS",
                authJson = "{\"rss_url\":\"https://feed.example.com/x\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\",\"x_transport_generation\":2,\"custom_keep\":\"v\"}",
            )
            env.items.upsertDraft(localId, draft("111"))
            val coordinator = env.xCoordinator()

            val unconfirmed = coordinator.startAuthorization(
                sourceId = localId,
                intent = ExternalAuthIntent.switchTransport,
                transport = ContentTransportMode.API,
                claimLocalAccount = false,
            )
            assertTrue(runCatching { coordinator.handleCallbackUrl(callbackUrl(unconfirmed.requestId)) }.isFailure)
            assertTrue(assertNotNull(env.sources.getById(localId)).account_id.startsWith("x-rss-local-"))

            val confirmed = coordinator.startAuthorization(
                sourceId = localId,
                intent = ExternalAuthIntent.switchTransport,
                transport = ContentTransportMode.API,
                claimLocalAccount = true,
            )
            val claimedId = coordinator.handleCallbackUrl(callbackUrl(confirmed.requestId))
            assertEquals(localId, claimedId, "the claim updates the existing row instead of inserting a new one")
            val claimed = assertNotNull(env.sources.getById(localId))
            assertEquals("42", claimed.account_id)
            assertEquals("@alice", claimed.account_name)
            assertEquals(1L, env.items.countBySource(localId))
            assertTrue(
                claimed.config_json.contains("\"custom_keep\":\"v\""),
                "unrelated configuration survives the claim; only the old transport's cursors are dropped",
            )
            assertEquals("api", xFavoriteTransport(claimed.config_json))
        }
    }

    @Test
    fun xAuthorizationKeepsTheStoredRssSubscriptionAndOnlyReplacesTheApiCredential() = runBlocking {
        withEnvironment { env ->
            val rssId = env.sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "42",
                accountName = "@alice",
                authJson = "{\"access_token\":\"old-api\",\"rss_url\":\"https://private.example.com/x\",\"rss_token\":\"rss-secret\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            val coordinator = env.xCoordinator()

            // Plain re-authorization of an RSS subscription must keep RSS and rotate only the API token.
            val reauth = coordinator.startAuthorization(rssId, ExternalAuthIntent.reauthorize, null)
            coordinator.handleCallbackUrl(callbackUrl(reauth.requestId))
            val reauthorized = assertNotNull(env.sources.getById(rssId))
            assertTrue(reauthorized.usesXRssTransport(), "an RSS subscription stays RSS after re-authorization")
            assertEquals("https://private.example.com/x", xFavoritesRssSubscription(reauthorized.auth_json)?.url)
            assertEquals("rss-secret", xFavoritesRssSubscription(reauthorized.auth_json)?.token)
            assertTrue(reauthorized.auth_json.contains("access-token"), "the fresh API credential is written")
            assertTrue(!reauthorized.auth_json.contains("old-api"), "the superseded API token is replaced, not merged")

            // The same contract applies when the user adds the same account again from "+".
            val duplicate = coordinator.startAuthorization(null, ExternalAuthIntent.create, ContentTransportMode.API)
            val duplicateId = coordinator.handleCallbackUrl(callbackUrl(duplicate.requestId))
            assertEquals(rssId, duplicateId)
            val afterDuplicate = assertNotNull(env.sources.getById(rssId))
            assertEquals("https://private.example.com/x", xFavoritesRssSubscription(afterDuplicate.auth_json)?.url)
            assertEquals("rss-secret", xFavoritesRssSubscription(afterDuplicate.auth_json)?.token)
            assertEquals(1, env.sources.getAll().size)
            assertTrue(afterDuplicate.usesXRssTransport(), "adding the same account never silently switches an existing transport")

            // The explicit switch rewrites the transport and still keeps the subscription for a later return.
            val claimed = coordinator.startAuthorization(rssId, ExternalAuthIntent.switchTransport, ContentTransportMode.API, claimLocalAccount = false)
            coordinator.handleCallbackUrl(callbackUrl(claimed.requestId))
            val switched = assertNotNull(env.sources.getById(rssId))
            assertEquals("api", xFavoriteTransport(switched.config_json))
            assertEquals("https://private.example.com/x", xFavoritesRssSubscription(switched.auth_json)?.url)
            assertEquals("rss-secret", xFavoritesRssSubscription(switched.auth_json)?.token)
        }
    }

    @Test
    fun claimingAnAccountOwnedByAnotherRowIsRejectedAndChangesNothing() = runBlocking {
        withEnvironment { env ->
            env.sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "42",
                accountName = "@alice",
                authJson = """{"access_token":"existing"}""",
                enabled = true,
                configJson = """{"transport":"api"}""",
            )
            val localId = env.sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-rss-local-other",
                accountName = "RSS",
                authJson = "{\"rss_url\":\"https://feed.example.com/y\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            val before = assertNotNull(env.sources.getById(localId))
            val coordinator = env.xCoordinator()
            val conflicting = coordinator.startAuthorization(
                sourceId = localId,
                intent = ExternalAuthIntent.switchTransport,
                transport = ContentTransportMode.API,
                claimLocalAccount = true,
            )
            assertTrue(runCatching { coordinator.handleCallbackUrl(callbackUrl(conflicting.requestId)) }.isFailure)
            assertEquals(before.account_id, assertNotNull(env.sources.getById(localId)).account_id)
            assertTrue(assertNotNull(env.sources.getById(localId)).usesXRssTransport())
        }
    }

    @Test
    fun githubLocalRssSourceClaimsTheVerifiedAccountOnTheSameRow() = runBlocking {
        withEnvironment { env ->
            val localId = env.sources.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "github-rss-local-1",
                accountName = "RSS",
                authJson = "{\"access_token\":\"ghp_old\",\"github_rss_url\":\"https://feed.example.com/gh\"}",
                enabled = true,
                configJson = "{\"transport\":\"rss\"}",
            )
            env.items.upsertDraft(localId, githubDraft("https://github.com/o/r"))
            val service = GitHubStarsRssSwitchService(
                env.sources, env.items, GitHubStarsRssReader(),
                verifyApiCredential = { "gh-9" },
                authService = ExternalAccountAuthService(env.sources),
            )
            assertTrue(
                service.switchToApi(localId, confirmed = true, claimLocalAccount = false) is GitHubTransportSwitchResult.Failure,
            )
            assertTrue(assertNotNull(env.sources.getById(localId)).account_id.startsWith("github-rss-local-"))

            val ok = service.switchToApi(localId, confirmed = true, claimLocalAccount = true, verifiedAccountName = "octocat")
            assertTrue(ok is GitHubTransportSwitchResult.Success)
            val claimed = assertNotNull(env.sources.getById(localId))
            assertEquals("gh-9", claimed.account_id)
            assertEquals("octocat", claimed.account_name)
            assertEquals(1L, env.items.countBySource(localId))
            assertTrue(!claimed.usesGitHubRssTransport())
        }
    }

    @Test
    fun githubPreviewCountsAStarAlreadySavedByTheApi() = runBlocking {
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
            env.items.upsertDraft(sourceId, githubDraft("https://github.com/o/r").copy(externalId = "4242"))
            val service = GitHubStarsRssSwitchService(
                env.sources, env.items,
                GitHubStarsRssReader(readPreview = { _, _ ->
                    RemoteNewsResult.Success(
                        RemoteFeedPreview(
                            listOf(RemoteFeedPreviewEntry(
                                "https://github.com/o/r",
                                RemoteArticle(id = 1, title = "o/r", url = "https://github.com/o/r", summary = "s", content = "c"),
                            )),
                            1,
                        ),
                    )
                }),
                verifyApiCredential = { "gh-1" },
                authService = ExternalAccountAuthService(env.sources),
            )
            val preview = service.preview(sourceId, "https://feed.example.com/gh") as GitHubRssPreviewResult.Success
            assertEquals(1, preview.existingItems, "an API-saved star is not new just because its id differs")
            assertEquals(0, preview.newItems)
        }
    }

    private fun draft(id: String) = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.X.id,
        externalId = id,
        canonicalUrl = "https://x.com/alice/status/" + id,
        title = "t", text = "", authorName = "", sourceCreatedAt = null, favoritedAt = null,
        normalizedJson = "{}", contentHash = ("h-" + id).hashCode().toString(), aiInputHash = ("a-" + id).hashCode().toString(),
    )

    private fun githubDraft(url: String) = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.GITHUB.id,
        externalId = url, canonicalUrl = url, title = url, text = "", authorName = "",
        sourceCreatedAt = null, favoritedAt = null, normalizedJson = "{}",
        contentHash = ("h-" + url).hashCode().toString(), aiInputHash = ("a-" + url).hashCode().toString(),
    )

    private class RecordingConnector : FavoriteConnector {
        var calls = 0
        override val provider = ExternalFavoriteProvider.X.id
        override val capabilities = FavoriteConnectorCapabilities(
            maxPageSize = 10, defaultBackoffMinutes = 15, maxPagesPerRun = 1,
            maxItemsPerRun = 10, supportsFolders = false, supportsFavoritedAt = true,
            supportsWriteBack = false, supportsRefreshToken = false,
        )

        override suspend fun fetchPage(
            source: com.dailysatori.shared.db.External_favorite_source,
            cursor: String?, pageSize: Int, httpLogger: FavoriteSyncHttpLogger,
            taskId: Long?, shouldFetchDetail: FavoriteFetchDetailPolicy, sinceExternalId: String?,
        ): FavoriteFetchPage {
            calls += 1
            return FavoriteFetchPage(emptyList(), null)
        }
    }

    private class Env(
        val sources: ExternalFavoriteSourceRepository,
        val items: ExternalFavoriteItemRepository,
    ) {
        fun xCoordinator(): XOAuthCoordinator {
            val store = object : XOAuthSessionStore {
                private var session: XOAuthPendingSession? = null
                override fun save(session: XOAuthPendingSession) { this.session = session }
                override fun load(): XOAuthPendingSession? = session
                override fun clear() { session = null }
            }
            val engine = MockEngine { request ->
                val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                if (request.url.toString().contains("token")) {
                    respond(
                        content = """{"access_token":"access-token","refresh_token":"r","expires_in":7200}""",
                        status = HttpStatusCode.OK,
                        headers = json,
                    )
                } else {
                    respond(
                        content = """{"data":{"id":"42","name":"Alice","username":"alice"}}""",
                        status = HttpStatusCode.OK,
                        headers = json,
                    )
                }
            }
            return XOAuthCoordinator(
                clientId = "client",
                redirectUri = "dailysatori://oauth/x",
                httpClient = HttpClient(engine),
                sourceRepo = sources,
                sessionStore = store,
            )
        }
    }

    private fun callbackUrl(state: String): String =
        "dailysatori://oauth/x?code=code-" + state + "&state=" + state

    private fun withEnvironment(block: suspend (Env) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            val db = DailySatoriDatabase(driver)
            block(Env(ExternalFavoriteSourceRepository(db), ExternalFavoriteItemRepository(db)))
        } finally {
            driver.close()
        }
    }
}
