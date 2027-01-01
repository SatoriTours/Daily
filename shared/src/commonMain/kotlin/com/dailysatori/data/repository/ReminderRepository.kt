package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.dailysatori.service.reminder.Reminder
import com.dailysatori.service.reminder.isUnscheduledSmsTodo
import com.dailysatori.service.reminder.nextCycleDate
import com.dailysatori.service.reminder.ReminderActiveDayRule
import com.dailysatori.service.reminder.ReminderDraft
import com.dailysatori.service.reminder.ReminderDataIssue
import com.dailysatori.service.reminder.ReminderProfileKind
import com.dailysatori.service.reminder.ReminderProfileSnapshot
import com.dailysatori.service.reminder.ReminderImportance
import com.dailysatori.service.reminder.ReminderLockScreenVisibility
import com.dailysatori.service.reminder.ReminderRecurrence
import com.dailysatori.service.reminder.LeapDayPolicy
import com.dailysatori.service.reminder.ReminderStatus
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Reminder_event
import com.dailysatori.shared.db.Reminder_record
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.Clock
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class ReminderState(val dismissalCount: Int, val stateDate: LocalDate?, val lastNotifiedAt: Instant? = null)

data class ReminderScheduleSnapshot(val reminder: Reminder, val state: ReminderState)

data class ReminderCompletionSnapshot(
    val reminder: Reminder,
    val dismissalCount: Int,
    val lastNotifiedAt: Long?,
    val lastDismissedAt: Long?,
    val nextOccurrenceAt: Long?,
)

data class ReminderProfile(
    val id: String,
    val name: String,
    val kind: ReminderProfileKind,
    val snapshot: ReminderProfileSnapshot,
)

data class ReminderEdit(
    val expectedVersion: Long,
    val content: String? = null,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    val firstReminderTime: LocalTime? = null,
    val activeDayRule: ReminderActiveDayRule? = null,
    val recurrence: ReminderRecurrence? = null,
    val profile: ReminderProfileSnapshot? = null,
    val deadlineAt: Instant? = null,
    val notes: String? = null,
)

