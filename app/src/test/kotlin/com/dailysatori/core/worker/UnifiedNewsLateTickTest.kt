package com.dailysatori.core.worker

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.task.enqueueUnifiedNewsRefresh
import com.dailysatori.core.task.unifiedNewsGenerateTaskPayloadJson
import com.dailysatori.core.task.unifiedNewsRefreshUniqueKey
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class UnifiedNewsLateTickTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var driver: AndroidSqliteDriver
    private lateinit var tasks: AsyncTaskRepository
    private val originalZone = java.util.TimeZone.getDefault()
    private val evening = Instant.parse("2026-12-18T12:49:00Z")
    private val morningTick = Instant.parse("2026-12-18T00:00:00Z").toEpochMilliseconds()
    private val eveningTick = Instant.parse("2026-12-18T10:00:00Z").toEpochMilliseconds()

    @Before
    fun setup() {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
        driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null)
        val db = DailySatoriDatabase(driver)
        tasks = AsyncTaskRepository(db)
        startKoin { modules(module {
            single { tasks }
            single { UnifiedNewsSummaryRepository(db) }
        }) }
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
    }

    @After
    fun teardown() {
        stopKoin()
        if (::driver.isInitialized) driver.close()
        java.util.TimeZone.setDefault(originalZone)
    }

    @Test
    fun aLateTickQueuesOnlyTheLatestDueChainAndArmsTheNextWindow() = runBlocking {
        assertEquals(ListenableWorker.Result.success(), worker(morningTick).doReadyWork())

        assertNotNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", eveningTick)))
        assertNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", morningTick)))
        assertNull(tasks.getLatestByUniqueKey("remote_article_sync:due:$morningTick:sync"))
        val next = WorkManager.getInstance(app).getWorkInfosForUniqueWork("unified-news-window-2100-2026-12-18").get()
        assertEquals(1, next.count { !it.state.isFinished })
    }

    @Test
    fun repeatedAutomaticWakeupsDoNotRebuildATerminalChain() = runBlocking {
        val tick = eveningTick
        val key = unifiedNewsRefreshUniqueKey("due", tick)
        worker(tick).doReadyWork()
        val first = assertNotNull(tasks.getLatestByUniqueKey(key))
        val sync = assertNotNull(tasks.predecessorIdOf(first.id))
        check(tasks.claimForRun(sync, "sync", Long.MAX_VALUE))
        tasks.finishFailure(sync, "offline", "offline")
        check(tasks.claimForRun(first.id, "generation", Long.MAX_VALUE))
        tasks.finishFailure(first.id, "no_material", "no material")

        repeat(3) { worker(tick).doReadyWork() }

        assertEquals(first.id, tasks.getLatestByUniqueKey(key)?.id)
        assertEquals("failed", tasks.getById(first.id)?.status)
    }

    @Test
    fun competingWindowsRetireOnlyTheOlderChainAndReuseTheCurrentOne() = runBlocking {
        val old = enqueueUnifiedNewsRefresh(tasks, true, false, "due", morningTick, schedule = {})
        val oldSync = assertNotNull(old.predecessorId)
        check(tasks.claimForRun(oldSync, "rss", Long.MAX_VALUE))
        check(tasks.claimForRun(old.taskId, "summary", Long.MAX_VALUE))
        val manual = enqueueUnifiedNewsRefresh(tasks, true, true, "manual", schedule = {})

        listOf(morningTick, eveningTick).map { tick ->
            async(Dispatchers.IO) { worker(tick).doReadyWork() }
        }.awaitAll().forEach { assertEquals(ListenableWorker.Result.success(), it) }

        assertFalse(tasks.hasRunningLease(old.taskId, "summary"))
        assertFalse(tasks.hasRunningLease(oldSync, "rss"))
        assertEquals("cancelled", tasks.getById(old.taskId)?.status)
        assertEquals("cancelled", tasks.getById(oldSync)?.status)
        assertEquals("queued", tasks.getById(manual.taskId)?.status)
        assertEquals(
            1, tasks.runnableTasks(Long.MAX_VALUE).count { it.unique_key == unifiedNewsRefreshUniqueKey("due", eveningTick) },
        )
    }

    @Test
    fun before0800TheLatestDueTickIsMidnightAndItsLegacyAliasIsReused() = runBlocking {
        val beforeMorning = Instant.parse("2026-12-17T23:47:00Z")
        val midnight = Instant.parse("2026-12-17T16:00:00Z").toEpochMilliseconds()
        val previousEvening = Instant.parse("2026-12-17T13:00:00Z").toEpochMilliseconds()

        worker(previousEvening, beforeMorning).doReadyWork()
        val initial = assertNotNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", midnight)))
        worker(midnight - 1, beforeMorning).doReadyWork()

        assertEquals(initial.id, tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", midnight))?.id)
        assertNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", midnight - 1)))
        assertNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", previousEvening)))
        val next = WorkManager.getInstance(app).getWorkInfosForUniqueWork("unified-news-window-0800-2026-12-18").get()
        assertEquals(1, next.count { !it.state.isFinished })
    }

    @Test
    fun anOldMidnightNoMaterialFailureCanCatchUpOnceAt0747() = runBlocking {
        val midnight = Instant.parse("2026-12-17T16:00:00Z").toEpochMilliseconds()
        val beforeMorning = Instant.parse("2026-12-17T23:47:00Z")
        val legacy = tasks.enqueue("remote_news_fetch", unifiedNewsGenerateTaskPayloadJson(true, false, "due", midnight - 1),
            unifiedNewsRefreshUniqueKey("due", midnight - 1))
        finishAt(legacy, midnight + 60_000L, "remote_news_fetch_failed",
            "远程来源未同步完成，当前时间窗口没有可用于生成的内容")
        val recoveryKey = "remote_news_fetch:due:$midnight:recovery"
        val workName = "unified-news-due-final-2026-12-17"
        val work = WorkManager.getInstance(app)
        val scheduler = UnifiedNewsScheduler(app)

        scheduler.ensureScheduled(Instant.fromEpochMilliseconds(midnight + 30 * 60_000), tasks = tasks)
        assertEquals(0, work.getWorkInfosForUniqueWork(workName).get().size, "cooldown starts at task completion")
        scheduler.ensureScheduled(beforeMorning, tasks = tasks)
        assertEquals(1, work.getWorkInfosForUniqueWork(workName).get().size)

        listOf(midnight - 1, midnight).map { tick ->
            async(Dispatchers.IO) { worker(tick, beforeMorning).doReadyWork() }
        }.awaitAll().forEach { assertEquals(ListenableWorker.Result.success(), it) }
        val recovery = assertNotNull(tasks.getLatestByUniqueKey(recoveryKey))
        val sync = assertNotNull(tasks.predecessorIdOf(recovery.id))
        assertEquals("remote_article_sync", tasks.getById(sync)?.type)
        assertEquals(1, tasks.runnableTasks(Long.MAX_VALUE).count { it.unique_key == recoveryKey })
        finishAt(recovery.id, beforeMorning.toEpochMilliseconds(), "remote_news_no_material", "no material")
        worker(midnight, Instant.parse("2026-12-17T23:59:00Z")).doReadyWork()
        assertEquals(recovery.id, tasks.getLatestByUniqueKey(recoveryKey)?.id)
    }

    @Test
    fun historicalEmptyResultSpendsOnlyOneCompensationEvenAfterAnotherCooldown() = runBlocking {
        val midnight = Instant.parse("2026-12-17T16:00:00Z").toEpochMilliseconds()
        worker(midnight, Instant.fromEpochMilliseconds(midnight)).doReadyWork()
        val initial = assertNotNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", midnight)))
        check(tasks.claimForRun(initial.id, "summary", Long.MAX_VALUE))
        tasks.updateProgress(initial.id, 2, 2, "当前时间窗口暂无足够可靠的新闻内容可总结", """{"stage":"completed"}""")
        tasks.finishSuccess(initial.id, "")
        setFinishedAt(initial.id, midnight + 60_000L)
        val retryAt = midnight + 31 * 60_000L
        worker(midnight, Instant.fromEpochMilliseconds(retryAt)).doReadyWork()
        val key = "remote_news_fetch:due:$midnight:recovery"
        val recovery = assertNotNull(tasks.getLatestByUniqueKey(key))
        finishAt(recovery.id, retryAt + 60_000L, "remote_news_no_material", "no material")

        worker(midnight - 1, Instant.parse("2026-12-17T23:47:00Z")).doReadyWork()

        assertEquals(recovery.id, tasks.getLatestByUniqueKey(key)?.id)
        assertEquals("failed", tasks.getById(recovery.id)?.status)
    }

    @Test
    fun anAiFailureAndAUserCancellationAreNotEligibleForCompensation() = runBlocking {
        val noon = Instant.parse("2026-12-18T05:30:00Z")
        worker(noon.toEpochMilliseconds(), noon).doReadyWork()
        val failed = assertNotNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", noon.toEpochMilliseconds())))
        finishAt(failed.id, noon.toEpochMilliseconds(), "remote_news_fetch_failed", "AI 生成超时，请稍后重试")
        worker(noon.toEpochMilliseconds(), Instant.parse("2026-12-18T07:00:00Z")).doReadyWork()
        assertNull(tasks.getLatestByUniqueKey("remote_news_fetch:due:${noon.toEpochMilliseconds()}:recovery"))

        worker(eveningTick).doReadyWork()
        val cancelled = assertNotNull(tasks.getLatestByUniqueKey(unifiedNewsRefreshUniqueKey("due", eveningTick)))
        tasks.cancel(cancelled.id)
        setFinishedAt(cancelled.id, eveningTick)
        worker(eveningTick).doReadyWork()
        assertNull(tasks.getLatestByUniqueKey("remote_news_fetch:due:$eveningTick:recovery"))
    }

    private fun finishAt(id: Long, atMs: Long, code: String, message: String) {
        check(tasks.claimForRun(id, "summary", Long.MAX_VALUE))
        tasks.finishFailure(id, code, message)
        setFinishedAt(id, atMs)
    }

    private fun setFinishedAt(id: Long, atMs: Long) {
        driver.execute(null, "UPDATE async_task SET finished_at = ? WHERE id = ?", 2) {
            bindLong(0, atMs)
            bindLong(1, id)
        }
    }

    private fun worker(tick: Long, now: Instant = evening) = TestListenableWorkerBuilder<UnifiedNewsWorker>(
        context = app,
        inputData = workDataOf(UnifiedNewsWorker.KEY_MODE to UnifiedNewsWorker.MODE_DUE, UnifiedNewsWorker.KEY_TICK_DUE_AT to tick),
    ).setWorkerFactory(object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
            UnifiedNewsWorker(appContext, workerParameters) { now }
    }).build()
}
