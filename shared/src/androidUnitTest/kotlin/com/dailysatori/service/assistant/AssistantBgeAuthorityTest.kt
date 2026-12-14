package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.data.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** The caller has already left the first synchronous infer when we enqueue the next one.
 * Cold cases instead stop inside load(). Neither barrier is inside a database transaction. */
internal class InferenceBarrier(private val driver: JdbcSqliteDriver, private val cold: Boolean) {
    private val release = CountDownLatch(1)
    private val entered = CompletableDeferred<Unit>()
    private val submitted = CompletableDeferred<Unit>()
    val calls = AtomicInteger()
    val model = LocalVectorModel("authority", "fixture", 2)
    val direct = OfflineVectorEncoder { _, _ -> floatArrayOf(1f, 0f) }

    private fun block() {
        assertNull(driver.currentTransaction())
        entered.complete(Unit)
        check(release.await(8, TimeUnit.SECONDS))
    }

    private val idle = IdleBgeEncoder(30_000) {
        if (cold) block()
        object : BgeSession {
            override fun infer(text: String, query: Boolean): FloatArray {
                assertNull(driver.currentTransaction())
                if (text == "occupy") block() else calls.incrementAndGet()
                return floatArrayOf(1f, 0f)
            }
            override fun close() = Unit
        }
    }

    // A transparent SAM decorator must not erase the caller's live authorization.
    val decorated = OfflineVectorEncoder { text, query ->
        coroutineScope {
            val result = async(start = CoroutineStart.UNDISPATCHED) { idle.encode(text, query) }
            submitted.complete(Unit)
            result.await()
        }
    }

    suspend fun exercise(cancel: Boolean = false, valid: Boolean = false, change: () -> Unit,
        invoke: suspend () -> Unit) = coroutineScope {
        try {
            if (!cold) {
                assertNull(withTimeoutOrNull(300) { idle.encode("occupy", false) })
                assertTrue(entered.isCompleted)
            }
            val request = async(Dispatchers.Default) { invoke() }
            withTimeout(3000) { if (cold) entered.await() else submitted.await() }
            change()
            if (cancel) request.cancel()
            release.countDown()
            if (cancel) request.join() else request.await()
            // Queue another valid call behind any cancelled worker: no stale work and no cooldown.
            idle.encode("valid", true)
            assertEquals(if (valid) 2 else 1, calls.get(), "only authorized calls may reach infer")
        } finally {
            release.countDown()
            idle.shutdown()
        }
    }
}

class AssistantBgeAuthorityTest {
    @Test fun queuedExcludedDiary() = verify("exclude")
    @Test fun queuedReplacedOwner() = verify("replace")
    @Test fun queuedNewSecret() = verify("secret")
    @Test fun queuedEditedBody() = verify("edit")
    @Test fun queuedCancellation() = verify("cancel")
    @Test fun coldExcludedDiary() = verify("exclude", cold = true)
    @Test fun coldReplacedOwner() = verify("replace", cold = true)
    @Test fun coldNewSecret() = verify("secret", cold = true)
    @Test fun coldCancellation() = verify("cancel", cold = true)
    @Test fun queuedQueryReplacedOwner() = verify("replace", query = true)
    @Test fun queuedQueryNewSecret() = verify("secret", query = true)
    @Test fun coldQueryReplacedOwner() = verify("replace", query = true, cold = true)
    @Test fun coldQueryNewSecret() = verify("secret", query = true, cold = true)
    @Test fun queuedQueryPermissionLost() = verify("permission", query = true)
    @Test fun coldQueryPermissionLost() = verify("permission", query = true, cold = true)
    @Test fun queuedQueryCancellation() = verify("cancel", query = true)
    @Test fun coldQueryCancellation() = verify("cancel", query = true, cold = true)
    @Test fun unchangedQueuedMaintenancePublishes() = verify("unchanged")
    @Test fun unchangedColdQueryReturnsHit() = verify("unchanged", query = true, cold = true)

    private fun verify(change: String, query: Boolean = false, cold: Boolean = false) = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = AssistantStore(driver)
            val barrier = InferenceBarrier(driver, cold)
            val question = AssistantHoldoutCorpus.questions.single { it.code == "S1" }.question
            db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(1,?,1,1)", "瓶插玫瑰延寿：斜剪茎端，清晨换水。")
            fun open() = AssistantLocalVectorIndex.open(driver, barrier.model, barrier.direct)
            if (query) assertEquals(1, open().maintain())
            val index = AssistantLocalVectorIndex.open(driver, barrier.model, barrier.decorated)
            var permitted = true
            val valid = change == "unchanged"
            barrier.exercise(change == "cancel", valid, {
                when (change) {
                    "exclude" -> AssistantPrivacyRepository(driver).exclude("diary", "1")
                    "replace" -> open()
                    "secret" -> db.exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('test_password',?,1,1)",
                        if (query) "刚买的鲜花" else "瓶插玫瑰")
                    "edit" -> db.exec("UPDATE diary SET content='已经修改' WHERE id=1")
                    "permission" -> permitted = false
                }
            }) {
                if (!query) index.maintain()
                else if (valid) assertEquals("1", index.search(question).single().id)
                else if (change != "permission") assertTrue(index.search(question).isEmpty())
                else {
                    val turn = AssistantTurn(1, "test", "one", 1, 1750000000000L, "UTC", null, false)
                    val plan = checkNotNull(AssistantRetrievalPlan.create(question, turn))
                    assertTrue(plan.supplement(AssistantDataGateway(driver), index, question, emptyList()) { permitted }.isEmpty())
                }
            }
            if (!query) assertEquals(if (valid) "1" else "0", db.text("SELECT count(*) FROM assistant_vector_segment"))
        }
    }
}
