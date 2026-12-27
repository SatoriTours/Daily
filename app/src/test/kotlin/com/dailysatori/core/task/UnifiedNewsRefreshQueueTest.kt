package com.dailysatori.core.task

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.AsyncTaskEnqueueRequest
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedNewsRefreshQueueTest {
    @Test
    fun bothDeviceMidnightInputsShareAWholePairInEitherOrder() = withShanghai {
        for ((firstTick, secondTick) in listOf(1797436800000L to 1797436799999L, 1797436799999L to 1797436800000L)) {
            withTasks { tasks ->
                val first = enqueueUnifiedNewsRefresh(tasks, true, false, "due", firstTick, schedule = {})
                val second = enqueueUnifiedNewsRefresh(tasks, true, false, "due", secondTick, schedule = {})
                assertTrue(first.created)
                assertFalse(second.created)
                assertEquals(first.taskId, second.taskId)
                assertEquals(first.predecessorId, second.predecessorId)
                assertEquals(listOf(first.taskId, first.predecessorId).toSet(), tasks.runnableTasks(Long.MAX_VALUE).map { it.id }.toSet())
                val row = requireNotNull(tasks.getById(first.taskId))
                val payload = Json.parseToJsonElement(row.payload_json).jsonObject
                assertEquals(1797436800000L, payload.getValue("tickDueAtMs").jsonPrimitive.long)
            }
        }
    }

    @Test
    fun anActiveLegacyMidnightPairIsReusedWithoutRestartingEitherTask() = withShanghai {
        withTasks { tasks ->
            val legacy = seedMidnightPair(tasks, 1797436799999L)
            val sync = requireNotNull(legacy.predecessorId)
            assertTrue(tasks.claimForRun(sync, "live-legacy-sync", Long.MAX_VALUE))

            val result = enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1797436800000L, schedule = {})

            assertFalse(result.created)
            assertEquals(legacy.taskId, result.taskId)
            assertEquals(sync, result.predecessorId)
            assertTrue(tasks.hasRunningLease(sync, "live-legacy-sync"))
        }
    }

    @Test
    fun aFailedLegacyMidnightChainDoesNotRestartUnderTheCanonicalKey() = withShanghai {
        withTasks { tasks ->
            val legacy = seedMidnightPair(tasks, 1797436799999L)
            assertTrue(tasks.claimForRun(legacy.taskId, "legacy", Long.MAX_VALUE))
            tasks.finishFailure(legacy.taskId, "offline", "offline")
            val scheduled = mutableListOf<Long>()

            val again = enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1797436800000L, schedule = scheduled::add)

            assertFalse(again.created)
            assertEquals(legacy.taskId, again.taskId)
            assertTrue(scheduled.isEmpty(), "a terminal receipt does not re-kick its RSS predecessor")
        }
    }

    @Test
    fun recoveryRetiresTheExtraPairWhenBothHistoricalMidnightKeysWereAlreadyQueued() = withShanghai {
        withTasks { tasks ->
            val earlier = seedMidnightPair(tasks, 1797436799999L)
            val duplicate = seedMidnightPair(tasks, 1797436800000L)

            retireSupersededNewsWork(tasks, 1797436800000L)

            assertEquals("queued", tasks.getById(earlier.taskId)?.status)
            assertEquals("queued", tasks.getById(requireNotNull(earlier.predecessorId))?.status)
            assertEquals("failed", tasks.getById(duplicate.taskId)?.status)
            assertEquals("failed", tasks.getById(requireNotNull(duplicate.predecessorId))?.status)
        }
    }

    private fun seedMidnightPair(tasks: AsyncTaskRepository, raw: Long) = tasks.enqueueUniqueFamilyChain(
        request = AsyncTaskEnqueueRequest(
            "remote_news_fetch", unifiedNewsGenerateTaskPayloadJson(true, false, "due", raw),
            "remote_news_fetch:due:$raw:news",
        ),
        uniqueKeyPrefix = "remote_news_fetch:due:$raw:",
        predecessor = AsyncTaskEnqueueRequest("remote_article_sync", """{"mode":"due"}""", "remote_article_sync:due:$raw:sync"),
    )

    private fun withShanghai(block: () -> Unit) {
        val previous = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            block()
        } finally {
            java.util.TimeZone.setDefault(previous)
        }
    }

    @Test
    fun manualAndAutomaticRefreshesKeepSeparateIdentities() = withTasks { tasks ->
        val manual = enqueueUnifiedNewsRefresh(tasks, true, false, "manual", schedule = {})
        assertTrue(tasks.claimForRun(manual.taskId, "test", Long.MAX_VALUE))
        val automatic = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = {},
        )

        assertTrue(automatic.created)
        assertNotEquals(manual.taskId, automatic.taskId)
        assertEquals("running", tasks.getById(manual.taskId)!!.status)
        assertFalse("_afterTaskId" in Json.parseToJsonElement(tasks.getById(manual.taskId)!!.payload_json).jsonObject)
    }

    @Test
    fun concurrentAutomaticEnqueuesForOneTickCreateASingleGenerationTask() = withTasks { tasks ->
        val scheduled = java.util.Collections.synchronizedList(mutableListOf<Long>())
        // JdbcSqliteDriver shares one connection, so true parallel writers cannot be exercised
        // here; the enqueue path itself is guarded by the family uniqueness plus the repository's
        // unique-constraint fallback. What this pins down is that repeated triggers for one tick
        // never add a second generation task.
        val first = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", schedule = { id -> scheduled.add(id) }, tickDueAtMs = 1_700_000_000_000L,
        )
        val second = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", schedule = { id -> scheduled.add(id) }, tickDueAtMs = 1_700_000_000_000L,
        )
        assertEquals(listOf(first.predecessorId, first.taskId), scheduled.toList())

        assertEquals(first.taskId, second.taskId)
        assertFalse(second.created)
        assertEquals(1, tasks.runnableTasksByType("remote_news_fetch", Long.MAX_VALUE).size)
    }

    @Test
    fun tickIdentityRoundTripsAndLegacyPayloadsStayNullable() = withTasks { tasks ->
        val withTick = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", schedule = { }, tickDueAtMs = 1_700_000_000_000L,
        )
        val lenient = Json { ignoreUnknownKeys = true }
        val tickPayload = lenient.decodeFromString<UnifiedNewsGenerateTaskPayload>(
            tasks.getById(withTick.taskId)!!.payload_json,
        )
        assertEquals(1_700_000_000_000L, tickPayload.tickDueAtMs)

        // An automatic task already in flight is reused, not duplicated, by another automatic run.
        val automaticAgain = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", schedule = { }, tickDueAtMs = 1_700_000_000_000L,
        )
        assertFalse(automaticAgain.created)
        assertEquals(withTick.taskId, automaticAgain.taskId)

        val legacy = lenient.decodeFromString<UnifiedNewsGenerateTaskPayload>(
            """{"force":true,"ignoreSourceTimeFilter":false,"mode":"due"}""",
        )
        assertEquals(null, legacy.tickDueAtMs)
    }

    @Test
    fun eachModeOwnsItsIdentityAndOnlySameIdentityMerges() = withTasks { tasks ->
        val scheduled = mutableListOf<Long>()
        val automatic = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = { id -> scheduled.add(id) },
        )
        val payload = Json.parseToJsonElement(tasks.getById(automatic.taskId)!!.payload_json).jsonObject
        val predecessor = payload.getValue("_afterTaskId").jsonPrimitive.long
        val manual = enqueueUnifiedNewsRefresh(tasks, true, false, "manual") { }
        val backfill = enqueueUnifiedNewsRefresh(tasks, false, false, "backfill") { }
        val manualAgain = enqueueUnifiedNewsRefresh(tasks, true, false, "manual") { }

        assertNotEquals(automatic.taskId, manual.taskId)
        assertNotEquals(automatic.taskId, backfill.taskId)
        assertEquals(listOf(predecessor, automatic.taskId), scheduled)
        assertEquals(manual.taskId, manualAgain.taskId)
        assertFalse(manualAgain.created)
        assertTrue(tasks.waitingForPredecessor(automatic.taskId))
        assertTrue(tasks.claimForRun(predecessor, "test", Long.MAX_VALUE))
        tasks.finishSuccess(predecessor, "")
        assertFalse(tasks.waitingForPredecessor(automatic.taskId))
    }

    @Test
    fun retryIsReusedWithinTheSameIdentityOnly() = withTasks { tasks ->
        val manual = enqueueUnifiedNewsRefresh(tasks, true, true, "manual", schedule = {})
        assertTrue(tasks.claimForRun(manual.taskId, "test", Long.MAX_VALUE))
        tasks.markRetry(manual.taskId, "network", "offline", Long.MAX_VALUE)
        val manualAgain = enqueueUnifiedNewsRefresh(tasks, true, false, "manual", schedule = {})
        val automatic = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = {},
        )

        assertEquals(manual.taskId, manualAgain.taskId)
        assertNotEquals(manual.taskId, automatic.taskId)
        val task = tasks.getById(manual.taskId)!!
        assertEquals("retrying", task.status)
        assertEquals(Long.MAX_VALUE, task.run_after_ms)
        val payload = Json.decodeFromString<UnifiedNewsGenerateTaskPayload>(task.payload_json)
        assertEquals(true, payload.force)
        assertEquals(true, payload.ignoreSourceTimeFilter)
    }

    @Test
    fun aStalledOlderWindowCannotBlockTheNextWindowGeneration() = withTasks { tasks ->
        // Reported stall: a generation whose sync predecessor never reaches a terminal state stays
        // queued forever; remote_news_fetch is serial, so that zombie would block every later window.
        val stalled = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = {},
        )
        val stalledPayload = Json.parseToJsonElement(tasks.getById(stalled.taskId)!!.payload_json).jsonObject
        assertTrue("_afterTaskId" in stalledPayload)

        val next = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_086_400_000L, schedule = {},
        )
        assertEquals("failed", tasks.getById(stalled.taskId)!!.status)

        val nextPayload = Json.parseToJsonElement(tasks.getById(next.taskId)!!.payload_json).jsonObject
        val nextPredecessor = nextPayload.getValue("_afterTaskId").jsonPrimitive.long
        assertTrue(tasks.claimForRun(nextPredecessor, "test", Long.MAX_VALUE))
        tasks.finishSuccess(nextPredecessor, "")
        assertTrue(
            tasks.claimForSerialRun(next.taskId, "remote_news_fetch", "test", Long.MAX_VALUE),
            "the newest window must still reach generation",
        )
    }

    @Test
    fun syncBackoffReleasesOnlyTheNewsGenerationDependency() = withTasks { tasks ->
        val refresh = enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1_700_000_000_000L, schedule = {})
        val sync = requireNotNull(refresh.predecessorId)
        val ordinarySuccessor = tasks.enqueue("save_article", "{}")
        tasks.linkSequentialTasks(listOf(sync, ordinarySuccessor))
        assertTrue(tasks.waitingForPredecessor(refresh.taskId))
        assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
        tasks.markRetry(sync, "timeout", "offline", Long.MAX_VALUE)

        assertFalse(tasks.waitingForPredecessor(refresh.taskId))
        assertTrue(tasks.waitingForPredecessor(ordinarySuccessor))
        assertEquals("retrying", tasks.getById(sync)?.status)
    }

    @Test
    fun stuckSyncDoesNotBlockGenerationPastThePersistedGracePeriod() = withTasks { tasks ->
        val refresh = enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1_700_000_000_000L, schedule = {})
        val sync = requireNotNull(refresh.predecessorId)
        assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
        val created = requireNotNull(tasks.getById(refresh.taskId)).created_at
        val runner = AsyncTaskRunner(
            tasks, AsyncTaskHandlerRegistry(emptyList()), nowMs = { created + 5 * 60_000L },
        )

        // With no registered handler a successful claim fails terminally; it must not stay blocked.
        assertIs<AsyncTaskRunOutcome.Failed>(runBlocking { runner.run(refresh.taskId) })
        assertEquals("handler_missing", tasks.getById(refresh.taskId)?.last_error_code)
        assertEquals("running", tasks.getById(sync)?.status)
    }

    @Test
    fun supersedingATickRetiresItsParkedGenerationAndSyncButNotSourceWork() = withTasks { tasks ->
        val first = enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1_700_000_000_000L, schedule = {})
        val sync = requireNotNull(first.predecessorId)
        val history = tasks.enqueue(
            "remote_article_sync", remoteArticleSyncTaskPayloadJson("history", 7), "remote_article_sync:source:7:history",
        )
        assertTrue(tasks.claimForRun(first.taskId, "generation", Long.MAX_VALUE))
        assertTrue(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
        tasks.markRetry(first.taskId, "offline", "offline", Long.MAX_VALUE)
        tasks.markRetry(sync, "offline", "offline", Long.MAX_VALUE)

        enqueueUnifiedNewsRefresh(tasks, true, false, "due", 1_700_086_400_000L, schedule = {})

        assertEquals("failed", tasks.getById(first.taskId)?.status)
        assertEquals("failed", tasks.getById(sync)?.status)
        assertEquals("queued", tasks.getById(history)?.status)
    }

    @Test
    fun reenteringAnOlderWindowDoesNotRetireTheNewerPendingWindow() = withTasks { tasks ->
        val newer = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_086_400_000L, schedule = {},
        )
        val older = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = {},
        )

        assertNotEquals(newer.taskId, older.taskId)
        assertEquals("queued", tasks.getById(newer.taskId)!!.status)
        assertEquals("queued", tasks.getById(older.taskId)!!.status)
    }

    @Test
    fun scheduledWindowKeepsThePendingManualRefresh() = withTasks { tasks ->
        val manual = enqueueUnifiedNewsRefresh(tasks, true, false, "manual", schedule = {})
        enqueueUnifiedNewsRefresh(tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = {})

        assertEquals("queued", tasks.getById(manual.taskId)!!.status)
    }

    @Test
    fun supersededRunningWindowIsCancelledThroughItsOwnLease() = withTasks { tasks ->
        val cancelledWork = mutableListOf<Long>()
        val older = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L,
            schedule = {}, cancelWork = { cancelledWork.add(it) },
        )
        assertTrue(tasks.claimForRun(older.taskId, "old-run", Long.MAX_VALUE))
        assertEquals("running", tasks.getById(older.taskId)!!.status)

        val newer = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_086_400_000L,
            schedule = {}, cancelWork = { cancelledWork.add(it) },
        )

        val superseded = tasks.getById(older.taskId)!!
        assertEquals("cancelled", superseded.status)
        assertNull(superseded.lease_owner, "the old execution must lose its lease")
        assertFalse(tasks.hasRunningLease(older.taskId, "old-run"), "a late write from the old run is rejected")
        assertEquals(listOf(older.taskId), cancelledWork)
        assertEquals("queued", tasks.getById(newer.taskId)!!.status)
    }

    @Test
    fun aRunningWindowIsReusedInsteadOfRestarted() = withTasks { tasks ->
        val first = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L, schedule = {},
        )
        assertTrue(tasks.claimForRun(first.taskId, "live-run", Long.MAX_VALUE))
        val again = enqueueUnifiedNewsRefresh(
            tasks, true, false, "due", tickDueAtMs = 1_700_000_000_000L,
            schedule = {}, cancelWork = { error("a healthy run must not be cancelled") },
        )

        assertEquals(first.taskId, again.taskId)
        assertFalse(again.created)
        assertEquals("running", tasks.getById(first.taskId)!!.status)
    }

    private fun withTasks(block: (AsyncTaskRepository) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            block(AsyncTaskRepository(DailySatoriDatabase(driver)))
        }
    }
}
