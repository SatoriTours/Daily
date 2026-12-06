package com.dailysatori.service.articleai

import com.dailysatori.data.repository.AsyncTaskCancellationSnapshot
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.datetime.Clock
import kotlin.test.*

/**
 * Property tests for the shared article_ai wake (one row that drives every queued reading job).
 *
 * The contract under test is the one d3575194 restored:
 * 1. at most one pending wake exists at a dispatch-quiescent point;
 * 2. a running wake may be joined by exactly one successor, never by a second executor;
 * 3. a cancellation preview taken before a newer request must not cancel the wake that request adopted;
 * 4. an explicit user cancel is never overwritten by process-restart or startup reconciliation;
 * 5. a system interruption does not spend the business retry budget;
 * 6. process recovery retires an interrupted paid request instead of replaying it and leaves
 *    payload-carrying article_ai work of other callers untouched.
 *
 * All state transitions are produced through production entry points (queue enqueue/history, the runner,
 * the TaskCenter cancellation snapshot, startup reconciliation). SQL is only read for assertions.
 * Enumeration is exhaustive over bounded event sequences, so a failure prints a replayable sequence.
 */
private const val MAX_SEQUENCE_LENGTH = 3
private const val REUSE_SEQUENCE_LENGTH = 4
private val INDEPENDENT_TASK_EVENTS = listOf(WakeEvent.Enqueue, WakeEvent.Claim, WakeEvent.UserCancel, WakeEvent.Reconcile)
private val REUSE_EVENTS = listOf(WakeEvent.Enqueue, WakeEvent.Preview, WakeEvent.ConfirmCancellation)
private val ACTIVE_STATUSES = setOf("queued", "running", "retrying")
private val SCHEDULED_STATUSES = setOf("queued", "retrying", "running")

/** What a user, the scheduler, a live owner and the process lifecycle can do to the queue. */
private enum class WakeEvent { Enqueue, Claim, Preview, ConfirmCancellation, UserCancel, Reconcile, ProcessRestart }

class ArticleAiWakePropertyTest {
    @Test fun everyBoundedEventSequenceKeepsTheSharedWakeContract() {
        withArticleAiFixture {
            val fixture = this
            val session = SharedWakeSession(fixture)
            var sequences = 0
            suspend fun walk(prefix: List<WakeEvent>) {
                if (prefix.isNotEmpty()) {
                    session.replay(prefix)
                    sequences++
                }
                if (prefix.size == MAX_SEQUENCE_LENGTH) return
                for (next in WakeEvent.entries) walk(prefix + next)
            }
            walk(emptyList())
            val events = WakeEvent.entries.size
            assertEquals(events + events * events + events * events * events, sequences)
        }
    }

    @Test fun everyFourStepReuseSequenceKeepsTheContract() {
        // Bounded four-step enumeration over the reuse alphabet; enqueue -> preview -> enqueue -> confirm
        // appears once among the 81 interleavings and is also checked explicitly below.
        withArticleAiFixture {
            val fixture = this
            val session = SharedWakeSession(fixture)
            val sequences = sequencesOfLength(REUSE_SEQUENCE_LENGTH, REUSE_EVENTS)
            assertEquals(81, sequences.size)
            sequences.forEach { session.replay(it) }
        }
    }

