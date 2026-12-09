package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.contentsource.ContentSourceKind
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.externalfavorites.ExternalFavoriteItemDraft
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ContentSourcesSettingsViewModelTest {

    private fun newDb(): Pair<JdbcSqliteDriver, DailySatoriDatabase> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        return driver to DailySatoriDatabase(driver)
    }

    private fun runVmTest(block: suspend kotlinx.coroutines.test.TestScope.() -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class Fixture(
        val db: DailySatoriDatabase,
        val favorites: ExternalFavoriteSourceRepository,
        val favoriteItems: ExternalFavoriteItemRepository,
        val news: RemoteNewsSourceRepository,
        val remoteItems: RemoteArticleSyncRepository,
        val links: ContentSourceLinkRepository,
        val linkService: ContentSourceLinkService,
        val articleSync: RemoteArticleSyncService,
        val viewModel: ContentSourcesSettingsViewModel,
    )

    private fun fixture(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        db: DailySatoriDatabase,
    ): Fixture {
        val favorites = ExternalFavoriteSourceRepository(db)
        val favoriteItems = ExternalFavoriteItemRepository(db)
        val news = RemoteNewsSourceRepository(db)
        val remoteItems = RemoteArticleSyncRepository(db)
        val links = ContentSourceLinkRepository(db)
        val service = ContentSourceLinkService(links)
        return Fixture(
            db = db,
            favorites = favorites,
            favoriteItems = favoriteItems,
            news = news,
            remoteItems = remoteItems,
            links = links,
            linkService = service,
            articleSync = RemoteArticleSyncService(ArticleRepository(db), remoteItems),
            viewModel = ContentSourcesSettingsViewModel(
                favoriteSourceRepo = favorites,
                favoriteItemRepo = favoriteItems,
                remoteNewsSourceRepo = news,
                remoteArticleRepo = remoteItems,
                linkRepo = links,
                linkService = service,
                removalService = com.dailysatori.service.contentsource.ContentSourceRemovalService(db, favorites, news, links),
                historyRepo = com.dailysatori.data.repository.RemoteFeedHistoryRepository(db),
                ioDispatcher = dispatcher,
            ),
        )
    }

    private fun saveX(favorites: ExternalFavoriteSourceRepository, account: String): Long = favorites.save(
        provider = ExternalFavoriteProvider.X.id,
        displayName = "X 收藏",
        accountId = "x-" + account,
        accountName = account,
        authJson = """{"access_token":"tok"}""",
        enabled = true,
        configJson = """{"transport":"api"}""",
    )

    private fun saveNews(news: RemoteNewsSourceRepository, name: String): Long {
        news.save(
            id = null,
            name = name,
            baseUrl = "https://news.example.com/feed",
            apiToken = "",
            enabled = true,
        )
        return news.getAll().maxByOrNull { it.id }!!.id
    }

    @Test
    fun oneRowPerLogicalSourceWithProtocolAsSecondaryLabel() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val alice = saveX(fixture.favorites, "@alice")
            val bob = saveX(fixture.favorites, "@bob")
            fixture.favorites.save(
                provider = ExternalFavoriteProvider.GITHUB.id,
                displayName = "GitHub Stars",
                accountId = "gh-1",
                accountName = "octocat",
                authJson = """{"token":"ghp"}""",
                enabled = true,
                configJson = "{}",
            )
            saveNews(fixture.news, "爱马仕")
            val apiNews = saveNews(fixture.news, "远程新闻")
            fixture.news.setTransport(apiNews, REMOTE_NEWS_TRANSPORT_API)

            fixture.viewModel.load()
            advanceUntilIdle()

            val rows = fixture.viewModel.state.value.sources
            assertEquals(5, rows.size, "each account and each news subscription is its own row")
            assertEquals(2, rows.count { it.kind == ContentSourceKind.X_FAVORITES })
            assertEquals(1, rows.count { it.kind == ContentSourceKind.GITHUB_STARS })
            assertEquals(2, rows.count { it.kind == ContentSourceKind.NEWS_FEED })
            assertEquals("@alice", rows.single { it.externalSourceId == alice }.accountLabel)
            // A protocol is a label on the row, never a section that decides identity.
            assertEquals("API", rows.single { it.remoteSourceId == apiNews }.protocolLabel())
            assertEquals("API", rows.single { it.externalSourceId == alice }.protocolLabel())
            assertNotNull(bob)
        }
    }

    @Test
    fun linkingTheOldXCollectionAndTheNewsFeedGivesOneRowWithOnePullSide() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val account = saveX(fixture.favorites, "@jimxl")
            val newsId = saveNews(fixture.news, "x收藏")
            fixture.articleSync.syncSourceArticles(
                newsId,
                "2026-12-06",
                listOf(
                    RemoteArticle(id = 1, title = "t", url = "https://x.com/jimxl/status/1", summary = "s", content = "b"),
                    RemoteArticle(id = 2, title = "t2", url = "https://x.com/jimxl/status/2", summary = "s", content = "b"),
                    RemoteArticle(id = 3, title = "t3", url = "https://x.com/jimxl/status/3", summary = "s", content = "b"),
                ),
                1_800_000_000_000L,
                owner = fixture.news.ownership().remote(newsId)!!,
            )
            (1..3).forEach { index ->
                fixture.favoriteItems.upsertDraft(
                    account,
                    ExternalFavoriteItemDraft(
                        provider = ExternalFavoriteProvider.X.id,
                        externalId = index.toString(),
                        canonicalUrl = "https://x.com/jimxl/status/" + index,
                        title = "t",
                        text = "",
                        authorName = "",
                        sourceCreatedAt = null,
                        favoritedAt = null,
                        normalizedJson = "{}",
                        contentHash = "hash-$index",
                        aiInputHash = "ai-$index",
                    ),
                )
            }

            fixture.viewModel.load()
            advanceUntilIdle()
            // Identical addresses never link on their own: opening the list is a pure read.
            assertEquals(2, fixture.viewModel.state.value.sources.size)
            assertTrue(fixture.links.all().isEmpty())
            assertFalse(fixture.linkService.suppressesExternalSync(account))

            // The user explicitly links the old X collection to the news feed and chooses the puller.
            val accountRow = fixture.viewModel.state.value.sources.single { it.externalSourceId == account }
            val candidate = fixture.viewModel.linkCandidates(accountRow).single()
            assertEquals(newsId, candidate.remoteSourceId)
            assertEquals(3L to 3L, fixture.viewModel.linkSideCounts(candidate))
            fixture.viewModel.link(candidate, ContentSourceLinkSide.REMOTE)
            advanceUntilIdle()

            val merged = fixture.viewModel.state.value.sources.single()
            assertEquals(newsId, merged.remoteSourceId)
            assertEquals("@jimxl", merged.accountLabel)
            assertEquals(ContentSourceLinkSide.REMOTE.value, merged.linkActiveSide)
            assertTrue(merged.syncSuppressed)
            assertEquals(3L, merged.itemCount)
            assertEquals(3L, merged.otherSideItemCount)
            assertTrue(fixture.linkService.suppressesExternalSync(account))
        }
    }

    @Test
    fun manualLinkSwitchAndUnlinkArePersistedAndReversible() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val account = saveX(fixture.favorites, "@jimxl")
            val newsId = saveNews(fixture.news, "x收藏")

            fixture.viewModel.load()
            advanceUntilIdle()
            val accountRow = fixture.viewModel.state.value.sources.single { it.externalSourceId == account }
            val candidates = fixture.viewModel.linkCandidates(accountRow)
            assertEquals(1, candidates.size, "an unlinked news subscription is offered for the account")
            assertEquals(newsId, candidates.single().remoteSourceId)

            fixture.viewModel.link(candidates.single(), ContentSourceLinkSide.EXTERNAL)
            advanceUntilIdle()
            val merged = fixture.viewModel.state.value.sources.single()
            assertNotNull(merged.linkId)
            // Nothing was pulled from either side, so the account stays the current transport.
            assertEquals(ContentSourceLinkSide.EXTERNAL.value, merged.linkActiveSide)

            fixture.viewModel.setActiveSide(merged, ContentSourceLinkSide.REMOTE)
            advanceUntilIdle()
            assertTrue(fixture.linkService.suppressesExternalSync(account))
            assertFalse(fixture.linkService.suppressesRemoteSync(newsId))

            fixture.viewModel.unlink(fixture.viewModel.state.value.sources.single())
            advanceUntilIdle()
            assertEquals(2, fixture.viewModel.state.value.sources.size)
            assertNull(fixture.links.byExternal(account))
        }
    }

    @Test
    fun addFlowOffersBothRealTransportsPerPlatform() {
        val screen = java.io.File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt",
        ).takeIf { it.exists() } ?: java.io.File(
            "app/src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt",
        )
        val source = screen.readText()
        val add = java.io.File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourceAddScreen.kt",
        ).takeIf { it.exists() } ?: java.io.File(
            "app/src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourceAddScreen.kt",
        )
        val addSource = add.readText()
        // One entry: the source is chosen first, both real protocols stay reachable per platform.
        assertTrue(source.contains("ContentSourceAddScreen("))
        assertTrue(addSource.contains("listOf(ContentTransportMode.API, ContentTransportMode.RSS)"))
        assertTrue(addSource.contains("listOf(ContentTransportMode.RSS)"), "a custom address only has RSS")
        assertTrue(source.contains("\"github-rss\""))
        assertTrue(source.contains("SourceTarget.News(null, if (transport == ContentTransportMode.API) \"api\" else \"rss\")"))
        assertTrue(source.contains("content_sources.menu_link"))
    }

    @Test
    fun detailScreensReceiveTheSingleSourceTheyMustOperate() {
        val navHost = java.io.File("src/main/kotlin/com/dailysatori/core/navigation/NavHost.kt").takeIf { it.exists() }
            ?: java.io.File("app/src/main/kotlin/com/dailysatori/core/navigation/NavHost.kt")
        val source = navHost.readText()
        assertTrue(source.contains("ProfileExternalFavoritesRoute(sourceId, addPlatform)"))
        assertTrue(source.contains("RemoteNewsSettingsRoute(sourceId, addTransport)"))
        assertTrue(source.contains("focusSourceId = route.focusSourceId"))
    }

    @Test
    fun removalHidesTheRowAndKeepsEveryStoredItem() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val account = saveX(fixture.favorites, "@alice")
            fixture.favoriteItems.upsertDraft(
                account,
                ExternalFavoriteItemDraft(
                    provider = "x",
                    externalId = "1",
                    canonicalUrl = "https://x.com/alice/status/1",
                    title = "kept",
                    text = "",
                    authorName = "alice",
                    sourceCreatedAt = null,
                    favoritedAt = null,
                    normalizedJson = "{}",
                    contentHash = "h",
                    aiInputHash = "a",
                ),
            )
            fixture.viewModel.load()
            advanceUntilIdle()
            val row = fixture.viewModel.state.value.sources.single()
            assertEquals(1L, row.itemCount)

            fixture.viewModel.remove(row)
            advanceUntilIdle()

            assertTrue(fixture.viewModel.state.value.sources.isEmpty(), "a removed source leaves the list")
            assertNotNull(fixture.favorites.getById(account), "the stored row is kept, not erased")
            assertEquals(1L, fixture.favoriteItems.countBySource(account), "its saved items are untouched")
        }
    }

    @Test
    fun aRemovedSourceIsNotRevivedByLoadingAgain() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val account = saveX(fixture.favorites, "@alice")
            fixture.viewModel.load()
            advanceUntilIdle()
            fixture.viewModel.remove(fixture.viewModel.state.value.sources.single { it.externalSourceId == account })
            advanceUntilIdle()

            // Repeated loads and fresh repository reads keep it hidden instead of restoring it.
            fixture.viewModel.load()
            advanceUntilIdle()
            assertTrue(fixture.viewModel.state.value.sources.isEmpty())
            assertTrue(fixture.favorites.getAll().isEmpty())
            assertTrue(fixture.favorites.getEnabled().isEmpty())
        }
    }

    @Test
    fun renamingChangesOnlyTheLabel() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val account = saveX(fixture.favorites, "@alice")
            fixture.viewModel.load()
            advanceUntilIdle()

            fixture.viewModel.rename(fixture.viewModel.state.value.sources.single(), "我的收藏")
            advanceUntilIdle()

            val stored = fixture.favorites.getById(account)
            assertEquals("我的收藏", stored?.display_name)
            assertEquals("x-@alice", stored?.account_id, "the account identity is untouched")
            assertEquals("我的收藏", fixture.viewModel.state.value.sources.single().title)
        }
    }

    @Test
    fun theXTimelineIsItsOwnSourceNextToThatAccountsBookmarks() = runVmTest {
        val (driver, db) = newDb()
        lateinit var fixture: Fixture
        driver.use {
            fixture = fixture(StandardTestDispatcher(testScheduler), db)
            val account = saveX(fixture.favorites, "@alice")
            val timeline = fixture.news.saveMode(
                id = null,
                name = "我的时间轴",
                mode = com.dailysatori.service.contentsource.ContentTransportMode.RSS,
                address = "https://feed.example/timeline",
                token = "",
                enabled = true,
                purpose = com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            fixture.viewModel.load()
            advanceUntilIdle()

            val rows = fixture.viewModel.state.value.sources
            assertEquals(2, rows.size, "the timeline and the bookmarks of one account are two sources")
            assertEquals(
                setOf(ContentSourceKind.X_FAVORITES, ContentSourceKind.X_TIMELINE),
                rows.map { it.kind }.toSet(),
            )
            assertEquals("我的时间轴", rows.single { it.kind == ContentSourceKind.X_TIMELINE }.title)
            assertEquals(ContentSourceKind.X_TIMELINE, rows.single { it.remoteSourceId == timeline }.kind)

            fixture.viewModel.rename(rows.single { it.kind == ContentSourceKind.X_TIMELINE }, "随手看的时间轴")
            advanceUntilIdle()
            assertEquals("随手看的时间轴", fixture.news.getById(timeline)?.name)
            assertEquals("X 收藏", fixture.favorites.getById(account)?.display_name,
                "renaming one source never renames the other")

            fixture.viewModel.remove(fixture.viewModel.state.value.sources.single { it.kind == ContentSourceKind.X_TIMELINE })
            advanceUntilIdle()
            assertEquals(
                listOf(ContentSourceKind.X_FAVORITES),
                fixture.viewModel.state.value.sources.map { it.kind },
                "removing the timeline leaves the same account's bookmarks in place",
            )
            assertTrue(fixture.news.getAll().isEmpty())
            assertNotNull(fixture.news.getById(timeline), "the removed timeline keeps its row and articles")
        }
    }

    @Test
    fun noHotNewsRowExistsUntilTheUserAddsOne() = runVmTest {
        val (driver, db) = newDb()
        driver.use {
            val fixture = fixture(StandardTestDispatcher(testScheduler), db)
            fixture.viewModel.load()
            advanceUntilIdle()

            assertTrue(fixture.viewModel.state.value.platforms.isEmpty(), "no platform placeholder is listed")
            assertEquals(
                com.dailysatori.service.hotnews.HotNewsPlatform.entries.size,
                fixture.viewModel.state.value.platformsToAdd.size,
                "the add entry is where an unadded platform appears",
            )
        }
    }
}
