package com.dailysatori.service.contentsource

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkResult
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteItemDraft
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.FavoriteConnector
import com.dailysatori.service.externalfavorites.FavoriteConnectorCapabilities
import com.dailysatori.service.externalfavorites.FavoriteConnectorRegistry
import com.dailysatori.service.externalfavorites.FavoriteFetchDetailPolicy
import com.dailysatori.service.externalfavorites.FavoriteFetchPage
import com.dailysatori.service.externalfavorites.FavoriteSyncHttpLogger
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.FavoriteSyncService
import com.dailysatori.service.externalfavorites.sha256Hex
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Identity rules of the content source list: a row is a logical source, protocols are transports,
 * and two subscriptions are merged only when the user explicitly links them. Shared article URLs are
 * never accepted as proof that two sources are the same account.
 */
class ContentSourceIdentityTest {

    @Test
    fun urlNormalizationIgnoresSyntaxOnlyNotDifferentAddresses() {
        assertEquals("https://x.com/alice/status/7", normalizeContentUrl("https://mobile.twitter.com/alice/status/7?s=20"))
        assertEquals("https://github.com/o/r", normalizeContentUrl("https://www.GitHub.com/o/r/"))
        assertEquals("https://github.com/o/r", normalizeContentUrl("https://github.com/o/r#readme"))
        assertNull(normalizeContentUrl("github.com/o/r"))
        assertNull(normalizeContentUrl("not a url"))
    }

    @Test
    fun twoSidesWithIdenticalUrlsAreNeverLinkedOrSuppressedAutomatically() = withEnvironment { env ->
        // A timeline with exactly the three posts the account bookmarked, and a second account that
        // saved the same posts: content overlap says nothing about who owns which source.
        val alice = env.saveXAccount("x-@alice", "@alice")
        val bob = env.saveXAccount("x-@bob", "@bob")
        env.addFavoriteItems(alice, listOf("https://x.com/alice/status/1", "https://x.com/alice/status/2", "https://x.com/alice/status/3"))
        env.addFavoriteItems(bob, listOf("https://x.com/alice/status/1", "https://x.com/alice/status/2", "https://x.com/alice/status/3"))
        val timeline = env.saveNews("x时间轴", listOf("https://x.com/alice/status/1", "https://x.com/alice/status/2", "https://x.com/alice/status/3"))
        val favoritesFeed = env.saveNews("x收藏", listOf("https://x.com/alice/status/1", "https://x.com/alice/status/2", "https://x.com/alice/status/3"))

        // Opening the list is a pure read: no link row may be inferred from the stored history.
        repeat(2) { env.registry.load() }

        assertTrue(env.links.all().isEmpty())
        assertFalse(env.linkService.suppressesExternalSync(alice))
        assertFalse(env.linkService.suppressesRemoteSync(timeline))
        val rows = env.registry.load()
        assertEquals(4, rows.size)
        assertEquals(0, rows.count { it.linkId != null })
        assertEquals(ContentSourceKind.NEWS_FEED, rows.single { it.remoteSourceId == timeline }.kind)
        assertEquals(ContentSourceKind.NEWS_FEED, rows.single { it.remoteSourceId == favoritesFeed }.kind)
    }

    @Test
    fun explicitLinkPicksOnePullingSideAndSurvivesReopenWithoutRebindingAfterUnlink() = withEnvironment { env ->
        val account = env.saveXAccount("x-@alice", "@alice")
        val news = env.saveNews("x收藏", listOf("https://x.com/alice/status/1"))
        env.addFavoriteItems(account, listOf("https://x.com/alice/status/1", "https://x.com/alice/status/2"))

        val linked = env.linkService.link(account, news, ContentSourceLinkSide.REMOTE)
        assertTrue(linked is ContentSourceLinkResult.Linked)
        val linkId = (linked as ContentSourceLinkResult.Linked).link.id

        // Reopening the list (a fresh registry) reads the persisted choice and keeps both histories.
        val reopened = ContentSourceRegistry(env.sources, env.items, env.remoteSources, env.remoteItems, env.links)
        val merged = reopened.load().single()
        assertEquals(account, merged.externalSourceId)
        assertEquals(news, merged.remoteSourceId)
        assertEquals(ContentSourceLinkSide.REMOTE.value, merged.linkActiveSide)
        assertEquals(ContentTransportMode.RSS, merged.activeTransport)
        assertTrue(merged.syncSuppressed)
        assertEquals(
            1L,
            merged.itemCount,
            "the row counts the pulling side: external=" + env.items.countBySource(account) +
                " remote=" + env.remoteItems.countBySource(news) + " side=" + merged.linkActiveSide +
                " twin=" + merged.remoteSourceId + " transports=" + merged.transports,
        )
        assertEquals(2L, merged.otherSideItemCount, "the other side keeps its own count, not a merged total")
        // The counterpart's name belongs to the menu and the detail page, not to the row status line.
        assertNull(merged.statusArg, "the news owner reports its own state instead of 'synced by …'")
        assertEquals(ContentSourceRegistry.STATUS_ENABLED, merged.statusKey)
        assertEquals("x收藏", merged.linkedLabel)
        assertEquals(2, env.items.countBySource(account))
        assertEquals(1, env.remoteItems.countBySource(news))

        // Switching the pulling side changes both the row status and which sync is suppressed.
        env.linkService.setActiveSide(linkId, ContentSourceLinkSide.EXTERNAL)
        val switched = reopened.load().single()
        assertEquals(ContentSourceLinkSide.EXTERNAL.value, switched.linkActiveSide)
        assertEquals(ContentTransportMode.API, switched.activeTransport)
        assertFalse(switched.syncSuppressed)
        assertEquals(2L, switched.itemCount)
        assertEquals(1L, switched.otherSideItemCount)
        assertNull(switched.statusArg, "the account owner reports its own health, not the news source name")
        assertEquals("x收藏", switched.linkedLabel)
        assertTrue(env.linkService.suppressesRemoteSync(news))
        assertFalse(env.linkService.suppressesExternalSync(account))

        env.links.unlink(linkId)
        // Reloading after an explicit unlink must not silently rebind the same pair.
        repeat(2) { env.registry.load() }
        assertEquals(2, env.registry.load().size)
        assertNull(env.links.byExternal(account))
        assertFalse(env.linkService.suppressesRemoteSync(news))
    }

