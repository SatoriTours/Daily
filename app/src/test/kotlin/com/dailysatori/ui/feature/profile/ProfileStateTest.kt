package com.dailysatori.ui.feature.profile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import com.dailysatori.service.asynctask.AsyncTaskOverview
import com.dailysatori.service.reminder.Reminder
import com.dailysatori.service.reminder.ReminderActiveDayRule
import com.dailysatori.service.reminder.ReminderProfileSnapshot
import com.dailysatori.service.reminder.ReminderStatus
import com.dailysatori.service.reminder.ReminderDataIssue
import com.dailysatori.service.reminder.ReminderRecurrence
import kotlinx.datetime.DayOfWeek

class ProfileStateTest {
    @Test
    fun profileContainsOnlyRealDestinations() {
        val state = ProfileUiState()

        assertEquals(
            listOf("favorites", "external_favorites", "remote_news", "tasks", "settings", "privacy"),
            state.destinations.map { it.id },
        )
        assertFalse(state.destinations.any { it.id in setOf("read_later", "history") })
    }

    @Test
    fun remoteNewsProjectionExposesCountsAndConfiguredSubtitle() {
        val state = ProfileUiState(
            remoteNewsArticleCount = 12,
            enabledRemoteNewsSourceCount = 3,
        )

        assertEquals(12, state.remoteNewsArticleCount)
        assertEquals(3, state.enabledRemoteNewsSourceCount)
        assertEquals("已同步 12 篇 · 3 个来源", remoteNewsProfileSubtitle(12, 3))
        assertEquals("尚未配置来源", remoteNewsProfileSubtitle(12, 0))
    }

    @Test
    fun taskProjectionExposesProgressAndFailureForTheProfile() {
        val summary = profileTaskSummary(AsyncTaskOverview(1, 1, 2, 5), dbRunningCount = 1)

        assertEquals(1, summary.runningCount)
        assertEquals(0, summary.queuedCount)
        assertEquals(0, summary.pausedCount)
        assertEquals(1, summary.pendingCount)
        assertEquals("2/5", summary.progressLabel)
        assertTrue(summary.canOpenFailedTasks)
    }

    @Test
    fun emptyOverviewHidesFailureActionAndProgress() {
        val summary = profileTaskSummary(AsyncTaskOverview(0, 0, 0, 0), dbRunningCount = 0)
        assertEquals(null, summary.progressLabel)

        assertEquals(0, summary.pendingCount)
        assertEquals(0, summary.runningCount)
        assertEquals(0, summary.queuedCount)
        assertEquals(0, summary.pausedCount)
        assertFalse(summary.canOpenFailedTasks)
    }

    @Test
    fun taskProjectionUsesTheSamePendingTotalAndQueueRowAsTaskCenter() {
        val summary = profileTaskSummary(
            AsyncTaskOverview(4, 9, 1, 4),
            dbRunningCount = 1,
            pendingTotal = 2,
            queuePhase = com.dailysatori.ui.feature.settings.taskcenter.ArticleQueuePhase.Paused,
        )

        assertEquals(1, summary.runningCount)
        assertEquals(3, summary.queuedCount)
        assertEquals(1, summary.pausedCount)
        assertEquals(2, summary.pendingCount)
        assertEquals("1/4", summary.progressLabel)
        assertTrue(summary.canOpenFailedTasks)
    }

    @Test
    fun pausedQueueIsNeverReportedAsRunningAndRealRunningIsSeparate() {
        val pausedOnly = profileTaskSummary(
            AsyncTaskOverview(0, 0, 0, 0),
            dbRunningCount = 0,
            queuePhase = com.dailysatori.ui.feature.settings.taskcenter.ArticleQueuePhase.Paused,
        )
        assertEquals(0, pausedOnly.runningCount)
        assertEquals(0, pausedOnly.queuedCount)
        assertEquals(1, pausedOnly.pausedCount)

        val queuedOnly = profileTaskSummary(
            AsyncTaskOverview(1, 0, 0, 0),
            dbRunningCount = 0,
            queuePhase = com.dailysatori.ui.feature.settings.taskcenter.ArticleQueuePhase.Queued,
        )
        assertEquals(0, queuedOnly.runningCount)
        assertEquals(2, queuedOnly.queuedCount)
        assertEquals(0, queuedOnly.pausedCount)

        val running = profileTaskSummary(
            AsyncTaskOverview(1, 0, 0, 0),
            dbRunningCount = 1,
            queuePhase = com.dailysatori.ui.feature.settings.taskcenter.ArticleQueuePhase.Running,
        )
        assertEquals(2, running.runningCount)
        assertEquals(0, running.queuedCount)
        assertEquals(0, running.pausedCount)
    }

    @Test
    fun reminderSummaryRecalculatesForTheProvidedDay() {
        val reminder = profileReminder(date = LocalDate(2026, 9, 2), content = "续费", hour = 8)

        assertEquals("续费", profileReminderSummary(listOf(reminder), LocalDate(2026, 9, 2)).nextContent)
        assertEquals("续费", profileReminderSummary(listOf(reminder), LocalDate(2026, 9, 3)).nextContent)
        assertEquals(null, profileReminderSummary(listOf(reminder.copy(status = ReminderStatus.COMPLETED)), LocalDate(2026, 9, 3)).nextContent)
    }

    @Test
    fun nextReminderUsesTheSameTodayOccurrenceRulesAsTheBadge() {
        val weekday = profileReminder(LocalDate(2026, 9, 5), "weekday", 8, ReminderActiveDayRule.Weekdays)
        val selected = profileReminder(LocalDate(2026, 9, 5), "selected", 9, ReminderActiveDayRule.SelectedWeekdays(setOf(DayOfWeek.SATURDAY)))
        val corrupt = profileReminder(LocalDate(2026, 9, 5), "corrupt", 7, dataIssue = ReminderDataIssue.CORRUPT_PROFILE)
        val monthly = profileReminder(LocalDate(2026, 9, 5), "monthly", 10, recurrence = ReminderRecurrence.Monthly(6))

        assertEquals("selected", profileReminderSummary(listOf(weekday, selected, corrupt, monthly), LocalDate(2026, 9, 5)).nextContent)
    }
}

private fun profileReminder(date: LocalDate, content: String, hour: Int, rule: ReminderActiveDayRule = ReminderActiveDayRule.Daily, dataIssue: ReminderDataIssue? = null, recurrence: ReminderRecurrence = ReminderRecurrence.Once) = Reminder(
    id = content, content = content, startDate = date, endDate = date, firstReminderTime = LocalTime(hour, 0),
    activeDayRule = rule, profile = ReminderProfileSnapshot.strong(), status = ReminderStatus.ACTIVE,
    timeZone = TimeZone.UTC, version = 1, dataIssue = dataIssue, recurrence = recurrence,
)
