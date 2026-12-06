package com.dailysatori.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.reminder.ReminderActiveDayRule
import com.dailysatori.service.reminder.ReminderDraft
import com.dailysatori.service.reminder.ReminderProfileSnapshot
import com.dailysatori.service.reminder.ReminderRecurrence
import com.dailysatori.service.reminder.ReminderStatus
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Reminder_event
import com.dailysatori.shared.db.Reminder_record
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * b636970a shared-layer contract matrix: every reminder lifecycle write is a conditional update on the row
 * version inside one transaction, and the event row is only appended after that conditional update matched.
 *
 * Local deduction (serialized callers only, not a concurrency or Android alarm proof):
 *   (1) each entry point reads the row and compares expectedVersion inside the same q.transaction;
 *   (2) the write is UPDATE ... WHERE id = ? AND version = ? and the code requires the changed-row count to be
 *       exactly one (changes() = 1) before inserting the lifecycle event;
 *   (3) therefore a stale expectedVersion performs no UPDATE and no event insert (no partial write), a fresh
 *       version advances status/version/counters exactly once, and a terminal row rejects every later event.
 *   Assumptions: a single writer connection per transaction (SQLite serializes writers), no external writer
 *   bypassing the repository, and the transitions themselves unchanged from the current code.
 *   Not tested here: no exception is injected, so a mid-transaction rollback is not exercised experimentally;
 *   the conclusion rests only on the real transaction boundaries and the conditional write, and proves neither
 *   concurrent callers nor Android alarm delivery.
 * The tests below drive the production repository on the real schema and compare against the explicit model
 * written beside each step; they do not enumerate interleavings, so they prove the version contract only for
 * serialized callers.
 */
class ReminderLifecycleVersionPropertyTest {
    private val noon = Instant.parse("2026-08-30T10:00:00Z")
    private val afternoon = Instant.parse("2026-08-30T14:00:00Z")

    private enum class Operation {
        Deliver, Dismiss, Complete, Expire;

        fun apply(repo: ReminderRepository, id: String, version: Long, at: Instant): Boolean = when (this) {
            Deliver -> repo.markDelivered(id, version, at)
            Dismiss -> repo.markDismissed(id, version, at)
            Complete -> repo.complete(id, version, at)
            Expire -> repo.expire(id, version, at)
        }
    }

    @Test
    fun staleVersionOperationsNeverWritePartially() = withRepository { repo, fixture ->
        for (operation in Operation.entries) {
            for (staleOffset in listOf(-1L, -5L, 1L, 5L)) {
                val id = fixture.createOnce(operation.name + staleOffset)
                val before = fixture.snapshot(id)
                val stale = before.row.version + staleOffset
                assertFalse(operation.apply(repo, id, stale, afternoon), operation.name + " at " + stale)
                assertEquals(before, fixture.snapshot(id), operation.name + " at " + stale + " must not write anything")
            }
        }
    }

    @Test
    fun legalSequenceAdvancesExactlyPerTheContractAndCompletionIsFinal() = withRepository { repo, fixture ->
        data class Step(
            val operation: Operation,
            val status: ReminderStatus,
            val dismissalCount: Int,
            val completedAt: Instant?,
            val event: String,
        )
        val steps = listOf(
            Step(Operation.Deliver, ReminderStatus.NOTIFIED, 0, null, "delivered"),
            Step(Operation.Dismiss, ReminderStatus.DISMISSED, 1, null, "dismissed"),
            Step(Operation.Deliver, ReminderStatus.NOTIFIED, 1, null, "delivered"),
            Step(Operation.Dismiss, ReminderStatus.DISMISSED, 2, null, "dismissed"),
            Step(Operation.Complete, ReminderStatus.COMPLETED, 2, noon, "completed"),
        )
        val id = fixture.createOnce("once-steps")
        for ((index, step) in steps.withIndex()) {
            assertTrue(step.operation.apply(repo, id, index.toLong(), noon), step.event + " at version " + index)
            val row = requireNotNull(repo.get(id))
            assertEquals(step.status, row.status, step.event + " status")
            assertEquals(index + 1L, row.version, step.event + " version")
            assertEquals(step.dismissalCount, requireNotNull(repo.state(id)).dismissalCount, step.event + " dismissal count")
            assertEquals(step.completedAt, row.completedAt, step.event + " completed_at")
            assertEquals(listOf("confirmed") + steps.take(index + 1).map { it.event }, fixture.eventTypes(id), step.event + " event history")
        }

        // Completion is final: both the current and every stale version are rejected without touching the row.
        val completed = fixture.snapshot(id)
        for (operation in Operation.entries) {
            for (version in listOf(completed.row.version, completed.row.version - 1, completed.row.version + 1)) {
                assertFalse(operation.apply(repo, id, version, afternoon), "late " + operation + " at " + version)
                assertEquals(completed, fixture.snapshot(id), "late " + operation + " at " + version + " must not write")
            }
        }
    }