    @Test
    fun linkedRowReflectsThePullingSideInsteadOfTheStoppedAccountState() = withEnvironment { env ->
        val account = env.saveXAccount("x-@paused", "@paused")
        env.sources.markPaused(account)
        val news = env.saveNews("x收藏", listOf("https://x.com/paused/status/1"))
        env.linkService.link(account, news, ContentSourceLinkSide.REMOTE)

        val row = env.registry.load().single()
        // The row reports its own state ("enabled"); which side pulls is visible from the menu and the
        // detail page, so the list never repeats "synced by <name>".
        assertEquals(ContentSourceRegistry.STATUS_ENABLED, row.statusKey)
        assertNull(row.statusArg)
        assertFalse(row.needsAttention)
        assertEquals(ContentTransportMode.RSS, row.activeTransport)
        assertEquals("x收藏", row.linkedLabel)

        // The news side being disabled is the state that actually blocks pulling.
        env.remoteSources.save(news, "x收藏", "https://news.example.com/feed", "", enabled = false)
        val disabled = env.registry.load().single()
        assertEquals(ContentSourceRegistry.STATUS_DISABLED, disabled.statusKey)
        assertNull(disabled.statusArg)
        assertTrue(disabled.needsAttention)
    }

    @Test
    fun legacyXWithoutARecordedTransportIsNotReportedAsApi() = withEnvironment { env ->
        val legacy = env.sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X 收藏",
            accountId = "x-@jimxl",
            accountName = "@jimxl",
            authJson = """{"access_token":"tok"}""",
            enabled = true,
            configJson = """{"history_complete":true}""",
        )
        val row = env.registry.load().single { it.externalSourceId == legacy }
        assertNull(row.activeTransport)
        assertEquals(ContentSourceRegistry.STATUS_PICK_TRANSPORT, row.statusKey)
        assertTrue(row.needsAttention)
    }

    @Test
    fun newsSourcesOnOneHostStayIndependentAndApiTransportIsTheirOwnMode() = withEnvironment { env ->
        val rss = env.saveNews("爱马仕", listOf("https://x.com/a/status/1"))
        val api = env.saveNews("远程新闻", emptyList(), transport = REMOTE_NEWS_TRANSPORT_API)
        val rows = env.registry.load()
        assertEquals(2, rows.size, "same platform and host must not collapse into one source")
        assertEquals(ContentTransportMode.RSS, rows.single { it.remoteSourceId == rss }.activeTransport)
        assertEquals(ContentTransportMode.API, rows.single { it.remoteSourceId == api }.activeTransport)
        assertEquals("API", transportLabel(ContentTransportMode.API))
    }

    @Test
    fun localRssSourceDoesNotRepeatItsProtocolAsAnAccountName() = withEnvironment { env ->
        val localId = env.sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X 收藏",
            accountId = "x-rss-local-abc123",
            accountName = "RSS",
            authJson = """{"rss_url":"https://feed.example.com/x"}""",
            enabled = true,
            configJson = """{"transport":"rss"}""",
        )
        val row = env.registry.load().single { it.externalSourceId == localId }
        assertEquals("", row.accountLabel)
        assertEquals(listOf(ContentTransportMode.RSS), row.transports)
    }

    @Test
    fun xRssListDistinguishesLegacyRestoreAndFailureFromTrueReconnectAndPause() = withEnvironment { env ->
        val privateAddress = "https://feed.example.com/x?token=fixture"
        val sourceId = env.sources.save(
            provider = "x", displayName = "X 收藏", accountId = "x-test", accountName = "@tester",
            authJson = """{"rss_url":"$privateAddress"}""", configJson = """{"transport":"rss"}""",
            status = "auth_check_required",
        )
        env.addFavoriteItems(sourceId, listOf("https://x.com/tester/status/1"))
        fun row() = env.registry.load().single()
        assertEquals(ContentSourceRegistry.STATUS_NEVER_SYNCED, row().statusKey)
        assertFalse(row().needsAttention)
        assertEquals(1L, row().itemCount)
        assertFalse(row().toString().contains(privateAddress))

        env.sources.markSyncFailed(sourceId, "auth_failed", "旧的 RSS 访问错误", "auth_required")
        assertEquals(ContentSourceRegistry.STATUS_FAILING, row().statusKey)
        assertTrue(row().needsAttention)

        env.sources.markSyncFailed(sourceId, "rss_auth_failed", "订阅入口拒绝访问", "auth_required")
        assertEquals(ContentSourceRegistry.STATUS_NEEDS_AUTH, row().statusKey)
        assertTrue(row().needsAttention)

        env.sources.markPaused(sourceId)
        assertEquals(ContentSourceRegistry.STATUS_PAUSED, row().statusKey)
        assertFalse(row().needsAttention)
    }

    @Test
    fun linkedPullingSideIsTheOnlyOneThatSyncs() {
        withEnvironment { env ->
            val account = env.saveXAccount("x-@alice", "@alice")
            val news = env.saveNews("x收藏", listOf("https://x.com/alice/status/1"))
            env.linkService.link(account, news, ContentSourceLinkSide.REMOTE)
            val connector = CountingConnector()
            val service = FavoriteSyncService(
                env.sources,
                env.items,
                FavoriteConnectorRegistry(listOf(connector)),
                linkService = env.linkService,
            )
            service.syncSource(account, FavoriteSyncMode.sync)
            assertEquals(0, connector.calls, "a linked inactive account must never pull the same content")
        }
    }

    private class CountingConnector : FavoriteConnector {
        var calls = 0
        override val provider = ExternalFavoriteProvider.X.id
        override val capabilities = FavoriteConnectorCapabilities(
            maxPageSize = 10, defaultBackoffMinutes = 15, maxPagesPerRun = 1,
            maxItemsPerRun = 10, supportsFolders = false, supportsFavoritedAt = true,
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
        ): FavoriteFetchPage {
            calls += 1
            return FavoriteFetchPage(emptyList(), null)
        }
    }

    private class Env(
        val driver: JdbcSqliteDriver,
        val db: DailySatoriDatabase,
        val sources: ExternalFavoriteSourceRepository,
        val items: ExternalFavoriteItemRepository,
        val remoteSources: RemoteNewsSourceRepository,
        val remoteItems: RemoteArticleSyncRepository,
        val links: ContentSourceLinkRepository,
        val linkService: ContentSourceLinkService,
        val articleSync: RemoteArticleSyncService,
        val registry: ContentSourceRegistry,
    ) {
        fun saveXAccount(accountId: String, accountName: String): Long = sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X 收藏",
            accountId = accountId,
            accountName = accountName,
            authJson = """{"access_token":"token"}""",
            enabled = true,
            configJson = """{"transport":"api"}""",
        )

        fun addFavoriteItems(sourceId: Long, urls: List<String>) {
            urls.forEachIndexed { index, url ->
                items.upsertDraft(
                    sourceId,
                    ExternalFavoriteItemDraft(
                        provider = ExternalFavoriteProvider.X.id,
                        externalId = "item-" + sourceId + "-" + index,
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

        fun saveNews(name: String, urls: List<String>, transport: String = "rss"): Long {
            remoteSources.save(
                id = null,
                name = name,
                baseUrl = "https://news.example.com/feed",
                apiToken = "",
                enabled = true,
                transport = transport,
            )
            val sourceId = remoteSources.getAll().maxByOrNull { it.id }!!.id
            if (urls.isNotEmpty()) {
                val articles = urls.mapIndexed { index, url ->
                    RemoteArticle(id = index + 1L, title = url, url = url, summary = "", content = "body")
                }
                runBlocking { articleSync.syncSourceArticles(sourceId, "2026-12-06", articles, 1_800_000_000_000L, articleSync.ownerFor(sourceId)) }
            }
            return sourceId
        }
    }

    private fun withEnvironment(block: suspend (Env) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val sources = ExternalFavoriteSourceRepository(db)
        val items = ExternalFavoriteItemRepository(db)
        val remoteSources = RemoteNewsSourceRepository(db)
        val remoteItems = RemoteArticleSyncRepository(db)
        val links = ContentSourceLinkRepository(db)
        val linkService = ContentSourceLinkService(links)
        val articleSync = RemoteArticleSyncService(ArticleRepository(db), remoteItems)
        val registry = ContentSourceRegistry(sources, items, remoteSources, remoteItems, links)
        val env = Env(driver, db, sources, items, remoteSources, remoteItems, links, linkService, articleSync, registry)
        try {
            block(env)
        } finally {
            driver.close()
        }
    }
}
