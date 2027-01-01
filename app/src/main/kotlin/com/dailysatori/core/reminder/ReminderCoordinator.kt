package com.dailysatori.core.reminder

import android.content.Context
import android.content.Intent
import android.net.Uri
import co.touchlab.kermit.Logger
import com.dailysatori.MainActivity
import com.dailysatori.data.repository.ReminderRepository
import com.dailysatori.data.repository.ReminderState
import com.dailysatori.data.repository.ReminderScheduleSnapshot
import com.dailysatori.data.repository.ReminderCompletionSnapshot
import com.dailysatori.service.reminder.Reminder
import com.dailysatori.service.reminder.ReminderActiveDayRule
import com.dailysatori.service.reminder.ReminderScheduleDecision
import com.dailysatori.service.reminder.ReminderScheduleEngine
import com.dailysatori.service.reminder.ReminderScheduleInput
import com.dailysatori.service.reminder.ReminderStatus
import com.dailysatori.service.reminder.ReminderRecurrence
import com.dailysatori.service.reminder.nextCycleDate
import com.dailysatori.service.reminder.nextOccurrenceOnOrAfter
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalTime
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

interface ReminderDeliveryStore {
    fun get(id: String): Reminder?
    fun recoverAndListIds(now: Instant): List<String>
    fun scheduleSnapshot(id: String): ReminderScheduleSnapshot?
    fun state(id: String): ReminderState?
    fun markDelivered(id: String, expectedVersion: Long, at: Instant, timeZone: TimeZone): Long?
    fun markDismissed(id: String, expectedVersion: Long, at: Instant, timeZone: TimeZone): Boolean
    fun complete(id: String, at: Instant): Boolean
    fun complete(id: String, expectedVersion: Long, at: Instant): Boolean
    fun completionSnapshot(id: String): ReminderCompletionSnapshot? = null
    fun undoCompletion(snapshot: ReminderCompletionSnapshot, at: Instant): Boolean = false
    fun expire(id: String, at: Instant): Boolean
    fun expire(id: String, expectedVersion: Long, at: Instant): Boolean = false
    fun advanceCutoff(id: String, expectedVersion: Long, at: Instant, cycleDate: kotlinx.datetime.LocalDate, nextStatus: ReminderStatus): Boolean = false
    fun completeCycle(id: String, expectedVersion: Long, at: Instant, cycleDate: kotlinx.datetime.LocalDate, nextStatus: ReminderStatus): Boolean =
        advanceCutoff(id, expectedVersion, at, cycleDate, nextStatus)
}

class RepositoryReminderDeliveryStore(
    private val repository: ReminderRepository,
) : ReminderDeliveryStore {
    override fun get(id: String) = repository.get(id)
    override fun recoverAndListIds(now: Instant): List<String> {
        repository.recoverCompletedRecurringReminders(now)
        return repository.schedulableIds()
    }
    override fun scheduleSnapshot(id: String) = repository.scheduleSnapshot(id)
    override fun state(id: String) = repository.state(id)
    override fun markDelivered(id: String, expectedVersion: Long, at: Instant, timeZone: TimeZone): Long? {
        if (!repository.markDelivered(id, expectedVersion, at, timeZone)) return null
        return expectedVersion + 1
    }
    override fun markDismissed(id: String, expectedVersion: Long, at: Instant, timeZone: TimeZone) =
        repository.markDismissed(id, expectedVersion, at, timeZone)
    override fun complete(id: String, at: Instant) = repository.complete(id, at)
    override fun complete(id: String, expectedVersion: Long, at: Instant) = repository.complete(id, expectedVersion, at)
    override fun completionSnapshot(id: String) = repository.completionSnapshot(id)
    override fun undoCompletion(snapshot: ReminderCompletionSnapshot, at: Instant) = repository.undoCompletion(snapshot, at)
    override fun expire(id: String, at: Instant) = repository.expire(id, at)
    override fun expire(id: String, expectedVersion: Long, at: Instant) = repository.expire(id, expectedVersion, at)
    override fun advanceCutoff(id: String, expectedVersion: Long, at: Instant, cycleDate: kotlinx.datetime.LocalDate, nextStatus: ReminderStatus) =
        repository.advanceCutoff(id, expectedVersion, at, cycleDate, nextStatus)
    override fun completeCycle(id: String, expectedVersion: Long, at: Instant, cycleDate: kotlinx.datetime.LocalDate, nextStatus: ReminderStatus) =
        repository.advanceCutoff(id, expectedVersion, at, cycleDate, nextStatus, completed = true)
}

