package com.dailysatori.core.task

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.service.remotenews.RemoteFeedHistoryImportService
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.remotenews.RemoteFeedHistoryStrategy
import com.dailysatori.service.remotenews.RemoteFeedSourceSyncService
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A bounded history round must not block the daily increment and must not lose its own continuation:
 * one source-scoped task chain carries the walk, a repeated daily trigger reuses it, and the same task
 * yields until the chain really ends.
 */
class V64RefreshTaskProbe {
    private val reporter = object : AsyncTaskProgressReporter {
      override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) = Unit
    }
    @Test
    fun aRefresh503MustReachTheTaskAsRetryable() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            val credentials = com.dailysatori.data.repository.XTimelineCredentialRepository(db)
            val syncRepo = RemoteArticleSyncRepository(db)
            val historyRepo = RemoteFeedHistoryRepository(db)
            val tasks = AsyncTaskRepository(db)
            val articleSync = RemoteArticleSyncService(ArticleRepository(db), syncRepo)
            val sourceId = sources.saveMode(
                id = null, name = "X 时间轴",
                mode = com.dailysatori.service.contentsource.ContentTransportMode.API,
                address = "https://api.x.com/2/users/42/timelines/reverse_chronological", token = "",
                enabled = true, purpose = com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE,
            )
            credentials.save(sourceId, "42", "@me", """{"access_token":"fake-user","refresh_token":"fake-refresh","client_id":"row-client"}""", cursor = "")
            var refreshes = 0
            val http = HttpClient(MockEngine { request ->
                if (request.url.encodedPath == "/2/oauth2/token") refreshes++
                respond("{}", if (request.url.encodedPath == "/2/oauth2/token") HttpStatusCode.ServiceUnavailable
                    else HttpStatusCode.Unauthorized, headersOf(HttpHeaders.ContentType, "application/json"))
            })
            val timeline = com.dailysatori.service.remotenews.XTimelineSyncService(
                sources, credentials, articleSync,
                com.dailysatori.service.remotenews.XTimelineClient(http),
                com.dailysatori.service.contentsource.ContentSourceOwnershipGate(db),
                com.dailysatori.service.remotenews.xTimelineTokenRefresher(http, com.dailysatori.data.repository.SettingRepository(db)),
            )
            val news = RemoteNewsService(http)
            val scheduled = mutableListOf<Long>()
            val handler = RemoteArticleSyncTaskHandler(
                sourceRepo = sources, remoteNewsService = news,
                remoteFeedSyncService = RemoteFeedSourceSyncService(
                    RemoteFeedSyncStateRepository(db), articleSync, news,
                    RemoteFeedHistoryImportService(historyRepo, syncRepo, articleSync, news),
                ),
                taskRepo = tasks, scheduleTask = { scheduled += it },
                historyRepo = historyRepo, xTimelineSyncService = timeline,
            )
            val payload = remoteArticleSyncTaskPayloadJson(
                mode = RemoteArticleSyncTaskHandler.MODE_MANUAL_SOURCE, sourceId = sourceId,
            )
            val task = tasks.enqueue(RemoteArticleSyncTaskHandler.TYPE, payload, uniqueKey = "timeline:retry")
            assertTrue(tasks.claimForRun(task, "owner-timeline-429", Long.MAX_VALUE))

            val result = handler.execute(task, payload, "", reporter)

            assertEquals(1, refreshes)
            assertIs<AsyncTaskExecutionResult.RetryableFailure>(
                result, "a refresh 503 is a retry, never a success",
            )
            assertTrue(scheduled.isEmpty(), "a retryable failure never enqueues a continuation")
            assertEquals(0L, syncRepo.countBySource(sourceId))
            http.close()
        }
    }

}