    @Test
    fun periodicCompletionOnlyAdvancesItsCycle() = withRepository { repo, fixture ->
        val id = fixture.createMonthly("monthly-cycle")
        assertEquals(0L, requireNotNull(repo.get(id)).version)

        assertTrue(repo.complete(id, 0L, noon))
        val row = requireNotNull(repo.get(id))
        assertEquals(ReminderStatus.ACTIVE, row.status, "a recurring reminder completes its cycle, not the series")
        assertEquals(1L, row.version)
        assertEquals(noon, row.completedAt)
        assertEquals(0, requireNotNull(repo.state(id)).dismissalCount)
        assertEquals(LocalDate(2026, 8, 31), requireNotNull(repo.state(id)).stateDate)
        assertEquals(listOf("confirmed", "cycle_completed"), fixture.eventTypes(id))

        // A late event bound to the previous version is rejected and changes nothing.
        val afterCycle = fixture.snapshot(id)
        assertFalse(repo.markDismissed(id, 0L, afternoon))
        assertEquals(afterCycle, fixture.snapshot(id))

        assertTrue(repo.complete(id, 1L, afternoon))
        assertEquals(2L, requireNotNull(repo.get(id)).version)
        assertEquals(listOf("confirmed", "cycle_completed", "cycle_completed"), fixture.eventTypes(id))
    }

    @Test
    fun expiryRejectsOtherLateEventsAndOnlyManualCompletionMayFollow() = withRepository { repo, fixture ->
        val id = fixture.createOnce("expire-once")
        assertTrue(repo.expire(id, 0L, noon))
        val row = requireNotNull(repo.get(id))
        assertEquals(ReminderStatus.EXPIRED, row.status)
        assertEquals(1L, row.version)
        assertNull(row.completedAt, "expiry is not a manual completion")
        assertEquals(listOf("confirmed", "expired"), fixture.eventTypes(id))

        // Deliver, dismiss and a second expiry are rejected without touching the row.
        val expired = fixture.snapshot(id)
        for (operation in listOf(Operation.Deliver, Operation.Dismiss, Operation.Expire)) {
            assertFalse(operation.apply(repo, id, 1L, afternoon), "late " + operation + " after expiry")
            assertEquals(expired, fixture.snapshot(id))
        }

        // Current contract: a manual completion after expiry is accepted (expiry is automatic, completion is a
        // user action) and then closes the row for every other event.
        assertTrue(repo.complete(id, 1L, afternoon), "manual completion after expiry is allowed by the contract")
        val completed = requireNotNull(repo.get(id))
        assertEquals(ReminderStatus.COMPLETED, completed.status)
        assertEquals(2L, completed.version)
        assertEquals(afternoon, completed.completedAt)
        assertEquals(listOf("confirmed", "expired", "completed"), fixture.eventTypes(id))
        val finalState = fixture.snapshot(id)
        for (operation in Operation.entries) {
            for (version in listOf(2L, 1L)) {
                assertFalse(operation.apply(repo, id, version, afternoon), "late " + operation + " after completion")
                assertEquals(finalState, fixture.snapshot(id))
            }
        }
    }

    @Test
    fun editIsVersionGatedWithoutPartialWrite() = withRepository { repo, fixture ->
        val id = fixture.createOnce("edit-once")
        val before = fixture.snapshot(id)
        assertFalse(repo.update(id, ReminderEdit(expectedVersion = before.row.version + 1, content = "过期编辑")))
        assertEquals(before, fixture.snapshot(id), "a stale edit must not change content or version")

        assertTrue(repo.update(id, ReminderEdit(expectedVersion = before.row.version, content = "合法编辑")))
        assertEquals("合法编辑", requireNotNull(repo.get(id)).content)
        assertEquals(before.row.version + 1, requireNotNull(repo.get(id)).version)
        assertFalse(repo.update(id, ReminderEdit(expectedVersion = before.row.version, content = "再来一次")))
        assertEquals("合法编辑", requireNotNull(repo.get(id)).content)
    }

    private fun withRepository(block: (ReminderRepository, Fixture) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            block(ReminderRepository(db, TimeZone.UTC), Fixture(db))
        } finally {
            driver.close()
        }
    }

    private class Fixture(private val db: DailySatoriDatabase) {
        private val repo = ReminderRepository(db, TimeZone.UTC)

        fun createOnce(id: String): String {
            repo.createConfirmed(draft(id), ReminderProfileSnapshot.strong())
            return id
        }

        fun createMonthly(id: String): String {
            repo.createConfirmed(
                draft(id).copy(recurrence = ReminderRecurrence.Monthly(31)),
                ReminderProfileSnapshot.strong(),
            )
            return id
        }

        /** Full event rows: rejection paths compare type, timestamps, metadata and the owning reminder. */
        fun snapshot(id: String): Snapshot = Snapshot(
            row = db.dailySatoriQueries.selectReminderById(id).executeAsOne(),
            events = db.dailySatoriQueries.selectReminderEvents(id, 100L).executeAsList().reversed(),
        )

        /** Event types stay the routing oracle for accepted operations. */
        fun eventTypes(id: String): List<String> = snapshot(id).events.map { it.event_type }

        private fun draft(id: String) = ReminderDraft(
            id = id,
            content = "测试提醒 " + id,
            startDate = LocalDate(2026, 8, 30),
            endDate = LocalDate(2026, 9, 2),
            firstReminderTime = LocalTime(18, 0),
            activeDayRule = ReminderActiveDayRule.ConsecutiveDateRange,
        )
    }

    private data class Snapshot(val row: Reminder_record, val events: List<Reminder_event>)
}
