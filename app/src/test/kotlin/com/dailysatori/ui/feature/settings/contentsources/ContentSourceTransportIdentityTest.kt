package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.data.repository.ContentSourceLinkRepository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.RemoteNewsTransportCapability
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsSettingsViewModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The available protocols belong to the stored source, not to the transient add route or the open form:
 * a custom feed stays RSS-only after its view model is gone, a documented news service keeps both, old
 * rows stay compatible, and an existing X source shows its current protocol plus both real actions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ContentSourceTransportIdentityTest {
    @Test
    fun aCustomFeedStaysRssOnlyAfterTheViewModelIsGone() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withDb { db ->
                val news = RemoteNewsSourceRepository(db)
                news.save(
                    null, "我的订阅", "https://feed.test/rss", "", enabled = true,
                    capability = RemoteNewsTransportCapability.RSS_ONLY,
                )
                val id = news.getAll().single().id

                // A brand-new view model: the add route and the previous form are gone.
                val vm = newsViewModel(db)
                vm.openEdit(assertNotNull(news.getById(id)))

                assertFalse(vm.state.value.editor.apiOptionAvailable, "the stored source is RSS-only")
                vm.updateTransport(REMOTE_NEWS_TRANSPORT_API)
                assertEquals(REMOTE_NEWS_TRANSPORT_RSS, vm.state.value.editor.transport)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNewsServiceCreatedAsRssKeepsBothProtocols() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withDb { db ->
                val news = RemoteNewsSourceRepository(db)
                news.save(
                    null, "远程新闻", "https://news.example.test/feed", "", enabled = true,
                    transport = REMOTE_NEWS_TRANSPORT_RSS,
                    capability = RemoteNewsTransportCapability.BOTH,
                )
                val id = news.getAll().single().id

                val vm = newsViewModel(db)
                vm.openEdit(assertNotNull(news.getById(id)))

                assertTrue(vm.state.value.editor.apiOptionAvailable, "a documented news service keeps the API")
                assertEquals(REMOTE_NEWS_TRANSPORT_RSS, vm.state.value.editor.transport)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aLegacyRowWithoutACapabilityMarkerKeepsBothProtocols() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withDb { db ->
                val news = RemoteNewsSourceRepository(db)
                // Written the way an older version stored it: no capability is recorded at all.
                news.save(null, "旧来源", "https://news.example.test/old", "", enabled = true)
                val id = news.getAll().single().id

                val vm = newsViewModel(db)
                vm.openEdit(assertNotNull(news.getById(id)))

                assertTrue(vm.state.value.editor.apiOptionAvailable, "old data is never narrowed by a URL guess")
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun anExistingXSourceOpensItsOwnDetailWithBothRealActions() {
        runBlocking {
            withDb { db ->
                val sources = ExternalFavoriteSourceRepository(db)
                val id = sources.save(
                    provider = ExternalFavoriteProvider.X.id,
                    displayName = "X 收藏",
                    accountId = "x-user-42",
                    accountName = "@tester",
                    authJson = """{"access_token":"tok"}""",
                    configJson = """{"transport":"api"}""",
                )
                val row = com.dailysatori.service.contentsource.LogicalContentSource(
                    key = "external-" + id,
                    kind = com.dailysatori.service.contentsource.ContentSourceKind.X_FAVORITES,
                    title = "X 收藏",
                    accountLabel = "",
                    externalSourceId = id,
                    remoteSourceId = null,
                    transports = listOf(com.dailysatori.service.contentsource.ContentTransportMode.API),
                    activeTransport = com.dailysatori.service.contentsource.ContentTransportMode.API,
                    itemCount = 0,
                    statusKey = "content_sources.status.connected",
                    needsAttention = false,
                )

                assertEquals(
                    SourceTarget.XSource(id),
                    sourceTargetOf(row),
                    "an X row opens its own detail, where both protocols are real actions",
                )
            }
        }
    }

    @Test
    fun anXApiSourcePreviewsRssFromItsDetailWithoutSwitchingSilently() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            withDb { db ->
                val sources = ExternalFavoriteSourceRepository(db)
                val id = sources.save(
                    provider = ExternalFavoriteProvider.X.id,
                    displayName = "X 收藏",
                    accountId = "x-user-42",
                    accountName = "@tester",
                    authJson = """{"access_token":"tok"}""",
                    configJson = """{"transport":"api"}""",
                )
                val client = HttpClient(
                    MockEngine {
                        respond(
                            content = """<?xml version="1.0"?><rss version="2.0"><channel><item><guid>g1</guid><title>P</title><link>https://x.com/a/status/1</link></item></channel></rss>""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                        )
                    },
                ) { followRedirects = false }
                val vm = XFavoritesRssSettingsViewModel(
                    sourceId = id,
                    sourceRepo = sources,
                    rssService = XFavoritesRssSourceService(
                        sources = sources,
                        items = ExternalFavoriteItemRepository(db),
                        reader = XFavoritesRssReader(RemoteNewsService(client)),
                        nowMs = { 1_000_000L },
                    ),
                    ioDispatcher = Dispatchers.Unconfined,
                    nowMs = { 1_000_000L },
                )

                assertFalse(vm.state.value.isAlreadyRss, "the detail states the really stored protocol")
                vm.updateUrl("https://rss.example.test/private/x")
                vm.runPrimaryAction()
                withTimeout(5_000) { vm.state.first { !it.isTesting && !it.isSwitching } }

                assertTrue(vm.state.value.canConfirmSwitch, "RSS preview is a real action from the API row")
                assertFalse(sources.getById(id)!!.usesXRssTransport(), "nothing switches before confirmation")
                assertEquals(1, sources.getAll().size)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun newsViewModel(db: DailySatoriDatabase): RemoteNewsSettingsViewModel {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return RemoteNewsSettingsViewModel(
            sourceRepo = RemoteNewsSourceRepository(db),
            syncRepo = RemoteArticleSyncRepository(db),
            asyncTaskRepo = AsyncTaskRepository(db),
            asyncTaskScheduler = AsyncTaskScheduler(context),
            remoteNewsService = RemoteNewsService(HttpClient(MockEngine { error("no fetch") })),
            historyRepo = RemoteFeedHistoryRepository(db),
            syncStateRepo = RemoteFeedSyncStateRepository(db),
            removalService = ContentSourceRemovalService(db, ExternalFavoriteSourceRepository(db), RemoteNewsSourceRepository(db), ContentSourceLinkRepository(db)),
        )
    }

    private fun withDb(block: suspend (DailySatoriDatabase) -> Unit) = runBlocking {
        AndroidSqliteDriver(
            DailySatoriDatabase.Schema,
            ApplicationProvider.getApplicationContext(),
            null,
        ).use { driver -> block(DailySatoriDatabase(driver)) }
    }
}
