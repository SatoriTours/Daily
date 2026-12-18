package com.dailysatori.core.task

import android.content.ContextWrapper
import io.ktor.client.engine.mock.respond
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.data.repository.*
import com.dailysatori.service.asynctask.*
import com.dailysatori.service.externalfavorites.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class ExternalFavoriteOrganizeTaskHandlerTest {
    @Test
    fun requestDuringRunningBatchQueuesOneDurableFollowup() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val tasks = AsyncTaskRepository(DailySatoriDatabase(driver))
            val scheduler = ExternalFavoriteSyncScheduler(ContextWrapper(null), tasks)
            val running = scheduler.enqueueOrganization(2)!!
            assertTrue(tasks.claimForRun(running, "test", Long.MAX_VALUE))
            val next = scheduler.enqueueOrganization(2)!!
            assertNotEquals(running, next)
            assertTrue(tasks.waitingForPredecessor(next))
            assertEquals(next, scheduler.enqueueOrganization(2))
            assertEquals(next, scheduler.enqueueOrganization(2, afterTaskId = running))
        } finally {
            driver.close()
        }
    }

    @Test fun aFavoriteRequestInterruptedAfterSendingIsNeverAutomaticallyReplayed() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val configs = AIConfigRepository(db)
            configs.insert("openai", "https://ai.example/v1", "mock-token", "mock-model", isDefault = 1)
            val source = sources.save(provider = "x", displayName = "test", accountId = "fixture", accountName = "test", authJson = "{}")
            items.upsertDraft(source, ExternalFavoriteItemDraft("x", "1", "https://x.com/a/status/1",
                "收藏标题", "可核对的收藏正文", "fixture", null, null, "{}", contentHash = "hash", aiInputHash = "ai"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(source)
            var sends = 0
            io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
                sends++
                throw kotlinx.io.IOException("simulated disconnection after sending")
            }).use { client ->
                fun organizer() = ExternalFavoriteAiOrganizer(items, articles,
                    com.dailysatori.service.ai.AiConfigService(configs), com.dailysatori.service.ai.AiService(client),
                    retryDelayMs = 1L)
                organizer().organizePendingForSource(source)
                organizer().organizePendingForSource(source)
                assertEquals(1, sends)
                assertEquals("ai_request_unknown", items.getBySource(source).single().last_error_code)
                assertTrue(items.retryableAiBySource(source, 4).isEmpty())
            }
        }
    }

    @Test fun exhaustedBudgetDoesNotAutomaticallyStartAnotherPaidBatch() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val tasks = AsyncTaskRepository(db)
            val sourceId = sources.save(provider = "x", displayName = "test", accountId = "42", accountName = "test",
                authJson = "{}", configJson = """{"x_official_content_request_limit":0}""")
            items.upsertDraft(sourceId, ExternalFavoriteItemDraft("x", "123", "https://x.com/writer/status/123", "Article", "https://t.co/a", "Writer",
                null, null, """{"is_article":true,"article_content_complete":false}""", contentHash = "hash", aiInputHash = "ai"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId)
            io.ktor.client.HttpClient(io.ktor.client.engine.mock.MockEngine {
                respond("{}", io.ktor.http.HttpStatusCode.NotFound)
            }).use { client ->
                val connector = XBookmarksConnector(client)
                val resolver = object : ExternalFavoriteSupplementResolver {
                    override suspend fun resolve(item: com.dailysatori.shared.db.External_favorite_item, input: ExternalFavoriteAiInput,
                        httpLogger: FavoriteSyncHttpLogger, taskId: Long?): ExternalFavoriteSupplement? {
                        connector.fetchPostById(sources.getById(sourceId), "123", expectedArticle = true)
                        return null
                    }
                }
                val scheduler = ExternalFavoriteSyncScheduler(ContextWrapper(null), tasks)
                val taskId = scheduler.enqueueOrganization(sourceId)!!
                val organizer = ExternalFavoriteAiOrganizer(items, articles, supplementResolver = resolver, sourceRepo = sources,
                    generateAnalysis = { error("Incomplete article must not reach AI") })
                val handler = ExternalFavoriteOrganizeTaskHandler(organizer, items, sources, scheduler, NoopFavoriteSyncHttpLogger)
                val messages = mutableListOf<String>()
                val reporter = object : AsyncTaskProgressReporter {
                    override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) { messages += message }
                }
                assertIs<AsyncTaskExecutionResult.Success>(handler.execute(taskId, """{"sourceId":$sourceId}""", "", reporter))
                assertEquals(1, items.pendingAiBySource(sourceId, 10).size)
                assertEquals("official_budget", items.getBySource(sourceId).single().last_error_code)
                assertTrue(tasks.runnableTasksByType(handler.type, Long.MAX_VALUE, 10).none { it.id != taskId })
                assertTrue(messages.last().contains("暂缓"))
            }
        }
    }

    @Test
    fun batchesPersistResultsAndQueueOnlyRemainingItems() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val tasks = AsyncTaskRepository(db)
            val sourceId = sources.save(provider = "x", displayName = "test", accountId = "account", accountName = "account", authJson = "{}")
            repeat(21) { index ->
                items.upsertDraft(sourceId, ExternalFavoriteItemDraft("x", "$index", "https://x.com/test/status/$index",
                    "收藏", "正文 $index", "test", null, null, "{}", contentHash = "$index", aiInputHash = "$index"))
            }
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId, 30)
            val scheduler = ExternalFavoriteSyncScheduler(ContextWrapper(null), tasks)
            val taskId = scheduler.enqueueOrganization(sourceId)!!
            assertEquals(taskId, scheduler.enqueueOrganization(sourceId))
            val handler = ExternalFavoriteOrganizeTaskHandler(
                ExternalFavoriteAiOrganizer(items, articles, generateAnalysis = { ExternalFavoriteAiAnalysis("标题", "摘要", "正文") }),
                items, sources, scheduler, NoopFavoriteSyncHttpLogger,
            )
            val progress = mutableListOf<Long>()
            val reporter = object : AsyncTaskProgressReporter {
                override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                    progress += current
                }
            }
            assertIs<AsyncTaskExecutionResult.Success>(handler.execute(taskId, """{"sourceId":$sourceId}""", "", reporter))
            assertEquals(4, items.getBySource(sourceId).count { it.ai_status == "completed" })
            assertEquals(17, items.pendingAiBySource(sourceId, 30).size)
            assertEquals((0L..4L).toList() + 4L, progress)
            var previous = taskId
            repeat(5) {
                val next = tasks.runnableTasksByType(handler.type, Long.MAX_VALUE, 20)
                    .first { it.payload_json.contains("\"_afterTaskId\":$previous}") }
                assertTrue(tasks.waitingForPredecessor(next.id))
                check(tasks.claimForRun(previous, "fixture", Long.MAX_VALUE))
                tasks.finishSuccess(previous, "")
                handler.execute(next.id, """{"sourceId":$sourceId}""", "", reporter)
                previous = next.id
            }
            assertEquals(21, items.getBySource(sourceId).count { it.ai_status == "completed" })
        } finally {
            driver.close()
        }
    }
}
