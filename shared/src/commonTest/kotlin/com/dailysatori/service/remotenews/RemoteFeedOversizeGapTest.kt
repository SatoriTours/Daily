package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A gap page above the single-document ceiling can never be read, so the scan stops with its real
 * reason and keeps its candidates instead of re-fetching the same page on every scheduled run.
 */
class RemoteFeedOversizeGapTest {
    @Test
    fun aGapPageAboveTheDocumentCeilingStopsInsteadOfRetryingForever() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val requested = mutableListOf<String>()
        val pages = mutableMapOf<String, String>()
        val http = HttpClient(
            MockEngine { request ->
                val path = request.url.encodedPath
                requested += path
                val body = pages[path]
                if (body == null) {
                    respond("", HttpStatusCode.NotFound)
                } else {
                    respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
                }
            },
        )
        try {
            val sourceRepo = RemoteNewsSourceRepository(db)
            sourceRepo.save(null, "示例", ENTRY, "", enabled = true, historyPolicy = RemoteFeedHistoryPolicy.NONE)
            val sourceId = sourceRepo.getAll().single().id
            val syncRepo = RemoteArticleSyncRepository(db)
            val articles = ArticleRepository(db)
            val news = RemoteNewsService(http)
            val articleSync = RemoteArticleSyncService(articles, syncRepo)
            val service = RemoteFeedSourceSyncService(
                RemoteFeedSyncStateRepository(db),
                articleSync,
                news,
                RemoteFeedHistoryImportService(RemoteFeedHistoryRepository(db), syncRepo, articleSync, news),
            )
            var now = 1_000L
            suspend fun round(): RemoteFeedSyncOutcome {
                now += 1_000L
                return service.sync(
                    remoteSourceId = sourceId,
                    entryUrl = ENTRY,
                    config = RemoteNewsConfigValues(ENTRY, ""),
                    sourceDate = TODAY,
                    now = now,
                    owner = sourceRepo.ownership().remote(sourceId)!!,
                    budget = RemoteFeedSyncBudget(maxBytes = 5_000),
                )
            }

            // First readable window becomes the checkpoint.
            pages["/feed"] = paged((200 downTo 181).toList(), next = "/page1")
            round()

            // The publisher replaced the whole window: the checkpoint is gone, so a gap opens and the
            // declared follow-up page is the only evidence left. That page is above the ceiling.
            pages["/feed"] = paged((300 downTo 281).toList(), next = "/page1")
            pages["/page1"] = paged((280 downTo 261).toList(), padding = 4_000)

            val blocked = round()

            assertTrue(blocked.entryRead, "the entry document itself is still read")
            assertTrue(blocked.blocked, "an unreadable page is reported as blocked")
            assertFalse(blocked.pending, "the same page must not be retried automatically")
            assertTrue(blocked.message.orEmpty().contains("5000"), "the real ceiling is named: " + blocked.message)
            assertEquals(0, blocked.stagedArticles, "nothing of the unreadable page is staged")
            assertEquals(40, syncRepo.countBySource(sourceId), "only the two readable windows are stored")

            val pageFetches = requested.count { it == "/page1" }
            val again = round()

            assertTrue(again.blocked)
            assertTrue(
                requested.count { it == "/page1" } <= pageFetches + 1,
                "a blocked gap is not re-crawled every round",
            )
            assertEquals(40, syncRepo.countBySource(sourceId), "nothing is duplicated")
        } finally {
            http.close()
            driver.close()
        }
    }

    @Test
    fun anOversizedEntryDocumentIsStoredAsTerminatedWithItsReason() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val pages = mutableMapOf<String, String>()
        val http = HttpClient(
            MockEngine { request ->
                val body = pages[request.url.encodedPath]
                if (body == null) respond("", HttpStatusCode.NotFound)
                else respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
            },
        )
        try {
            val sourceRepo = RemoteNewsSourceRepository(db)
            sourceRepo.save(null, "示例", ENTRY, "", enabled = true, historyPolicy = RemoteFeedHistoryPolicy.NONE)
            val sourceId = sourceRepo.getAll().single().id
            val syncRepo = RemoteArticleSyncRepository(db)
            val articles = ArticleRepository(db)
            val news = RemoteNewsService(http)
            val articleSync = RemoteArticleSyncService(articles, syncRepo)
            val stateRepo = RemoteFeedSyncStateRepository(db)
            val service = RemoteFeedSourceSyncService(
                stateRepo,
                articleSync,
                news,
                RemoteFeedHistoryImportService(RemoteFeedHistoryRepository(db), syncRepo, articleSync, news),
            )
            // The entry document itself is above the single-document ceiling.
            pages["/feed"] = paged((200 downTo 181).toList(), next = "/page1", padding = 6_000)

            val first = service.sync(
                remoteSourceId = sourceId,
                owner = sourceRepo.ownership().remote(sourceId)!!,
                entryUrl = ENTRY,
                config = RemoteNewsConfigValues(ENTRY, ""),
                sourceDate = TODAY,
                now = 1_000L,
                budget = RemoteFeedSyncBudget(maxBytes = 5_000),
            )

            assertFalse(first.entryRead, "an unreadable entry document is not a stored read")
            assertTrue(first.blocked, "the source is terminated instead of silently retried forever")

            // Re-opening the detail reads the stored state, not the finished run.
            val stored = assertNotNull(stateRepo.find(sourceId))
            assertTrue(stored.blocked)
            assertTrue(stored.blockedReason.contains("5000"), "the stored reason names the ceiling: " + stored.blockedReason)
            assertEquals(0L, syncRepo.countBySource(sourceId), "nothing is invented for an unreadable document")
        } finally {
            http.close()
            driver.close()
        }
    }

    private companion object {
        const val ENTRY = "https://feed.test/feed"
        const val TODAY = "2026-11-16"
    }
}
