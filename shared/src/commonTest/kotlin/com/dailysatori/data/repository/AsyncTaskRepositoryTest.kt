package com.dailysatori.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.asynctask.AsyncTaskFilter
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AsyncTaskRepositoryTest {
    @Test fun recoverySnapshotPreservesBothWakeupsWithoutReadingTaskPayload() = withDatabase { db ->
        val repo = AsyncTaskRepository(db)
        fun at(now: Long) = repo.recoveryWakeups("external_favorite_sync", now)
        assertEquals(false to null, at(10))
        repo.enqueue("external_favorite_sync", "x".repeat(1024 * 1024))
        val later = repo.enqueue("external_favorite_sync", "{}")
        assertTrue(repo.claimForRun(later, "test", Long.MAX_VALUE))
        repo.markRetry(later, "timeout", "", 20)
        assertEquals(true to 20L, at(10))
        assertEquals(true to null, at(20))
    }

    @Test
    fun attentionFindsRecentFailuresEvenBeyondTheDefaultPage() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val old = repository.enqueue("save_article", "{}")
        repository.claimForRun(old, "test", Long.MAX_VALUE)
        db.dailySatoriQueries.finishAsyncTask("failed", "", 999, "network", "offline", 999, old)
        val failure = repository.enqueue("save_article", "{}")
        repository.claimForRun(failure, "test", Long.MAX_VALUE)
        db.dailySatoriQueries.finishAsyncTask("failed", "", 1_000, "network", "offline", 1_000, failure)
        repeat(60) { repository.enqueue("save_article", "{}") }
        runBlocking {
            assertTrue(repository.observeTaskCenter(AsyncTaskFilter()).first().tasks.none { it.id == failure })
            assertEquals(listOf(failure), repository.observeTasksNeedingAttention(1_000).first().map { it.id })
        }
    }

    @Test
    fun acknowledgementUpdatesObserversPersistsAndKeepsFailureHistory() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val failure = repository.enqueue("save_article", "{}")
        repository.claimForRun(failure, "test", Long.MAX_VALUE)
        db.dailySatoriQueries.finishAsyncTask("failed", "", 1_000, "network", "offline", 1_000, failure)
        runBlocking {
            withTimeout(5_000) {
                val initial = CompletableDeferred<Unit>()
                val updates = async {
                    repository.observeTasksNeedingAttention(0).onEach { initial.complete(Unit) }.take(2).toList()
                }
                initial.await()
                repository.acknowledgeFailure(failure, 1_000)
                assertEquals(listOf(listOf(failure), emptyList()), updates.await().map { tasks -> tasks.map { it.id } })
            }
            assertTrue(AsyncTaskRepository(db).observeTasksNeedingAttention(0).first().isEmpty())
            assertEquals(listOf(failure), repository.observeTaskCenter(AsyncTaskFilter()).first().tasks.map { it.id })
            assertEquals("failed", repository.getById(failure)?.status)
        }
    }

    @Test
    fun acknowledgementCannotHideANewerFailureOrAnActiveTask() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val task = repository.enqueue("save_article", "{}")
        repository.acknowledgeFailure(task, repository.getById(task)!!.updated_at)
        assertNull(SettingRepository(db).get("async_task_failure_seen:$task"))
        repository.claimForRun(task, "test", Long.MAX_VALUE)
        db.dailySatoriQueries.finishAsyncTask("failed", "", 1_000, "network", "offline", 1_000, task)
        repository.acknowledgeFailure(task, 999)
        runBlocking { assertEquals(listOf(task), repository.observeTasksNeedingAttention(0).first().map { it.id }) }
        repository.acknowledgeFailure(task, 1_000)
        val fresh = repository.enqueue("save_article", "{}")
        repository.claimForRun(fresh, "test", Long.MAX_VALUE)
        db.dailySatoriQueries.finishAsyncTask("failed", "", 2_000, "timeout", "timeout", 2_000, fresh)
        repository.acknowledgeFailure(task, 1_000)
        runBlocking { assertEquals(listOf(fresh), repository.observeTasksNeedingAttention(0).first().map { it.id }) }
    }

    @Test
    fun laterSuccessClearsOnlyTheMatchingFailureAndANewFailureReturns() = withRepository { repository ->
        fun fail(key: String): Long = repository.enqueue("save_article", "{}", uniqueKey = key).also {
            repository.claimForRun(it, "test", Long.MAX_VALUE)
            repository.finishFailure(it, "network", "offline")
        }
        fail("article:1")
        val unrelated = fail("article:2")
        val success = repository.enqueue("save_article", "{}", uniqueKey = "article:1")
        repository.claimForRun(success, "test", Long.MAX_VALUE)
        repository.finishSuccess(success, "{}")
        runBlocking {
            assertEquals(listOf(unrelated), repository.observeTasksNeedingAttention(0).first().map { it.id })
        }
        val fresh = fail("article:1")
        runBlocking {
            assertEquals(setOf(unrelated, fresh), repository.observeTasksNeedingAttention(0).first().map { it.id }.toSet())
        }
    }

    @Test
    fun replacedAndAutomaticNoMaterialTasksRemainInHistoryOnly() = withRepository { repository ->
        fun fail(key: String, code: String): Long {
            val id = repository.enqueue("remote_news_fetch", "{}", key)
            check(repository.claimForRun(id, "failure", Long.MAX_VALUE))
            repository.finishFailure(id, code, code)
            return id
        }
        val replaced = fail("due:old", "superseded_window")
        val noMaterial = fail("due:current", "remote_news_no_material")
        val actionable = fail("due:configuration", "configuration")
        runBlocking {
            assertEquals(listOf(actionable), repository.observeTasksNeedingAttention(0).first().map { it.id })
        }
        assertEquals("failed", repository.getById(replaced)?.status)
        assertEquals("failed", repository.getById(noMaterial)?.status)
    }

    @Test
    fun explicitOpportunityRequestPromotesTheSameQueuedAutomaticTask() = withRepository { repo ->
        val type = "news_opportunity_analysis"
        val automatic = repo.enqueue(type, """{"automatic":true}""", type)
        check(repo.claimForRun(automatic, "fixture", Long.MAX_VALUE))
        repo.updateProgress(automatic, 3, 40, "saved", """{"completed":3}""")
        repo.markRetry(automatic, "", "", Long.MAX_VALUE, consumeAttempt = false)
        val manual = repo.enqueue(type, """{"automatic":false}""", type, priority = 10)
        val task = requireNotNull(repo.getById(manual))
        assertEquals(automatic, manual)
        assertEquals(10L, task.priority)
        assertEquals("""{"automatic":false}""", task.payload_json)
        assertEquals("""{"completed":3}""", task.checkpoint_json)
        assertNull(task.run_after_ms)
    }

    @Test
    fun opportunityPromotionNeverMovesBusinessRetryAfterOrChangesRunningPayload() = withRepository { repo ->
        val type = "news_opportunity_analysis"
        val id = repo.enqueue(type, """{"automatic":true}""", type)
        check(repo.claimForRun(id, "fixture", Long.MAX_VALUE))
        assertEquals(id, repo.enqueue(type, """{"automatic":false}""", type, priority = 10))
        assertEquals("""{"automatic":true}""", repo.getById(id)?.payload_json)
        repo.markRetry(id, "rate_limited", "retry-after", Long.MAX_VALUE)
        assertEquals(id, repo.enqueue(type, """{"automatic":false}""", type, priority = 10))
        assertEquals("rate_limited", repo.getById(id)?.last_error_code)
        assertEquals(Long.MAX_VALUE, repo.getById(id)?.run_after_ms)
        val promoted = requireNotNull(repo.getById(id))
        val duplicateManual = repo.enqueue(type, """{"automatic":false}""", type, priority = 10)
        val afterManual = requireNotNull(repo.getById(id))
        val duplicateAutomatic = repo.enqueue(type, """{"automatic":true}""", type)
        val afterAutomatic = requireNotNull(repo.getById(id))
        assertEquals(id, duplicateManual)
        assertEquals(id, duplicateAutomatic)
        assertEquals(promoted, afterManual)
        assertEquals(promoted, afterAutomatic)
        assertEquals(id, repo.enqueueUniqueFamily(type, """{"automatic":true}""", type, type))
        assertEquals(promoted, repo.getById(id))
        repo.cancel(id)
        val new = repo.enqueue(type, """{"automatic":false}""", type, priority = 10)
        assertNotEquals(new, id)
        assertEquals("cancelled", repo.getById(id)?.status)
    }

    @Test
    fun retentionAlsoRemovesAcknowledgementsForDeletedFailures() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val failure = repository.enqueue("save_article", "{}")
        repository.claimForRun(failure, "test", Long.MAX_VALUE)
        db.dailySatoriQueries.finishAsyncTask("failed", "", 1_000, "network", "offline", 1_000, failure)
        repository.acknowledgeFailure(failure, 1_000)
        repository.cancel(repository.enqueue("save_article", "{}"))
        assertEquals(listOf(failure), repository.pruneOldTasks(1))
        assertNull(SettingRepository(db).get("async_task_failure_seen:$failure"))
    }

    @Test
    fun invalidDependencyPayloadRollsBackTheEntireFamilyChain() = withRepository { repository ->
        assertFailsWith<IllegalArgumentException> {
            repository.enqueueUniqueFamilyChain(
                request = AsyncTaskEnqueueRequest("remote_news_fetch", "invalid", "remote_news_fetch:due"),
                uniqueKeyPrefix = "remote_news_fetch:",
                predecessor = AsyncTaskEnqueueRequest("remote_article_sync", "{}", "remote_article_sync:due"),
            )
        }
        assertNull(repository.getLatestByUniqueKey("remote_news_fetch:due"))
        assertNull(repository.getLatestByUniqueKey("remote_article_sync:due"))
    }

    @Test
    fun overviewOfEmptyDatabaseHasZeroCountsAndNoProgress() = withRepository { repository ->
        val overview = runBlocking { repository.observeTaskOverview(1_000).first() }
        assertEquals(0, overview.activeCount)
        assertEquals(0, overview.failedCount)
        assertEquals(0, overview.progressCurrent)
        assertEquals(0, overview.progressTotal)
    }

    @Test
    fun articleAiCancellationOnlyTargetsTheReadingQueueAndKeepsOtherTasks() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val wake = repository.enqueueArticleAiWakeup()
        val other = repository.enqueue("save_article", "{}")

        val snapshot = repository.articleAiCancellationSnapshot()
        assertEquals(listOf(wake), snapshot.tasks.map { it.id }, "the preview never includes other task types")
        val cancelled = repository.cancelActiveSnapshot(snapshot, 1_000)
        assertEquals(listOf(wake), cancelled.map { it.id })
        assertEquals("cancelled", repository.getById(wake)?.status)
        assertEquals("queued", repository.getById(other)?.status, "other tasks keep running")
    }

    @Test
    fun aNewerArticleRequestInvalidatesThePreviewWithoutCancellingItOrOtherTasks() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val wake = repository.enqueueArticleAiWakeup()
        val other = repository.enqueue("save_article", "{}")
        val snapshot = repository.articleAiCancellationSnapshot()

        // A newer article request adopts the shared wake and bumps the revision after the preview.
        assertEquals(wake, repository.enqueueArticleAiWakeup())
        val cancelled = repository.cancelActiveSnapshot(snapshot, 1_000)

        assertTrue(cancelled.isEmpty(), "a wake reused by a newer request must not be cancelled")
        assertTrue(repository.getById(wake)?.status in setOf("queued", "retrying"))
        assertEquals("queued", repository.getById(other)?.status)
    }

    @Test
    fun overviewAndRecentFailureEntryAreNotLimitedByUnrelatedTaskPages() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        repeat(60) { repository.enqueue("save_article", "{}") }
        val running = repository.enqueue("save_article", "{}")
        repository.claimForRun(running, "test", Long.MAX_VALUE)
        repository.updateProgress(running, 2, 5, "", "")
        val retrying = repository.enqueue("save_article", "{}")
        repository.claimForRun(retrying, "test", Long.MAX_VALUE)
        repository.markRetry(retrying, "retry", "", Long.MAX_VALUE)
        val failures = listOf(999L, 1_000L, 1_001L).map { timestamp ->
            repository.enqueue("save_article", "{}").also { id ->
                repository.claimForRun(id, "test", Long.MAX_VALUE)
                db.dailySatoriQueries.finishAsyncTask("failed", "", timestamp, "", "", timestamp, id)
            }
        }
        repeat(60) {
            val id = repository.enqueue("save_article", "{}")
            repository.claimForRun(id, "test", Long.MAX_VALUE)
            repository.finishSuccess(id, "{}")
        }
        runBlocking {
            val overview = repository.observeTaskOverview(1_000).first()
            assertEquals(62, overview.activeCount)
            assertEquals(2, overview.failedCount)
            assertEquals(2, overview.progressCurrent)
            assertEquals(5, overview.progressTotal)
            val filter = AsyncTaskFilter(statuses = setOf("failed"), updatedSince = 1_000)
            val firstPage = repository.observeTaskCenter(filter, limit = 1).first()
            val allFailures = repository.observeTaskCenter(filter).first()
            assertEquals(listOf(failures.last()), firstPage.tasks.map { it.id })
            assertEquals(failures.drop(1).reversed(), allFailures.tasks.map { it.id })
            assertEquals(overview.failedCount, allFailures.tasks.size.toLong())
            assertEquals(50, repository.observeTaskCenter(AsyncTaskFilter()).first().tasks.size)
        }
    }

    @Test
    fun externalFavoriteUniqueFamilyDeduplicatesModesForSameSource() {
        withRepository { repository ->
            val firstId = repository.enqueueUniqueFamily(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = """{"sourceId":7,"mode":"sync"}""",
                uniqueKey = "external_favorite_sync:7:sync",
                uniqueKeyPrefix = "external_favorite_sync:7:",
            )

            val secondId = repository.enqueueUniqueFamily(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = """{"sourceId":7,"mode":"full_rescan"}""",
                uniqueKey = "external_favorite_sync:7:full_rescan",
                uniqueKeyPrefix = "external_favorite_sync:7:",
            )

            assertEquals(firstId, secondId)
        }
    }

    @Test
    fun serialClaimUsesRunnableFifoAndSkipsDelayedRetry() {
        withRepository { repository ->
            val delayedId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
            )
            repository.claimForRun(delayedId, "prepare", Long.MAX_VALUE)
            repository.markRetry(delayedId, "limited", "later", Long.MAX_VALUE)
            val firstReady = repository.enqueue(type = AsyncTaskType.external_favorite_sync.name, payloadJson = "{}")
            val secondReady = repository.enqueue(type = AsyncTaskType.external_favorite_sync.name, payloadJson = "{}")

            assertEquals(
                firstReady,
                repository.runnableTasksByType(AsyncTaskType.external_favorite_sync.name, Long.MAX_VALUE - 1, 1).single().id,
            )
            assertTrue(repository.claimForSerialRun(firstReady, AsyncTaskType.external_favorite_sync.name, "queue-a", Long.MAX_VALUE))
            assertEquals(false, repository.claimForSerialRun(secondReady, AsyncTaskType.external_favorite_sync.name, "queue-b", Long.MAX_VALUE))
        }
    }

    @Test
    fun cancellingTerminalTaskDoesNotOverwriteItsResult() {
        withRepository { repository ->
            val taskId = repository.enqueue(type = AsyncTaskType.external_favorite_sync.name, payloadJson = "{}")
            repository.claimForRun(taskId, "worker", Long.MAX_VALUE)
            repository.finishSuccess(taskId, "{}")

            repository.cancel(taskId)

            assertEquals(AsyncTaskStatus.succeeded.name, repository.getById(taskId)!!.status)
        }
    }

    @Test
    fun ordinaryDuplicateEnqueuePreservesRetryAndPayload() {
        withRepository { repository ->
            val key = "external_favorite_sync:1:sync"
            val id = repository.enqueue("external_favorite_sync", "{}", key)
            assertTrue(repository.claimForRun(id, "worker", Long.MAX_VALUE))
            repository.markRetry(id, "rate_limited", "retry later", Long.MAX_VALUE)
            val before = repository.getById(id)
            assertEquals(id, repository.enqueue("external_favorite_sync", """{"mode":"different"}""", key, priority = 4))
            assertEquals(before, repository.getById(id))
        }
    }

    @Test
    fun explicitRetryRefreshesExistingRetryingUniqueTaskForImmediateManualRun() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
                uniqueKey = "external_favorite_sync:1:sync",
            )
            repository.claimForRun(taskId, leaseOwner = "worker-a", leaseUntilMs = 10_000)
            repository.markRetry(
                id = taskId,
                code = "rate_limited",
                message = "retry later",
                runAfterMs = 9_999_999_999_999L,
            )
            val retrying = repository.getById(taskId)!!
            Thread.sleep(2)

            assertTrue(repository.retryPendingNow(taskId))

            val refreshed = repository.getById(taskId)!!
            assertEquals(taskId, refreshed.id)
            assertEquals(AsyncTaskStatus.retrying.name, refreshed.status)
            assertNull(refreshed.run_after_ms)
            assertTrue(refreshed.updated_at > retrying.updated_at)
            assertEquals(retrying.attempt_count, refreshed.attempt_count)
            assertEquals(retrying.checkpoint_json, refreshed.checkpoint_json)
        }
    }

    @Test
    fun remoteSourceAliasesPreserveBackoffAndKeepSourceTenAndHistoryIndependent() = withRepository { repo ->
        val source = "remote_article_sync:source:"
        val mode = """{"mode":"auto_refresh","sourceId":1}"""
        val first = repo.enqueueWithResult("remote_article_sync", mode, "${source}1:freshness")
        assertTrue(first.created)
        assertTrue(repo.claimForRun(first.taskId, "owner", Long.MAX_VALUE))
        repo.markRetry(first.taskId, "network", "", Long.MAX_VALUE)
        val before = repo.getById(first.taskId)
        val manual = repo.enqueueWithResult("remote_article_sync", """{"mode":"manual_source","sourceId":1}""", "${source}1")
        assertEquals(first.taskId, manual.taskId)
        assertEquals(false, manual.wake)
        assertEquals(before, repo.getById(first.taskId))
        assertTrue(repo.enqueueWithResult("remote_article_sync", """{"sourceId":10}""", "${source}10").created)
        assertTrue(repo.enqueueWithResult("remote_article_sync", """{"mode":"history","sourceId":1}""", "${source}1:history").created)
        repo.cancel(first.taskId)
        assertTrue(repo.enqueueWithResult("remote_article_sync", mode, "${source}1").created)
    }

    @Test
    fun batchScopeIsFencedByLeaseAndSurvivesRestartOnlyForCompletedSources() = withRepository { repo ->
        val type = "remote_article_sync"
        val id = repo.enqueue(type, """{"mode":"due"}""", "remote_article_sync:due:1")
        assertTrue(repo.claimForRun(id, "before-restart", Long.MAX_VALUE))
        assertEquals(RemoteBatchSourceAdmission.Owned, repo.admitRemoteBatchSource(id, "before-restart", 1))
        assertEquals(RemoteBatchSourceAdmission.Owned, repo.admitRemoteBatchSource(id, "before-restart", 10))
        repo.releaseRemoteBatchSource(id, "before-restart", 10, success = true)
        val merged = repo.enqueueWithResult(type, """{"sourceId":1}""", "remote_article_sync:source:1")
        assertEquals(id, merged.taskId)
        assertEquals(false, merged.created)
        repo.markRunningForRetryAfterProcessRestart(100)
        assertTrue(repo.claimForRun(id, "after-restart", Long.MAX_VALUE))
        assertEquals(RemoteBatchSourceAdmission.Completed, repo.admitRemoteBatchSource(id, "after-restart", 10))
        assertEquals(RemoteBatchSourceAdmission.Owned, repo.admitRemoteBatchSource(id, "after-restart", 1))
        repo.releaseRemoteBatchSource(id, "before-restart", 1, success = true)
        assertEquals(id, repo.activeRemoteSourceTask(1)?.id)
        repo.releaseRemoteBatchSource(id, "after-restart", 1, success = false, retry = true)
        repo.markRetry(id, "network", "retry later", Long.MAX_VALUE)
        assertEquals(id, repo.activeRemoteSourceTask(1)?.id)
        assertEquals(Long.MAX_VALUE, repo.getById(id)?.run_after_ms)
        repo.cancel(id)
        assertNull(repo.activeRemoteSourceTask(1))
    }

    @Test
    fun staggeredBatchReusesOnlyCoveredSourcesAndSkipsAnOverlapWithPartialFailure() = withRepository { repo ->
        val type = "remote_article_sync"
        val old = repo.enqueue(type, """{"mode":"due"}""", "batch-old")
        val overlapping = repo.enqueue(type, """{"mode":"due"}""", "batch-overlap")
        assertTrue(repo.claimForRun(old, "old", Long.MAX_VALUE))
        repo.finishSuccess(old, """{"sourceIds":[1,10],"completedSourceIds":[10],"successfulSources":1,"failureCount":1}""")
        assertTrue(repo.claimForRun(overlapping, "new", Long.MAX_VALUE))
        assertEquals(RemoteBatchSourceAdmission.Busy, repo.admitRemoteBatchSource(overlapping, "new", 1))
        assertEquals(RemoteBatchSourceAdmission.Completed, repo.admitRemoteBatchSource(overlapping, "new", 10))
        val fresh = repo.enqueueRemoteFreshness(10, """{"mode":"auto_refresh","sourceId":10}""", sampledAt = 0)
        assertEquals(old, fresh.taskId)
        assertEquals(false, fresh.created)
        assertTrue(repo.enqueueWithResult(type, """{"mode":"manual_source","sourceId":1}""", "remote_article_sync:source:1").created)
    }

    @Test
    fun favoriteIngressCoalescesEquivalentRequestsButKeepsDifferentPoliciesAndModes() = withRepository { repo ->
        val type = "external_favorite_sync"
        val latest = repo.enqueueWithResult(type, """{"mode":"recent"}""", "external_favorite_auto_sync:5:recent")
        val duplicate = repo.enqueueWithResult(type, """{"mode":"recent"}""", "external_favorite_auto_sync:5:recent")
        assertEquals(latest.taskId, duplicate.taskId)
        assertEquals(false, duplicate.wake)
        assertTrue(repo.enqueueWithResult(type, """{"mode":"recent"}""", "external_favorite_sync:5:recent").created)
        assertTrue(repo.enqueueWithResult(type, """{"mode":"history"}""", "external_favorite_sync:5:history").created)
        assertTrue(repo.enqueueWithResult(type, """{"mode":"full_rescan"}""", "external_favorite_sync:5:full_rescan").created)
    }

    @Test
    fun batchOnlyRecordsNewWorkAndDoesNotRelinkTheExistingOwner() = withRepository { repo ->
        val first = repo.enqueue("save_article", """{"first":true}""", "save_article:1")
        val before = repo.getById(first)
        val batch = repo.enqueueBatch("new", listOf(
            AsyncTaskEnqueueRequest("save_article", "{}", "save_article:1"),
            AsyncTaskEnqueueRequest("save_article", "{}", "save_article:2"),
            AsyncTaskEnqueueRequest("save_article", "{}", "save_article:2"),
        ))
        assertEquals(before, repo.getById(first))
        assertEquals(batch.batchId, repo.getById(batch.taskIds.single())?.batch_id)
        assertNull(repo.enqueueBatch("duplicate", listOf(AsyncTaskEnqueueRequest("save_article", "{}", "save_article:2"))).batchId)
    }

    @Test
    fun activeUniqueKeyIndexRejectsDuplicateRunnableTasks() {
        withDatabase { db ->
            val q = db.dailySatoriQueries
            q.insertAsyncTask(
                type = AsyncTaskType.external_favorite_sync.name,
                status = AsyncTaskStatus.queued.name,
                payload_json = "{}",
                checkpoint_json = "",
                result_json = "",
                progress_current = 0,
                progress_total = 0,
                progress_message = "",
                attempt_count = 0,
                max_attempts = 5,
                priority = 0,
                unique_key = "external_favorite_sync:1:sync",
                batch_id = null,
                run_after_ms = null,
                lease_owner = null,
                lease_until_ms = null,
                started_at = null,
                finished_at = null,
                last_error_code = "",
                last_error_message = "",
                created_at = 1,
                updated_at = 1,
            )

            assertFailsWith<Exception> {
                q.insertAsyncTask(
                    type = AsyncTaskType.external_favorite_sync.name,
                    status = AsyncTaskStatus.running.name,
                    payload_json = "{}",
                    checkpoint_json = "",
                    result_json = "",
                    progress_current = 0,
                    progress_total = 0,
                    progress_message = "",
                    attempt_count = 0,
                    max_attempts = 5,
                    priority = 0,
                    unique_key = "external_favorite_sync:1:sync",
                    batch_id = null,
                    run_after_ms = null,
                    lease_owner = null,
                    lease_until_ms = null,
                    started_at = 2,
                    finished_at = null,
                    last_error_code = "",
                    last_error_message = "",
                    created_at = 2,
                    updated_at = 2,
                )
            }
        }
    }

    @Test
    fun enqueueCreatesNewTaskForUniqueKeyAfterPreviousTaskSucceeded() {
        withRepository { repository ->
            val firstId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
                uniqueKey = "external_favorite_sync:1:sync",
            )
            repository.claimForRun(firstId, leaseOwner = "worker-a", leaseUntilMs = 10_000)
            repository.finishSuccess(firstId, """{"ok":true}""")

            val secondId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
                uniqueKey = "external_favorite_sync:1:sync",
            )

            assertTrue(secondId > firstId)
            assertEquals(AsyncTaskStatus.succeeded.name, repository.getById(firstId)!!.status)
            assertEquals(AsyncTaskStatus.queued.name, repository.getById(secondId)!!.status)
        }
    }

    @Test
    fun runningTaskCannotBeClaimedAgain() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
            )

            val firstClaim = repository.claimForRun(taskId, leaseOwner = "worker-a", leaseUntilMs = 10_000)
            val secondClaim = repository.claimForRun(taskId, leaseOwner = "worker-b", leaseUntilMs = 10_000)

            assertEquals(true, firstClaim)
            assertEquals(false, secondClaim)
            assertEquals("worker-a", repository.getById(taskId)!!.lease_owner)
        }
    }

    @Test
    fun terminalTaskIgnoresLateProgressUpdates() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
            )
            repository.claimForRun(taskId, leaseOwner = "worker-a", leaseUntilMs = 10_000)
            repository.finishSuccess(taskId, "{}")
            val finished = repository.getById(taskId)!!

            repository.updateProgress(taskId, current = 7, total = 9, message = "late", checkpointJson = """{"late":true}""")

            val task = repository.getById(taskId)!!
            assertEquals(AsyncTaskStatus.succeeded.name, task.status)
            assertEquals(finished.progress_current, task.progress_current)
            assertEquals(finished.progress_total, task.progress_total)
            assertEquals(finished.progress_message, task.progress_message)
            assertEquals(finished.checkpoint_json, task.checkpoint_json)
        }
    }

    @Test
    fun cancelledTaskIgnoresLateRetryTransition() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
            )
            repository.claimForRun(taskId, leaseOwner = "worker-a", leaseUntilMs = 10_000)
            repository.cancel(taskId)

            repository.markRetry(taskId, "cancelled", "late cancellation", 20_000)
            repository.finishSuccess(taskId, "{}")
            repository.finishFailure(taskId, "late", "late failure")

            assertEquals(AsyncTaskStatus.cancelled.name, repository.getById(taskId)!!.status)
        }
    }

    @Test
    fun cancellingByUniqueKeyReturnsRunningTaskId() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
                uniqueKey = "external_favorite_sync:7:history",
            )
            repository.claimForRun(taskId, leaseOwner = "worker-a", leaseUntilMs = Long.MAX_VALUE)

            val cancelledId = repository.cancelLatestByUniqueKey("external_favorite_sync:7:history")

            assertEquals(taskId, cancelledId)
            assertEquals(AsyncTaskStatus.cancelled.name, repository.getById(taskId)!!.status)
        }
    }

    @Test
    fun processRestartImmediatelyReleasesUnexpiredRunningLease() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
            )
            repository.claimForRun(taskId, leaseOwner = "dead-process", leaseUntilMs = Long.MAX_VALUE)

            repository.markRunningForRetryAfterProcessRestart(nowMs = 1234)

            val recovered = repository.getById(taskId)!!
            assertEquals(AsyncTaskStatus.retrying.name, recovered.status)
            assertNull(recovered.lease_owner)
            assertNull(recovered.lease_until_ms)
        }
    }

    @Test
    fun taskCenterQueryLoadsOnlyRequestedRows() {
        withRepository { repository ->
            repeat(75) { index ->
                repository.enqueue(
                    type = AsyncTaskType.external_favorite_sync.name,
                    payloadJson = """{"index":$index}""",
                )
            }

            val page = runBlocking {
                repository.observeTaskCenter(AsyncTaskFilter(showTerminal = true), limit = 50).first()
            }

            assertEquals(50, page.tasks.size)
            assertEquals(50, page.loadedCount)
            assertEquals(50, page.requestedLimit)
            assertEquals(true, page.hasMore)
        }
    }

    @Test
    fun taskCenterFilterSearchesBeyondNewestUnfilteredPage() {
        withRepository { repository ->
            val targetId = repository.enqueue(
                type = AsyncTaskType.book_viewpoint_generate.name,
                payloadJson = """{"target":true}""",
            )
            repeat(75) { index ->
                repository.enqueue(
                    type = AsyncTaskType.external_favorite_sync.name,
                    payloadJson = """{"index":$index}""",
                )
            }

            val page = runBlocking {
                repository.observeTaskCenter(
                    AsyncTaskFilter(types = setOf(AsyncTaskType.book_viewpoint_generate.name), showTerminal = true),
                    limit = 10,
                ).first()
            }

            assertEquals(listOf(targetId), page.tasks.map { it.id })
            assertEquals(1, page.loadedCount)
            assertEquals(false, page.hasMore)
        }
    }

    @Test
    fun taskCenterShowsExplicitTerminalStatusFilterWhenTerminalRowsAreHiddenByDefault() {
        withRepository { repository ->
            val taskId = repository.enqueue(
                type = AsyncTaskType.external_favorite_sync.name,
                payloadJson = "{}",
            )
            repository.claimForRun(taskId, leaseOwner = "worker-a", leaseUntilMs = 10_000)
            repository.finishSuccess(taskId, "{}")

            val page = runBlocking {
                repository.observeTaskCenter(
                    AsyncTaskFilter(statuses = setOf(AsyncTaskStatus.succeeded.name), showTerminal = false),
                    limit = 10,
                ).first()
            }

            assertEquals(listOf(taskId), page.tasks.map { it.id })
        }
    }

    @Test
    fun pruneOldTasksNeverDeletesQueuedTasks() {
        withRepository { repository ->
            val ids = (0 until 25).map { index ->
                repository.enqueue(
                    type = AsyncTaskType.external_favorite_sync.name,
                    payloadJson = """{"index":$index}""",
                )
            }

            val deletedIds = repository.pruneOldTasks(keepLatest = 20)

            assertEquals(emptyList(), deletedIds)
            assertTrue(repository.getById(ids.first()) != null)
            assertTrue(repository.getById(ids.last()) != null)
            val page = runBlocking {
                repository.observeTaskCenter(AsyncTaskFilter(showTerminal = true), limit = 30).first()
            }
            assertEquals(25, page.tasks.size)
        }
    }

    @Test
    fun predecessorParsingIsIdenticalForWaitingLookupAndFamilyReuse() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)
        val chain = repository.enqueueUniqueFamilyChain(
            request = AsyncTaskEnqueueRequest("remote_news_fetch", "{}", "remote_news_fetch:read"),
            uniqueKeyPrefix = "remote_news_fetch:",
            predecessor = AsyncTaskEnqueueRequest("remote_article_sync", "{}", "remote_article_sync:read"),
        )
        assertTrue(chain.created)
        assertEquals(chain.predecessorId, repository.predecessorIdOf(chain.taskId))
        assertTrue(repository.waitingForPredecessor(chain.taskId))

        val reused = repository.enqueueUniqueFamilyChain(
            request = AsyncTaskEnqueueRequest("remote_news_fetch", "{}", "remote_news_fetch:read"),
            uniqueKeyPrefix = "remote_news_fetch:",
        )
        assertEquals(chain.taskId, reused.taskId)
        assertEquals(chain.predecessorId, reused.predecessorId)
        assertEquals(chain.predecessorId, repository.predecessorIdOf(reused.taskId))

        // A legacy payload the current API never writes: parsing stays lenient and never invents a link.
        db.dailySatoriQueries.updateAsyncTaskDependencyPayload("""{"_afterTaskId":"not-a-number"}""", chain.taskId)
        assertNull(repository.predecessorIdOf(chain.taskId))
        assertEquals(false, repository.waitingForPredecessor(chain.taskId))
    }

    private fun withRepository(block: (AsyncTaskRepository) -> Unit) {
        withDatabase { db -> block(AsyncTaskRepository(db)) }
    }

    @Test
    fun sequentialDependencySurvivesRetryAndReleasesAfterTerminalResult() = withRepository { repository ->
        val first = repository.enqueue("save_article", "{}")
        val second = repository.enqueue("article_memory_extract", "{}")
        repository.linkSequentialTasks(listOf(first, second))
        assertTrue(repository.waitingForPredecessor(second))
        repository.claimForRun(first, "test", Long.MAX_VALUE)
        repository.markRetry(first, "network", "offline", Long.MAX_VALUE)
        assertTrue(repository.waitingForPredecessor(second))
        repository.cancel(first)
        assertEquals(false, repository.waitingForPredecessor(second))
    }

    @Test
    fun differentBusinessSourcesAreNotSerializedAgainstEachOther() = withRepository { repository ->
        val first = repository.enqueue("remote_article_sync", """{"sourceId":1}""", uniqueKey = "ln:source:1")
        val second = repository.enqueue("remote_article_sync", """{"sourceId":2}""", uniqueKey = "ln:source:2")

        assertTrue(repository.claimForRun(first, "run-1", Long.MAX_VALUE))
        assertTrue(
            repository.claimForRun(second, "run-2", Long.MAX_VALUE),
            "a different news source must not wait for another source",
        )
        assertEquals(listOf(first, second), repository.runningTasksOfType("remote_article_sync", 10).map { it.id }.sorted())
    }

    @Test
    fun historyPruningKeepsRecentManualAndAutomaticNews() = withRepository { repository ->
        fun finish(key: String): Long {
            val id = repository.enqueue("remote_news_fetch", "{}", key)
            check(repository.claimForRun(id, "test", Long.MAX_VALUE))
            repository.finishFailure(id, "remote_news_no_material", "no material")
            return id
        }
        val original = finish("remote_news_fetch:due:1797436800000:news")
        val recovery = finish("remote_news_fetch:due:1797436800000:recovery")
        val manual = finish("remote_news_fetch:manual:news")
        val newer = repository.enqueue("save_article", "{}")
        check(repository.claimForRun(newer, "test", Long.MAX_VALUE))
        repository.finishSuccess(newer, "")

        assertTrue(repository.pruneOldTasks(1).isEmpty())
        assertEquals("failed", repository.getById(manual)?.status)
        assertEquals("failed", repository.getById(original)?.status)
        assertEquals("failed", repository.getById(recovery)?.status)
    }

    @Test
    fun retentionOnlyCountsTerminalHistory() = withRepository { repository ->
        val active = repository.enqueue("save_article", "{}")
        val terminal = (1..25).map {
            repository.enqueue("save_article", "{}").also(repository::cancel)
        }
        assertTrue(repository.pruneOldTasks(20).isEmpty())
        assertTrue(terminal.all { repository.getById(it) != null })
        val last = requireNotNull(repository.getById(terminal.last())?.finished_at)
        assertEquals(terminal.take(5), repository.pruneOldTasks(20, last + 8L * 86_400_000).sorted())
        assertTrue(repository.getById(active) != null)
    }

    /**
     * Behavioral conformance for the local proof recorded in the slice status (same evidence directory).
     *
     * P(s) = type = 'article_ai' AND payload_json = '{}' AND unique_key IS NULL AND batch_id IS NULL AND
     * status IN ('queued', 'retrying'); order K(s) = (attempt_count >= max_attempts, started_at IS NULL, id).
     * Inside one write transaction the compaction behind enqueueArticleAiWakeup() matches, for any finite
     * table: the first P row by K is retained, every other P row is retired, rows outside P are untouched,
     * and running it again changes no column of any row. LIMIT 2 only detects "at least two rows"; the
     * UPDATE itself has no LIMIT.
     *
     * Priority keys: the exhausted row has the smallest id and the never-started row the second smallest, so
     * dropping either priority key would retain a different row and this fixture notices. The final id key is
     * NOT proven here: two equal-level started rows differ only in id, and SQLite leaves row order unspecified
     * without an explicit key, so this test does not claim to catch removal of the id key. That tie-break is
     * pinned by the source-contract test AsyncTaskSchemaSourceTest.pendingWakeSelectionEndsItsOrderByTheRowId,
     * and the proof text records it as verified by reading the production SQL.
     */
    @Test
    fun wakeCompactionCollapsesExactlyThePredicateRowsToTheirFirstRow() = withDatabase { db ->
        val repository = AsyncTaskRepository(db)

        val exhaustedStarted = repository.enqueue("article_ai", "{}")
        repeat(5) { round ->
            assertTrue(repository.claimForRun(exhaustedStarted, "exhaust-" + round, Long.MAX_VALUE))
            repository.markRetry(exhaustedStarted, "network", "", 0, consumeAttempt = true)
        }
        assertEquals(5L, repository.getById(exhaustedStarted)?.attempt_count)
        val neverStarted = repository.enqueue("article_ai", "{}")
        val startedFirst = repository.enqueue("article_ai", "{}")
        assertTrue(repository.claimForRun(startedFirst, "start-first", Long.MAX_VALUE))
        repository.markRetry(startedFirst, "network", "", 0, consumeAttempt = false)
        val startedSecond = repository.enqueue("article_ai", "{}")
        assertTrue(repository.claimForRun(startedSecond, "start-second", Long.MAX_VALUE))
        repository.markRetry(startedSecond, "network", "", 0, consumeAttempt = false)
        assertTrue(
            exhaustedStarted < neverStarted && neverStarted < startedFirst && startedFirst < startedSecond,
            "the priority rows hold smaller ids than the retained row, so dropping a priority key changes it",
        )

        // Rows outside P: another type, another payload, a unique key, a batch owner, and two terminal statuses.
        val otherType = repository.enqueue("remote_news_fetch", "{}")
        val otherPayload = repository.enqueue("article_ai", """{"intent":9}""")
        val otherUniqueKey = repository.enqueue("article_ai", "{}", uniqueKey = "independent-wake")
        val otherBatch = repository.enqueueBatch(
            "legacy",
            listOf(AsyncTaskEnqueueRequest("article_ai", "{}")),
        ).taskIds.single()
        val otherRunning = repository.enqueue("article_ai", "{}")
        assertTrue(repository.claimForRun(otherRunning, "run", Long.MAX_VALUE))
        val otherSucceeded = repository.enqueue("article_ai", "{}")
        assertTrue(repository.claimForRun(otherSucceeded, "run", Long.MAX_VALUE))
        repository.finishSuccess(otherSucceeded, "{}")
        val outside = listOf(otherType, otherPayload, otherUniqueKey, otherBatch, otherRunning, otherSucceeded)

        val allIds = listOf(exhaustedStarted, neverStarted, startedFirst, startedSecond) + outside
        val before = allIds.associateWith { requireNotNull(repository.getById(it)) }

        assertEquals(startedFirst, repository.enqueueArticleAiWakeup(), "the first row by K is retained")

        listOf(exhaustedStarted, neverStarted, startedSecond).forEach { id ->
            val previous = before.getValue(id)
            val after = requireNotNull(repository.getById(id))
            val expected = previous.copy(
                status = "cancelled",
                run_after_ms = null,
                lease_owner = null,
                lease_until_ms = null,
                last_error_code = REDUNDANT_ARTICLE_AI_WAKEUP,
                last_error_message = after.last_error_message,
                finished_at = after.finished_at,
                updated_at = after.updated_at,
            )
            assertEquals(expected, after, "every other predicate row is retired on exactly these columns: " + id)
            assertEquals("重复唤醒已合并，文章处理请求保留", after.last_error_message)
            assertEquals(after.finished_at, after.updated_at, "finish and update share one timestamp: " + id)
            assertTrue((after.updated_at ?: 0) >= (previous.updated_at ?: 0), "timestamps move forward: " + id)
        }
        assertEquals(before.getValue(startedFirst), repository.getById(startedFirst), "the retained row keeps every column")
        outside.forEach { id ->
            assertEquals(before.getValue(id), repository.getById(id), "rows outside P are untouched: " + id)
        }

        val tableBefore = allIds.associateWith { requireNotNull(repository.getById(it)) }
        assertEquals(startedFirst, repository.enqueueArticleAiWakeup(), "a second compaction keeps the same row")
        allIds.forEach { id ->
            assertEquals(tableBefore.getValue(id), repository.getById(id), "a second compaction changes no column: " + id)
        }
        // Retention keeps every one of these rows, so this fixture database holds no other row.
        assertEquals(emptyList(), repository.pruneOldTasks(keepLatest = allIds.size.toLong()))
    }

    private fun withDatabase(block: (DailySatoriDatabase) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        block(db)
        driver.close()
    }
}