    @Test fun aNewerRequestAdoptsThePendingWakeAndSurvivesTheOlderCancellation() {
        withArticleAiFixture {
            val fixture = this
            val first = fixture.save("reuse-first", "The first English body of the reuse sequence.")
            fixture.queue.onNewBody(fixture.articles.getById(first)!!)
            val wake = fixture.pendingWakeIds().single()
            val revisionBefore = fixture.wakeRevision()
            val preview = fixture.tasks.activeCancellationSnapshot()

            val second = fixture.save("reuse-second", "The second English body belongs to the newer request.")
            fixture.queue.onNewBody(fixture.articles.getById(second)!!)

            assertEquals(listOf(wake), fixture.pendingWakeIds(), "the newer request must adopt the pending wake")
            assertEquals(revisionBefore + 1, fixture.wakeRevision(), "adoption must bump the shared wake revision")
            assertEquals(2, fixture.queuedJobCount(), "both reading requests must be persisted")
            assertEquals("queued", fixture.jobSnapshot(first)?.state)
            assertEquals("queued", fixture.jobSnapshot(second)?.state)

            fixture.tasks.cancelActiveSnapshot(preview, 1)
            assertEquals(listOf(wake), fixture.pendingWakeIds(), "the older preview must not cancel the adopted wake")
            assertEquals(2, fixture.queuedJobCount(), "a surviving wake keeps both requests")

            // Both requests are read through the same wake and the real runner.
            val runner = AsyncTaskRunner(fixture.tasks, AsyncTaskHandlerRegistry(listOf(fixture.queue)))
            assertEquals(AsyncTaskRunOutcome.RetryScheduled, runner.run(wake))
            waitUntilDue(fixture, wake)
            assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(wake))

            assertEquals("succeeded", fixture.tasks.getById(wake)?.status)
            assertEquals(listOf(wake), fixture.sharedWakes().map { it.first }, "one wake identity for the whole sequence")
            assertEquals("succeeded", fixture.jobSnapshot(first)?.state)
            assertEquals("succeeded", fixture.jobSnapshot(second)?.state)
            assertEquals(2, fixture.requests.size, "each persisted request is read exactly once")
            assertNotNull(fixture.view(first).translation)
            assertNotNull(fixture.view(second).translation)
        }
    }

    @Test fun processRecoveryRetiresAnInterruptedPaidRequestInsteadOfReplayingIt() {
        withArticleAiFixture {
            val fixture = this
            val paid = fixture.save("paid-restart", "The English body whose request an earlier process already paid for.")
            fixture.queue.onNewBody(fixture.articles.getById(paid)!!)
            val wake = fixture.pendingWakeIds().single()
            val waiting = fixture.save("waiting-restart", "Another English body is still waiting in the queue.")
            fixture.queue.onNewBody(fixture.articles.getById(waiting)!!)
            assertEquals(listOf(wake), fixture.pendingWakeIds(), "both requests share one wake")

            // The previous process claimed the wake and started the paid request.
            assertTrue(fixture.tasks.claimForRun(wake, "dead-owner", Long.MAX_VALUE))
            val job = requireNotNull(fixture.repo.pick(fixture.clock))
            assertEquals(paid, job.article_id)
            fixture.repo.begin(job, fixture.clock)
            assertEquals("running", fixture.jobSnapshot(paid)?.state)
            assertEquals(1L, fixture.jobSnapshot(paid)?.requests)

            // Production process-restart recovery.
            fixture.tasks.markRunningForRetryAfterProcessRestart(1)
            fixture.tasks.reconcileArticleAiWakeups()
            val recovered = requireNotNull(fixture.tasks.getById(wake))
            assertEquals("retrying", recovered.status, "a restarted owner becomes retryable")
            assertNull(recovered.lease_owner, "the dead process's lease is cleared")
            assertFalse(fixture.tasks.hasRunningLease(wake, "dead-owner"), "the dead process's lease is invalid")
            assertTrue(fixture.repo.blocked().isEmpty())

            // The first real execution interrupts the paid attempt instead of replaying it.
            val runner = AsyncTaskRunner(fixture.tasks, AsyncTaskHandlerRegistry(listOf(fixture.queue)))
            assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(wake))
            val retired = requireNotNull(fixture.jobSnapshot(paid))
            assertEquals("failed", retired.state, "an interrupted paid request is retired, not replayed")
            assertEquals("interrupted", retired.code)
            assertEquals(1L, retired.requests, "the paid request is not repeated")
            assertEquals(1L, retired.attempts, "no second audit attempt is created")
            assertNull(fixture.view(paid).translation, "an interrupted request produces no partial result")
            assertEquals("succeeded", fixture.jobSnapshot(waiting)?.state)
            assertNotNull(fixture.view(waiting).translation)
            assertEquals(1, fixture.requests.size, "only the still-queued body reached the paid boundary")

            // A terminal wake cannot re-enter, so the retired body stays untouched.
            assertEquals(AsyncTaskRunOutcome.Skipped, runner.run(wake))
            assertEquals(1, fixture.requests.size)
            assertEquals(1L, fixture.jobSnapshot(paid)?.requests)
        }
    }

    @Test fun historyCandidatesShareOneWakeAndIndependentWorkSurvivesRecovery() {
        withArticleAiFixture {
            val fixture = this
            val first = fixture.save("history-restart-a", "First stored English body for the history batch.")
            val second = fixture.save("history-restart-b", "Second stored English body for the history batch.")
            assertEquals(2, fixture.queue.historyStatus().pending, "both stored articles are history candidates")

            fixture.queue.startHistory()
            val liveWake = fixture.sharedWakeRows().single().id
            // A legacy backlog of the same shared shape (the current enqueue never produces it, so the
            // repository insert stands in for rows written by an older build).
            val legacyOne = fixture.tasks.enqueue("article_ai", "{}")
            val legacyTwo = fixture.tasks.enqueue("article_ai", "{}")
            assertTrue(legacyOne != legacyTwo && legacyOne != liveWake && legacyTwo != liveWake)

            // Another caller's payload-carrying task keeps its own identity through recovery.
            val independent = fixture.tasks.enqueue("article_ai", """{"intent":9}""", "independent-intent")
            val independentBefore = requireNotNull(fixture.tasks.getById(independent))

            val mergeable = fixture.sharedWakeRows().filter { it.status == "queued" || it.status == "retrying" }
            assertEquals(3, mergeable.size, "three shared wakes are pending and mergeable before recovery")
            assertTrue(mergeable.all { it.payload == "{}" && it.uniqueKey == null }, "only shared-shape wakes merge")
            assertEquals(2, fixture.queuedJobCount(), "the history jobs are queued before recovery")

            fixture.tasks.markRunningForRetryAfterProcessRestart(1)
            fixture.tasks.reconcileArticleAiWakeups()

            val rows = fixture.sharedWakeRows()
            val pending = rows.filter { it.status == "queued" || it.status == "retrying" }
            assertEquals(listOf(liveWake), pending.map { it.id }, "only one shared wake survives recovery")
            val merged = rows.filter { it.id != liveWake }
            assertEquals(listOf(legacyOne, legacyTwo), merged.map { it.id })
            assertTrue(merged.all { it.status == "cancelled" && it.code == "redundant_article_ai_wakeup" },
                "recovery only merges the redundant duplicates: " + merged.toString())
            assertEquals(liveWake, fixture.pendingWakeIds().single())

            val independentAfter = requireNotNull(fixture.tasks.getById(independent))
            assertEquals(independentBefore.id, independentAfter.id)
            assertEquals("queued", independentAfter.status, "independent work keeps its live state")
            assertEquals("""{"intent":9}""", independentAfter.payload_json, "independent payload is preserved")
            assertEquals("independent-intent", independentAfter.unique_key, "independent unique key is preserved")
            assertEquals(2, fixture.queuedJobCount(), "history jobs are kept through recovery")

            val runner = AsyncTaskRunner(fixture.tasks, AsyncTaskHandlerRegistry(listOf(fixture.queue)))
            var runs = 0
            while (fixture.queuedJobCount() > 0 && runs < 4) {
                val wake = fixture.pendingWakeIds().firstOrNull() ?: break
                runner.run(wake)
                runs++
                if (fixture.queuedJobCount() > 0) waitUntilDue(fixture, wake)
            }
            assertEquals(0, fixture.queuedJobCount(), "history work finishes through its shared wake")
            assertNotNull(fixture.view(first).translation)
            assertNotNull(fixture.view(second).translation)
            assertEquals("succeeded", fixture.tasks.getById(liveWake)?.status)
            val independentFinished = requireNotNull(fixture.tasks.getById(independent))
            assertEquals("queued", independentFinished.status, "the shared wake never consumes another caller's task")
            assertEquals("""{"intent":9}""", independentFinished.payload_json)
            assertEquals("independent-intent", independentFinished.unique_key)
        }
    }

    @Test fun theSharedWakeYieldsToAnEarlierIndependentArticleAiTask() {
        withArticleAiFixture {
            val fixture = this
            val independent = fixture.tasks.enqueue("article_ai", """{"intent":9}""", "independent-intent")
            val article = fixture.save("serial-order", "A stored English body that waits behind independent work.")
            fixture.queue.onNewBody(fixture.articles.getById(article)!!)
            val wake = fixture.pendingWakeIds().single()
            assertTrue(wake > independent, "the shared wake is the newer serial task in this fixture")

            val runner = AsyncTaskRunner(fixture.tasks, AsyncTaskHandlerRegistry(listOf(fixture.queue)))
            assertEquals(
                AsyncTaskRunOutcome.Blocked("serial_owner", independent),
                runner.run(wake),
                "the earlier serial owner keeps the lane instead of being bypassed",
            )
            assertEquals("queued", fixture.tasks.getById(independent)?.status)
            assertEquals("queued", fixture.tasks.getById(wake)?.status, "the blocked wake is not consumed")
            assertEquals("queued", fixture.jobSnapshot(article)?.state, "the reading request stays queued")
            assertTrue(fixture.requests.isEmpty(), "a blocked wake never reaches the paid boundary")
        }
    }

    @Test fun independentArticleAiWorkSurvivesEveryCompactionSequence() {
        // Payload-carrying article_ai tasks are not the shared wake: compaction, reconciliation and a
        // single-wake cancel target only "{}". A task-centre bulk confirmation is intentionally scoped to
        // every active task, so it is not part of this alphabet.
        withArticleAiFixture {
            val fixture = this
            val session = SharedWakeSession(fixture, keepIndependentTask = true)
            for (length in 1..MAX_SEQUENCE_LENGTH) {
                for (sequence in sequences(length, INDEPENDENT_TASK_EVENTS)) {
                    session.replay(sequence)
                }
            }
        }
    }

    @Test fun explicitUserCancelOfTheLastWakeIsNeverUndoneByRecovery() {
        withArticleAiFixture {
            val fixture = this
            val recoveries = listOf(
                listOf(WakeEvent.Reconcile),
                listOf(WakeEvent.ProcessRestart),
                listOf(WakeEvent.Reconcile, WakeEvent.Reconcile),
                listOf(WakeEvent.ProcessRestart, WakeEvent.Reconcile),
                listOf(WakeEvent.Reconcile, WakeEvent.ProcessRestart),
            )
            for ((index, recovery) in recoveries.withIndex()) {
                fixture.resetQueueTables()
                val article = fixture.save(
                    "user-cancel-" + index,
                    "This English body waits for an explicit user decision.",
                )
                fixture.queue.onNewBody(fixture.articles.getById(article)!!)
                val wake = fixture.pendingWakeIds().single()
                fixture.tasks.cancelActive(wake, 1)
                assertEquals("user_cancelled", fixture.repo.blocked(), "cancelling the only wake pauses the lane")
                recovery.forEach { fixture.recover(it) }
                assertEquals("cancelled", fixture.tasks.getById(wake)?.status, "recovery must not resurrect a cancelled wake")
                assertEquals("user_cancelled", fixture.repo.blocked(), "recovery must not rewrite the explicit user reason")
                assertEquals("queued", fixture.queuedJobStates().single(), "the user's cancelled request is kept, not replayed")
                assertTrue(fixture.sharedWakes().none { it.second in ACTIVE_STATUSES }, "recovery must not create a replacement wake")
            }
        }
    }

    @Test fun systemInterruptionNeverSpendsTheBusinessRetryBudget() {
        withArticleAiFixture {
            val fixture = this
            var handlerCalls = 0
            val handler = object : AsyncTaskHandler {
                override val type = "article_ai"
                override suspend fun execute(
                    taskId: Long,
                    payloadJson: String,
                    checkpointJson: String,
                    reporter: AsyncTaskProgressReporter,
                ): AsyncTaskExecutionResult {
                    handlerCalls++
                    throw CancellationException("system stop")
                }
            }
            val runner = AsyncTaskRunner(fixture.tasks, AsyncTaskHandlerRegistry(listOf(handler)))
            val maxAttempts = 5L
            // Bounded domain: every legal attempt count of an article_ai wake plus the exhausted boundary.
            for (attempts in 0L..maxAttempts) {
                fixture.resetQueueTables()
                val id = fixture.tasks.enqueue("article_ai", "{}", maxAttempts = maxAttempts)
                // Reach the exact attempt count through the production claim/retry path, not raw SQL.
                repeat(attempts.toInt()) { round ->
                    assertTrue(fixture.tasks.claimForRun(id, "seed-" + round, Long.MAX_VALUE))
                    fixture.tasks.markRetry(id, "seed", "", 0, consumeAttempt = true)
                }
                assertEquals(attempts, fixture.tasks.getById(id)?.attempt_count)
                val before = handlerCalls
                if (attempts == maxAttempts) {
                    assertEquals(AsyncTaskRunOutcome.Failed, runner.run(id))
                    assertEquals("retry_budget_exhausted", fixture.tasks.getById(id)?.last_error_code)
                    assertEquals(before, handlerCalls, "exhausted wakes never reach the paid handler")
                } else {
                    assertFailsWith<CancellationException> { runner.run(id) }
                    val after = fixture.tasks.getById(id)
                    assertEquals(attempts, after?.attempt_count, "interruption at " + attempts + " attempts must not spend the budget")
                    assertEquals("retrying", after?.status)
                    assertEquals("interrupted", after?.last_error_code)
                    assertNotNull(after?.run_after_ms, "an interrupted wake stays scheduled")
                }
            }
        }
    }
}