class ReminderRepository(
    private val db: DailySatoriDatabase,
    private val timeZone: TimeZone = TimeZone.currentSystemDefault(),
) {
    private val q get() = db.dailySatoriQueries

    /** A stable draft ID makes confirmation safe to resume after scheduling or UI interruption. */
    fun createConfirmedOnce(draft: ReminderDraft, profileSnapshot: ReminderProfileSnapshot): Reminder = q.transactionWithResult {
        get(draft.id) ?: createConfirmed(draft, profileSnapshot)
    }

    fun createConfirmed(draft: ReminderDraft, profileSnapshot: ReminderProfileSnapshot): Reminder = q.transactionWithResult {
        val startDate = requireNotNull(draft.startDate) { "Confirmed reminder requires a start date" }
        val endDate = requireNotNull(draft.endDate) { "Confirmed reminder requires an end date" }
        val firstTime = requireNotNull(draft.firstReminderTime) { "Confirmed reminder requires a first time" }
        require(draft.content.isNotBlank() && draft.content.length <= MAX_CONTENT_LENGTH)
        require(endDate >= startDate)
        require(draft.activeDayRule.isValid())
        val now = Clock.System.now().toEpochMilliseconds()
        val profileJson = profileSnapshot.toBoundedJson()
        q.insertReminder(
            id = draft.id,
            content = draft.content,
            notes = draft.notes,
            status = ReminderStatus.ACTIVE.name,
            start_date = startDate.toString(),
            end_date = endDate.toString(),
            first_reminder_time = firstTime.toString(),
            active_day_rule = draft.activeDayRule.encode(),
            recurrence_rule = draft.recurrence.encode(),
            time_zone_id = draft.timeZone.id,
            policy_snapshot_id = ReminderPolicySnapshots(db).intern(profileJson),
            version = 0,
            state_date = null,
            dismissal_count = 0,
            last_notified_at = null,
            last_dismissed_at = null,
            completed_at = null,
            next_occurrence_at = null,
            created_at = now,
            updated_at = now,
        )
        draft.deadlineAt?.let { q.setReminderDeadline(it.toEpochMilliseconds(), draft.id) }
        recordEvent(draft.id, "confirmed", Instant.fromEpochMilliseconds(now))
        requireNotNull(get(draft.id))
    }

    fun get(id: String): Reminder? = q.selectReminderById(id).executeAsOneOrNull()?.toReminder()

    fun observeAll(): Flow<List<Reminder>> = q.selectAllReminders().asFlow().mapToList(Dispatchers.IO).map { rows -> rows.map { it.toReminder() } }

    fun observeBadgeCandidates(): Flow<List<Reminder>> = q.selectReminderBadgeCandidates().asFlow()
        .mapToList(Dispatchers.IO).map { rows -> rows.map { it.toReminder() } }

    fun schedulableIds(): List<String> = q.selectSchedulableReminderIds().executeAsList()

    fun scheduleSnapshot(id: String): ReminderScheduleSnapshot? = q.selectReminderById(id).executeAsOneOrNull()?.let { row ->
        val reminder = row.toReminder()
        ReminderScheduleSnapshot(reminder, row.toState(reminder.stateDate))
    }

    fun upsertProfile(profile: ReminderProfile) {
        require(profile.id.isNotBlank() && profile.id.length <= 128)
        require(profile.name.isNotBlank() && profile.name.length <= 80)
        val now = Clock.System.now().toEpochMilliseconds()
        q.upsertReminderProfile(profile.id, profile.name, profile.kind.name, profile.snapshot.toBoundedJson(), now, now)
    }

    fun getProfile(id: String): ReminderProfile? = q.selectReminderProfileById(id).executeAsOneOrNull()?.let {
        runCatching { ReminderProfile(it.id, it.name, ReminderProfileKind.valueOf(it.kind), it.profile_json.toProfile()) }.getOrNull()
    }

    fun profiles(): List<ReminderProfile> = q.selectAllReminderProfiles().executeAsList().mapNotNull {
        runCatching { ReminderProfile(it.id, it.name, ReminderProfileKind.valueOf(it.kind), it.profile_json.toProfile()) }.getOrNull()
    }

    fun observeProfiles(): Flow<List<ReminderProfile>> = q.selectAllReminderProfiles().asFlow().mapToList(Dispatchers.IO).map { rows ->
        rows.mapNotNull { runCatching { ReminderProfile(it.id, it.name, ReminderProfileKind.valueOf(it.kind), it.profile_json.toProfile()) }.getOrNull() }
    }

    fun deleteProfile(id: String): Boolean {
        if (getProfile(id) == null) return false
        q.deleteReminderProfile(id)
        return true
    }

    fun delete(id: String): Boolean {
        if (get(id) == null) return false
        q.transaction {
            // SQLite JDBC tests do not enable foreign keys by default; keep deletion correct on every driver.
            q.deleteReminderAiDraftsByReminder(id)
            q.deleteAllReminderEvents(id)
            q.deleteReminder(id)
        }
        return true
    }

    fun activeAt(now: Instant): List<Reminder> = q.selectActiveReminders().executeAsList().map { it.toReminder() }
        .filter { reminder ->
            val date = now.toLocalDateTime(reminder.timeZone).date
            reminder.status.name in deliverableStatuses && date in reminder.startDate..reminder.endDate && reminder.activeDayRule.isActiveOn(date)
        }

    fun state(id: String): ReminderState? = q.selectReminderById(id).executeAsOneOrNull()?.let {
        it.toState(it.state_date?.let(LocalDate::parse))
    }

    private fun Reminder_record.toState(date: LocalDate?) =
        ReminderState(dismissal_count.toInt(), date, last_notified_at?.let(Instant::fromEpochMilliseconds))

    fun markDelivered(id: String, expectedVersion: Long, at: Instant, timeZone: TimeZone? = null): Boolean = transition(id, expectedVersion, at) { row ->
        if (row.status !in deliverableStatuses || !row.hasValidProfile()) null else Lifecycle(
            status = ReminderStatus.NOTIFIED,
            stateDate = at.toLocalDateTime(timeZone ?: TimeZone.of(row.time_zone_id)).date,
            dismissalCount = row.dismissal_count.toInt(),
            lastNotifiedAt = at.toEpochMilliseconds(),
            lastDismissedAt = row.last_dismissed_at,
            completedAt = row.completed_at,
            nextOccurrenceAt = row.next_occurrence_at,
            eventType = "delivered",
        )
    }

    fun markDismissed(id: String, expectedVersion: Long, at: Instant, timeZone: TimeZone? = null): Boolean = transition(id, expectedVersion, at) { row ->
        if (row.status !in deliverableStatuses || !row.hasValidProfile()) return@transition null
        val date = at.toLocalDateTime(timeZone ?: TimeZone.of(row.time_zone_id)).date
        val count = if (row.state_date == date.toString()) row.dismissal_count.toInt() + 1 else 1
        Lifecycle(ReminderStatus.DISMISSED, date, count, row.last_notified_at, at.toEpochMilliseconds(), row.completed_at, row.next_occurrence_at, "dismissed")
    }

    fun complete(id: String, at: Instant = Clock.System.now()): Boolean {
        repeat(MAX_CAS_RETRIES) {
            val reminder = get(id) ?: return false
            if (reminder.status == ReminderStatus.COMPLETED) return false
            if (complete(id, reminder.version, at)) return true
        }
        return false
    }

    /** Older completion entry points ended the whole series instead of just its current cycle. */
    fun recoverCompletedRecurringReminders(at: Instant) = q.transaction {
        q.selectCompletedRecurringReminders(::Reminder_record).executeAsList().forEach { row ->
            val state = recurringCompletion(row, Instant.fromEpochMilliseconds(requireNotNull(row.completed_at))) ?: return@forEach
            saveLifecycle(row, state.copy(eventType = "recurring_completion_recovered"), at)
        }
    }

    private fun recurringCompletion(row: com.dailysatori.shared.db.Reminder_record, at: Instant): Lifecycle? {
        val reminder = row.toReminder()
        if (reminder.recurrence == ReminderRecurrence.Once || reminder.dataIssue != null || !reminder.activeDayRule.isValid()) return null
        var nextDate = nextCycleDate(reminder, at.toLocalDateTime(reminder.timeZone).date) ?: return null
        while (!reminder.activeDayRule.isActiveOn(nextDate)) {
            nextDate = nextCycleDate(reminder, nextDate) ?: return null
        }
        val status = if (reminder.status == ReminderStatus.PAUSED) ReminderStatus.PAUSED else ReminderStatus.ACTIVE
        return Lifecycle(status, nextDate, 0, row.last_notified_at, row.last_dismissed_at,
            at.toEpochMilliseconds(), null, "cycle_completed")
    }

    fun completionSnapshot(id: String): ReminderCompletionSnapshot? = q.selectReminderById(id).executeAsOneOrNull()?.let { row ->
        ReminderCompletionSnapshot(row.toReminder(), row.dismissal_count.toInt(), row.last_notified_at, row.last_dismissed_at, row.next_occurrence_at)
    }

    fun undoCompletion(snapshot: ReminderCompletionSnapshot, at: Instant): Boolean {
        val previous = snapshot.reminder
        return transition(previous.id, previous.version + 1, at) { row ->
            if (row.completed_at == null) return@transition null
            Lifecycle(previous.status, previous.stateDate, snapshot.dismissalCount, snapshot.lastNotifiedAt,
                snapshot.lastDismissedAt, previous.completedAt?.toEpochMilliseconds(), snapshot.nextOccurrenceAt, "completion_undone")
        }
    }

    fun complete(id: String, expectedVersion: Long, at: Instant): Boolean = transition(id, expectedVersion, at) { row ->
        if (row.status == ReminderStatus.COMPLETED.name) return@transition null
        if (row.recurrence_rule.decodeRecurrence() != ReminderRecurrence.Once) return@transition recurringCompletion(row, at)
        Lifecycle(
            ReminderStatus.COMPLETED,
            row.state_date?.let(LocalDate::parse),
            row.dismissal_count.toInt(),
            row.last_notified_at,
            row.last_dismissed_at,
            at.toEpochMilliseconds(),
            null,
            "completed",
        )
    }

    fun expire(id: String, at: Instant = Clock.System.now()): Boolean = terminalTransition(id, ReminderStatus.EXPIRED, at, "expired")

    fun expire(id: String, expectedVersion: Long, at: Instant): Boolean = transition(id, expectedVersion, at) { row ->
        if (row.status !in deliverableStatuses) return@transition null
        Lifecycle(ReminderStatus.EXPIRED, row.state_date?.let(LocalDate::parse), row.dismissal_count.toInt(), row.last_notified_at, row.last_dismissed_at, row.completed_at, null, "expired")
    }

    fun advanceCutoff(id: String, expectedVersion: Long, at: Instant, cycleDate: LocalDate, nextStatus: ReminderStatus, completed: Boolean = false): Boolean = transition(id, expectedVersion, at) { row ->
        val pausedCompletion = row.status == ReminderStatus.PAUSED.name && nextStatus == ReminderStatus.PAUSED
        val expiredCompletion = completed && row.status == ReminderStatus.EXPIRED.name && nextStatus == ReminderStatus.ACTIVE
        if (row.status !in deliverableStatuses && !pausedCompletion && !expiredCompletion) return@transition null
        require(nextStatus == ReminderStatus.ACTIVE || nextStatus == ReminderStatus.NOTIFIED || pausedCompletion)
        Lifecycle(nextStatus, cycleDate, 0, row.last_notified_at, row.last_dismissed_at,
            if (completed) at.toEpochMilliseconds() else row.completed_at, null,
            if (completed) "cycle_completed" else "daily_cutoff")
    }

    fun pause(id: String, at: Instant = Clock.System.now()): Boolean = simpleTransition(id, ReminderStatus.PAUSED, at, "paused")

    fun resume(id: String, at: Instant = Clock.System.now()): Boolean =
        if (get(id)?.isUnscheduledSmsTodo == true) false else simpleTransition(id, ReminderStatus.ACTIVE, at, "resumed")

    fun update(id: String, edit: ReminderEdit, at: Instant = Clock.System.now()): Boolean = q.transactionWithResult {
        val row = q.selectReminderById(id).executeAsOneOrNull() ?: return@transactionWithResult false
        if (row.version != edit.expectedVersion || row.status in terminalStatuses) return@transactionWithResult false
        val start = edit.startDate ?: LocalDate.parse(row.start_date)
        val end = edit.deadlineAt?.toLocalDateTime(TimeZone.of(row.time_zone_id))?.date ?: edit.endDate ?: LocalDate.parse(row.end_date)
        val content = edit.content ?: row.content
        val rule = edit.activeDayRule ?: row.active_day_rule.decode()
        val recurrence = edit.recurrence ?: row.recurrence_rule.decodeRecurrence()
        if ((row.deadline_at != null || edit.deadlineAt != null) && recurrence != ReminderRecurrence.Once) return@transactionWithResult false
        if (edit.deadlineAt != null && edit.deadlineAt <= at) return@transactionWithResult false
        if (end < start || content.isBlank() || content.length > MAX_CONTENT_LENGTH || !rule.isValid()) return@transactionWithResult false
        if(edit.profile==null && !row.hasValidProfile()) return@transactionWithResult false
        val policyId=edit.profile?.let { ReminderPolicySnapshots(db).intern(it.toBoundedJson()) } ?: row.policy_snapshot_id
        if (q.updateReminderEditableIfVersion(content, edit.notes ?: row.notes, start.toString(), end.toString(), (edit.firstReminderTime ?: LocalTime.parse(row.first_reminder_time)).toString(), rule.encode(), recurrence.encode(), policyId, row.version + 1, at.toEpochMilliseconds(), id, row.version).value != 1L) return@transactionWithResult false
        edit.deadlineAt?.let { q.setReminderDeadline(it.toEpochMilliseconds(), id) }
        if (((id.startsWith("sms:") && row.deadline_at == null && edit.deadlineAt != null) ||
                (id.startsWith("assistant:todo:") && edit.firstReminderTime != null)) && row.status == ReminderStatus.PAUSED.name) {
            simpleTransition(id, ReminderStatus.ACTIVE, at, "resumed")
        }
        com.dailysatori.service.reminder.ReminderScheduleOutbox(db).enqueue(id,checkNotNull(get(id)).version)
        recordEvent(id, "edited", at)
        true
    }

    fun recordEvent(id: String, eventType: String, at: Instant, metadata: Map<String, String> = emptyMap(), scheduledAt: Instant? = null) {
        require(eventType.length in 1..64)
        q.transaction {
            insertBoundedEvent(id, eventType, at, emptyMap(), scheduledAt)
        }
    }

    fun events(id: String): List<Reminder_event> = q.selectReminderEvents(id, MAX_EVENT_HISTORY.toLong()).executeAsList()

    private fun transition(id: String, expectedVersion: Long, at: Instant, next: (com.dailysatori.shared.db.Reminder_record) -> Lifecycle?): Boolean = q.transactionWithResult {
        val row = q.selectReminderById(id).executeAsOneOrNull() ?: return@transactionWithResult false
        if (row.version != expectedVersion) return@transactionWithResult false
        val lifecycle = next(row) ?: return@transactionWithResult false
        saveLifecycle(row, lifecycle, at)
    }

    private fun terminalTransition(id: String, target: ReminderStatus, at: Instant, eventType: String): Boolean {
        repeat(MAX_CAS_RETRIES) {
            val result = q.transactionWithResult {
                val row = q.selectReminderById(id).executeAsOneOrNull() ?: return@transactionWithResult TerminalResult.TERMINAL
                if (row.status == ReminderStatus.COMPLETED.name || row.status == ReminderStatus.EXPIRED.name && target != ReminderStatus.COMPLETED) return@transactionWithResult TerminalResult.TERMINAL
                val completedAt = if (target == ReminderStatus.COMPLETED) at.toEpochMilliseconds() else row.completed_at
                if (saveLifecycle(row, Lifecycle(target, row.state_date?.let(LocalDate::parse), row.dismissal_count.toInt(), row.last_notified_at, row.last_dismissed_at, completedAt, null, eventType), at)) TerminalResult.UPDATED else TerminalResult.RETRY
            }
            if (result != TerminalResult.RETRY) return result == TerminalResult.UPDATED
        }
        return false
    }

    private fun simpleTransition(id: String, target: ReminderStatus, at: Instant, eventType: String): Boolean = q.transactionWithResult {
        val row = q.selectReminderById(id).executeAsOneOrNull() ?: return@transactionWithResult false
        if (row.status in terminalStatuses || row.status == target.name || target == ReminderStatus.ACTIVE && !row.hasValidProfile()) return@transactionWithResult false
        saveLifecycle(row, Lifecycle(target, row.state_date?.let(LocalDate::parse), row.dismissal_count.toInt(), row.last_notified_at, row.last_dismissed_at, row.completed_at, if (target == ReminderStatus.PAUSED) null else row.next_occurrence_at, eventType), at)
    }

    private fun saveLifecycle(row: com.dailysatori.shared.db.Reminder_record, state: Lifecycle, at: Instant): Boolean {
        if (q.updateReminderLifecycleIfVersion(state.status.name, row.version + 1, state.stateDate?.toString(), state.dismissalCount.toLong(), state.lastNotifiedAt, state.lastDismissedAt, state.completedAt, state.nextOccurrenceAt, at.toEpochMilliseconds(), row.id, row.version).value != 1L) return false
        insertBoundedEvent(row.id, state.eventType, at, emptyMap(), null)
        return true
    }

    private fun insertBoundedEvent(id: String, eventType: String, at: Instant, metadata: Map<String, String>, scheduledAt: Instant?) {
        q.insertReminderEvent(id, eventType, scheduledAt?.toEpochMilliseconds(), at.toEpochMilliseconds(), metadata.toJson())
        q.deleteReminderEventsAfterLimit(id, id, MAX_EVENT_HISTORY.toLong())
    }

    private fun com.dailysatori.shared.db.Reminder_record.toReminder(): Reminder {
        val decodedProfile = runCatching { profile_json.toProfile() }
        // Older versions stored the expiry timestamp in completed_at, without any manual completion.
        val completedAt = completed_at?.takeUnless { status == ReminderStatus.EXPIRED.name && it == updated_at }
        return Reminder(
            id, content, LocalDate.parse(start_date), LocalDate.parse(end_date), LocalTime.parse(first_reminder_time),
            active_day_rule.decode(), decodedProfile.getOrElse { quarantinedProfile() },
            if (decodedProfile.isFailure) ReminderStatus.PAUSED else ReminderStatus.valueOf(status),
            TimeZone.of(time_zone_id), version,
            if (decodedProfile.isFailure) ReminderDataIssue.CORRUPT_PROFILE else null,
            recurrence_rule.decodeRecurrence(),
            deadline_at?.let(Instant::fromEpochMilliseconds),
            notes = notes,
            stateDate = state_date?.let(LocalDate::parse),
            completedAt = completedAt?.let(Instant::fromEpochMilliseconds),
        )
    }

    private fun com.dailysatori.shared.db.Reminder_record.hasValidProfile() = runCatching { profile_json.toProfile() }.isSuccess

    private data class Lifecycle(val status: ReminderStatus, val stateDate: LocalDate?, val dismissalCount: Int, val lastNotifiedAt: Long?, val lastDismissedAt: Long?, val completedAt: Long?, val nextOccurrenceAt: Long?, val eventType: String)

    companion object {
        const val MAX_EVENT_HISTORY = 50
        private const val MAX_CONTENT_LENGTH = 2_000
        private const val MAX_CAS_RETRIES = 3
        private val terminalStatuses = setOf(ReminderStatus.COMPLETED.name, ReminderStatus.EXPIRED.name)
        private val deliverableStatuses = setOf(ReminderStatus.ACTIVE.name, ReminderStatus.NOTIFIED.name, ReminderStatus.DISMISSED.name)
    }

    private enum class TerminalResult { UPDATED, TERMINAL, RETRY }
}