class ReminderCoordinator(
    private val store: ReminderDeliveryStore,
    private val engine: ReminderScheduleEngine,
    private val scheduler: ReminderScheduler,
    private val notifier: ReminderNotifier,
    private val clock: Clock = Clock.System,
    private val context: Context? = null,
    private val currentTimeZone: (() -> TimeZone)? = null,
) {
    @Synchronized
    fun recompute(id: String) {
        recomputeSchedule(id)
    }

    @Synchronized
    fun recomputeAfterStateChange(id: String) {
        notifier.cancel(id)
        recomputeSchedule(id)
    }

    private fun recomputeSchedule(id: String) {
        scheduler.cancel(id)
        val snapshot = store.scheduleSnapshot(id) ?: return
        val reminder = snapshot.reminder.inCurrentTimeZone()
        if (reminder.dataIssue != null) return
        val decision = engine.next(reminder.toScheduleInput(clock.now(), snapshot.state))
        when (decision) {
            is ReminderScheduleDecision.Schedule -> scheduler.schedule(id, decision.expectedVersion, decision.at)
            is ReminderScheduleDecision.Cutoff -> scheduler.scheduleCutoff(id, decision.expectedVersion, decision.at)
            is ReminderScheduleDecision.None -> if (decision.status == ReminderStatus.EXPIRED) {
                store.expire(id, reminder.version, clock.now())
            }
        }
    }

    @Synchronized
    fun recomputeAll() {
        store.recoverAndListIds(clock.now()).forEach(::recomputeSchedule)
    }

    @Synchronized
    fun deliver(id: String, expectedVersion: Long) {
        val now = clock.now()
        val reminder = store.get(id)?.inCurrentTimeZone() ?: return
        if (reminder.version != expectedVersion) return
        if (!reminder.isEligibleAt(now)) {
            if (reminder.deadlineAt?.let { now >= it } == true || now.toLocalDateTime(reminder.timeZone).date > reminder.endDate && reminder.deadlineAt == null) store.expire(id, now)
            scheduler.cancel(id)
            if (store.get(id)?.status !in terminalStatuses) recomputeSchedule(id)
            return
        }
        val post = ReminderNotificationPost(reminder, ReminderNotificationPolicy.forDelivery(reminder, now))
        if (!notifier.canPost(post)) {
            // Keep the occurrence pending. Capability recovery will schedule it again;
            // immediately rescheduling an overdue occurrence would create a busy loop.
            scheduler.cancel(id)
            return
        }
        // Notification actions carry the generation that will be committed on success.
        val posted = try {
            notifier.post(post.copy(reminder = reminder.copy(version = expectedVersion + 1)))
        } catch (_: SecurityException) {
            false
        }
        if (!posted) {
            scheduler.cancel(id)
            return
        }
        val deliveredVersion = store.markDelivered(id, expectedVersion, now, reminder.timeZone)
        val current = store.get(id)
        if (deliveredVersion == null || current?.version != deliveredVersion || current.status != ReminderStatus.NOTIFIED) {
            notifier.cancel(id)
        }
        recomputeSchedule(id)
    }

    @Synchronized
    fun cutoff(id: String, expectedVersion: Long) {
        val now = clock.now()
        val reminder = store.get(id)?.inCurrentTimeZone() ?: return
        if (reminder.version != expectedVersion || reminder.status !in deliverableStatuses) return
        val deadline = reminder.deadlineAt
        if (deadline != null) {
            if (now >= deadline && store.expire(id, expectedVersion, now)) {
                scheduler.cancel(id)
                // Do not resurrect stale deadline notifications during recovery.
                if (now.toEpochMilliseconds() - deadline.toEpochMilliseconds() < 60_000) {
                    val expired = store.get(id) ?: return
                    notifier.post(ReminderNotificationPost(expired, ReminderNotificationPolicy.forDelivery(expired, now)))
                }
            } else recomputeSchedule(id)
            return
        }
        val local = now.toLocalDateTime(reminder.timeZone)
        val fallbackCycleDate = if (reminder.profile.dailyCutoff == LocalTime(0, 0)) local.date.minus(1, DateTimeUnit.DAY) else local.date
        val cycleDate = store.state(id)?.stateDate ?: fallbackCycleDate
        val nextCycleDate = nextActiveCycleDate(reminder, cycleDate)
        val changed = if (nextCycleDate == null) {
            store.expire(id, expectedVersion, now)
        } else {
            val wrapsQuietHours = reminder.profile.sleepStart > reminder.profile.sleepEnd
            val nextStatus = if (wrapsQuietHours && reminder.status == ReminderStatus.NOTIFIED) ReminderStatus.NOTIFIED else ReminderStatus.ACTIVE
            store.advanceCutoff(id, expectedVersion, now, nextCycleDate, nextStatus)
        }
        if (changed) {
            scheduler.cancel(id)
            if (nextCycleDate != null) recomputeSchedule(id)
        }
    }

    @Synchronized
    fun dismiss(id: String, version: Long): Boolean {
        val reminder = store.get(id) ?: return false
        if (reminder.status == ReminderStatus.EXPIRED && version in (reminder.version - 1)..reminder.version) {
            notifier.cancel(id)
            return true
        }
        val changed = store.markDismissed(id, version, clock.now(), reminder.currentTimeZone())
        if (changed) {
            notifier.cancel(id)
            recomputeSchedule(id)
        }
        return changed
    }

    @Synchronized
    fun complete(id: String): Boolean {
        val reminder = store.get(id)?.inCurrentTimeZone() ?: return false
        return finishCompletion(id, reminder, completeOccurrence(reminder, null))
    }

    @Synchronized
    fun completeUndoable(id: String, expectedVersion: Long? = null): ReminderCompletionSnapshot? {
        val snapshot = store.completionSnapshot(id) ?: return null
        if (expectedVersion != null && snapshot.reminder.version != expectedVersion) return null
        if (!complete(id, snapshot.reminder.version)) return null
        return snapshot
    }

    @Synchronized
    fun undoCompletion(snapshot: ReminderCompletionSnapshot): Boolean {
        if (!store.undoCompletion(snapshot, clock.now())) return false
        recomputeAfterStateChange(snapshot.reminder.id)
        return true
    }

    @Synchronized
    fun complete(id: String, version: Long): Boolean {
        val reminder = store.get(id)?.inCurrentTimeZone() ?: return false
        val retainedVersion = if (reminder.status == ReminderStatus.EXPIRED && reminder.version == version + 1) reminder.version else version
        if (reminder.version != retainedVersion) return false
        return finishCompletion(id, reminder, completeOccurrence(reminder, retainedVersion))
    }

    private fun completeOccurrence(reminder: Reminder, expectedVersion: Long?): Boolean {
        val now = clock.now()
        if (reminder.recurrence == ReminderRecurrence.Once) {
            return if (expectedVersion == null) store.complete(reminder.id, now) else store.complete(reminder.id, expectedVersion, now)
        }
        val nextDate = nextActiveCycleDate(reminder, now.toLocalDateTime(reminder.timeZone).date)
        val nextStatus = if (reminder.status == ReminderStatus.PAUSED) ReminderStatus.PAUSED else ReminderStatus.ACTIVE
        return nextDate != null && store.completeCycle(reminder.id, reminder.version, now, nextDate, nextStatus)
    }

    private fun finishCompletion(id: String, reminder: Reminder, changed: Boolean): Boolean {
        if (changed) {
            scheduler.cancel(id)
            notifier.cancel(id)
            if (reminder.recurrence != ReminderRecurrence.Once) recomputeSchedule(id)
        }
        return changed
    }

    fun viewIntent(id: String): Intent {
        val appContext = checkNotNull(context) { "Android context is required for view intents" }
        return Intent(appContext, MainActivity::class.java)
            .setAction(ACTION_VIEW_REMINDER)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setData(Uri.parse("dailysatori://reminder/view/${Uri.encode(id)}"))
            .putExtra(EXTRA_REMINDER_ID, id)
    }

    private fun Reminder.toScheduleInput(now: Instant, state: ReminderState): ReminderScheduleInput {
        val localDate = now.toLocalDateTime(timeZone).date
        val cycleDate = state.stateDate ?: nextActiveCycleDateOnOrAfter(this, localDate) ?: startDate
        return ReminderScheduleInput(
            now = now,
            timeZone = timeZone,
            startDate = if (recurrence == ReminderRecurrence.Once) startDate else cycleDate,
            endDate = if (recurrence == ReminderRecurrence.Once) endDate else cycleDate,
            firstReminderTime = firstReminderTime,
            activeDayRule = activeDayRule,
            profile = profile,
            status = status,
            dismissalCount = state.dismissalCount,
            stateDate = state.stateDate,
            expectedVersion = version,
            recurring = recurrence != ReminderRecurrence.Once,
            deadlineAt = deadlineAt,
            lastNotifiedAt = state.lastNotifiedAt,
        )
    }

    private fun nextActiveCycleDate(reminder: Reminder, after: kotlinx.datetime.LocalDate): kotlinx.datetime.LocalDate? {
        if (reminder.recurrence == ReminderRecurrence.Once) {
            return nextActiveDate(reminder, after.plus(1, DateTimeUnit.DAY))
        }
        var candidate = nextCycleDate(reminder, after) ?: return null
        while (!reminder.activeDayRule.includes(candidate.dayOfWeek)) {
            candidate = nextCycleDate(reminder, candidate) ?: return null
        }
        return candidate
    }

    private fun nextActiveCycleDateOnOrAfter(reminder: Reminder, onOrAfter: kotlinx.datetime.LocalDate): kotlinx.datetime.LocalDate? {
        if (reminder.recurrence == ReminderRecurrence.Once) return nextActiveDate(reminder, onOrAfter)
        var candidate = reminder.nextOccurrenceOnOrAfter(onOrAfter) ?: return null
        while (!reminder.activeDayRule.includes(candidate.dayOfWeek)) {
            candidate = nextCycleDate(reminder, candidate) ?: return null
        }
        return candidate
    }

    private fun nextActiveDate(reminder: Reminder, from: kotlinx.datetime.LocalDate): kotlinx.datetime.LocalDate? {
        var candidate = from
        while (candidate <= reminder.endDate) {
            if (reminder.activeDayRule.includes(candidate.dayOfWeek)) return candidate
            candidate = candidate.plus(1, DateTimeUnit.DAY)
        }
        return null
    }
    private fun Reminder.inCurrentTimeZone(): Reminder = copy(
        timeZone = currentTimeZone(),
    )

    private fun Reminder.currentTimeZone(): TimeZone =
        currentTimeZone?.invoke() ?: if (context != null) TimeZone.currentSystemDefault() else timeZone

    private fun Reminder.isEligibleAt(now: Instant): Boolean {
        if (dataIssue != null || status !in deliverableStatuses) return false
        deadlineAt?.let { deadline ->
            if (now >= deadline) return false
            val lead = Instant.fromEpochMilliseconds(deadline.toEpochMilliseconds() - 2 * 60 * 60 * 1_000L)
            val last = store.state(id)?.lastNotifiedAt ?: return now >= lead
            return last < lead && now >= lead
        }
        val local = now.toLocalDateTime(timeZone)
        if (local.date !in startDate..endDate || !activeDayRule.includes(local.date.dayOfWeek)) return false
        if (local.date == startDate && local.time < firstReminderTime) return false
        if (profile.dailyCutoff != LocalTime(0, 0) && local.time >= profile.dailyCutoff) return false
        val firstOnce = recurrence == ReminderRecurrence.Once && startDate == endDate &&
            status == ReminderStatus.ACTIVE && store.state(id)?.lastNotifiedAt == null
        return firstOnce || !profile.isSleepTime(local.time)
    }

    private fun ReminderActiveDayRule.includes(day: kotlinx.datetime.DayOfWeek): Boolean = when (this) {
        ReminderActiveDayRule.Daily, ReminderActiveDayRule.ConsecutiveDateRange -> true
        ReminderActiveDayRule.Weekdays -> day.value <= 5
        is ReminderActiveDayRule.SelectedWeekdays -> day in days
    }

    private fun com.dailysatori.service.reminder.ReminderProfileSnapshot.isSleepTime(time: LocalTime): Boolean =
        if (sleepStart <= sleepEnd) time >= sleepStart && time < sleepEnd else time >= sleepStart || time < sleepEnd

    companion object {
        const val ACTION_VIEW_REMINDER = "com.dailysatori.reminder.VIEW"
        const val EXTRA_REMINDER_ID = "reminder_id"
        private val deliverableStatuses = setOf(ReminderStatus.ACTIVE, ReminderStatus.NOTIFIED, ReminderStatus.DISMISSED)
        private val terminalStatuses = setOf(ReminderStatus.COMPLETED, ReminderStatus.EXPIRED, ReminderStatus.PAUSED, ReminderStatus.DRAFT)
    }
}

data class ReminderCapabilitySnapshot(
    val notificationsAllowed: Boolean,
    val exactAlarmsAllowed: Boolean,
    val disabledChannelIds: Set<String> = emptySet(),
)

class ReminderRecoveryController(
    private val capabilitySnapshot: () -> ReminderCapabilitySnapshot,
    private val recoveryScope: CoroutineScope,
    private val recover: suspend () -> Unit,
) {
    private var previous: ReminderCapabilitySnapshot? = null
    private var started = false

    @Synchronized
    fun startup() {
        if (started) return
        started = true
        previous = capabilitySnapshot()
        launchRecovery()
    }

    @Synchronized
    fun resume() {
        val current = capabilitySnapshot()
        val changed = previous?.let { it != current } == true
        previous = current
        if (changed) launchRecovery()
    }

    private fun launchRecovery() = recoveryScope.launch {
        try {
            recover()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Logger.withTag("ReminderRecovery").w { "Startup recovery failed (${error::class.simpleName})" }
        }
    }
}
