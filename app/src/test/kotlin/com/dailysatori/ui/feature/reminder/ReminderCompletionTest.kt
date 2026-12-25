package com.dailysatori.ui.feature.reminder

import android.content.ContextWrapper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.reminder.ReminderCoordinator
import com.dailysatori.core.reminder.ReminderNotificationPost
import com.dailysatori.core.reminder.ReminderNotifier
import com.dailysatori.core.reminder.ReminderScheduler
import com.dailysatori.core.reminder.RepositoryReminderDeliveryStore
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ReminderAiBatchRepository
import com.dailysatori.data.repository.ReminderRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.reminder.LeapDayPolicy
import com.dailysatori.service.reminder.ReminderDraft
import com.dailysatori.service.reminder.ReminderProfileSnapshot
import com.dailysatori.service.reminder.ReminderRecurrence
import com.dailysatori.service.reminder.ReminderScheduleEngine
import com.dailysatori.service.reminder.ReminderStatus
import com.dailysatori.service.reminder.ReminderSummary
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderCompletionTest {
    private val today = LocalDate(2026, 9, 2)
    private var now = Instant.parse("2026-09-02T08:00:00Z")
    private lateinit var driver: JdbcSqliteDriver
    private lateinit var repository: ReminderRepository
    private lateinit var coordinator: ReminderCoordinator
    private lateinit var viewModel: ReminderViewModel
    private val scheduled = mutableMapOf<String, Instant>()
    private val posted = mutableListOf<ReminderNotificationPost>()
    private val cancelled = mutableListOf<String>()
    private var completeGate: CompletableDeferred<Unit>? = null
    private var completeFailure: Exception? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        Class.forName("org.sqlite.JDBC")
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        repository = ReminderRepository(db, TimeZone.UTC)
        val scheduler = object : ReminderScheduler {
            override fun schedule(id: String, expectedVersion: Long, at: Instant) { scheduled[id] = at }
            override fun cancel(id: String) { scheduled.remove(id) }
        }
        val notifier = object : ReminderNotifier {
            override fun post(post: ReminderNotificationPost): Boolean { posted += post; return true }
            override fun cancel(id: String) { cancelled += id }
        }
        coordinator = ReminderCoordinator(
            RepositoryReminderDeliveryStore(repository), ReminderScheduleEngine(), scheduler, notifier,
            clock = object : Clock { override fun now() = now },
        )
        val context = unusedContext()
        viewModel = ReminderViewModel(
            SavedStateHandle(), repository, coordinator, SettingRepository(db),
            ReminderAiBatchRepository(db), AsyncTaskRepository(db), AsyncTaskScheduler(context), context,
            completeAction = { id, expectedVersion ->
                completeGate?.await()
                completeFailure?.let { throw it }
                coordinator.completeUndoable(id, expectedVersion)
            },
        )
    }

    @After
    fun tearDown() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        if (::driver.isInitialized) driver.close()
        Dispatchers.resetMain()
    }

    @Test
    fun retainedNotificationCanCompleteExpiredOnceReminder() {
        val reminder = create(ReminderRecurrence.Once)
        now = Instant.parse("2026-09-02T10:00:00Z")
        coordinator.deliver(reminder.id, reminder.version)
        val notificationVersion = posted.single().reminder.version
        now = Instant.parse("2026-09-03T00:00:00Z")
        coordinator.cutoff(reminder.id, notificationVersion)
        assertEquals(ReminderStatus.EXPIRED, repository.get(reminder.id)!!.status)
        assertTrue(cancelled.isEmpty())
        assertTrue(coordinator.complete(reminder.id, notificationVersion))
        assertEquals(ReminderStatus.COMPLETED, repository.get(reminder.id)!!.status)
    }

    @Test
    fun recoveryRestoresLegacyCompletedYearlyTaskWithoutCompletingNextYear() {
        val reminder = create(ReminderRecurrence.Yearly(9, 2, LeapDayPolicy.FEBRUARY_28))
        val completedAt = now
        driver.execute(null, "UPDATE reminder SET status = 'COMPLETED', completed_at = ? WHERE id = ?", 2) {
            bindLong(0, completedAt.toEpochMilliseconds())
            bindString(1, reminder.id)
        }
        val once = create(ReminderRecurrence.Once)
        assertTrue(repository.complete(once.id, now))
        val completedOnce = repository.get(once.id)
        now = Instant.parse("2026-10-25T08:00:00Z")

        coordinator.recomputeAll()

        val restored = assertNotNull(repository.get(reminder.id))
        assertEquals(ReminderStatus.ACTIVE, restored.status)
        assertEquals(completedAt, restored.completedAt)
        assertEquals(LocalDate(2027, 9, 2), restored.stateDate)
        assertEquals(Instant.parse("2027-09-02T10:00:00Z"), scheduled[reminder.id])
        val list = buildReminderListState(listOf(restored), LocalDate(2026, 10, 25), ReminderListMode.RECENT, ReminderListFilter())
        val item = list.sections.single().items.single()
        assertEquals(ReminderStatus.ACTIVE, item.status)
        assertEquals(LocalDate(2027, 9, 2), item.occurrenceDate)
        coordinator.recomputeAll()
        assertEquals(restored, repository.get(reminder.id))
        assertEquals(completedOnce, repository.get(once.id))
    }

    @Test
    fun undoCompletionRestoresOnceReminderAndRejectsOldNotificationGeneration() = runBlocking {
        val reminder = create(ReminderRecurrence.Once)
        coordinator.recompute(reminder.id)
        val originalSchedule = scheduled[reminder.id]

        viewModel.complete(reminder.id, reminder.version).join()
        val undo = assertNotNull(viewModel.state.value.completionUndo)
        viewModel.undoCompletion(undo).join()

        val restored = assertNotNull(repository.get(reminder.id))
        assertEquals(ReminderStatus.ACTIVE, restored.status)
        assertNull(restored.completedAt)
        assertEquals(reminder.version + 2, restored.version)
        assertEquals(originalSchedule, scheduled[reminder.id])
        assertNull(viewModel.state.value.completionUndo)
        coordinator.deliver(reminder.id, reminder.version)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun undoRecurringCompletionRestoresCycleAndDismissalBackoff() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        assertTrue(repository.markDismissed(reminder.id, reminder.version, now))
        coordinator.recomputeAfterStateChange(reminder.id)
        val original = assertNotNull(repository.get(reminder.id))
        val originalState = repository.state(reminder.id)
        val originalSchedule = scheduled[reminder.id]

        viewModel.complete(reminder.id, original.version).join()
        assertEquals(LocalDate(2026, 10, 2), repository.state(reminder.id)?.stateDate)
        viewModel.undoCompletion(assertNotNull(viewModel.state.value.completionUndo)).join()

        assertEquals(original.status, repository.get(reminder.id)?.status)
        assertEquals(originalState, repository.state(reminder.id))
        assertEquals(originalSchedule, scheduled[reminder.id])
        assertNull(repository.get(reminder.id)?.completedAt)
    }

    @Test
    fun undoExpiredCompletionKeepsTaskVisibleWithoutSchedulingAnExpiredAlarm() = runBlocking {
        val reminder = create(ReminderRecurrence.Once)
        now = Instant.parse("2026-09-03T08:00:00Z")
        assertTrue(repository.expire(reminder.id, now))
        viewModel.complete(reminder.id).join()

        viewModel.undoCompletion(assertNotNull(viewModel.state.value.completionUndo)).join()

        assertEquals(ReminderStatus.EXPIRED, repository.get(reminder.id)?.status)
        assertNull(scheduled[reminder.id])
        assertEquals(1, ReminderSummary.todayPendingCount(listOf(repository.get(reminder.id)!!), LocalDate(2026, 9, 3)))
    }

    @Test
    fun undoDoesNotOverwriteAnEditAfterCompletion() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        viewModel.complete(reminder.id).join()
        val undo = assertNotNull(viewModel.state.value.completionUndo)
        val completed = assertNotNull(repository.get(reminder.id))
        assertTrue(repository.update(reminder.id, com.dailysatori.data.repository.ReminderEdit(completed.version, content = "Changed task")))

        viewModel.undoCompletion(undo).join()

        assertEquals("Changed task", repository.get(reminder.id)?.content)
        assertEquals(LocalDate(2026, 10, 2), repository.state(reminder.id)?.stateDate)
        assertEquals(ReminderCompletionError.UNDO, viewModel.state.value.completionError)
    }

    @Test
    fun staleRowCannotCompleteTheFollowingRecurringOccurrence() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        viewModel.complete(reminder.id, reminder.version).join()
        val completed = repository.get(reminder.id)

        viewModel.complete(reminder.id, reminder.version).join()

        assertEquals(completed, repository.get(reminder.id))
        assertFalse(repository.get(reminder.id)?.status == ReminderStatus.COMPLETED)
    }

    @Test
    fun undoPausedCompletionPreservesPause() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        assertTrue(repository.pause(reminder.id, now))
        viewModel.complete(reminder.id).join()
        viewModel.undoCompletion(assertNotNull(viewModel.state.value.completionUndo)).join()

        assertEquals(ReminderStatus.PAUSED, repository.get(reminder.id)?.status)
        assertNull(repository.state(reminder.id)?.stateDate)
        assertNull(scheduled[reminder.id])
    }

    @Test
    fun manualCompletionBeforeFirstNotificationEndsOnceReminder() = runBlocking {
        val reminder = create(ReminderRecurrence.Once)
        coordinator.recompute(reminder.id)
        assertEquals(Instant.parse("2026-09-02T10:00:00Z"), scheduled[reminder.id])

        completeManually(reminder.id)

        assertEquals(ReminderStatus.COMPLETED, repository.get(reminder.id)?.status)
        assertNull(scheduled[reminder.id])
        assertEquals(listOf(reminder.id), cancelled)
        coordinator.deliver(reminder.id, reminder.version)
        assertTrue(posted.isEmpty())
        assertEquals(0, ReminderSummary.todayPendingCount(listOf(repository.get(reminder.id)!!), today))
    }

    @Test
    fun manualCompletionBeforeNotificationKeepsNextMonthlyAndYearlyCycles() = runBlocking {
        val cases = listOf(
            ReminderRecurrence.Monthly(2) to Instant.parse("2026-10-02T10:00:00Z"),
            ReminderRecurrence.Yearly(9, 2, LeapDayPolicy.FEBRUARY_28) to Instant.parse("2027-09-02T10:00:00Z"),
        )
        for ((recurrence, nextAt) in cases) {
            val reminder = create(recurrence)
            coordinator.recompute(reminder.id)

            completeManually(reminder.id)

            assertEquals(ReminderStatus.ACTIVE, repository.get(reminder.id)?.status)
            assertEquals(nextAt, scheduled[reminder.id])
            coordinator.deliver(reminder.id, reminder.version)
            assertTrue(posted.isEmpty())
        }
    }

    @Test
    fun optimisticRecurringCompletionHidesTodayAtOnceThenShowsNextCycle() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        coordinator.recompute(reminder.id)
        val before = listOfNotNull(repository.get(reminder.id))
        assertEquals(listOf(reminder.id), displayReminders(before, viewModel.state.value).map { it.id })
        val gate = CompletableDeferred<Unit>()
        completeGate = gate

        val job = viewModel.complete(reminder.id, reminder.version)
        assertEquals(setOf(reminder.id), viewModel.state.value.optimisticallyCompletedIds)
        assertEquals(emptyList(), displayReminders(before, viewModel.state.value),
            "the completed occurrence must leave the list immediately, before persistence finishes")
        val duplicate = viewModel.complete(reminder.id, reminder.version)
        duplicate.join()

        gate.complete(Unit)
        job.join()
        assertEquals(emptySet(), viewModel.state.value.optimisticallyCompletedIds)
        assertEquals(reminder.version + 1, repository.get(reminder.id)?.version, "a duplicate tap must not persist twice")
        val updated = listOfNotNull(repository.get(reminder.id))
        assertEquals(listOf(reminder.id), displayReminders(updated, viewModel.state.value).map { it.id })
        val nextList = buildReminderListState(updated, today, ReminderListMode.RECENT, ReminderListFilter())
        assertTrue(nextList.sections.flatMap { it.items }.any { it.id == reminder.id && it.occurrenceDate == LocalDate(2026, 10, 2) },
            "recurring work must reappear at its next occurrence")
        completeGate = null
    }

    @Test
    fun failedCompletionRollsBackTheOptimisticRemoval() = runBlocking {
        val reminder = create(ReminderRecurrence.Once)
        coordinator.recompute(reminder.id)
        completeFailure = IllegalStateException("disk")

        viewModel.complete(reminder.id, reminder.version).join()

        assertEquals(emptySet(), viewModel.state.value.optimisticallyCompletedIds)
        assertEquals(emptySet(), viewModel.state.value.completingIds)
        assertEquals(ReminderStatus.ACTIVE, repository.get(reminder.id)?.status)
        assertEquals(ReminderCompletionError.COMPLETE, viewModel.state.value.completionError)
        completeFailure = null
    }

    @Test
    fun completingPausedRecurringReminderPreservesPauseAndAdvancesItsCycle() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        repository.pause(reminder.id, now)

        completeManually(reminder.id)

        assertEquals(ReminderStatus.PAUSED, repository.get(reminder.id)?.status)
        assertEquals(LocalDate(2026, 10, 2), repository.state(reminder.id)?.stateDate)
        assertNull(scheduled[reminder.id])
        assertTrue(repository.resume(reminder.id, now))
        coordinator.recomputeAfterStateChange(reminder.id)
        assertEquals(Instant.parse("2026-10-02T10:00:00Z"), scheduled[reminder.id])
    }

    @Test
    fun completingRecurringOccurrenceRemovesTodayBadgeAndShowsNextDate() {
        val reminder = create(ReminderRecurrence.Monthly(2))
        assertTrue(coordinator.complete(reminder.id))
        val updated = listOf(repository.get(reminder.id)!!)

        assertEquals(0, ReminderSummary.todayPendingCount(updated, today))
        val list = buildReminderListState(updated, today, ReminderListMode.RECENT, ReminderListFilter())
        val item = list.sections.flatMap { it.items }.single()
        assertEquals(LocalDate(2026, 10, 2), item.occurrenceDate)
        assertEquals(false, item.isTodayPending)
        val todayList = buildReminderListState(updated, today, ReminderListMode.RECENT, ReminderListFilter(todayOnly = true))
        assertTrue(todayList.sections.isEmpty())
        coordinator.recomputeAll()
        assertEquals(Instant.parse("2026-10-02T10:00:00Z"), scheduled[reminder.id])
    }

    @Test
    fun expiredUnfinishedReminderStaysPendingAndCanStillBeCompleted() = runBlocking {
        val reminder = repository.createConfirmed(
            ReminderDraft("yesterday", "Unfinished task", LocalDate(2026, 9, 1), LocalDate(2026, 9, 1), LocalTime(10, 0), timeZone = TimeZone.UTC),
            ReminderProfileSnapshot.strong(),
        )
        assertTrue(repository.expire(reminder.id, now))
        val expired = listOf(repository.get(reminder.id)!!)
        assertEquals(1, ReminderSummary.todayPendingCount(expired, today))
        val list = buildReminderListState(expired, today, ReminderListMode.RECENT, ReminderListFilter(todayOnly = true))
        assertEquals(listOf("overdue"), list.sections.map { it.key })
        assertEquals("yesterday", list.sections.single().items.single().id)
        assertTrue(ReminderAction.COMPLETE in reminderActions(expired.single()))

        completeManually(reminder.id)

        assertEquals(ReminderStatus.COMPLETED, repository.get(reminder.id)?.status)
        assertEquals(0, ReminderSummary.todayPendingCount(listOf(repository.get(reminder.id)!!), today))
        assertNull(scheduled[reminder.id])
    }

    @Test
    fun cutoffDoesNotHideUnfinishedRecurringReminderAndOnlyLatestCycleIsShown() {
        val reminder = create(ReminderRecurrence.Monthly(2))
        now = Instant.parse("2026-09-03T00:00:00Z")
        coordinator.cutoff(reminder.id, reminder.version)
        assertEquals(LocalDate(2026, 10, 2), repository.state(reminder.id)?.stateDate)
        val reminders = listOf(repository.get(reminder.id)!!)

        for ((date, occurrence) in listOf(
            LocalDate(2026, 9, 3) to LocalDate(2026, 9, 2),
            LocalDate(2026, 10, 3) to LocalDate(2026, 10, 2),
            LocalDate(2026, 12, 3) to LocalDate(2026, 12, 2),
        )) {
            assertEquals(1, ReminderSummary.todayPendingCount(reminders, date))
            val list = buildReminderListState(reminders, date, ReminderListMode.RECENT, ReminderListFilter(todayOnly = true))
            assertEquals(listOf("overdue"), list.sections.map { it.key })
            assertEquals(occurrence, list.sections.single().items.single().occurrenceDate)
        }
        assertTrue(posted.isEmpty())
    }

    @Test
    fun completingOverdueRecurringCycleStaysHiddenUntilTheNextCycle() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        now = Instant.parse("2026-09-03T08:00:00Z")
        coordinator.cutoff(reminder.id, reminder.version)

        completeManually(reminder.id)

        val updated = listOf(repository.get(reminder.id)!!)
        assertEquals(0, ReminderSummary.todayPendingCount(updated, LocalDate(2026, 9, 3)))
        assertEquals(0, ReminderSummary.todayPendingCount(updated, LocalDate(2026, 9, 30)))
        assertEquals(1, ReminderSummary.todayPendingCount(updated, LocalDate(2026, 10, 2)))
        assertEquals(Instant.parse("2026-10-02T10:00:00Z"), scheduled[reminder.id])
    }

    @Test
    fun completingExpiredRecurringTaskOnlyCompletesItsLatestCycle() = runBlocking {
        val reminder = create(ReminderRecurrence.Monthly(2))
        now = Instant.parse("2026-09-03T08:00:00Z")
        assertTrue(repository.expire(reminder.id, now))

        completeManually(reminder.id)

        val updated = listOf(repository.get(reminder.id)!!)
        assertEquals(ReminderStatus.ACTIVE, updated.single().status)
        assertEquals(0, ReminderSummary.todayPendingCount(updated, LocalDate(2026, 9, 3)))
        assertEquals(1, ReminderSummary.todayPendingCount(updated, LocalDate(2026, 10, 2)))
    }

    private suspend fun completeManually(id: String) {
        val scopeJob = viewModel.viewModelScope.coroutineContext[Job]!!
        val existingJobs = scopeJob.children.toSet()
        viewModel.complete(id)
        scopeJob.children.filter { it !in existingJobs }.toList().joinAll()
    }

    // Completion does not call Android APIs; keep JDBC and ViewModel tests in one JVM classloader.
    private fun unusedContext(): ContextWrapper {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, ContextWrapper::class.java) as ContextWrapper
    }

    private fun create(recurrence: ReminderRecurrence) = repository.createConfirmed(
        ReminderDraft(
            id = recurrence.toString(), content = "Pay bill", startDate = today,
            endDate = today,
            firstReminderTime = LocalTime(10, 0), timeZone = TimeZone.UTC, recurrence = recurrence,
        ),
        ReminderProfileSnapshot.strong(),
    )
}
