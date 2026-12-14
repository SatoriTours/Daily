package com.dailysatori.service.ai

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.service.asynctask.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlin.test.*

class AiRequestPriorityTest {
    @Test fun unrelatedAndDistantErrorsDoNotFormATransientBurst() = runBlocking {
        var now = 1_000L
        val gate = AiRequestCoordinator(nowMs = { now }, backgroundIntervalMs = 0)
        suspend fun fail(status: Int) {
            assertEquals(status, assertFailsWith<AiHttpFailure> {
                gate.withRequest(origin, AiPurpose.INTERACTIVE) { throw AiHttpFailure(status) }
            }.status)
        }
        fail(503); fail(502); fail(400); fail(503)
        gate.withRequest(origin, AiPurpose.INTERACTIVE) {}
        fail(503); fail(502)
        now += 10 * 60_000
        fail(503)
        gate.withRequest(origin, AiPurpose.INTERACTIVE) {}
    }

    private val origin = "https://example.test/v1"

    @Test fun taskIntentControlsAdmissionNotTheModelRoute() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val tasks = AsyncTaskRepository(DailySatoriDatabase(driver))
            val gate = AiRequestCoordinator(backgroundIntervalMs = 0)
            val release = CompletableDeferred<Unit>()
            val busy = List(2) { async(start = CoroutineStart.UNDISPATCHED) {
                gate.withRequest(origin, AiPurpose.INTERACTIVE) { release.await() }
            } }
            val started = mutableListOf<String>()
            val types = listOf("assistant_summary", "sms_reminder_parse", "save_article", "book_viewpoint_generate", "reminder_ai_parse")
            val handlers = types.map { name -> object : AsyncTaskHandler {
                override val type = name
                override suspend fun execute(taskId: Long, payloadJson: String, checkpointJson: String,
                    reporter: AsyncTaskProgressReporter): AsyncTaskExecutionResult {
                    // Automatic SMS uses the interactive model, but must not take interactive capacity.
                    val purpose = if (type == "sms_reminder_parse") AiPurpose.INTERACTIVE else AiPurpose.EXTERNAL_CONTENT
                    gate.withRequest(origin, purpose) { started += type }
                    return AsyncTaskExecutionResult.Success()
                }
            } }
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(handlers))
            val queued = types.map { type -> async(start = CoroutineStart.UNDISPATCHED) {
                runner.run(tasks.enqueue(type, "{}", priority = if (type == "save_article") 1 else 0))
            } }
            release.complete(Unit)
            busy.awaitAll()
            assertTrue(queued.awaitAll().all { it == AsyncTaskRunOutcome.Succeeded })
            assertEquals(listOf("reminder_ai_parse", "save_article", "book_viewpoint_generate", "sms_reminder_parse", "assistant_summary"), started)
        }
    }

    @Test fun aWaitingBackgroundTicketEventuallyWinsAgainstLaterInteractiveTraffic() = runBlocking {
        val gate = AiRequestCoordinator(backgroundIntervalMs = 0)
        val release = CompletableDeferred<Unit>()
        val busy = List(2) { async(start = CoroutineStart.UNDISPATCHED) {
            gate.withRequest(origin, AiPurpose.INTERACTIVE) { release.await() }
        } }
        val order = mutableListOf<Int>()
        val queued = (0..16).map { id -> async(start = CoroutineStart.UNDISPATCHED) {
            gate.withRequest(origin, if (id == 0) AiPurpose.REFLECTION else AiPurpose.INTERACTIVE) { order += id }
        } }
        queued[2].cancelAndJoin()
        release.complete(Unit)
        busy.awaitAll()
        queued.filterNot { it.isCancelled }.awaitAll()
        assertTrue(order.indexOf(0) in 1..12, order.toString())
        assertEquals((1..16).filterNot { it == 2 }, order.filterNot { it == 0 })
    }

    @Test fun transientBurstBacksOffOnlyThatOriginAndSuccessResetsIt() = runBlocking {
        var now = 10_000L
        val gate = AiRequestCoordinator(nowMs = { now }, backgroundIntervalMs = 0)
        repeat(3) {
            assertFailsWith<Exception> { gate.withRequest(origin, AiPurpose.INTERACTIVE) {
                if (it == 0) throw kotlinx.io.IOException("synthetic") else throw AiHttpFailure(503)
            } }
        }
        var sends = 0
        val failure = assertFailsWith<AiHttpFailure> {
            gate.withRequest("https://example.test/other", AiPurpose.EXTERNAL_CONTENT) { sends++ }
        }
        assertEquals(0, sends)
        assertEquals(503, failure.status)
        assertTrue(requireNotNull(failure.retryAtMs) in (now+1)..(now+30_000))
        gate.withRequest("https://another.test/v1", AiPurpose.INTERACTIVE) { sends++ }
        now = requireNotNull(failure.retryAtMs)
        gate.withRequest(origin, AiPurpose.INTERACTIVE) { sends++ }
        assertFailsWith<AiHttpFailure> { gate.withRequest(origin, AiPurpose.INTERACTIVE) { throw AiHttpFailure(502) } }
        gate.withRequest(origin, AiPurpose.INTERACTIVE) { sends++ }
        assertEquals(3, sends)
    }
}
