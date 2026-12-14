package com.dailysatori.core.task

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ReminderAiBatchRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ReminderRepository
import com.dailysatori.core.navigation.ReminderAiBatchRoute
import com.dailysatori.service.asynctask.AsyncTaskExecutionLease
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.service.asynctask.reminderAiRetryDecision
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSink
import com.dailysatori.service.diagnostics.Diagnostics
import com.dailysatori.service.diagnostics.SafeDiagnosticEvent
import com.dailysatori.service.reminder.ReminderBatchCodec
import com.dailysatori.service.reminder.ReminderDraftCodec
import com.dailysatori.service.reminder.ReminderInputFragment
import com.dailysatori.service.reminder.ReminderInterpretationRemote
import com.dailysatori.service.reminder.ReminderAiBatchStatus
import com.dailysatori.service.reminder.ReminderProfileSnapshot
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ReminderAiParseTaskHandlerTest {
    @Test
    fun invalidFieldsReportSpecificChineseValidationReason() = runBlocking {
        val events = mutableListOf<SafeDiagnosticEvent>()
        val previous = DiagnosticLog.diagnostics
        DiagnosticLog.diagnostics = Diagnostics(DiagnosticSink { events.add(it) })
        try {
            withRepository { repository ->
                val batch = repository.enqueueOrReuse("续费", TimeZone.UTC, LocalDate(2026, 9, 2))
                val response = """[{"source_index":0,"content":"续费","start_date":"2026-09-02","end_date":"2026-09-02","first_reminder_time":"25:00","active_day_rule":"daily","recurrence_rule":"monthly:2"}]"""
                val result = ReminderAiParseTaskHandler(repository, RecordingRemote(response), fixedBatchCodec(), FixedClock)
                    .execute(94, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

                assertIs<AsyncTaskExecutionResult.PermanentFailure>(result)
                val error = repository.getBatch(batch.id)!!.errorSummary
                assertTrue(error.contains("第 1 条"), error)
                assertTrue(error.contains("first_reminder_time 必须是本地时间 HH:MM"), error)
                assertEquals(listOf("first_reminder_time"), events.map { it.attributes["reminderField"] })
                assertTrue(events.all { it.contentOmitted })
            }
        } finally {
            DiagnosticLog.diagnostics = previous
        }
    }

    @Test
    fun orphanRecoveryRunsToOneNotificationRouteAndIdempotentConfirmedReminder() = runBlocking {
        withDatabase { database, _ ->
            val batches = ReminderAiBatchRepository(database)
            val tasks = AsyncTaskRepository(database)
            val orphan = batches.enqueueOrReuse("pay card", TimeZone.UTC, LocalDate(2026, 9, 2))
            val notifier = RecordingNotifier()
            val taskIds = batches.reconcileOrphanedActiveBatches(
                ReminderAiParseTaskHandler.TYPE,
                ::reminderAiParseTaskPayloadJson,
                { "reminder_ai_parse:$it" },
            )
            val handler = ReminderAiParseTaskHandler(
                batches,
                RecordingRemote("""[{"source_index":0,"content":"pay card","start_date":"2026-09-02","end_date":"2026-09-02","first_reminder_time":"09:00","active_day_rule":"daily","recurrence_rule":"once"}]"""),
                fixedBatchCodec(), FixedClock, notifier,
            )
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)), nowMs = { FixedClock.now().toEpochMilliseconds() })

            assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(taskIds.single()))
            assertEquals(listOf(orphan.id), notifier.ready)
            assertEquals(orphan.id, ReminderAiBatchRoute(orphan.id).batchId)

            val ready = batches.getBatch(orphan.id)!!
            val reminderId = "${orphan.id}:0"
            val codec = ReminderDraftCodec(now = { FixedClock.now() }, currentTimeZone = { TimeZone.UTC })
            val draft = codec.decodeInterpretationResponse(ready.drafts.single().draftJson, TimeZone.UTC).copy(id = reminderId)
            val reminders = ReminderRepository(database, TimeZone.UTC)
            val scheduleId=kotlin.test.assertNotNull(batches.confirmDraft(orphan.id,0,0,draft,ReminderProfileSnapshot.standard()))
            assertEquals(scheduleId,batches.confirmDraft(orphan.id,0,0,draft,ReminderProfileSnapshot.standard()))
            val scheduled=mutableSetOf<String>()
            val scheduling=com.dailysatori.service.reminder.ReminderScheduleTaskHandler(batches,tasks) { scheduled+=it }
            val schedulingRunner=AsyncTaskRunner(tasks,AsyncTaskHandlerRegistry(listOf(scheduling)))
            assertEquals(AsyncTaskRunOutcome.Succeeded,schedulingRunner.run(scheduleId))
            assertEquals(setOf(reminderId),scheduled)

            assertEquals(reminderId, reminders.get(reminderId)?.id)
            assertEquals(ReminderAiBatchStatus.CONFIRMED, batches.getBatch(orphan.id)?.status)
            assertEquals(1, notifier.ready.size)
        }
    }

    @Test
    fun parsesAllFragmentsInOneAiCallAndPersistsReadyDraftsWithTimingCheckpoints() = runBlocking {
        withRepository { repository ->
            val batch = repository.enqueueOrReuse("first; second", TimeZone.UTC, LocalDate(2026, 9, 2))
            val reporter = RecordingReporter()
            val remote = RecordingRemote("""
                [{"source_index":0,"content":"first","start_date":"2026-09-02","end_date":"2026-09-02","first_reminder_time":"09:00","active_day_rule":"daily","recurrence_rule":"once"},{"source_index":1,"content":"second","start_date":"2026-09-03","end_date":"2026-09-03","first_reminder_time":"10:00","active_day_rule":"daily","recurrence_rule":"once"}]
            """.trimIndent(), onRequest = { assertEquals(1L to 4L, reporter.progress.last()) })
            val notifier = RecordingNotifier()
            val handler = ReminderAiParseTaskHandler(repository, remote, fixedBatchCodec(), FixedClock, notifier)

            val result = handler.execute(91, reminderAiParseTaskPayloadJson(batch.id), "", reporter)

            assertIs<AsyncTaskExecutionResult.Success>(result)
            assertEquals(1, remote.calls)
            assertEquals(listOf(0, 1), remote.fragments.single().map(ReminderInputFragment::index))
            assertEquals(listOf("first", "second"), repository.getBatch(batch.id)?.drafts?.map { it.sourceText })
            assertEquals(listOf(batch.id), notifier.ready)
            assertTrue(reporter.checkpoints.any { it.contains("queue_wait_ms") })
            assertTrue(reporter.checkpoints.any { it.contains("persist_ms") })
            assertEquals((0L..4L).map { it to 4L }, reporter.progress)
        }
    }

    @Test
    fun terminalFailureClaimsAndPostsOnlyOnceAcrossDuplicateWorkerDelivery() = runBlocking {
        withRepository { repository ->
            val batch = repository.enqueueOrReuse("do not notify twice", TimeZone.UTC, LocalDate(2026, 9, 2))
            val notifier = RecordingNotifier()
            val handler = ReminderAiParseTaskHandler(
                repository,
                RecordingRemote(IllegalStateException("AI is not configured")),
                fixedBatchCodec(),
                FixedClock,
                notifier,
            )

            handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())
            handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

            assertEquals(listOf(batch.id), notifier.failed)
            assertTrue(repository.getBatch(batch.id)?.terminalNotificationAt != null)
        }
    }

    @Test
    fun fencedAiResponseProducesReadyDraftAndRetainsOriginalInput() = runBlocking {
        withRepository { repository ->
            val original = "renew domain"
            val batch = repository.enqueueOrReuse(original, TimeZone.UTC, LocalDate(2026, 9, 2))
            val remote = RecordingRemote("""
                Here is the parsed reminder:
                ```json
                [{"source_index":0,"content":"renew domain","start_date":"2026-09-02","end_date":"2026-09-02","first_reminder_time":"09:00","active_day_rule":"daily","recurrence_rule":"once"}]
                ```
            """.trimIndent())
            val handler = ReminderAiParseTaskHandler(repository, remote, fixedBatchCodec(), FixedClock)

            val result = handler.execute(93, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

            assertIs<AsyncTaskExecutionResult.Success>(result)
            val ready = repository.getBatch(batch.id)!!
            assertEquals(ReminderAiBatchStatus.READY_FOR_CONFIRMATION, ready.status)
            assertEquals(original, ready.originalInput)
            assertEquals(listOf(0), ready.drafts.map { it.sourceIndex })
            assertEquals(1, remote.calls)
        }
    }

    @Test
    fun recoveredTerminalBatchClaimsAndPostsExactlyOnceAfterPersistenceBeforeClaim() = runBlocking {
        withRepository { repository ->
            val batch = repository.enqueueOrReuse("persisted before crash", TimeZone.UTC, LocalDate(2026, 9, 2))
            repository.markRunning(batch.id, 92, 1)
            repository.markReady(batch.id, listOf(com.dailysatori.service.reminder.ReminderAiBatchDraft(0, "persisted before crash", "{}")))
            val notifier = RecordingNotifier()
            val handler = ReminderAiParseTaskHandler(repository, RecordingRemote("[]"), fixedBatchCodec(), FixedClock, notifier)

            handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())
            handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

            assertEquals(listOf(batch.id), notifier.ready)
            assertTrue(repository.getBatch(batch.id)?.terminalNotificationAt != null)
        }
    }

    @Test
    fun recoveredFailedBatchClaimsAndPostsOnceAfterPersistenceBeforeClaim() = runBlocking {
        withRepository { repository ->
            val batch = repository.enqueueOrReuse("failed before crash", TimeZone.UTC, LocalDate(2026, 9, 2))
            repository.markRunning(batch.id, 92, 1)
            repository.markFailed(batch.id, "AI is not configured")
            val notifier = RecordingNotifier()
            val handler = ReminderAiParseTaskHandler(repository, RecordingRemote("[]"), fixedBatchCodec(), FixedClock, notifier)

            handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())
            handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

            assertEquals(listOf(batch.id), notifier.failed)
            assertTrue(repository.getBatch(batch.id)?.terminalNotificationAt != null)
        }
    }

    @Test
    fun retriesTransientFailuresAtThirtySecondsThenTwoMinutesAndPersistsFinalOriginalInputFailure() = runBlocking {
        withRepository { repository ->
            val batch = repository.enqueueOrReuse("do not lose this", TimeZone.UTC, LocalDate(2026, 9, 2))
            val handler = ReminderAiParseTaskHandler(repository, RecordingRemote(IllegalStateException("timeout")), fixedBatchCodec(), FixedClock)

            val first = handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())
            val second = handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())
            val third = handler.execute(92, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

            assertEquals(30_000L, reminderAiRetryDecision(IllegalStateException("timeout"), 1).retryDelayMs)
            assertEquals(120_000L, reminderAiRetryDecision(IllegalStateException("timeout"), 2).retryDelayMs)
            assertTrue(assertIs<AsyncTaskExecutionResult.RetryableFailure>(first).retryAfterMs!! > 30_000L)
            assertTrue(assertIs<AsyncTaskExecutionResult.RetryableFailure>(second).retryAfterMs!! > 120_000L)
            assertIs<AsyncTaskExecutionResult.PermanentFailure>(third)
            assertEquals("do not lose this", repository.getBatch(batch.id)?.originalInput)
        }
    }

    @Test
    fun configurationAuthAndMalformedResponsesFailPermanentlyWithoutRetry() = runBlocking {
        withRepository { repository ->
            listOf(
                IllegalStateException("AI is not configured"),
                IllegalStateException("401 unauthorized"),
                "[{\"source_index\":0,\"content\":\"missing required fields\"}]",
            ).forEachIndexed { index, response ->
                val batch = repository.enqueueOrReuse("input $index", TimeZone.UTC, LocalDate(2026, 9, 2))
                val result = ReminderAiParseTaskHandler(
                    repository,
                    RecordingRemote(response),
                    fixedBatchCodec(),
                    FixedClock,
                ).execute(index.toLong() + 100, reminderAiParseTaskPayloadJson(batch.id), "", RecordingReporter())

                assertIs<AsyncTaskExecutionResult.PermanentFailure>(result)
                assertEquals(ReminderAiBatchStatus.PARSE_FAILED, repository.getBatch(batch.id)?.status)
                assertEquals("input $index", repository.getBatch(batch.id)?.originalInput)
            }
        }
    }

    @Test
    fun runnerTimeoutUsesReminderRetryScheduleAndTerminallyFailsOriginalBatch() = runBlocking {
        withDatabase { database, driver ->
            val batches = ReminderAiBatchRepository(database)
            val tasks = AsyncTaskRepository(database)
            val batch = batches.enqueueOrReuse("keep this input", TimeZone.UTC, LocalDate(2026, 9, 2))
            val handler = ReminderAiParseTaskHandler(batches, RecordingRemote("[]", delayMillis = 50), fixedBatchCodec(), FixedClock)
            val taskId = tasks.enqueue(ReminderAiParseTaskHandler.TYPE, reminderAiParseTaskPayloadJson(batch.id), maxAttempts = 5)
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)), nowMs = { FixedClock.now().toEpochMilliseconds() }, executionTimeoutMs = { 1 })

            assertEquals(AsyncTaskRunOutcome.RetryScheduled, runner.run(taskId))
            assertEquals(FixedClock.now().toEpochMilliseconds() + 30_000L, tasks.getById(taskId)?.run_after_ms)
            makeRunnable(driver, taskId)
            assertEquals(AsyncTaskRunOutcome.RetryScheduled, runner.run(taskId))
            assertEquals(FixedClock.now().toEpochMilliseconds() + 120_000L, tasks.getById(taskId)?.run_after_ms)
            makeRunnable(driver, taskId)
            assertEquals(AsyncTaskRunOutcome.Failed, runner.run(taskId))
            assertEquals("failed", tasks.getById(taskId)?.status)
            assertEquals(ReminderAiBatchStatus.PARSE_FAILED, batches.getBatch(batch.id)?.status)
            assertEquals("keep this input", batches.getBatch(batch.id)?.originalInput)
        }
    }

    @Test
    fun timeoutBeforeHandlerConsumesEachLeasedAttempt() = verifyTimeouts(emptySet())

    @Test
    fun timeoutAfterMarkRunningDoesNotConsumeTwice() = verifyTimeouts(setOf(1, 2, 3))

    @Test
    fun timeoutBeforeHandlerAfterEarlierMarkRunningUsesCurrentAttempt() = verifyTimeouts(setOf(1, 3))

    private fun verifyTimeouts(enterHandler: Set<Int>) = withDatabase { database, driver ->
        val batches = ReminderAiBatchRepository(database)
        val tasks = AsyncTaskRepository(database)
        val input = "明天取件\n后天还书"
        val batch = batches.enqueueOrReuse(input, TimeZone.UTC, LocalDate(2026, 9, 2))
        val notifier = RecordingNotifier()
        val remote = RecordingRemote("[]")
        val handler = ReminderAiParseTaskHandler(batches, remote, fixedBatchCodec(), FixedClock, notifier)
        val taskId = tasks.enqueue(handler.type, reminderAiParseTaskPayloadJson(batch.id), maxAttempts = 5)
        var run = 0
        val interrupted = object : AsyncTaskHandler by handler {
            override suspend fun execute(taskId: Long, payloadJson: String, checkpointJson: String,
                reporter: AsyncTaskProgressReporter): AsyncTaskExecutionResult {
                // Trigger the runner's timeout path without depending on a scheduler or a wall-clock race.
                if (++run !in enterHandler) withTimeout(0L) { error("must not enter handler") }
                return handler.execute(taskId, payloadJson, checkpointJson, object : AsyncTaskProgressReporter by reporter {
                    override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                        assertEquals(run.toLong(), batches.getBatch(batch.id)?.attemptCount)
                        withTimeout(0L) { error("must not pass first progress report") }
                    }
                })
            }
        }
        val now = FixedClock.now().toEpochMilliseconds()
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(interrupted)), nowMs = { now })
        for ((index, wait) in listOf(30_000L, 120_000L).withIndex()) {
            assertEquals(AsyncTaskRunOutcome.RetryScheduled, runner.run(taskId))
            assertEquals(now + wait, tasks.getById(taskId)?.run_after_ms)
            assertEquals(index + 1L, tasks.getById(taskId)?.attempt_count)
            assertEquals(index + 1L, batches.getBatch(batch.id)?.attemptCount)
            assertTrue(notifier.failed.isEmpty())
            makeRunnable(driver, taskId)
        }
        assertEquals(AsyncTaskRunOutcome.Failed, runner.run(taskId))
        assertEquals("failed", tasks.getById(taskId)?.status)
        val failed = requireNotNull(batches.getBatch(batch.id))
        assertEquals(3L, failed.attemptCount)
        assertEquals(ReminderAiBatchStatus.PARSE_FAILED, failed.status)
        assertEquals(input, failed.originalInput)
        assertEquals(listOf(batch.id), notifier.failed)
        assertEquals(0, remote.calls)
    }

    @Test
    fun interruptedAttemptIsReusedAfterTakeoverAndStaleTimeoutCannotFailBatch() = withDatabase { database, _ ->
        val batches = ReminderAiBatchRepository(database)
        val tasks = AsyncTaskRepository(database)
        val batch = batches.enqueueOrReuse("keep original", TimeZone.UTC, LocalDate(2026, 9, 2))
        val payload = reminderAiParseTaskPayloadJson(batch.id)
        val handler = ReminderAiParseTaskHandler(batches, RecordingRemote(IllegalStateException("timeout")), fixedBatchCodec(), FixedClock)
        val id = tasks.enqueue(handler.type, payload, maxAttempts = 5)
        fun reporter(owner: String) = object : AsyncTaskProgressReporter by RecordingReporter() {
            override val executionLease = AsyncTaskExecutionLease(id, owner)
        }
        assertTrue(tasks.claimForRun(id, "old", 1L))
        assertTrue(batches.markRunning(batch.id, id, 1))
        tasks.markExpiredRunningForRetry(2L)
        assertTrue(tasks.claimForRun(id, "new", Long.MAX_VALUE))
        val retry = assertIs<AsyncTaskExecutionResult.RetryableFailure>(handler.execute(id, payload, "", reporter("new")))
        assertEquals(FixedClock.now().toEpochMilliseconds() + 30_000L, retry.retryAfterMs)
        assertEquals(1L, batches.getBatch(batch.id)?.attemptCount)
        tasks.markRetry(id, retry.code, retry.message, 0L)
        assertTrue(tasks.claimForRun(id, "third", Long.MAX_VALUE))
        handler.onExecutionTimeout(id, payload, "", reporter("old"))
        assertEquals(1L, batches.getBatch(batch.id)?.attemptCount)
        tasks.cancel(id)
        handler.onExecutionTimeout(id, payload, "", reporter("third"))
        assertEquals(1L, batches.getBatch(batch.id)?.attemptCount)
        assertEquals(ReminderAiBatchStatus.RUNNING, batches.getBatch(batch.id)?.status)
    }

    @Test
    fun cancellationAtFinalTimeoutReportCannotCommitFailure() = withDatabase { database, _ ->
        val batches = ReminderAiBatchRepository(database)
        val tasks = AsyncTaskRepository(database)
        val batch = batches.enqueueOrReuse("原输入", TimeZone.UTC, LocalDate(2026, 9, 2))
        val notifier = RecordingNotifier()
        val handler = ReminderAiParseTaskHandler(batches, RecordingRemote("[]"), fixedBatchCodec(), FixedClock, notifier)
        val payload = reminderAiParseTaskPayloadJson(batch.id)
        val id = tasks.enqueue(handler.type, payload, maxAttempts = 5)
        for (index in 1..2) {
            assertTrue(tasks.claimForRun(id, "owner-$index", Long.MAX_VALUE))
            tasks.markRetry(id, "timeout", "", 0L)
        }
        assertTrue(tasks.claimForRun(id, "last", Long.MAX_VALUE))
        assertTrue(batches.markRunning(batch.id, id, 3))
        handler.onExecutionTimeout(id, payload, "", object : AsyncTaskProgressReporter {
            override val executionLease = AsyncTaskExecutionLease(id, "last")
            override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                tasks.cancel(id)
            }
        })
        assertEquals("cancelled", tasks.getById(id)?.status)
        assertEquals(ReminderAiBatchStatus.RUNNING, batches.getBatch(batch.id)?.status)
        assertTrue(notifier.failed.isEmpty())
    }

    @Test
    fun timeoutAfterThirdFailureWasPersistedKeepsTaskFailed() = withDatabase { database, _ ->
        val batches = ReminderAiBatchRepository(database)
        val tasks = AsyncTaskRepository(database)
        val batch = batches.enqueueOrReuse("保留原文", TimeZone.UTC, LocalDate(2026, 9, 2))
        val notifier = RecordingNotifier()
        val handler = ReminderAiParseTaskHandler(batches, RecordingRemote(IllegalStateException("timeout")),
            fixedBatchCodec(), FixedClock, notifier)
        val id = tasks.enqueue(handler.type, reminderAiParseTaskPayloadJson(batch.id), maxAttempts = 5)
        for (index in 1..2) {
            assertTrue(tasks.claimForRun(id, "owner-$index", Long.MAX_VALUE))
            tasks.markRetry(id, "timeout", "", 0L)
        }
        val interrupted = object : AsyncTaskHandler by handler {
            override suspend fun execute(taskId: Long, payloadJson: String, checkpointJson: String,
                reporter: AsyncTaskProgressReporter): AsyncTaskExecutionResult {
                assertIs<AsyncTaskExecutionResult.PermanentFailure>(handler.execute(taskId, payloadJson, checkpointJson, reporter))
                return withTimeout(0L) { error("cannot return the result before timeout") }
            }
        }
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(interrupted)))
        assertEquals(AsyncTaskRunOutcome.Failed, runner.run(id))
        assertEquals("failed", tasks.getById(id)?.status)
        assertEquals(ReminderAiBatchStatus.PARSE_FAILED, batches.getBatch(batch.id)?.status)
        assertEquals(3L, batches.getBatch(batch.id)?.attemptCount)
        assertEquals(listOf(batch.id), notifier.failed)
    }

    private fun withRepository(block: suspend (ReminderAiBatchRepository) -> Unit) = withDatabase { database, _ ->
        block(ReminderAiBatchRepository(database))
    }

    private fun withDatabase(block: suspend (DailySatoriDatabase, JdbcSqliteDriver) -> Unit) = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            block(DailySatoriDatabase(driver), driver)
        } finally {
            driver.close()
        }
    }

    private class RecordingReporter : AsyncTaskProgressReporter {
        val checkpoints = mutableListOf<String>()
        val progress = mutableListOf<Pair<Long, Long>>()
        override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
            checkpoints += checkpointJson
            progress += current to total
        }
    }

    private class RecordingNotifier : com.dailysatori.core.reminder.ReminderAiParseNotifier {
        val ready = mutableListOf<String>()
        val failed = mutableListOf<String>()
        override fun notifyReady(batchId: String) { ready += batchId }
        override fun notifyFailed(batchId: String) { failed += batchId }
    }

    private fun makeRunnable(driver: JdbcSqliteDriver, taskId: Long) {
        driver.execute(null, "UPDATE async_task SET run_after_ms = 0 WHERE id = $taskId", 0)
    }

    private class RecordingRemote(
        private val response: Any,
        private val delayMillis: Long = 0,
        private val onRequest: () -> Unit = {},
    ) : ReminderInterpretationRemote {
        var calls = 0
        val fragments = mutableListOf<List<ReminderInputFragment>>()
        override suspend fun interpret(text: String, now: Instant, zone: TimeZone): String = error("single parser is not used")
        override suspend fun interpretBatch(fragments: List<ReminderInputFragment>, now: Instant, zone: TimeZone): String {
            calls += 1
            this.fragments += fragments
            onRequest()
            if (delayMillis > 0) delay(delayMillis)
            if (response is Throwable) throw response
            return response as String
        }
    }

    private object FixedClock : Clock { override fun now(): Instant = Instant.parse("2026-09-02T00:00:00Z") }

    private fun fixedBatchCodec() = ReminderBatchCodec(
        ReminderDraftCodec(now = { FixedClock.now() }, currentTimeZone = { TimeZone.UTC }),
    )
}
