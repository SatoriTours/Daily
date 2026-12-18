package com.dailysatori.core.worker

import android.app.Activity
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.task.enqueueUnifiedNewsRefresh
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.service.unifiednews.NextUnifiedNewsWindow
import com.dailysatori.service.unifiednews.UnifiedNewsWindowKey
import com.dailysatori.service.unifiednews.nextUnifiedNewsWindow
import com.dailysatori.service.unifiednews.tickDueAtMs
import com.dailysatori.shared.db.Unified_news_summary
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Instant
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class UnifiedNewsSchedulerTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val workManager get() = WorkManager.getInstance(app)
    private val now = Instant.parse("2026-11-10T10:00:00Z")

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
    }

    @Test
    fun armingTheNextWindowKeepsTheRunningWindowWork() {
        val runningName = unifiedNewsWindowWorkName(
            NextUnifiedNewsWindow(UnifiedNewsWindowKey.W0800, Instant.parse("2026-11-10T00:00:00Z")),
        )
        workManager.enqueueUniqueWork(runningName, ExistingWorkPolicy.KEEP, buildUnifiedNewsNextWorkRequest(now))

        val nextName = unifiedNewsWindowWorkName(nextUnifiedNewsWindow(now))
        runBlocking { UnifiedNewsScheduler(app).scheduleNext(now) }

        assertNotEquals(runningName, nextName)
        assertTrue(unfinishedStates(runningName).isNotEmpty(), "the running window work must not be cancelled")
        assertNotEquals(listOf(WorkInfo.State.CANCELLED), states(runningName))
        assertEquals(1, unfinishedStates(nextName).size)

        runBlocking { UnifiedNewsScheduler(app).scheduleNext(now) }
        assertEquals(1, unfinishedStates(nextName).size, "arming the same window twice must not duplicate work")
    }

    @Test
    fun midnightScheduleAndStartupUseTheSameTickWithoutMovingTheContentEnd() = runBlocking {
        val savedZone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            val midnight = 1797436800000L
            val cachedWork = buildUnifiedNewsNextWorkRequest(Instant.fromEpochMilliseconds(midnight - 60_000))
            val startupAt = Instant.fromEpochMilliseconds(midnight + 53 * 60_000)
            val due = latestDueUnifiedNewsWindow(startupAt)
            val dueName = unifiedNewsCatchUpWorkName(due)
            val sentTicks = mutableMapOf<String, Long>()
            val scheduler = UnifiedNewsScheduler(app, enqueueOperation = { name, request ->
                sentTicks[name] = request.workSpec.input.getLong(UnifiedNewsWorker.KEY_TICK_DUE_AT, -1)
                workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
            })
            assertTrue(scheduler.ensureScheduled(startupAt))

            assertEquals(UnifiedNewsWindowKey.FINAL, due.key)
            assertEquals(1797436799999L, due.endMs)
            assertEquals(midnight, cachedWork.workSpec.input.getLong(UnifiedNewsWorker.KEY_TICK_DUE_AT, -1))
            assertEquals(midnight, sentTicks[dueName])
            assertTrue(unifiedNewsNeedsCatchUp(startupAt, summary(generatedAt = due.endMs)))
            assertFalse(unifiedNewsNeedsCatchUp(startupAt, summary(generatedAt = midnight)))
        } finally {
            java.util.TimeZone.setDefault(savedZone)
        }
    }

    @Test
    fun startupArmsNextWindowAndCatchesUpTheDueWindowOnce() {
        val dueName = unifiedNewsCatchUpWorkName(latestDueUnifiedNewsWindow(now))

        runBlocking { UnifiedNewsScheduler(app).ensureScheduled(now, latestSuccessful = { null }) }

        // The immediate catch-up work is eligible at once, so it may already have run here; the
        // assertion is that startup armed exactly one of it (dedupe of the delayed window work is
        // covered above).
        assertEquals(1, states(dueName).size)
        assertEquals(1, unfinishedStates(unifiedNewsWindowWorkName(nextUnifiedNewsWindow(now))).size)
    }

    @Test
    fun warmReturnsCheckTheLatestWindowWithoutRestartingItsActiveOrFailedChain() = runBlocking {
        val originalZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        try {
            AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
                verifyForegroundChecks(AsyncTaskRepository(DailySatoriDatabase(driver)))
            }
        } finally {
            java.util.TimeZone.setDefault(originalZone)
        }
    }

    private suspend fun verifyForegroundChecks(tasks: AsyncTaskRepository) = kotlinx.coroutines.coroutineScope {
        var now = Instant.parse("2026-12-18T00:30:00Z")
        val sent = mutableListOf<String>()
        val scheduler = UnifiedNewsScheduler(app, enqueueOperation = { name, request ->
            if (name.startsWith("unified-news-due-")) sent += name
            workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request)
        })
        val requests = UnifiedNewsForegroundRequests()
        app.registerActivityLifecycleCallbacks(requests)
        val screen = Robolectric.buildActivity(Activity::class.java).create().start().resume()
        val checked = Channel<Unit>(Channel.UNLIMITED)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            requests.collect {
                scheduler.ensureScheduled(now, tasks = tasks)
                checked.send(Unit)
            }
        }
        try {
            withTimeout(5_000) { checked.receive() }
            assertEquals(listOf("unified-news-due-0800-2026-12-18"), sent)
            assertTrue(checked.tryReceive().isFailure, "cold-start and first foreground must coalesce")

            suspend fun returnToForeground(at: String) {
                screen.pause().stop()
                now = Instant.parse(at)
                screen.restart().resume()
                withTimeout(5_000) { checked.receive() }
            }
            returnToForeground("2026-12-18T12:49:00Z")
            val evening = "unified-news-due-1800-2026-12-18"
            assertEquals(listOf("unified-news-due-0800-2026-12-18", evening), sent)
            val task = enqueueUnifiedNewsRefresh(tasks, true, false, "due",
                Instant.parse("2026-12-18T10:00:00Z").toEpochMilliseconds(), schedule = {})
            returnToForeground("2026-12-18T12:50:00Z")
            assertEquals(1, sent.count { it == evening }, "an active chain owns this window")
            check(tasks.claimForRun(task.taskId, "generation", Long.MAX_VALUE))
            tasks.finishFailure(task.taskId, "offline", "offline")
            returnToForeground("2026-12-18T12:51:00Z")
            assertEquals(1, sent.count { it == evening }, "returning to the foreground is not a retry policy")
            returnToForeground("2026-12-18T13:10:00Z")
            assertEquals("unified-news-due-2100-2026-12-18", sent.last())
            assertEquals(3, sent.size)
        } finally {
            job.cancel()
            screen.pause().stop().destroy()
            app.unregisterActivityLifecycleCallbacks(requests)
        }
    }

    @Test
    fun freshSuccessfulSummaryDoesNotArmACatchUpRun() {
        val due = latestDueUnifiedNewsWindow(now)

        runBlocking { UnifiedNewsScheduler(app).ensureScheduled(now, latestSuccessful = { summary(generatedAt = due.tickDueAtMs()) }) }

        assertTrue(unfinishedStates(unifiedNewsCatchUpWorkName(due)).isEmpty())
    }

    @Test
    fun legacySharedWindowNameIsDroppedSoItCannotFireTwice() {
        workManager.enqueueUniqueWork(
            LegacyUnifiedNewsWorkName, ExistingWorkPolicy.KEEP, buildUnifiedNewsNextWorkRequest(now),
        )

        runBlocking { UnifiedNewsScheduler(app).ensureScheduled(now, latestSuccessful = { null }) }

        assertEquals(listOf(WorkInfo.State.CANCELLED), states(LegacyUnifiedNewsWorkName))
    }

    @Test
    fun catchUpOnlyLooksAtTheMostRecentDueWindow() {
        val due = latestDueUnifiedNewsWindow(now)
        val tick = due.tickDueAtMs()

        assertTrue(unifiedNewsNeedsCatchUp(now, null))
        assertFalse(unifiedNewsNeedsCatchUp(now, summary(generatedAt = tick)))
        assertFalse(unifiedNewsNeedsCatchUp(now, summary(generatedAt = tick + 60_000L)))
        assertTrue(unifiedNewsNeedsCatchUp(now, summary(generatedAt = tick - 1L)))
        assertTrue(unifiedNewsNeedsCatchUp(now, summary(generatedAt = due.startMs - 24 * 60 * 60 * 1000L)))
    }

    private fun summary(generatedAt: Long) = Unified_news_summary(
        id = 1L,
        summary_date = "2026-11-10",
        window_key = UnifiedNewsWindowKey.DAILY.value,
        window_start_ms = 0L,
        window_end_ms = 0L,
        title = "旧汇总",
        content = "# 旧的中文汇总",
        status = "success",
        error_message = null,
        source_warnings = null,
        generated_at = generatedAt,
        created_at = generatedAt,
        updated_at = generatedAt,
    )

    private fun states(name: String): List<WorkInfo.State> =
        workManager.getWorkInfosForUniqueWork(name).get().map { it.state }

    private fun unfinishedStates(name: String): List<WorkInfo.State> =
        states(name).filter { !it.isFinished }
}
