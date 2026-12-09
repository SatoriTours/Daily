package com.dailysatori.service.remotenews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.contentsource.ContentSourceOwnershipGate
import com.dailysatori.service.contentsource.ContentTransportMode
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
import io.ktor.http.HttpStatusCode

/**
 * The owner is bound to one configuration snapshot. A token change on the same address, a transport
 * switch that later comes back, or a remove-and-re-add all produce a new generation, so an in-flight
 * result of the old configuration can never be written.
 */
class RemoteOwnershipGenerationTest {

    private fun withDb(block: suspend (DailySatoriDatabase) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            block(DailySatoriDatabase(driver))
        } finally {
            driver.close()
        }
    }

    private fun RemoteNewsSourceRepository.rss(id: Long?, address: String, token: String, name: String = "订阅") =
        saveMode(id, name, ContentTransportMode.RSS, address, token, enabled = true)

    @Test
    fun changingOnlyTheTokenOnTheSameAddressInvalidatesTheOldOwner() = withDb { db ->
        val repo = RemoteNewsSourceRepository(db)
        val gate = ContentSourceOwnershipGate(db)
        val id = repo.rss(null, "https://feed.example/a", "token-1")
        val before = assertNotNull(gate.remoteSource(id))
        val oldOwner = assertNotNull(gate.remoteOwnerOf(before))
        assertEquals(0L, before.config_generation)

        repo.rss(id, "https://feed.example/a", "token-2")

        val after = assertNotNull(gate.remoteSource(id))
        assertTrue(after.config_generation > before.config_generation, "a credential change is a new generation")
        assertFalse(gate.isCurrent(oldOwner), "the old owner can never write the new configuration")
        assertEquals("token-2", after.rss_token)
    }

    @Test
    fun switchingTheTransportOutAndBackInvalidatesTheOldOwner() = withDb { db ->
        val repo = RemoteNewsSourceRepository(db)
        val gate = ContentSourceOwnershipGate(db)
        val id = repo.rss(null, "https://feed.example/a", "token")
        val oldOwner = assertNotNull(gate.remoteOwnerOf(assertNotNull(gate.remoteSource(id))))
        val firstGeneration = assertNotNull(gate.remoteSource(id)).config_generation

        repo.setTransport(id, com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API)
        repo.setTransport(id, com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS)

        val back = assertNotNull(gate.remoteSource(id))
        assertTrue(back.config_generation > firstGeneration, "A -> B -> A is a new generation, not a reuse")
        assertFalse(gate.isCurrent(oldOwner))
    }

    @Test
    fun renameAndHistoryPolicyDoNotInvalidateARunningOwner() = withDb { db ->
        val repo = RemoteNewsSourceRepository(db)
        val gate = ContentSourceOwnershipGate(db)
        val id = repo.rss(null, "https://feed.example/a", "token")
        val owner = assertNotNull(gate.remoteOwnerOf(assertNotNull(gate.remoteSource(id))))
        val generation = assertNotNull(gate.remoteSource(id)).config_generation

        repo.rename(id, "新名字")
        repo.setHistoryPolicy(id, "none")

        assertEquals(generation, assertNotNull(gate.remoteSource(id)).config_generation,
            "a label or a history choice is not a pull-configuration change")
        assertTrue(gate.isCurrent(owner), "the running owner keeps writing its own progress")
    }

    @Test
    fun aStaleOwnerWritesNothingAndRequestsNoSecondPage() = withDb { db ->
            val repo = RemoteNewsSourceRepository(db)
            val gate = ContentSourceOwnershipGate(db)
            val id = repo.rss(null, "https://feed.example/a", "token-1")
            val staleOwner = assertNotNull(gate.remoteOwnerOf(assertNotNull(gate.remoteSource(id))))

            val requested = mutableListOf<Int>()
            val articles = listOf(
                RemoteArticle(id = 1, title = "A", url = "https://example.com/a", summary = "s", content = "body"),
                RemoteArticle(id = 2, title = "B", url = "https://example.com/b", summary = "s", content = "body"),
            )
            val syncRepo = RemoteArticleSyncRepository(db)
            val service = RemoteNewsApiSyncService(
                com.dailysatori.service.remotenews.RemoteArticleSyncService(ArticleRepository(db), syncRepo),
                RemoteNewsService(HttpClient(MockEngine { respond("", HttpStatusCode.OK) })),
                { _, page, _ ->
                    requested += page
                    RemoteNewsResult.Success(RemoteArticlesResponse(articles, RemoteNewsPagination(1, 50, 3, 2, null)))
                },
            )

            // The user changes the token before the run starts.
            repo.rss(id, "https://feed.example/a", "token-2")

            val result = runCatching {
                service.sync(id, "https://feed.example/a", "token-2", "2026-12-06", 1L, owner = staleOwner)
            }

            assertEquals(0L, syncRepo.countBySource(id), "the stale snapshot writes no article")
            assertEquals(0L, syncRepo.countBySource(id))
            assertTrue(requested.size <= 1, "at most the page already in flight is requested")
            val outcome = result.getOrNull()
            assertTrue(outcome == null || !outcome.entryRead, "nothing is reported as read for the stale owner")
    }
}
