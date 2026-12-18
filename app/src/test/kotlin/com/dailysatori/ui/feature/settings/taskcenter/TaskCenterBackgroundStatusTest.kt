package com.dailysatori.ui.feature.settings.taskcenter

import kotlin.test.Test
import kotlin.test.assertEquals

class TaskCenterBackgroundStatusTest {
    private val now = 1_800_000_000_000L

    @Test fun nextCheckDistinguishesCheckingScheduledOverdueAndUnknown() {
        assertEquals(
            TaskCenterNextCheck.Checking,
            taskCenterNextCheck(listOf(TaskCenterWorkPlan("health-periodic", running = true)), now),
        )
        assertEquals(
            TaskCenterNextCheck.Scheduled(now + 30 * 60_000L),
            taskCenterNextCheck(listOf(TaskCenterWorkPlan("health-periodic", enqueued = true, nextScheduleAtMs = now + 30 * 60_000L)), now),
        )
        assertEquals(
            TaskCenterNextCheck.Overdue(now),
            taskCenterNextCheck(listOf(TaskCenterWorkPlan("health-periodic", enqueued = true, nextScheduleAtMs = now)), now),
        )
        val stale = now - 1
        assertEquals(
            TaskCenterNextCheck.Overdue(stale),
            taskCenterNextCheck(listOf(TaskCenterWorkPlan("health-periodic", enqueued = true, nextScheduleAtMs = stale)), now),
        )
        assertEquals(TaskCenterNextCheck.Unknown, taskCenterNextCheck(emptyList(), now))
        assertEquals(
            TaskCenterNextCheck.Unknown,
            taskCenterNextCheck(listOf(TaskCenterWorkPlan("health-periodic", enqueued = true, nextScheduleAtMs = Long.MAX_VALUE)), now),
        )
        assertEquals(
            TaskCenterNextCheck.Unknown,
            taskCenterNextCheck(listOf(TaskCenterWorkPlan("health-periodic")), now),
        )
    }

    @Test fun missingPlanAndBlockedConditionsNeverClaimHealthy() {
        val missing = taskCenterBackgroundModel(emptyList(), now, offline = false, restricted = false)
        assertEquals(TaskCenterNextCheck.Unknown, missing.nextCheck)
        assertEquals(null, missing.blocker)
        assertEquals(
            TaskCenterNextCheck.Scheduled(now + 60_000L),
            taskCenterBackgroundModel(
                listOf(TaskCenterWorkPlan("health-periodic", enqueued = true, nextScheduleAtMs = now + 60_000L)),
                now, offline = false, restricted = false,
            ).nextCheck,
        )
        assertEquals(
            TaskCenterBackgroundBlocker.SystemRestricted,
            taskCenterBackgroundModel(
                listOf(TaskCenterWorkPlan("health-periodic", enqueued = true, nextScheduleAtMs = now + 60_000L)),
                now, offline = true, restricted = true,
            ).blocker,
        )
        assertEquals(
            TaskCenterBackgroundBlocker.Offline,
            taskCenterBackgroundModel(emptyList(), now, offline = true, restricted = false).blocker,
        )
    }
}