private fun ReminderActiveDayRule.encode(): String = when (this) {
    ReminderActiveDayRule.Daily -> "daily"
    ReminderActiveDayRule.Weekdays -> "weekdays"
    ReminderActiveDayRule.ConsecutiveDateRange -> "range"
    is ReminderActiveDayRule.SelectedWeekdays -> "selected:" + days.sortedBy { it.ordinal }.joinToString(",") { it.name }
}

private fun String.decode(): ReminderActiveDayRule = when {
    this == "daily" -> ReminderActiveDayRule.Daily
    this == "weekdays" -> ReminderActiveDayRule.Weekdays
    this == "range" -> ReminderActiveDayRule.ConsecutiveDateRange
    startsWith("selected:") -> ReminderActiveDayRule.SelectedWeekdays(removePrefix("selected:").split(',').filter { it.isNotBlank() }.map(DayOfWeek::valueOf).toSet())
    else -> error("Unknown reminder active-day rule")
}

private fun ReminderRecurrence.encode(): String = when (this) {
    ReminderRecurrence.Once -> "once"
    is ReminderRecurrence.Monthly -> "monthly:$dayOfMonth"
    is ReminderRecurrence.Yearly -> "yearly:$month:$dayOfMonth:${leapDayPolicy.name}"
}

private fun String.decodeRecurrence(): ReminderRecurrence = when {
    this == "once" -> ReminderRecurrence.Once
    startsWith("monthly:") -> ReminderRecurrence.Monthly(removePrefix("monthly:").toInt())
    startsWith("yearly:") -> split(':').let { parts ->
        require(parts.size == 4)
        ReminderRecurrence.Yearly(parts[1].toInt(), parts[2].toInt(), LeapDayPolicy.valueOf(parts[3]))
    }
    else -> error("Unknown reminder recurrence rule")
}

