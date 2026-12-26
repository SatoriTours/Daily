package com.dailysatori.core.task

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiPurpose
import com.dailysatori.service.ai.AiRequestCoordinator
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.asynctask.AsyncTaskExecutionLease
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.service.asynctask.NoopAsyncTaskLogger
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.service.remotenews.RemoteFeedSourceSyncService
import com.dailysatori.service.remotenews.RemoteFeedHistoryState
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.remotenews.RemoteFeedSyncState
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.service.unifiednews.dailyUnifiedNewsWindowFor
import com.dailysatori.service.unifiednews.UnifiedNewsSummaryService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 1482 (remote_article_sync 0/1) walked through the real chain: real handler, real repositories, real
 * RemoteArticleSyncService, real feed parsing; only HTTP is a controllable response. "0/1" is one source:
 * the handler reports progress only after a whole source finishes.
 */
class RemoteArticleSyncChainTest {
    private fun feed(count: Int = 2): String = pagedFeed(1..count)

    private fun pagedFeed(ids: Iterable<Int>, next: String? = null): String = buildString {
        append("<rss version=\"2.0\" xmlns:atom=\"http://www.w3.org/2005/Atom\"><channel><title>远程新闻</title>")
        if (next != null) append("<atom:link rel=\"next\" href=\"$next\"/>")
        ids.forEach { n ->
            append("<item><title>第" + n + "篇</title><link>https://news.example.com/" + n + "</link>")
            append("<description>摘要" + n + "</description>")
            append("<pubDate>Tue, 12 Nov 2026 08:00:00 GMT</pubDate></item>")
        }
        append("</channel></rss>")
    }

    /** Real failure injection without touching production schema: abort only the second article's mapping write. */
    private fun failSecondMapping(driver: JdbcSqliteDriver) {
        driver.execute(
            null,
            """CREATE TRIGGER fail_second_mapping BEFORE INSERT ON remote_article_sync_item
               WHEN NEW.url LIKE '%/2' BEGIN SELECT RAISE(ABORT, 'test failure'); END;""",
            0,
        )
    }

    private fun mappingCount(driver: JdbcSqliteDriver): Long =
        driver.executeQuery(
            null,
            "SELECT COUNT(*) FROM remote_article_sync_item",
            { cursor -> app.cash.sqldelight.db.QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
            0,
        ).value

    private class ProgressLog : AsyncTaskProgressReporter {
        val reports = mutableListOf<String>()
        override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
            reports += current.toString() + "/" + total
        }
    }

