package com.dailysatori.ui.feature.settings.contentsources

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Behaviour of one source's transport from the real list: the row opens that source's own detail, a
 * rejected preview never replaces the current protocol, and one account is never stored twice.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContentSourceTransportFlowTest {
    private val secretUrl = "https://rss.example.test/private/x-bookmarks?token=super-secret-999"

    private fun runVmTest(block: suspend () -> Unit) = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun theListRowOpensItsOwnTransportDetailWithoutSplittingSources() = runVmTest {
        withDb { db ->
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val xSourceId = seedRssXSource(sources)
            val news = RemoteNewsSourceRepository(db)
            news.save(null, "远程新闻", "https://news.example.test/rss", "", enabled = true)

            val listVm = listViewModel(db)
            listVm.load()
            val rows = listVm.state.value.sources

            assertEquals(2, rows.size, "one row per logical source, never one per protocol")
            val xRow = rows.single { it.externalSourceId == xSourceId }
            assertEquals(ContentTransportMode.RSS, xRow.activeTransport)
            assertTrue(xRow.opensExternalDetail(), "an RSS account row opens its RSS detail")

            // The row leads to exactly that source's detail, which already runs in RSS mode.
            val detail = XFavoritesRssSettingsViewModel(
                sourceId = xRow.externalSourceId,
                sourceRepo = sources,
                rssService = xRssService(sources, items) {
                    HttpStatusCode.OK to sampleRss("Post 1" to "https://x.com/alice/status/1001")
                },
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )
            assertTrue(detail.state.value.isAlreadyRss, "the detail shows the protocol the row reports")
        }
    }

    @Test
    fun aRejectedPreviewKeepsTheCurrentProtocolAndStoresNothing() = runVmTest {
        withDb { db ->
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val sourceId = sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-user-42",
                accountName = "@tester",
                authJson = """{"access_token":"old-oauth-token"}""",
                configJson = """{"transport":"api"}""",
            )
            val detail = XFavoritesRssSettingsViewModel(
                sourceId = sourceId,
                sourceRepo = sources,
                rssService = xRssService(sources, items) { HttpStatusCode.InternalServerError to "boom" },
                ioDispatcher = Dispatchers.Unconfined,
                nowMs = { 1_000_000L },
            )

            detail.updateUrl(secretUrl)
            detail.runPrimaryAction()
            detail.awaitSettled()

            assertNotNull(detail.state.value.errorMessage, "a failed read is reported, not hidden")
            assertFalse(detail.state.value.canConfirmSwitch, "nothing may be confirmed after a failure")
            val stored = sources.getById(sourceId)!!
            assertFalse(stored.usesXRssTransport(), "the current API protocol stays in place")
            assertFalse(stored.auth_json.contains("super-secret-999"), "a rejected address is never stored")
            assertEquals(0L, items.countBySource(sourceId))
        }
    }

    @Test
    fun oneAccountIsStoredOnceAndListedOnce() = runVmTest {
        withDb { db ->
            val sources = ExternalFavoriteSourceRepository(db)
            sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏",
                accountId = "x-user-42",
                accountName = "@tester",
                authJson = """{"access_token":"tok"}""",
                configJson = """{"transport":"api"}""",
            )
            // Adding the same platform account a second time must not create a second subscription.
            sources.save(
                provider = ExternalFavoriteProvider.X.id,
                displayName = "X 收藏（重复）",
                accountId = "x-user-42",
                accountName = "@tester",
                authJson = """{"access_token":"other"}""",
                configJson = """{"transport":"api"}""",
            )

            val listVm = listViewModel(db)
            listVm.load()

            assertEquals(1, sources.getAll().size, "the same platform account is one stored source")
            assertEquals(1, listVm.state.value.sources.size, "and exactly one row in the list")
        }
    }

    private suspend fun XFavoritesRssSettingsViewModel.awaitSettled() {
        kotlinx.coroutines.withTimeout(5_000L) {
            state.first { !it.isTesting && !it.isSwitching }
        }
    }

    private fun withDb(block: suspend (DailySatoriDatabase) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        try {
            block(DailySatoriDatabase(driver))
        } finally {
            driver.close()
        }
    }

    private fun listViewModel(db: DailySatoriDatabase): ContentSourcesSettingsViewModel {
        val links = ContentSourceLinkRepository(db)
        return ContentSourcesSettingsViewModel(
            favoriteSourceRepo = ExternalFavoriteSourceRepository(db),
            favoriteItemRepo = ExternalFavoriteItemRepository(db),
            remoteNewsSourceRepo = RemoteNewsSourceRepository(db),
            remoteArticleRepo = RemoteArticleSyncRepository(db),
            linkRepo = links,
            linkService = ContentSourceLinkService(links),
            removalService = com.dailysatori.service.contentsource.ContentSourceRemovalService(
                db,
                ExternalFavoriteSourceRepository(db),
                RemoteNewsSourceRepository(db),
                links,
            ),
            historyRepo = RemoteFeedHistoryRepository(db),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    private fun seedRssXSource(sources: ExternalFavoriteSourceRepository): Long {
        val id = sources.save(
            provider = ExternalFavoriteProvider.X.id,
            displayName = "X 收藏",
            accountId = "x-rss-local-1",
            accountName = "",
            authJson = """{"access_token":"old-oauth-token"}""",
            configJson = """{"transport":"api"}""",
        )
        sources.switchToRssTransport(
            id = id,
            authJson = """{"access_token":"old-oauth-token","rss_url":"$secretUrl"}""",
            configJson = """{"transport":"rss","x_rss_scope":"current_window","x_transport_generation":1}""",
        )
        return id
    }

    private fun xRssService(
        sources: ExternalFavoriteSourceRepository,
        items: ExternalFavoriteItemRepository,
        responder: suspend (String) -> Pair<HttpStatusCode, String>,
    ): XFavoritesRssSourceService {
        val client = HttpClient(
            MockEngine { request ->
                val (status, body) = responder(request.url.toString())
                respond(
                    content = body,
                    status = status,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                )
            },
        ) { followRedirects = false }
        return XFavoritesRssSourceService(
            sources = sources,
            items = items,
            reader = XFavoritesRssReader(RemoteNewsService(client)),
            nowMs = { 1_000_000L },
        )
    }

    private fun sampleRss(vararg items: Pair<String, String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>X</title>""")
        items.forEachIndexed { idx, (title, link) ->
            append("<item><guid>g-$idx</guid><title>$title</title><link>$link</link><description>body-$idx</description></item>")
        }
        append("</channel></rss>")
    }
}