private fun ReminderActiveDayRule.isActiveOn(date: LocalDate): Boolean = when (this) {
    ReminderActiveDayRule.Daily, ReminderActiveDayRule.ConsecutiveDateRange -> true
    ReminderActiveDayRule.Weekdays -> date.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
    is ReminderActiveDayRule.SelectedWeekdays -> date.dayOfWeek in days
}

private fun ReminderActiveDayRule.isValid(): Boolean = this !is ReminderActiveDayRule.SelectedWeekdays || days.isNotEmpty()

private fun ReminderProfileSnapshot.toBoundedJson(): String {
    require(daytimeDismissalBackoffMinutes.size <= 8 && daytimeDismissalBackoffMinutes.all { it in 1..1_440 })
    require(eveningTimes.size <= 8 && workDays.size <= 7)
    val json = buildJsonObject {
        put("kind", kind.name); put("eveningStart", eveningStart.toString()); put("eveningInterval", eveningIntervalMinutes); put("dailyCutoff", dailyCutoff.toString()); put("sound", soundEnabled); put("vibration", vibrationEnabled); put("sleepStart", sleepStart.toString()); put("sleepEnd", sleepEnd.toString()); put("workStart", workStart.toString()); put("workEnd", workEnd.toString()); put("importance", importance.name); put("lockScreenVisibility", lockScreenVisibility.name)
        putJsonArray("backoff") { daytimeDismissalBackoffMinutes.forEach { add(JsonPrimitive(it)) } }
        putJsonArray("eveningTimes") { eveningTimes.sorted().forEach { add(JsonPrimitive(it.toString())) } }
        putJsonArray("workDays") { workDays.sortedBy { it.ordinal }.forEach { add(JsonPrimitive(it.name)) } }
    }
    return json.toString().also { require(it.length <= 4_096) }
}