    private fun withChain(
        respondWith: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        block: suspend kotlinx.coroutines.CoroutineScope.(RemoteArticleSyncTaskHandler, ArticleRepository, ProgressLog, JdbcSqliteDriver) -> Unit,
    ) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "远程源", "https://feed.test/rss", "", true)
            val articles = ArticleRepository(db)
            HttpClient(MockEngine { request -> respondWith(request) }).use { client ->
                val handler = RemoteArticleSyncTaskHandler(
                    sourceRepo = sources,
                    remoteNewsService = RemoteNewsService(client),
                    remoteFeedSyncService = RemoteFeedSourceSyncService(
                        RemoteFeedSyncStateRepository(db),
                        RemoteArticleSyncService(articles, RemoteArticleSyncRepository(db)),
                        RemoteNewsService(client),
                    ),
                    historyRepo = RemoteFeedHistoryRepository(db),
                )
                this.block(handler, articles, ProgressLog(), driver)
            }
        }
    }

    /** Same real chain, but driven through the real runner so task status/attempts are observed. */
    private fun withRunnerChain(
        respondWith: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        block: suspend kotlinx.coroutines.CoroutineScope.(AsyncTaskRepository, AsyncTaskRunner) -> Unit,
    ) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "远程源", "https://feed.test/rss", "", true)
            val articles = ArticleRepository(db)
            val tasks = AsyncTaskRepository(db)
            HttpClient(MockEngine { request -> respondWith(request) }).use { client ->
                val handler = RemoteArticleSyncTaskHandler(
                    sourceRepo = sources,
                    remoteNewsService = RemoteNewsService(client),
                    remoteFeedSyncService = RemoteFeedSourceSyncService(
                        RemoteFeedSyncStateRepository(db),
                        RemoteArticleSyncService(articles, RemoteArticleSyncRepository(db)),
                        RemoteNewsService(client),
                    ),
                )
                val runner = AsyncTaskRunner(
                    repository = tasks,
                    registry = AsyncTaskHandlerRegistry(listOf(handler)),
                    logger = NoopAsyncTaskLogger,
                    leaseOwnerProvider = { "chain-test" },
                    nowMs = { 1_000_000L },
                    executionTimeoutMs = { 60_000L },
                )
                this.block(tasks, runner)
            }
        }
    }

    @Test
    fun aNotFoundSourceEndsTheTaskInsteadOfRetryingInTheBackground() {
        withChain({ respond("missing", HttpStatusCode.NotFound) }) { handler, _, log, _ ->
            val result = handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log)

            val failure = assertIs<AsyncTaskExecutionResult.PermanentFailure>(result,
                "a 404 cannot heal by waiting: " + result)
            assertEquals("remote_article_sync_failed", failure.code)
            assertTrue(failure.message.contains("远程源"), "the source is named: " + failure.message)
            assertTrue(failure.message.contains("停止重试"), "the terminal reason is explicit: " + failure.message)
        }
    }

    @Test
    fun aNonFeedBodyEndsTheTaskInsteadOfRetryingInTheBackground() {
        // A 200 answer that is not a feed (an HTML page or a JSON API root) must not be retried forever.
        withChain({ respond("<html><body>login</body></html>", HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "text/html")) }) { handler, _, log, _ ->
            val failure = assertIs<AsyncTaskExecutionResult.PermanentFailure>(
                handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log),
            )
            assertTrue(failure.message.contains("RSS") || failure.message.contains("订阅"),
                "the safe reason explains the body is not a feed: " + failure.message)
            assertTrue(failure.message.contains("停止重试"))
        }
    }

    @Test
    fun aTransientServerErrorKeepsTheExistingBoundedRetry() {
        withChain({ respond("boom", HttpStatusCode.InternalServerError) }) { handler, _, log, _ ->
            val retry = assertIs<AsyncTaskExecutionResult.RetryableFailure>(
                handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log),
            )
            assertEquals("remote_article_sync_failed", retry.code)
        }
    }

    @Test
    fun aTerminalParentFailureDoesNotLeaveItsSuccessorWaiting() = runBlocking {
        withRunnerChain({ respond("missing", HttpStatusCode.NotFound) }) { repository, runner ->
            val parent = repository.enqueue("remote_article_sync", remoteArticleSyncTaskPayloadJson("manual"))
            val successor = repository.enqueue("remote_article_sync", remoteArticleSyncTaskPayloadJson("manual"))
            repository.linkSequentialTasks(listOf(parent, successor))

            assertIs<com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Failed>(runner.run(parent))
            assertEquals("failed", repository.getById(parent)!!.status, "the parent is terminal, not queued")

            // The successor must run (and fail on its own source) instead of staying blocked forever.
            assertIs<com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Failed>(runner.run(successor))
            assertNotEquals("retrying", repository.getById(successor)!!.status)
        }
    }

    @Test
    fun anAlreadyRetryingTaskIsReclassifiedOnItsNextAttempt() = runBlocking {
        withRunnerChain({ respond("missing", HttpStatusCode.NotFound) }) { repository, runner ->
            val taskId = repository.enqueue("remote_article_sync", remoteArticleSyncTaskPayloadJson("manual"), maxAttempts = 3)
            // A legacy task left behind by the old always-retry behaviour (markRetry only applies to a
            // claimed/running row, so claim it first like the old owner did).
            repository.claimForRun(taskId, "legacy-owner", leaseUntilMs = 1L)
            repository.markRetry(taskId, "remote_article_sync_failed", "旧的无限重试", 0L, consumeAttempt = false)
            assertEquals("retrying", repository.getById(taskId)!!.status)

            assertIs<com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Failed>(runner.run(taskId))

            assertEquals("failed", repository.getById(taskId)!!.status, "the next attempt reclassifies it as terminal")
            assertTrue(repository.getById(taskId)!!.last_error_message.contains("停止重试"))
        }
    }

    @Test
    fun aHealthyFeedFillsProgressAndSavesEveryArticle() {
        withChain({ respond(feed(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml")) }) { handler, articles, log, _ ->
            val result = handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log)

            assertIs<AsyncTaskExecutionResult.Success>(result, "a healthy feed completes the source: " + result)
            assertEquals("0/1", log.reports.first(), "the source is not complete while articles are processed")
            assertEquals("1/1", log.reports.last(), "the source completes only at the end")
            assertTrue(log.reports.size >= 4, "article progress includes the first and final commit: " + log.reports)
            assertNotNull(articles.getByUrl("https://news.example.com/1"), "first article saved")
            assertNotNull(articles.getByUrl("https://news.example.com/2"), "second article saved")
        }
    }

    @Test
    fun aLargeFeedCommitsEveryArticleWithoutWritingTaskProgressForEveryRow() {
        withChain({ respond(feed(80), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml")) }) { handler, _, log, driver ->
            assertIs<AsyncTaskExecutionResult.Success>(
                handler.execute(1L, remoteArticleSyncTaskPayloadJson("due"), "", log),
            )
            assertEquals(80L, mappingCount(driver))
            assertTrue(log.reports.size in 4..12, "80 articles, ${log.reports.size} task progress writes")
        }
    }

    @Test
    fun catchUpPromotionSharesTheSameProgressBudgetAsTheEntryPage() {
        var scan = false
        withChain({ request ->
            val page = when {
                request.url.encodedPath == "/older" -> pagedFeed(79 downTo 1)
                scan -> pagedFeed(82 downTo 80, "/older")
                else -> pagedFeed(2 downTo 1, "/older")
            }
            respond(page, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
        }) { handler, _, log, driver ->
            val payload = remoteArticleSyncTaskPayloadJson("manual_source")
            assertIs<AsyncTaskExecutionResult.Success>(handler.execute(1L, payload, "", log))
            scan = true
            log.reports.clear()

            assertIs<AsyncTaskExecutionResult.Success>(handler.execute(2L, payload, "", log))
            assertEquals(82L, mappingCount(driver))
            assertTrue(log.reports.size in 4..12, "80 articles across entry and promotion, ${log.reports.size} task progress writes")
        }
    }

    @Test
    fun aStalledScheduledSourceDoesNotPreventTheNextSourceFromFetching() {
        val slowStarted = CompletableDeferred<Unit>()
        val healthyCommitted = CompletableDeferred<Unit>()
        withChain({ request ->
            if (request.url.host == "feed.test") {
                slowStarted.complete(Unit)
                awaitCancellation()
            }
            respond(feed(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
        }) { handler, _, _, driver ->
            RemoteNewsSourceRepository(DailySatoriDatabase(driver))
                .save(null, "齐", "https://healthy.test/rss", "", true)
            val progress = object : AsyncTaskProgressReporter {
                override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                    if (current == 1L && total == 2L) healthyCommitted.complete(Unit)
                }
            }
            val run = launch { handler.execute(1L, remoteArticleSyncTaskPayloadJson("due"), "", progress) }
            try {
                withTimeout(2_000) { slowStarted.await() }
                assertTrue(withTimeoutOrNull(2_000) { healthyCommitted.await(); true } == true)
                assertEquals(2L, mappingCount(driver))
            } finally {
                run.cancelAndJoin()
            }
        }
    }

    @Test
    fun aRevokedSyncCannotCommitTheFirstArticleOrItsMapping() = verifyRevokedResponse(feed())

    @Test
    fun aRevokedSyncCannotCommitACheckpointForAnEmptyResponse() = verifyRevokedResponse(feed(0))

    private fun verifyRevokedResponse(body: String) {
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withChain({
            requested.complete(Unit)
            release.await()
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml"))
        }) { handler, articles, _, driver ->
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
            val first = enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1_700_000_000_000L, schedule = {})
            val sync = requireNotNull(first.predecessorId)
            val run = async { runner.run(sync) }
            withTimeout(2_000) { requested.await() }
            // Delay WorkManager's asynchronous stop: the durable lease alone must fence the response.
            enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1_700_086_400_000L, schedule = {})
            assertEquals("cancelled", tasks.getById(sync)?.status)
            release.complete(Unit)
            assertEquals(AsyncTaskRunOutcome.Skipped, withTimeout(2_000) { run.await() })
            assertNull(articles.getByUrl("https://news.example.com/1"))
            assertEquals(0L, mappingCount(driver))
            val sourceId = RemoteNewsSourceRepository(db).getAll().single().id
            assertNull(RemoteFeedSyncStateRepository(db).find(sourceId))
        }
    }

    @Test
    fun terminalRssFailureReleasesGenerationUsingTodaysLocalMaterial() =
        verifyNewsGeneration(0, "succeeded", "success", feedStatus = HttpStatusCode.NotFound, prepare = ::runFailedRssSync)

    @Test
    fun terminalRssFailureWithoutMaterialDoesNotReplaceASuccessfulSummary() =
        verifyNewsGeneration(4, "failed", "success", seedSummary = true, feedStatus = HttpStatusCode.NotFound,
            prepare = ::runFailedRssSync)

    private suspend fun runFailedRssSync(
        _db: DailySatoriDatabase,
        tasks: AsyncTaskRepository,
        sync: Long,
        handler: RemoteArticleSyncTaskHandler,
    ) {
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
        assertIs<AsyncTaskRunOutcome.Failed>(runner.run(sync))
        assertEquals("failed", tasks.getById(sync)?.status)
    }

    @Test
    fun aParkedSyncCanGenerateOnceFromAnEligibleLocalSnapshot() = verifyNewsGeneration(1, "succeeded", "success")

    @Test
    fun aParkedSyncWithOnlyStaleContentRetriesInsteadOfSavingAnEmptySuccess() = verifyNewsGeneration(4, "retrying", "failed")

    @Test
    fun anAuthoritativeEmptyWindowIsStillAllowedAfterSyncSucceeds() =
        verifyNewsGeneration(4, "succeeded", "empty") { _, tasks, sync, _ ->
            assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
            tasks.finishSuccess(sync, """{"failureCount":0}""")
        }

    @Test
    fun aPrunedFailureCannotBecomeAnEmptySuccess() =
        verifyNewsGeneration(4, "failed", "failed", prepare = ::pruneFailedSync)

    @Test
    fun aPrunedFailureStillAllowsAnEligibleLocalSnapshot() =
        verifyNewsGeneration(1, "succeeded", "success", prepare = ::pruneFailedSync)

    private fun pruneFailedSync(db: DailySatoriDatabase, tasks: AsyncTaskRepository, sync: Long, handler: RemoteArticleSyncTaskHandler) {
        assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
        tasks.finishFailure(sync, "offline", "offline")
        repeat(21) {
            val newer = tasks.enqueue("save_article", "{}")
            assertTrue(tasks.claimForRun(newer, "fixture", Long.MAX_VALUE))
            tasks.finishSuccess(newer, "")
        }
        val afterRetention = requireNotNull(tasks.getById(sync)?.finished_at) + 8L * 86_400_000
        assertTrue(sync in tasks.pruneOldTasks(20, afterRetention))
        assertNull(tasks.getById(sync))
    }

    @Test
    fun reusingASuccessfulEntryWithAnOpenHistoryCannotMakeEmptyAuthoritative() =
        verifyNewsGeneration(4, "retrying", "failed") { db, tasks, sync, handler ->
            val source = RemoteNewsSourceRepository(db).getAll().single()
            val history = RemoteFeedHistoryRepository(db)
            history.save(source.id, RemoteFeedHistoryState(entryUrl = source.base_url, status = RemoteFeedHistoryStatus.PENDING), source.created_at)
            assertIs<AsyncTaskExecutionResult.Success>(handler.execute(77, remoteArticleSyncTaskPayloadJson("manual"), "", ProgressLog()))
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
            assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(sync))
            assertTrue(history.find(source.id)?.status?.open == true)
        }

    @Test
    fun staleBatchFlagsCannotBlockAnAuthoritativeEmptyAfterContinuationFinishes() =
        verifyNewsGeneration(4, "succeeded", "empty") { db, tasks, sync, _ ->
            val sources = RemoteNewsSourceRepository(db)
            val source = sources.getAll().single()
            sources.save(null, "无关来源", "https://other.test/rss", "", true)
            val unrelatedId = sources.getAll().single { it.id != source.id }.id
            val history = RemoteFeedHistoryRepository(db)
            val gap = RemoteFeedSyncStateRepository(db)
            history.save(source.id, RemoteFeedHistoryState(entryUrl = source.base_url, status = RemoteFeedHistoryStatus.RUNNING), source.created_at)
            gap.save(source.id, RemoteFeedSyncState(entryUrl = source.base_url, gapOpen = true), source.created_at)
            assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
            tasks.finishSuccess(sync, """{"failureCount":0,"historyPending":true,"pendingCatchUp":true,"sourceIds":[${source.id}]}""")
            history.save(source.id, history.find(source.id)!!.copy(status = RemoteFeedHistoryStatus.COMPLETE), source.created_at + 1)
            gap.save(source.id, gap.find(source.id)!!.copy(gapOpen = false), source.created_at + 1)
            history.save(unrelatedId, RemoteFeedHistoryState(entryUrl = "https://other.test/rss", status = RemoteFeedHistoryStatus.PENDING), source.created_at)
        }

    @Test
    fun anOpenIncrementalGapDoesNotRelyOnTheBatchFlag() =
        verifyNewsGeneration(4, "retrying", "failed") { db, tasks, sync, _ ->
            val source = RemoteNewsSourceRepository(db).getAll().single()
            RemoteFeedSyncStateRepository(db).save(
                source.id, RemoteFeedSyncState(entryUrl = source.base_url, gapOpen = true), source.created_at,
            )
            assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
            tasks.finishSuccess(sync, """{"failureCount":0,"pendingCatchUp":false,"sourceIds":[${source.id}]}""")
        }

    private fun verifyNewsGeneration(
        snapshotAgeDays: Int,
        expectedTaskStatus: String,
        expectedSummaryStatus: String,
        seedSummary: Boolean = false,
        feedStatus: HttpStatusCode = HttpStatusCode.OK,
        prepare: suspend (DailySatoriDatabase, AsyncTaskRepository, Long, RemoteArticleSyncTaskHandler) -> Unit =
            { _, tasks, sync, _ ->
                assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
                tasks.markRetry(sync, "offline", "offline", Long.MAX_VALUE)
            },
    ) =
        withChain({ respond(feed(0), feedStatus, headersOf(HttpHeaders.ContentType, "application/rss+xml")) }) { syncHandler, articles, _, driver ->
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val sources = RemoteNewsSourceRepository(db)
            val mappings = RemoteArticleSyncRepository(db)
            val summaries = UnifiedNewsSummaryRepository(db)
            val now = Clock.System.now()
            val window = dailyUnifiedNewsWindowFor(now)
            val previous = if (seedSummary) summaries.upsertSummary(
                window, "已生成", "# 已有成功总结", "success", null, null, window.startMs - 1,
            ) else null
            val article = RemoteArticle(
                id = 101, title = "开源工具发布新版本", url = "https://news.example.com/release",
                content = "开源工具的新版本改善了本地文档的整理与归档，并新增了 Markdown 导出功能。".repeat(4),
            )
            val syncService = RemoteArticleSyncService(articles, mappings)
            val sourceId = sources.getAll().single().id
            syncService.syncSourceArticles(
                sourceId, if (snapshotAgeDays == 0) window.summaryDate else "2020-01-01",
                listOf(article), window.startMs - snapshotAgeDays * 86_400_000L,
                owner = syncService.ownerFor(sourceId),
            )
            val configs = AIConfigRepository(db)
            configs.insert("openai", "https://ai.example/v1", "test-token", "test-model", isDefault = 1)
            var requests = 0
            HttpClient(MockEngine {
                requests++
                respond("""{"choices":[{"message":{"content":"## 今日要点\\n- 开源工具发布新版本并支持导出。[R1]"},"finish_reason":"stop"}]}""")
            }).use { http ->
                val service = UnifiedNewsSummaryService(AiService(http), AiConfigService(configs), articles, sources, mappings, summaries)
                val handler = UnifiedNewsGenerateTaskHandler(
                    service, nowMs = { now.toEpochMilliseconds() }, taskRepo = tasks,
                    syncContinuations = UnifiedNewsSyncContinuations(
                        sources, RemoteFeedHistoryRepository(db), RemoteFeedSyncStateRepository(db),
                    ),
                )
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
                val refresh = enqueueUnifiedNewsRefresh(tasks, true, false, "due", schedule = {})
                val sync = requireNotNull(refresh.predecessorId)
                prepare(db, tasks, sync, syncHandler)
                runner.run(refresh.taskId)
                runner.run(refresh.taskId) // replayed WorkSpec must not send another request

                assertEquals(expectedTaskStatus, tasks.getById(refresh.taskId)?.status, tasks.getById(refresh.taskId)?.last_error_message)
                assertEquals(if (expectedSummaryStatus == "success" && !seedSummary) 1 else 0, requests)
                val summary = assertNotNull(summaries.getByWindow(window.summaryDate, "daily"))
                assertEquals(expectedSummaryStatus, summary.status)
                if (!seedSummary && summary.status == "success") {
                    assertEquals(refresh.taskId, tasks.headlineTaskId(summary.id, requireNotNull(summary.generated_at)))
                }
                if (seedSummary) assertEquals(previous, summary)
            }
        }

    @Test
    fun recoveredMidnightChainSyncsAgainThenGeneratesFromNewMaterial() {
        var feedRequests = 0
        val contents = "新版增加本地阅读资料整理和 Markdown 导出能力。".repeat(8)
        withChain({
            if (++feedRequests == 1) respond("not found", HttpStatusCode.NotFound)
            else respond("""<rss version="2.0"><channel><title>测试源</title><item><title>开源工具新版</title><link>https://news.example.com/tool</link><description>$contents</description></item></channel></rss>""",
                headers = headersOf(HttpHeaders.ContentType, "application/rss+xml"))
        }) { syncHandler, articles, _, driver ->
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val sources = RemoteNewsSourceRepository(db)
            val summaries = UnifiedNewsSummaryRepository(db)
            val mappings = RemoteArticleSyncRepository(db)
            val configs = AIConfigRepository(db)
            val zone = TimeZone.currentSystemDefault()
            val midnight = dailyUnifiedNewsWindowFor(Clock.System.now(), zone).startMs
            var now = midnight + 60_000
            configs.insert("openai", "https://ai.example/v1", "test-token", "test-model", isDefault = 1)
            var sends = 0
            HttpClient(MockEngine {
                sends++
                respond("""{"choices":[{"message":{"content":"## 今日要点\n- 开源工具支持 Markdown 导出。[R1]"},"finish_reason":"stop"}]}""")
            }).use { http ->
                val service = UnifiedNewsSummaryService(AiService(http), AiConfigService(configs), articles, sources, mappings, summaries)
                val generation = UnifiedNewsGenerateTaskHandler(service, nowMs = { now }, taskRepo = tasks, leaseIsHeld = tasks::hasRunningLease)
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(syncHandler, generation)))
                val original = enqueueUnifiedNewsRefresh(tasks, true, false, "due", midnight, schedule = {})
                assertIs<AsyncTaskRunOutcome.Failed>(runner.run(assertNotNull(original.predecessorId)))
                assertIs<AsyncTaskRunOutcome.Failed>(runner.run(original.taskId))
                assertEquals(NEWS_NO_MATERIAL_CODE, tasks.getById(original.taskId)?.last_error_code)
                assertEquals(0, sends)
                driver.execute(null, "UPDATE async_task SET finished_at = ? WHERE id = ?", 2) {
                    bindLong(0, now)
                    bindLong(1, original.taskId)
                }
                now = midnight + (7 * 60 + 47) * 60_000L
                val attempt = unifiedNewsDueAttempt(tasks, midnight, now, zone)
                assertTrue(attempt.startNew && attempt.recovery)
                val recovery = enqueueUnifiedNewsRefresh(tasks, true, false, "due", midnight, recovery = attempt.recovery, schedule = {})
                assertNotEquals(original.predecessorId, recovery.predecessorId)
                assertIs<AsyncTaskRunOutcome.Succeeded>(runner.run(assertNotNull(recovery.predecessorId)))
                assertIs<AsyncTaskRunOutcome.Succeeded>(runner.run(recovery.taskId))
                assertEquals(1, sends)
                assertEquals("success", summaries.getLatestSuccessful()?.status)
            }
        }
    }

    @Test
    fun crossingTheWindowDuringCollectionSendsNoAiRequest() = verifyOldWindowDoesNotSend("collected")

    @Test
    fun crossingTheWindowWhileWaitingForAiPermitSendsNoAiRequest() = verifyOldWindowDoesNotSend("ai_queued")

    @Test
    fun aRevokedLeaseWhileWaitingForAiPermitSendsNoAiRequest() =
        verifyOldWindowDoesNotSend("ai_queued", revokeLease = true)

    private fun verifyOldWindowDoesNotSend(crossAtStage: String, revokeLease: Boolean = false) =
        withChain({ respond(feed(0), HttpStatusCode.OK) }) { _, articles, _, driver ->
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val sources = RemoteNewsSourceRepository(db)
            val mappings = RemoteArticleSyncRepository(db)
            val summaries = UnifiedNewsSummaryRepository(db)
            val configs = AIConfigRepository(db)
            val zone = TimeZone.currentSystemDefault()
            fun at(time: String) = LocalDateTime.parse("2026-12-18T" + time).toInstant(zone)
            var now = at("20:59:00")
            val window = dailyUnifiedNewsWindowFor(now)
            val source = sources.getAll().single()
            val sync = RemoteArticleSyncService(articles, mappings)
            sync.syncSourceArticles(source.id, window.summaryDate, listOf(RemoteArticle(
                id = 41, title = "开源工具发布新版本", url = "https://news.example.com/tool",
                content = "新版本改善了阅读资料的本地文档整理，并新增 Markdown 导出功能。".repeat(5),
            )), now.toEpochMilliseconds(), owner = sync.ownerFor(source.id))
            configs.insert("openai", "https://ai.example/v1", "test-token", "test-model", isDefault = 1)
            val gate = AiRequestCoordinator(backgroundIntervalMs = 0)
            var requests = 0
            HttpClient(MockEngine {
                requests++
                respond("""{"choices":[{"message":{"content":"工具新增了导出功能。[R1]"},"finish_reason":"stop"}]}""")
            }).use { http ->
                val service = UnifiedNewsSummaryService(AiService(http, gate), AiConfigService(configs), articles, sources, mappings, summaries)
                val realHandler = UnifiedNewsGenerateTaskHandler(service, nowMs = { now.toEpochMilliseconds() },
                    leaseIsHeld = tasks::hasRunningLease, taskRepo = tasks)
                val task = enqueueUnifiedNewsRefresh(tasks, true, false, "due", at("18:00:00").toEpochMilliseconds(), schedule = {})
                check(tasks.claimForRun(task.taskId, "summary", Long.MAX_VALUE))
                val release = CompletableDeferred<Unit>()
                var holders = 0
                val bothHeld = CompletableDeferred<Unit>()
                if (crossAtStage == "ai_queued") {
                    repeat(2) {
                        launch {
                            gate.withRequest("https://ai.example/v1", AiPurpose.INTERACTIVE) {
                                if (++holders == 2) bothHeld.complete(Unit)
                                release.await()
                            }
                        }
                    }
                    withTimeout(2_000) { bothHeld.await() }
                }
                var crossed = false
                val reporter = object : AsyncTaskProgressReporter {
                    override val executionLease = AsyncTaskExecutionLease(task.taskId, "summary")
                    override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                        if (checkpointJson.contains("\"stage\":\"$crossAtStage\"")) {
                            crossed = true
                            if (revokeLease) tasks.cancel(task.taskId) else now = at("21:00:00")
                            release.complete(Unit)
                        }
                    }
                }
                val result = try {
                    withTimeout(4_000) {
                        realHandler.execute(task.taskId, assertNotNull(tasks.getById(task.taskId)).payload_json, "", reporter)
                    }
                } finally {
                    release.complete(Unit)
                }
                assertTrue(crossed, "test must reach $crossAtStage")
                assertEquals(0, requests, "the real HTTP engine must not see an expired or unowned request")
                assertIs<AsyncTaskExecutionResult.Success>(result)
                assertNull(summaries.getByWindow(window.summaryDate, "daily"))
            }
        }

    @Test
    fun aPermanentFeedFailureEndsTheTaskWithAReason() {
        withChain({ respond("not found", HttpStatusCode.NotFound) }) { handler, _, log, _ ->
            val result = handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log)

            // Approved behaviour: a 404 is not retried in the background; it ends with a safe reason.
            val failure = assertIs<AsyncTaskExecutionResult.PermanentFailure>(result, "404 must not hang: " + result)
            assertEquals("remote_article_sync_failed", failure.code)
            assertTrue(failure.message.isNotBlank(), "the user gets a reason")
            assertEquals(listOf("0/1", "1/1"), log.reports)
        }
    }

    @Test
    fun aFailedArticleCommitLeavesNoHalfWrittenStateAndLaterArticlesStillSucceed() {
        withChain({ respond(feed(3), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml")) }) { handler, articles, log, driver ->
            failSecondMapping(driver)

            val result = handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log)

            assertIs<AsyncTaskExecutionResult.Success>(result, "one bad article must not fail the whole source: " + result)
            assertNotNull(articles.getByUrl("https://news.example.com/1"), "the committed article stays")
            assertNull(articles.getByUrl("https://news.example.com/2"), "no half-written article for the aborted transaction")
            assertNotNull(articles.getByUrl("https://news.example.com/3"), "the next article still commits")
            assertEquals(2L, mappingCount(driver), "only committed articles own a mapping")
            assertEquals("1/1", log.reports.last(), "the source still completes with the good articles")
        }
    }

    @Test
    fun aRerunAfterAFailureCompletesWithoutDuplicatingMappings() {
        withChain({ respond(feed(3), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml")) }) { handler, articles, log, driver ->
            failSecondMapping(driver)
            handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log)
            driver.execute(null, "DROP TRIGGER fail_second_mapping", 0)

            val rerun = handler.execute(2L, remoteArticleSyncTaskPayloadJson("manual"), "", log)

            assertIs<AsyncTaskExecutionResult.Success>(rerun, "the rerun completes: " + rerun)
            assertNotNull(articles.getByUrl("https://news.example.com/2"))
            assertEquals(3L, mappingCount(driver), "a rerun never duplicates mappings")
        }
    }

    @Test
    fun aWaitingFetchHoldsNoDatabaseLock() {
        withChain({ awaitCancellation() }) { handler, _, log, driver ->
            val child = launch { handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log) }
            delay(200)
            try {
                // The fetch is still waiting; another writer must not be blocked by any open transaction here.
                withTimeout(1_000) {
                    withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.dailysatori.data.repository.SettingRepository(DailySatoriDatabase(driver)).upsert("probe.key", "ok")
                    }
                }
                val stored = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.dailysatori.data.repository.SettingRepository(DailySatoriDatabase(driver)).get("probe.key")
                }
                assertEquals("ok", stored)
            } finally {
                child.cancelAndJoin()
            }
        }
    }

    @Test
    fun theExportRedactorKeepsTheSyncStageField() {
        val kept = com.dailysatori.service.diagnostics.DiagnosticRedactor.fields(mapOf("syncStage" to "sync_start"))
        assertEquals("sync_start", kept["syncStage"], "a stage the export drops is no evidence at all")
        assertTrue(com.dailysatori.service.diagnostics.DiagnosticRedactor.fields(mapOf("syncStage" to "https://secret")).isEmpty())
        val fields = mapOf("syncStage" to "article_progress", "syncSourceId" to "9", "processedCount" to "16")
        assertEquals(fields, com.dailysatori.service.diagnostics.DiagnosticRedactor.fields(fields + ("title" to "private")))
    }

    @Test
    fun cancellingAtAnArticleBoundaryKeepsCommittedArticlesAndTheNextRunCompletes() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "远程源", "https://feed.test/rss", "", true)
            val sourceId = sources.getAll().first().id
            val articles = ArticleRepository(db)
            val service = RemoteArticleSyncService(articles, RemoteArticleSyncRepository(db))
            val feedArticles = (1..3).map { n ->
                RemoteArticle(id = n.toLong(), title = "第" + n + "篇", url = "https://news.example.com/" + n, summary = "摘要" + n)
            }

            // Cancellation arrives at the article boundary from inside the progress callback (after article 1)
            // and only cancels this syncing coroutine, never the test scope.
            var syncJob: kotlinx.coroutines.Job? = null
            val child = launch {
                syncJob = currentCoroutineContext()[kotlinx.coroutines.Job]
                service.syncSourceArticles(sourceId, "2026-11-14", feedArticles, 1L, owner = service.ownerFor(sourceId)) { progress ->
                    if (progress.processed == 1) syncJob?.cancel()
                }
            }
            child.join()

            assertNotNull(articles.getByUrl("https://news.example.com/1"), "the committed article survives cancellation")
            assertNull(articles.getByUrl("https://news.example.com/2"), "cancellation starts no new transaction")
            assertEquals(1L, mappingCount(driver))

            val rerun = service.syncSourceArticles(sourceId, "2026-11-14", feedArticles, 1L, owner = service.ownerFor(sourceId))
            assertEquals(0, rerun.failures.size)
            assertEquals(3L, mappingCount(driver), "the rerun completes without duplicating mappings")
        }
    }

    @Test
    fun cancellingAStalledFetchPropagatesInsteadOfHangingOrReportingSuccess() {
        withChain({ awaitCancellation() }) { handler, _, log, _ ->
            val started = CompletableDeferred<Unit>()
            val job = launch {
                started.complete(Unit)
                handler.execute(1L, remoteArticleSyncTaskPayloadJson("manual"), "", log)
            }
            started.await()
            delay(200)
            job.cancelAndJoin()

            assertEquals(listOf("0/1"), log.reports, "a cancelled source never reports completion")
        }
    }
}
