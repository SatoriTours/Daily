package com.dailysatori.core.task

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.service.remotenews.RemoteFeedSourceSyncService
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Value-level failures of the real sync chain (RemoteNewsResult.Failure, SourceFetch.failures) must not
 * be treated as a shared success: no reuse window, no false success count, and the next attempt fetches
 * again.
 */
class RemoteArticleSyncTaskHandlerValueFailureTest {
    private val reporter = object : AsyncTaskProgressReporter {
        override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) = Unit
    }

    @Test
    fun aRemoteFailureNeverOpensTheReuseWindowOrCountsAsSuccess() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "来源一", "https://news.example/v1", "token", enabled = true)
            var requests = 0
            HttpClient(MockEngine {
                requests++
                respond("", HttpStatusCode.InternalServerError)
            }).use { http ->
                val handler = RemoteArticleSyncTaskHandler(
                    sourceRepo = sources,
                    remoteNewsService = RemoteNewsService(http),
                    remoteFeedSyncService = RemoteFeedSourceSyncService(
                        RemoteFeedSyncStateRepository(db),
                        RemoteArticleSyncService(ArticleRepository(db), RemoteArticleSyncRepository(db)),
                        RemoteNewsService(http),
                    ),
                    coordinator = RemoteArticleSyncCoordinator(),
                )
                val tasks = AsyncTaskRepository(db)
                val payload = """{"mode":"manual_source","sourceId":1}"""

                repeat(2) { attempt ->
                    val taskId = tasks.enqueue("remote_article_sync", payload, uniqueKey = "ln:source:1:" + attempt)
                    tasks.claimForRun(taskId, "owner-" + attempt, Long.MAX_VALUE)
                    val result = handler.execute(taskId, payload, "", reporter)
                    assertIs<AsyncTaskExecutionResult.RetryableFailure>(result,
                        "a value-level failure must stay a failure, never a success count")
                }
                assertEquals(2, requests, "a failed source may not be reused from a false success")
            }
        }
    }

    @Test
    fun aSuccessfulSyncIsReusedAndCountedOnlyOnce() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "来源一", "https://news.example/v1", "token", enabled = true)
            var requests = 0
            HttpClient(MockEngine {
                requests++
                respond("""<rss version="2.0"><channel><title>来源一</title></channel></rss>""", HttpStatusCode.OK)
            }).use { http ->
                val handler = RemoteArticleSyncTaskHandler(
                    sourceRepo = sources,
                    remoteNewsService = RemoteNewsService(http),
                    remoteFeedSyncService = RemoteFeedSourceSyncService(
                        RemoteFeedSyncStateRepository(db),
                        RemoteArticleSyncService(ArticleRepository(db), RemoteArticleSyncRepository(db)),
                        RemoteNewsService(http),
                    ),
                    coordinator = RemoteArticleSyncCoordinator(),
                )
                val tasks = AsyncTaskRepository(db)
                // A scheduled window may reuse a just-fetched source inside the short window.
                val payload = """{"mode":"due","sourceId":1}"""
                val first = tasks.enqueue("remote_article_sync", payload, uniqueKey = "ln:source:1:a")
                tasks.claimForRun(first, "owner-a", Long.MAX_VALUE)
                val success = assertIs<AsyncTaskExecutionResult.Success>(handler.execute(first, payload, "", reporter))
                val result = Json.parseToJsonElement(success.resultJson).jsonObject
                assertEquals("0", result["failureCount"].toString())
                assertEquals("[1]", result["sourceIds"].toString())

                val second = tasks.enqueue("remote_article_sync", payload, uniqueKey = "ln:source:1:b")
                tasks.claimForRun(second, "owner-b", Long.MAX_VALUE)
                assertIs<AsyncTaskExecutionResult.Success>(handler.execute(second, payload, "", reporter))
                assertEquals(1, requests, "a real success is merged inside the reuse window")

                // A user command is never merged: it must really run so a pause/resume intent is honoured.
                val manualPayload = remoteArticleSyncTaskPayloadJson("manual_source", 1)
                val manual = tasks.enqueue("remote_article_sync", manualPayload, uniqueKey = "ln:source:1:c")
                tasks.claimForRun(manual, "owner-c", Long.MAX_VALUE)
                assertIs<AsyncTaskExecutionResult.Success>(handler.execute(manual, manualPayload, "", reporter))
                assertEquals(2, requests, "a user command always owns its fetch")
            }
        }
    }
}