/** All event sequences of length 0..[length], each exactly once. */
private fun sequences(length: Int, events: List<WakeEvent>): List<List<WakeEvent>> =
    (0..length).flatMap { n -> sequencesOfLength(n, events) }

private fun sequencesOfLength(length: Int, events: List<WakeEvent>): List<List<WakeEvent>> =
    if (length == 0) listOf(emptyList())
    else sequencesOfLength(length - 1, events).flatMap { prefix -> events.map { prefix + it } }

/** Bounded wait for a scheduled retry to become due; the production delay is at most a few seconds. */
private suspend fun waitUntilDue(fixture: ArticleAiQueueFixture, wakeId: Long, timeoutMs: Long = 5_000) {
    val deadline = Clock.System.now().toEpochMilliseconds() + timeoutMs
    while (Clock.System.now().toEpochMilliseconds() < deadline) {
        val task = fixture.tasks.getById(wakeId) ?: return
        val due = task.run_after_ms ?: 0L
        if (due <= Clock.System.now().toEpochMilliseconds()) return
        delay(25)
    }
}

private class SharedWakeSession(
    private val fixture: ArticleAiQueueFixture,
    private val keepIndependentTask: Boolean = false,
) {
    private val runner = AsyncTaskRunner(fixture.tasks, AsyncTaskHandlerRegistry(listOf(fixture.queue)))
    private var articleSeq = 0
    private var preview: AsyncTaskCancellationSnapshot? = null
    private val adoptedAfterPreview = mutableListOf<Long>()

    suspend fun replay(events: List<WakeEvent>) {
        fixture.resetQueueTables()
        preview = null
        adoptedAfterPreview.clear()
        val independent = if (keepIndependentTask) {
            fixture.tasks.enqueue("article_ai", """{"intent":9}""", "independent-intent")
        } else null
        for ((index, event) in events.withIndex()) {
            apply(event)
            assertInvariants(events.take(index + 1), independent)
        }
        drain(events)
    }

    private suspend fun apply(event: WakeEvent) {
        when (event) {
            WakeEvent.Enqueue -> {
                articleSeq++
                val body = "English body " + articleSeq + " is queued by the property sequence."
                val id = fixture.save(
                    "wake-property-" + articleSeq,
                    body,
                    title = "English property title " + articleSeq,
                )
                fixture.queue.onNewBody(fixture.articles.getById(id)!!)
                if (preview != null) fixture.pendingWakeIds().forEach { wake ->
                    if (wake !in adoptedAfterPreview) adoptedAfterPreview += wake
                }
            }
            WakeEvent.Claim -> fixture.pendingWakeIds().firstOrNull()
                ?.let { fixture.tasks.claimForRun(it, "sequence-owner", Long.MAX_VALUE) }
            WakeEvent.Preview -> {
                preview = fixture.tasks.activeCancellationSnapshot()
                adoptedAfterPreview.clear()
            }
            WakeEvent.ConfirmCancellation -> preview?.let { snapshot ->
                fixture.tasks.cancelActiveSnapshot(snapshot, 1)
                for (wake in adoptedAfterPreview) {
                    assertNotEquals(
                        "cancelled", fixture.tasks.getById(wake)?.status,
                        "a wake that accepted a request after the preview must survive the confirmation",
                    )
                }
            }
            WakeEvent.UserCancel -> fixture.pendingWakeIds().firstOrNull()
                ?.let { fixture.tasks.cancelActive(it, 1) }
            WakeEvent.Reconcile -> fixture.tasks.reconcileArticleAiWakeups()
            WakeEvent.ProcessRestart -> {
                fixture.tasks.markRunningForRetryAfterProcessRestart(1)
                assertTrue(
                    fixture.pendingWakeIds().size <= 2,
                    "a restarted owner plus its successor is the widest transient before compaction",
                )
                fixture.tasks.reconcileArticleAiWakeups()
            }
        }
    }

    private fun assertInvariants(prefix: List<WakeEvent>, independentWake: Long?) {
        val trace = prefix.joinToString(" -> ")
        val wakes = fixture.sharedWakes()
        val pending = wakes.filter { it.second == "queued" || it.second == "retrying" }
        val running = wakes.filter { it.second == "running" }
        val active = wakes.filter { it.second in ACTIVE_STATUSES }
        assertTrue(pending.size <= 1, "at most one pending shared wake after " + trace + ": " + wakes)
        assertTrue(active.size <= 2, "one owner plus one successor at most after " + trace + ": " + wakes)
        if (active.size == 2) {
            assertEquals(1, running.size, "the second active wake must be the successor of the running one after " + trace + ": " + wakes)
        }
        if (independentWake != null) {
            assertEquals("queued", fixture.tasks.getById(independentWake)?.status,
                "independent article_ai work is never compacted: " + trace)
        }
        if (fixture.queuedJobCount() > 0 && fixture.repo.blocked().isEmpty()) {
            assertTrue(
                fixture.usableWakeCount() > 0,
                "queued reading work without an explicit pause must keep a usable wake after " + trace + ": " + wakes,
            )
        }
    }

    /**
     * One bounded dispatch through the real runner. The queue must either finish the reading work or
     * keep a scheduled wake — the runner never bypasses the wake/lease path.
     */
    private suspend fun drain(events: List<WakeEvent>) {
        val trace = events.joinToString(" -> ")
        if (fixture.repo.blocked().isNotEmpty()) return
        val wake = fixture.pendingWakeIds().firstOrNull() ?: return
        val outcome = runner.run(wake)
        val queued = fixture.queuedJobCount()
        val paused = fixture.repo.blocked().isNotEmpty()
        val wakes = fixture.sharedWakes()
        val scheduled = wakes.any { it.first == wake && it.second in SCHEDULED_STATUSES }
        assertTrue(
            queued == 0L || paused || scheduled,
            "queued reading work must finish or stay scheduled after " + trace +
                ": outcome=" + outcome + " queued=" + queued + " wakes=" + wakes,
        )
    }
}

private fun ArticleAiQueueFixture.recover(event: WakeEvent) {
    when (event) {
        WakeEvent.Reconcile -> tasks.reconcileArticleAiWakeups()
        WakeEvent.ProcessRestart -> tasks.markRunningForRetryAfterProcessRestart(1).also {
            tasks.reconcileArticleAiWakeups()
        }
        else -> error("not a recovery event: " + event)
    }
}
