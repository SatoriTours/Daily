package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RemoteNewsApiSyncTest {

    @Test
    fun apiTransportStoresArticlesAndARepeatedRunCreatesNoDuplicates() = runBlocking {
        withEnvironment { env ->
            val articles = listOf(
                RemoteArticle(id = 1, title = "A", url = "https://example.com/a", summary = "s", content = "body"),
                RemoteArticle(id = 2, title = "B", url = "https://example.com/b", summary = "s", content = "body"),
            )
            val service = env.apiService { _, _, _ -> RemoteNewsResult.Success(RemoteArticlesResponse(articles, emptyPagination())) }

            val first = service.sync(env.sourceId, "https://news.example.com", "token", "2026-12-06", now = 1_800_000_000_000L)
            assertTrue(first.entryRead)
            assertEquals(2, first.inserted)
            assertEquals(2, env.remoteItems.countBySource(env.sourceId))

            val second = service.sync(env.sourceId, "https://news.example.com", "token", "2026-12-06", now = 1_800_000_100_000L)
            assertEquals(0, second.inserted, "a repeated API run must not duplicate stored articles")
            assertEquals(2, env.remoteItems.countBySource(env.sourceId))
        }
    }

    @Test
    fun apiFailureOnTheFirstPageLeavesStoredHistoryUntouched() = runBlocking {
        withEnvironment { env ->
            val ok = env.apiService { _, _, _ -> RemoteNewsResult.Success(RemoteArticlesResponse(
                listOf(RemoteArticle(id = 7, title = "kept", url = "https://example.com/kept", summary = "s", content = "b")),
                emptyPagination(),
            )) }
            assertEquals(1, ok.sync(env.sourceId, "https://news.example.com", "token", "2026-12-06", now = 1L).inserted)

            val failing = env.apiService { _, _, _ -> RemoteNewsResult.Failure("接口暂时不可用", transient = true, code = "server_error") }
            val result = failing.sync(env.sourceId, "https://news.example.com", "token", "2026-12-06", now = 2L)
            assertFalse(result.entryRead)
            assertTrue(result.transient)
            assertEquals(1, env.remoteItems.countBySource(env.sourceId), "a failed API run never deletes stored articles")
        }
    }

    @Test
    fun aFullBoundedWindowIsReportedAsTruncatedInsteadOfComplete() = runBlocking {
        withEnvironment { env ->
            val page = { start: Long -> (0 until 2).map { offset ->
                RemoteArticle(id = start + offset, title = "t", url = "https://example.com/" + (start + offset), summary = "s", content = "b")
            } }
            val service = env.apiService { _, pageIndex, _ ->
                RemoteNewsResult.Success(RemoteArticlesResponse(page((pageIndex - 1) * 2L), emptyPagination()))
            }
            val result = service.sync(
                env.sourceId, "https://news.example.com", "token", "2026-12-06",
                now = 1L, maxPages = 2, perPage = 2,
            )
            assertEquals(4, result.inserted)
            assertNotNull(result.message, "a full last page means more history exists than this run reads")
            assertTrue(result.message!!.contains("仅同步最近"))
        }
    }

    private fun emptyPagination() = RemoteNewsPagination(page = 1, perPage = 50, total = 0, totalPages = 1, next = null)

    private class Env(
        val driver: JdbcSqliteDriver,
        val remoteItems: RemoteArticleSyncRepository,
        val articleSync: RemoteArticleSyncService,
        val remoteNews: RemoteNewsService,
        val sourceId: Long,
    ) {
        fun apiService(
            fetch: suspend (RemoteNewsConfigValues, Int, Int) -> RemoteNewsResult<RemoteArticlesResponse>,
        ) = RemoteNewsApiSyncService(articleSync, remoteNews, fetch)
    }

    private fun withEnvironment(block: suspend (Env) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val remoteItems = RemoteArticleSyncRepository(db)
        val remoteSources = RemoteNewsSourceRepository(db)
        remoteSources.save(
            id = null,
            name = "远程新闻",
            baseUrl = "https://news.example.com",
            apiToken = "token",
            enabled = true,
            transport = com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API,
        )
        val sourceId = remoteSources.getAll().maxByOrNull { it.id }!!.id
        val remoteNews = RemoteNewsService(HttpClient(MockEngine { respond("") }))
        val env = Env(
            driver,
            remoteItems,
            RemoteArticleSyncService(ArticleRepository(db), remoteItems),
            remoteNews,
            sourceId,
        )
        try {
            block(env)
        } finally {
            driver.close()
        }
    }
}
