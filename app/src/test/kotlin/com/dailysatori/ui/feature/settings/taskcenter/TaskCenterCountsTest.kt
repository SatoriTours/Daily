package com.dailysatori.ui.feature.settings.taskcenter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TaskCenterCountsTest {
    private fun summary(
        counts: TaskCountBreakdown,
        includePending: Boolean = false,
        separator: String = " · ",
        empty: String = "",
    ): String = taskCountSummary(
        counts = counts,
        format = { category, count ->
            when (category) {
                TaskCountCategory.Pending -> "待处理 $count"
                TaskCountCategory.Running -> "执行中 $count"
                TaskCountCategory.Queued -> "排队中 $count"
                TaskCountCategory.Paused -> "已暂停 $count"
            }
        },
        separator = separator,
        includePending = includePending,
        empty = empty,
    )

    @Test
    fun pausedAndHistoryPausedQueuesCountOnlyAsPaused() {
        listOf(ArticleQueuePhase.Paused, ArticleQueuePhase.HistoryPaused).forEach { phase ->
            val counts = taskCenterCurrentBreakdown(
                dbRunning = 0,
                dbCurrentTotal = 0,
                queuePhase = phase,
            )
            assertEquals(TaskCountBreakdown(running = 0, queued = 0, paused = 1), counts)
            assertEquals(1L, counts.currentTotal)
            assertEquals("已暂停 1", summary(counts))
        }
    }

    @Test
    fun queuedStatusesAndQueuePhasesCountAsQueued() {
        assertEquals(TaskCountCategory.Queued, taskCountCategoryForCurrentStatus("queued"))
        assertEquals(TaskCountCategory.Queued, taskCountCategoryForCurrentStatus("retrying"))
        assertEquals(TaskCountCategory.Running, taskCountCategoryForCurrentStatus("running"))
        assertNull(taskCountCategoryForCurrentStatus("succeeded"))

        listOf(ArticleQueuePhase.Retrying, ArticleQueuePhase.Waiting, ArticleQueuePhase.Queued).forEach { phase ->
            assertEquals(TaskCountCategory.Queued, taskCountCategoryForQueuePhase(phase))
        }
        assertEquals(TaskCountCategory.Running, taskCountCategoryForQueuePhase(ArticleQueuePhase.Running))
        assertEquals(TaskCountCategory.Paused, taskCountCategoryForQueuePhase(ArticleQueuePhase.Paused))
        assertEquals(TaskCountCategory.Paused, taskCountCategoryForQueuePhase(ArticleQueuePhase.HistoryPaused))
        assertNull(taskCountCategoryForQueuePhase(null))

        val queueOnly = taskCenterCurrentBreakdown(0, 0, ArticleQueuePhase.Queued)
        assertEquals(1L, queueOnly.queued, "the whole reading queue counts as one visible row")
        assertEquals(0L, queueOnly.running)
        assertEquals(0L, queueOnly.paused)
        assertEquals("排队中 1", summary(queueOnly))

        val mixedQueue = taskCenterCurrentBreakdown(0, 2, ArticleQueuePhase.Waiting)
        assertEquals(TaskCountBreakdown(running = 0, queued = 3, paused = 0), mixedQueue)
    }

    @Test
    fun runningTasksAndRunningQueueCountOnlyAsRunning() {
        val task = taskCenterCurrentBreakdown(1, 1, null)
        assertEquals(TaskCountBreakdown(running = 1, queued = 0, paused = 0), task)
        assertEquals("执行中 1", summary(task))

        val withQueue = taskCenterCurrentBreakdown(1, 1, ArticleQueuePhase.Running)
        assertEquals(TaskCountBreakdown(running = 2, queued = 0, paused = 0), withQueue)
        assertEquals("执行中 2", summary(withQueue))
    }

    @Test
    fun mixedCategoriesStayOrderedAndZeroIsExplicit() {
        val counts = taskCenterCurrentBreakdown(1, 3, ArticleQueuePhase.Paused)
            .copy(pending = 3)
        assertEquals(4L, counts.currentTotal)
        assertEquals(
            "待处理 3 / 执行中 1 / 排队中 2 / 已暂停 1",
            summary(counts, includePending = true, separator = " / "),
        )
        assertEquals(
            "执行中 1 · 排队中 2 · 已暂停 1",
            summary(counts, includePending = false, separator = " · "),
        )
        assertEquals(
            "当前无任务",
            summary(TaskCountBreakdown(), empty = "当前无任务"),
        )
    }

    @Test
    fun queueStateChangesMoveTheSingleRowBetweenGroups() {
        val paused = taskCenterCurrentBreakdown(0, 0, ArticleQueuePhase.Paused)
        assertEquals(1L, paused.paused)
        assertEquals(0L, paused.running)

        val running = taskCenterCurrentBreakdown(0, 0, ArticleQueuePhase.Running)
        assertEquals(1L, running.running)
        assertEquals(0L, running.paused)

        val queued = taskCenterCurrentBreakdown(0, 0, ArticleQueuePhase.Queued)
        assertEquals(1L, queued.queued)
        assertEquals(0L, running.queued)

        val idle = taskCenterCurrentBreakdown(0, 0, null)
        assertEquals(0L, idle.currentTotal)
        assertEquals("", summary(idle))
    }
}
