package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.hotnews.HOT_NEWS_MODE_OFFICIAL
import com.dailysatori.service.hotnews.HOT_NEWS_MODE_RSS
import com.dailysatori.service.hotnews.HotNewsClient
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsService
import com.dailysatori.service.hotnews.HotNewsStore
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PlatformSourceActionsViewModelTest {
    private class Fixture(
        val service: HotNewsService,
        val viewModel: ContentSourcesSettingsViewModel,
        val requests: MutableList<String>,
    )

    private fun runVmTest(
        failFetch: Boolean = false,
        delayGate: CompletableDeferred<Unit>? = null,
        requestStarted: CompletableDeferred<Unit>? = null,
        block: suspend (Fixture) -> Unit,
    ) = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                val db = DailySatoriDatabase(driver)
                val favoriteSources = ExternalFavoriteSourceRepository(db)
                val favoriteItems = ExternalFavoriteItemRepository(db)
                val newsSources = RemoteNewsSourceRepository(db)
                val remoteArticles = RemoteArticleSyncRepository(db)
                val links = ContentSourceLinkRepository(db)
                val linkService = ContentSourceLinkService(links)
                val requests = mutableListOf<String>()
                val body = """<rss version="2.0"><channel><item><title>测试新闻</title><link>https://x.com/sample/status/123</link></item></channel></rss>"""
                HttpClient(MockEngine { request ->
                    requests += request.url.toString()
                    requestStarted?.complete(Unit)
                    delayGate?.await()
                    if (failFetch) respond("", HttpStatusCode.InternalServerError)
                    else respond(body)
                }).use { http ->
                    val client = HotNewsClient(http)
                    val service = HotNewsService(
                        client,
                        HotNewsStore(SettingRepository(db)),
                        { error("Platform test must not call AI") },
                    )
                    val viewModel = ContentSourcesSettingsViewModel(
                        favoriteSourceRepo = favoriteSources,
                        favoriteItemRepo = favoriteItems,
                        remoteNewsSourceRepo = newsSources,
                        remoteArticleRepo = remoteArticles,
                        linkRepo = links,
                        linkService = linkService,
                        removalService = ContentSourceRemovalService(db, favoriteSources, newsSources, links),
                        historyRepo = RemoteFeedHistoryRepository(db),
                        hotNewsService = service,
                        hotNewsClient = client,
                        ioDispatcher = Dispatchers.Unconfined,
                    )
                    block(Fixture(service, viewModel, requests))
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun awaitPlatformRow(
        fixture: Fixture,
        predicate: (PlatformSourceUi) -> Boolean = { true },
    ): Pair<PlatformSourceUi, ContentSourcesSettingsState> = withTimeout(5_000) {
        fixture.viewModel.state.first { state ->
            state.platforms.size == 1 && state.testingPlatformKey == null && predicate(state.platforms.single())
        }.let { it.platforms.single() to it }
    }

    @Test
    fun disabledAddedPlatformStaysVisibleAndTogglesThroughTheOriginalService() = runVmTest { fixture ->
        fixture.service.configure(HotNewsPlatform.X, false, "https://feed.example/x", "我的 X 热点", HOT_NEWS_MODE_RSS)
        fixture.viewModel.load()
        val (row, _) = awaitPlatformRow(fixture)
        assertEquals("我的 X 热点", row.title)
        assertFalse(row.enabled)
        assertEquals(ContentSourceRegistry.STATUS_DISABLED, row.statusKey)

        fixture.viewModel.setPlatformEnabled("x", true)
        val enabledState = withTimeout(5_000) {
            fixture.viewModel.state.first {
                it.notice?.key == "content_sources.notice.platform_enabled" &&
                    it.platforms.singleOrNull()?.enabled == true
            }
        }
        val enabledRow = enabledState.platforms.single()
        assertTrue(fixture.service.preferences.value.source(HotNewsPlatform.X).enabled)
        assertTrue(enabledRow.enabled)
        assertEquals(ContentSourceRegistry.STATUS_ENABLED, enabledRow.statusKey)
        assertTrue(fixture.requests.isNotEmpty(), "enabling verifies the feed before saving")

        val beforeDisable = fixture.requests.size
        fixture.viewModel.setPlatformEnabled("x", false)
        val disabledState = withTimeout(5_000) {
            fixture.viewModel.state.first {
                it.notice?.key == "content_sources.notice.platform_disabled" &&
                    it.platforms.singleOrNull()?.enabled == false
            }
        }
        val disabledRow = disabledState.platforms.single()
        assertFalse(fixture.service.preferences.value.source(HotNewsPlatform.X).enabled)
        assertEquals(ContentSourceRegistry.STATUS_DISABLED, disabledRow.statusKey)
        assertEquals(beforeDisable, fixture.requests.size, "disabling needs no network read")
    }

    @Test
    fun enablingAnUnconfiguredPlatformReportsTheRequiredFeedWithoutChangingState() = runVmTest { fixture ->
        fixture.service.configure(HotNewsPlatform.X, false, "", "X 热点", HOT_NEWS_MODE_RSS)
        fixture.viewModel.load()
        awaitPlatformRow(fixture)

        fixture.viewModel.setPlatformEnabled("x", true)
        val state = withTimeout(5_000) {
            fixture.viewModel.state.first { it.notice?.key == "news_sources.feed_required" }
        }

        assertFalse(fixture.service.preferences.value.source(HotNewsPlatform.X).enabled)
        assertEquals(ContentSourceRegistry.STATUS_NEEDS_FEED, state.platforms.single().statusKey)
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun testingAPlatformReportsTheFetchedCountAndFailureVisibly() {
        runVmTest { fixture ->
            fixture.service.configure(HotNewsPlatform.X, true, "https://feed.example/x", "X 热点", HOT_NEWS_MODE_RSS)
            fixture.viewModel.load()
            awaitPlatformRow(fixture)

            fixture.viewModel.testPlatform("x")
            val state = withTimeout(5_000) {
                fixture.viewModel.state.first { it.testingPlatformKey == null && it.notice != null }
            }

            val notice = state.notice
            assertNotNull(notice)
            assertEquals("news_sources.test_success", notice.key)
            assertEquals("X", notice.arg)
            assertEquals(1, notice.intArg)
            assertEquals(1, fixture.requests.size)
        }
        runVmTest(failFetch = true) { fixture ->
            fixture.service.configure(HotNewsPlatform.X, true, "https://feed.example/x", "X 热点", HOT_NEWS_MODE_RSS)
            fixture.viewModel.load()
            awaitPlatformRow(fixture)

            fixture.viewModel.testPlatform("x")
            val state = withTimeout(5_000) {
                fixture.viewModel.state.first { it.testingPlatformKey == null && it.notice != null }
            }

            assertEquals("news_sources.test_failed", state.notice?.key)
        }
    }

    @Test
    fun renameKeepsOfficialRankingAndRemoveHidesThePlatform() = runVmTest { fixture ->
        fixture.service.configure(HotNewsPlatform.GITHUB, true, "", "GitHub 热点", HOT_NEWS_MODE_OFFICIAL)
        fixture.viewModel.load()
        val (officialRow, _) = awaitPlatformRow(fixture)
        assertEquals("content_sources.type_official", officialRow.modeKey)

        fixture.viewModel.renamePlatform("github", "我的热点")
        awaitPlatformRow(fixture) { it.title == "我的热点" }
        val renamed = fixture.service.preferences.value.source(HotNewsPlatform.GITHUB)
        assertEquals("我的热点", renamed.name)
        assertEquals(HOT_NEWS_MODE_OFFICIAL, renamed.mode, "renaming keeps the official ranking")

        fixture.viewModel.removePlatform("github")
        val removed = withTimeout(5_000) {
            fixture.viewModel.state.first { it.platforms.isEmpty() && it.notice != null }
        }
        assertTrue(removed.platforms.isEmpty())
        assertFalse(fixture.service.preferences.value.isAdded(HotNewsPlatform.GITHUB))
        assertEquals("content_sources.notice.platform_removed", removed.notice?.key)
    }

    @Test
    fun staleEnableResultCannotReviveAPlatformDeletedWhileTheFeedWasBeingChecked() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        runVmTest(delayGate = gate, requestStarted = started) { fixture ->
            try {
                fixture.service.configure(HotNewsPlatform.X, false, "https://feed.example/x", "X 热点", HOT_NEWS_MODE_RSS)
                fixture.viewModel.load()
                awaitPlatformRow(fixture)

                fixture.viewModel.setPlatformEnabled("x", true)
                withTimeout(5_000) { started.await() }
                assertEquals("x", fixture.viewModel.state.value.togglingPlatformKey,
                    "the row shows a visible busy state while validating")

                fixture.viewModel.removePlatform("x")
                withTimeout(5_000) { fixture.viewModel.state.first { it.platforms.isEmpty() } }

                gate.complete(Unit)
                val finalState = withTimeout(5_000) {
                    fixture.viewModel.state.first {
                        it.togglingPlatformKey == null &&
                            it.notice?.key in setOf(
                                "content_sources.notice.platform_enabled",
                                "content_sources.notice.platform_failed",
                            )
                    }
                }

                assertFalse(fixture.service.preferences.value.isAdded(HotNewsPlatform.X),
                    "a late enable must not revive a platform deleted during the check")
                assertTrue(finalState.platforms.isEmpty())
                assertEquals("content_sources.notice.platform_failed", finalState.notice?.key)
            } finally {
                gate.complete(Unit)
            }
        }
    }

    @Test
    fun staleEnableResultCannotOverwriteAConfigurationChangedWhileTheFeedWasBeingChecked() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        runVmTest(delayGate = gate, requestStarted = started) { fixture ->
            try {
                fixture.service.configure(HotNewsPlatform.X, false, "https://feed.example/x", "旧名字", HOT_NEWS_MODE_RSS)
                fixture.viewModel.load()
                awaitPlatformRow(fixture)

                fixture.viewModel.setPlatformEnabled("x", true)
                withTimeout(5_000) { started.await() }
                assertEquals("x", fixture.viewModel.state.value.togglingPlatformKey)

                fixture.viewModel.renamePlatform("x", "新名字")
                withTimeout(5_000) {
                    fixture.viewModel.state.first { state -> state.platforms.singleOrNull()?.title == "新名字" }
                }

                gate.complete(Unit)
                withTimeout(5_000) {
                    fixture.viewModel.state.first {
                        it.togglingPlatformKey == null &&
                            it.notice?.key in setOf(
                                "content_sources.notice.platform_enabled",
                                "content_sources.notice.platform_failed",
                            )
                    }
                }

                val stored = fixture.service.preferences.value.source(HotNewsPlatform.X)
                assertFalse(stored.enabled, "a late enable must not enable a newer configuration")
                assertEquals("新名字", stored.name, "a late enable must not overwrite a newer name")
                assertEquals("https://feed.example/x", stored.feedUrl)
            } finally {
                gate.complete(Unit)
            }
        }
    }

    @Test
    fun repeatedEnableClicksWhileCheckingDoNotStartASecondRequest() {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        runVmTest(delayGate = gate, requestStarted = started) { fixture ->
            try {
                fixture.service.configure(HotNewsPlatform.X, false, "https://feed.example/x", "X 热点", HOT_NEWS_MODE_RSS)
                fixture.viewModel.load()
                awaitPlatformRow(fixture)

                fixture.viewModel.setPlatformEnabled("x", true)
                withTimeout(5_000) { started.await() }
                assertEquals("x", fixture.viewModel.state.value.togglingPlatformKey)
                fixture.viewModel.setPlatformEnabled("x", true)
                delay(200)

                assertEquals(1, fixture.requests.size, "repeated clicks while busy must be ignored")

                gate.complete(Unit)
                withTimeout(5_000) {
                    fixture.viewModel.state.first {
                        it.togglingPlatformKey == null && it.notice?.key == "content_sources.notice.platform_enabled"
                    }
                }
                assertEquals(1, fixture.requests.size)
                assertTrue(fixture.service.preferences.value.source(HotNewsPlatform.X).enabled)
            } finally {
                gate.complete(Unit)
            }
        }
    }
}
