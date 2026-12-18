package com.dailysatori.ui.feature.settings.taskcenter

import com.dailysatori.data.repository.ArticleAiActivity
import com.dailysatori.service.asynctask.AsyncTaskListItem
import com.dailysatori.service.asynctask.AsyncTaskType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskCenterArticleAiActivityTest {
    private val now = 1_000_000L
    private val strings = testStrings()

    private fun activity(
        retained: Int = 0,
        schedulable: Int = 0,
        runningId: Long? = null,
        retrying: Int = 0,
        nextAt: Long? = null,
        blocked: String = "",
        historyQueued: Int = 0,
        failed: Int = 0,
        latestAt: Long? = null,
    ) = ArticleAiActivity(
        runningArticleId = runningId,
        runningTitle = if (runningId != null) "文章" else null,
        retainedQueued = retained,
        schedulableQueued = schedulable,
        retrying = retrying,
        nextAtMs = nextAt,
        blocked = blocked,
        historyQueued = historyQueued,
        failedCount = failed,
        latestAtMs = latestAt,
    )

    private fun task(
        id: Long,
        status: String = "failed",
        type: String = "remote_news_fetch",
        updatedAt: Long = now,
    ) = AsyncTaskListItem(
        id = id,
        type = type,
        status = status,
        progressCurrent = 0,
        progressTotal = 0,
        progressMessage = "",
        checkpointJson = "",
        createdAt = updatedAt,
        startedAt = updatedAt,
        finishedAt = updatedAt,
        updatedAt = updatedAt,
        lastErrorMessage = "",
        attemptCount = 1,
    )

    @Test
    fun idleQueueLeavesTheListEvenWhenAPauseFlagLingers() {
        assertNull(articleQueueItem(null, emptySet(), emptySet(), null, now))
        assertNull(articleQueueItem(ArticleAiActivity(blocked = "configuration"), emptySet(), emptySet(), null, now))
        assertNull(articleQueueItem(activity(retained = 0), emptySet(), emptySet(), null, now))
    }

    @Test
    fun realWorkAppearsOnceAndObeysTypeStatusAndTimeFilters() {
        val queued = activity(retained = 3, schedulable = 3, latestAt = now - 10)
        assertNotNull(articleQueueItem(queued, emptySet(), emptySet(), null, now))
        assertNull(articleQueueItem(queued, setOf(AsyncTaskType.save_article.name), emptySet(), null, now))
        assertNull(articleQueueItem(queued, emptySet(), setOf("running"), null, now))
        assertNull(articleQueueItem(queued, emptySet(), emptySet(), now, now))

        val running = activity(retained = 2, schedulable = 2, runningId = 7L, latestAt = now)
        assertEquals(ArticleQueuePhase.Running, articleQueueItem(running, emptySet(), setOf("running"), null, now)?.phase)
        assertEquals(ArticleQueuePhase.Queued, articleQueueItem(queued, emptySet(), setOf("queued"), null, now)?.phase)
    }

    @Test
    fun pausedHistoryAndWaitingPhasesAreDistinctFromRunningAndExplicitRetry() {
        val paused = activity(retained = 9, blocked = "configuration")
        assertEquals(ArticleQueuePhase.Paused, articleQueuePhase(paused, now))
        assertNull(articleQueueItem(paused, emptySet(), setOf("running"), null, now))
        assertNull(articleQueueItem(paused, emptySet(), setOf("queued"), null, now))

        val historyPaused = activity(retained = 9, historyQueued = 9)
        assertEquals(ArticleQueuePhase.HistoryPaused, articleQueuePhase(historyPaused, now))
        assertNull(articleQueueItem(historyPaused, emptySet(), setOf("queued"), null, now))

        val mixed = activity(retained = 9, schedulable = 2, historyQueued = 7)
        assertEquals(ArticleQueuePhase.Queued, articleQueuePhase(mixed, now), "parked history must not pause runnable work")
        assertEquals(ArticleQueuePhase.Waiting, articleQueuePhase(activity(retained = 1, schedulable = 1, nextAt = now + 60_000), now))
        assertEquals(
            ArticleQueuePhase.Retrying,
            articleQueuePhase(activity(retained = 1, schedulable = 1, retrying = 1, nextAt = now + 60_000), now),
        )
        assertEquals(ArticleQueuePhase.Queued, articleQueuePhase(activity(retained = 1, schedulable = 1, nextAt = now - 1), now))
        assertEquals(
            ArticleQueuePhase.Queued,
            articleQueuePhase(activity(retained = 1, schedulable = 0, nextAt = null), now),
            "retained work without schedulable input keeps its item but has no executable round",
        )
    }

    @Test
    fun aSucceededWakeCannotHideAPerArticleFailure() {
        val failure = ArticleAiFailureUi(11, 21, "失败文章", "http_500", now - 5)
        val page = taskCenterPendingPage(
            attention = emptyList(),
            failures = listOf(failure),
            types = emptySet(),
            effectiveStatuses = setOf("failed"),
            updatedSince = null,
            limit = 50,
        )
        assertEquals(1, page.total)
        assertTrue(page.items.single() is TaskCenterPendingItem.ArticleFailure)
    }

    @Test
    fun pendingGroupsOnlyTheSameSourceAndErrorAndDropsSupersededRows() {
        fun failed(id: Long, source: Int, code: String = "timeout") =
            task(id, type = "remote_article_sync", updatedAt = now + id).copy(
                payloadJson = """{"sourceId":$source}""", lastErrorCode = code,
            )
        val page = taskCenterPendingPage(
            listOf(failed(1, 3), failed(2, 3), failed(3, 4), failed(4, 3, "superseded_window")),
            emptyList(), emptySet(), setOf("failed"), null, 20,
        )
        assertEquals(2, page.total)
        assertEquals(listOf(3L, 2L), page.items.map { (it as TaskCenterPendingItem.Task).item.id })
    }

    @Test
    fun pendingFiltersApplyBeforeThePageBoundary() {
        val failures = listOf(ArticleAiFailureUi(1, 10, "A", "http_500", now))
        val attention = listOf(task(2, updatedAt = now - 1), task(3, updatedAt = now - 2))

        val running = taskCenterPendingPage(attention, failures, emptySet(), setOf("running"), null, 50)
        assertEquals(0, running.total, "an empty status intersection renders nothing")
        assertTrue(running.items.isEmpty())

        val otherType = taskCenterPendingPage(attention, failures, setOf("save_article"), setOf("failed"), null, 50)
        assertEquals(0, otherType.total)

        val page = taskCenterPendingPage(attention, failures, emptySet(), setOf("failed"), null, 2)
        assertEquals(3, page.total)
        assertEquals(2, page.items.size)
        assertTrue(page.items.first() is TaskCenterPendingItem.ArticleFailure)
    }

    @Test
    fun recordedExecutionIncludesYieldedRoundButNotItsWait() {
        val log = """
            2026-12-18T00:00:00Z TASK started
            2026-12-18T00:00:02Z TASK yielded after productive work
            2026-12-18T00:04:00Z TASK started
            2026-12-18T00:04:03Z TASK succeeded
        """.trimIndent()
        val events = taskCenterLifecycleEvents(log, testStrings())
        assertEquals(TaskCenterLifecycleEventKind.Yielded, events[1].kind)
        assertFalse(events[1].abnormal)
        assertEquals(5_000L, taskCenterRecordedExecutionMs(taskCenterLifecycleRounds(events)))
    }

    @Test
    fun executionTimingDoesNotIncludeTheWaitBetweenRoundsOrInventAnOldStart() {
        fun round(start: Long, end: Long) = TaskCenterLifecycleRound(start, end, listOf(
            TaskCenterLifecycleEvent(start, "", TaskCenterLifecycleEventKind.Started),
            TaskCenterLifecycleEvent(end, "", TaskCenterLifecycleEventKind.Succeeded),
        ))
        val incomplete = TaskCenterLifecycleRound(1, 5, listOf(
            TaskCenterLifecycleEvent(1, "", TaskCenterLifecycleEventKind.Progress),
        ))
        assertEquals(null, taskCenterRecordedExecutionMs(listOf(incomplete)))
        assertEquals(500L, taskCenterRecordedExecutionMs(listOf(incomplete, round(100, 300), round(3_000, 3_300))))
    }

    @Test
    fun historyStatusFilterMapsToRealJobStatesAndPagesAfterMerging() {
        assertEquals(
            setOf("succeeded", "failed", "obsolete"),
            taskCenterArticleHistoryStates(setOf("succeeded", "failed", "cancelled")),
        )
        assertEquals(setOf("failed"), taskCenterArticleHistoryStates(setOf("failed")))
        assertEquals(emptySet(), taskCenterArticleHistoryStates(setOf(TASK_CENTER_NO_MATCH_STATUS)))

        val tasks = listOf(task(10, status = "succeeded", updatedAt = 300))
        val articles = listOf(
            com.dailysatori.data.repository.ArticleAiHistoryRecord(1, 100, "A", "failed", "http_500", 1, 400),
            com.dailysatori.data.repository.ArticleAiHistoryRecord(2, 101, "B", "succeeded", "", 1, 200),
        )
        val page = taskCenterHistoryPage(tasks, articles, 2)
        assertEquals(2, page.size)
        assertTrue(page.first() is TaskCenterHistoryItem.Article)
        assertEquals(400L, page.first().sortAt)
        assertTrue(page.drop(1).single() is TaskCenterHistoryItem.Task, "page boundary applies after merge")
    }

    @Test
    fun normalYieldIsSchedulingNotAUserFailure() {
        val yielded = taskCenterRowText(
            task(1, status = "retrying").copy(lastErrorCode = "", lastErrorMessage = ""),
            strings,
        )
        assertEquals("yielded-waiting", yielded.headline)
        assertEquals("", yielded.detail)

        val realRetry = taskCenterRowText(
            task(2, status = "retrying").copy(lastErrorCode = "timeout", lastErrorMessage = "请求超时"),
            strings,
        )
        assertEquals("retrying", realRetry.headline)
        assertEquals("请求超时", realRetry.detail)
    }
}
