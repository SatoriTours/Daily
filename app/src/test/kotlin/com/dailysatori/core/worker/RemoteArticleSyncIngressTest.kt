package com.dailysatori.core.worker

import android.app.Application
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.task.RemoteArticleSyncTaskHandler
import com.dailysatori.core.task.remoteArticleSyncTaskPayloadJson
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.service.remotenews.RemoteFeedSourceSyncService
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodedPath
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class RemoteArticleSyncIngressTest {
    @Test
    fun oneHundredConcurrentIngressesCreateAndClaimExactlyOneSourceTask() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val name = "task-ingress-${System.nanoTime()}.db"
        try {
            AndroidSqliteDriver(DailySatoriDatabase.Schema, app, name).use { driver ->
                val tasks = AsyncTaskRepository(DailySatoriDatabase(driver))
                verifyConcurrentIngress(tasks)
            }
        } finally {
            app.deleteDatabase(name)
        }
    }

    private suspend fun verifyConcurrentIngress(tasks: AsyncTaskRepository) = coroutineScope {
        val start = CompletableDeferred<Unit>()
        val calls = List(100) { index ->
            async(Dispatchers.IO) {
                start.await()
                val automatic = index % 2 == 0
                val mode = if (automatic) "auto_refresh" else "manual_source"
                val key = if (automatic) "remote_article_sync:source:1:freshness" else "remote_article_sync:source:1"
                tasks.enqueueWithResult("remote_article_sync", remoteArticleSyncTaskPayloadJson(mode, 1), key)
            }
        }
        start.complete(Unit)
        val results = withTimeout(15_000) { calls.awaitAll() }
        val task = results.single { it.created }
        assertEquals(setOf(task.taskId), results.map { it.taskId }.toSet())
        assertEquals(1, results.count { it.wake })
        val claims = List(100) {
            async(Dispatchers.IO) { tasks.claimForRun(task.taskId, "same-token", Long.MAX_VALUE) }
        }
        assertEquals(1, withTimeout(15_000) { claims.awaitAll() }.count { it })
        assertEquals("running", tasks.getById(task.taskId)?.status)
    }

    @Test
    fun scheduledBatchesSkipBusySourcesEvenWhenAllConcurrentSlotsWouldBeOccupied() = runBlocking {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, RuntimeEnvironment.getApplication(), null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            val tasks = AsyncTaskRepository(db)
            (1..4).forEach { id -> sources.save(null, "来源$id", "https://news.example/$id", "", enabled = true) }
            val entered = List(4) { CompletableDeferred<Unit>() }
            val release = List(4) { CompletableDeferred<Unit>() }
            val requests = ConcurrentLinkedQueue<Int>()
            HttpClient(MockEngine { request ->
                val id = request.url.encodedPath.removePrefix("/").toInt()
                requests += id
                entered[id - 1].complete(Unit)
                release[id - 1].await()
                if (id == 1) respond("", HttpStatusCode.ServiceUnavailable)
                else respond("""<rss version="2.0"><channel><title>来源$id</title></channel></rss>""")
            }).use { http ->
                val news = RemoteNewsService(http)
                val handler = RemoteArticleSyncTaskHandler(sources, news, RemoteFeedSourceSyncService(
                    RemoteFeedSyncStateRepository(db),
                    RemoteArticleSyncService(ArticleRepository(db), RemoteArticleSyncRepository(db)),
                    news,
                ), taskRepo = tasks)
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
                val manual = (1L..3L).map { id ->
                    tasks.enqueue("remote_article_sync", remoteArticleSyncTaskPayloadJson("manual_source", id),
                        "remote_article_sync:source:$id")
                }
                val owners = manual.map { id -> async { runner.run(id) } }
                var batchRun: Deferred<AsyncTaskRunOutcome>? = null
                try {
                    withTimeout(5_000) { entered.take(3).forEach { it.await() } }
                    val automatic = List(100) {
                        async {
                            tasks.enqueueWithResult("remote_article_sync", remoteArticleSyncTaskPayloadJson("auto_refresh", 1),
                                "remote_article_sync:source:1:freshness")
                        }
                    }.awaitAll()
                    assertTrue(automatic.all { !it.created && !it.wake && it.taskId == manual.first() })
                    val firstBatch = tasks.enqueue("remote_article_sync", remoteArticleSyncTaskPayloadJson("due"), "batch-first")
                    val runningBatch = async { runner.run(firstBatch) }
                    batchRun = runningBatch
                    withTimeout(5_000) { entered.last().await() }
                    val fourth = tasks.enqueueWithResult("remote_article_sync", remoteArticleSyncTaskPayloadJson("manual_source", 4),
                        "remote_article_sync:source:4")
                    assertEquals(firstBatch, fourth.taskId)
                    assertFalse(fourth.created)

                    val allBusy = tasks.enqueue("remote_article_sync", remoteArticleSyncTaskPayloadJson("due"), "batch-all-busy")
                    val successor = tasks.enqueue("remote_news_fetch", "{}", "news-successor")
                    tasks.linkSequentialTasks(listOf(allBusy, successor))
                    assertTrue(tasks.waitingForPredecessor(successor))
                    assertEquals(AsyncTaskRunOutcome.Succeeded, withTimeout(5_000) { runner.run(allBusy) })
                    assertFalse(tasks.waitingForPredecessor(successor))
                    val skipped = Json.parseToJsonElement(requireNotNull(tasks.getById(allBusy)).result_json).jsonObject
                    assertEquals("\"skipped\"", skipped["outcome"].toString())
                    assertEquals("[]", skipped["sourceIds"].toString())
                    assertEquals("4", skipped["busySources"].toString())
                    assertTrue(owners.none { it.isCompleted })

                    release.last().complete(Unit)
                    assertEquals(AsyncTaskRunOutcome.Succeeded, withTimeout(5_000) { runningBatch.await() })
                    val mixed = Json.parseToJsonElement(requireNotNull(tasks.getById(firstBatch)).result_json).jsonObject
                    assertEquals("[4]", mixed["sourceIds"].toString())
                    assertEquals("3", mixed["busySources"].toString())
                    release.take(3).forEach { it.complete(Unit) }
                    assertEquals(AsyncTaskRunOutcome.RetryScheduled, withTimeout(5_000) { owners.first().await() })
                    assertEquals("retrying", tasks.getById(manual.first())?.status)
                    assertEquals(listOf(1, 2, 3, 4), requests.sorted())
                } finally {
                    release.forEach { it.complete(Unit) }
                    batchRun?.join()
                    owners.joinAll()
                }
            }
        }
    }
}