private fun String.toProfile(): ReminderProfileSnapshot {
    require(length <= 4_096)
    val root = Json.parseToJsonElement(this).jsonObject
    fun string(name: String) = requireNotNull(root.getValue(name).jsonPrimitive.contentOrNull)
    fun strings(name: String): JsonArray = root.getValue(name).jsonArray
    fun boolean(name: String) = when (val value = string(name)) { "true" -> true; "false" -> false; else -> error("Invalid $name: $value") }
    return ReminderProfileSnapshot(ReminderProfileKind.valueOf(string("kind")), strings("backoff").map { requireNotNull(it.jsonPrimitive.contentOrNull).toInt() }, LocalTime.parse(string("eveningStart")), root["eveningInterval"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), strings("eveningTimes").map { LocalTime.parse(requireNotNull(it.jsonPrimitive.contentOrNull)) }.toSet(), LocalTime.parse(string("dailyCutoff")), boolean("sound"), boolean("vibration"), LocalTime.parse(string("sleepStart")), LocalTime.parse(string("sleepEnd")), strings("workDays").map { DayOfWeek.valueOf(requireNotNull(it.jsonPrimitive.contentOrNull)) }.toSet(), LocalTime.parse(string("workStart")), LocalTime.parse(string("workEnd")), root["importance"]?.jsonPrimitive?.contentOrNull?.let(ReminderImportance::valueOf) ?: ReminderImportance.HIGH, root["lockScreenVisibility"]?.jsonPrimitive?.contentOrNull?.let(ReminderLockScreenVisibility::valueOf) ?: ReminderLockScreenVisibility.PRIVATE).also {
        require(it.daytimeDismissalBackoffMinutes.size <= 8 && it.daytimeDismissalBackoffMinutes.all { minutes -> minutes in 1..1_440 })
        require(it.eveningTimes.size <= 8 && it.workDays.size <= 7)
        require(it.eveningIntervalMinutes == null || it.eveningIntervalMinutes in 1..1_440)
    }
}

private fun quarantinedProfile() = ReminderProfileSnapshot.gentle().copy(
    eveningTimes = emptySet(),
    eveningIntervalMinutes = null,
    soundEnabled = false,
    vibrationEnabled = false,
    lockScreenVisibility = ReminderLockScreenVisibility.SECRET,
)

private fun Map<String, String>.toJson(): String = buildJsonObject { forEach { (key, value) -> put(key, value) } }.toString()
