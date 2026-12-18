package com.dailysatori.core.worker

import android.app.Application
import android.content.Context
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.weekly.WeeklySummaryService
import com.dailysatori.service.weekly.latestDueWeeklySummaryRange
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AsyncTaskHealthSchedulerTest {
    @Test fun aForegroundFreshnessSignalIsNotSwallowedByPendingBackgroundWork() {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val scheduler = AsyncTaskHealthScheduler(app)
        scheduler.request(false).result.get(5, TimeUnit.SECONDS)
        scheduler.request(true).result.get(5, TimeUnit.SECONDS)
        scheduler.request(true).result.get(5, TimeUnit.SECONDS)
        val manager = WorkManager.getInstance(app)
        val foreground = manager.getWorkInfosForUniqueWork("content-freshness-foreground").get(5, TimeUnit.SECONDS)
        assertEquals(1, foreground.count { !it.state.isFinished })
    }

    @Test fun anOverdueFavoriteWithAnArmedFuturePlanGetsOneLatestTask() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val tasks = AsyncTaskRepository(db)
            val id = sources.save(provider = "github", displayName = "fixture", accountId = "fixture",
                accountName = "fixture", authJson = "{}", syncIntervalMinutes = 60)
            driver.execute(null, "UPDATE external_favorite_source SET created_at=1 WHERE id=?", 1) { bindLong(0, id) }
            val scheduler = ExternalFavoriteSyncScheduler(app, tasks, sourceRepo = sources)
            scheduler.recoverMissedLatest()
            assertEquals(0, tasks.runnableTasks(Long.MAX_VALUE).size, "a missing or disabled plan is not enabled automatically")
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(externalFavoriteSyncWorkName(id, "periodic"),
                ExistingPeriodicWorkPolicy.KEEP, buildExternalFavoritePeriodicSyncWorkRequest(id, 60))
                .result.get(5, TimeUnit.SECONDS)
            repeat(2) { scheduler.recoverMissedLatest() }
            val task = tasks.runnableTasks(Long.MAX_VALUE).single()
            assertEquals("external_favorite_auto_sync:$id:recent", task.unique_key)
            tasks.cancel(task.id)
            scheduler.recoverMissedLatest()
            assertEquals(emptyList(), tasks.runnableTasks(Long.MAX_VALUE), "a canceled window is not recreated")
        }
    }

    @Test fun aLateFavoritePlanReusesTheCompensationWithoutMovingItsRetryOrSyncingTwice() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val tasks = AsyncTaskRepository(db)
            val id = sources.save(provider = "github", displayName = "fixture", accountId = "fixture",
                accountName = "fixture", authJson = "{}", syncIntervalMinutes = 60)
            driver.execute(null, "UPDATE external_favorite_source SET created_at=1 WHERE id=?", 1) { bindLong(0, id) }
            val scheduler = ExternalFavoriteSyncScheduler(app, tasks, sourceRepo = sources)
            val work = WorkManager.getInstance(app)
            val periodic = PeriodicWorkRequestBuilder<ExternalFavoriteSyncWorker>(60, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setNextScheduleTimeOverride(System.currentTimeMillis() - 16 * 60_000L)
                .build()
            work.enqueueUniquePeriodicWork(externalFavoriteSyncWorkName(id, "periodic"), ExistingPeriodicWorkPolicy.KEEP,
                periodic).result.get(5, TimeUnit.SECONDS)
            repeat(2) { scheduler.recoverMissedLatest() }
            val task = tasks.runnableTasks(Long.MAX_VALUE).single()
            check(tasks.claimForRun(task.id, "fixture", Long.MAX_VALUE))
            tasks.markRetry(task.id, "rate_limited", "retry-after", Long.MAX_VALUE)
            scheduler.deliverLegacyWork(periodic.id, id, "sync", automatic = true)
            assertEquals(Long.MAX_VALUE, tasks.getById(task.id)?.run_after_ms)

            // Advance past the persisted deadline without changing the host clock.
            driver.execute(null, "UPDATE async_task SET run_after_ms=0 WHERE id=?", 1) { bindLong(0, task.id) }
            check(tasks.claimForRun(task.id, "fixture", Long.MAX_VALUE))
            sources.markSyncSucceeded(id, itemsSeen = 1, pagesSeen = 1)
            tasks.finishSuccess(task.id, "{}")
            scheduler.deliverLegacyWork(periodic.id, id, "sync", automatic = true)
            assertEquals(emptyList(), tasks.runnableTasks(Long.MAX_VALUE))
        }
    }

    @Test fun aLateWeeklyPlanEnqueuesOneCatchUpAndTheOriginalRunDoesNotSendAgain() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val work = WorkManager.getInstance(app)
        val week = latestDueWeeklySummaryRange()
        val catchUp = "weekly-summary-missed-${week.first}"
        val request = PeriodicWorkRequestBuilder<WeeklySummaryWorker>(7, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setNextScheduleTimeOverride(System.currentTimeMillis() - 16 * 60_000L)
            .build()
        work.enqueueUniquePeriodicWork("weekly-summary", ExistingPeriodicWorkPolicy.KEEP, request)
            .result.get(5, TimeUnit.SECONDS)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            val repo = WeeklySummaryRepository(db)
            var sends = 0
            HttpClient(MockEngine {
                sends++
                respond("""{"choices":[{"message":{"role":"assistant","content":"synthetic summary"}}]}""")
            }).use { client ->
                val service = WeeklySummaryService(AiService(client), ArticleRepository(db), DiaryRepository(db, driver),
                    BookViewpointRepository(db), repo, AiConfigService(configs))
                val scheduler = WeeklySummaryScheduler(app)
                scheduler.recoverMissed(service)
                assertTrue(work.getWorkInfosForUniqueWork(catchUp).get(5, TimeUnit.SECONDS).isEmpty())
                configs.insert("deepseek", "https://ai.test/v1", "fixture", "fixture", isDefault = 1)
                db.dailySatoriQueries.insertDiary("离线测试日记", null, week.first, week.first)
                repeat(2) { scheduler.recoverMissed(service) }
                assertEquals(1, work.getWorkInfosForUniqueWork(catchUp).get(5, TimeUnit.SECONDS).size)
                repeat(2) { assertTrue(service.checkAndGenerate(week)) } // Catch-up, then the delayed periodic run.
                assertEquals(1, sends)
                assertEquals("completed", repo.getByWeekRange(week.first, week.second)?.status)
            }
        }
    }

    @Test fun aLateBackupPlanEnqueuesOneConstrainedCatchUpOnlyWhenDue() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val work = WorkManager.getInstance(app)
        val request = PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build())
            .setNextScheduleTimeOverride(System.currentTimeMillis() - 16 * 60_000L)
            .build()
        work.enqueueUniquePeriodicWork("daily-backup", ExistingPeriodicWorkPolicy.KEEP, request)
            .result.get(5, TimeUnit.SECONDS)
        val scheduler = BackupScheduler(app)
        val expectedName = "daily-backup-missed-${System.currentTimeMillis() / TimeUnit.HOURS.toMillis(24)}"
        scheduler.recoverMissed { false }
        assertTrue(work.getWorkInfosForUniqueWork(expectedName).get(5, TimeUnit.SECONDS).isEmpty())
        repeat(2) { scheduler.recoverMissed { true } }
        val catchUp = work.getWorkInfosForUniqueWork(expectedName).get(5, TimeUnit.SECONDS).single()
        assertTrue(catchUp.constraints.requiresBatteryNotLow())
        assertTrue(catchUp.constraints.requiresStorageNotLow())
    }

    @Test fun aLongOverdueEnqueuedPlanIsNotMistakenForDelivery() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val release = CompletableDeferred<Unit>()
        val factory = object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) =
                object : CoroutineWorker(appContext, workerParameters) {
                    override suspend fun doWork(): Result {
                        release.await()
                        return Result.retry()
                    }
                }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setWorkerFactory(factory).build())
        val work = WorkManager.getInstance(app)
        val name = "fixture-periodic"
        work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, buildExternalFavoritePeriodicSyncWorkRequest(1, 60))
            .result.get(5, TimeUnit.SECONDS)
        val plan = work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).single()
        val deadline = plan.nextScheduleTimeMillis
        val late = deadline + 16 * 60_000L
        assertFalse(work.canRecoverMissedPlan(name, deadline + 14 * 60_000L))
        assertTrue(work.canRecoverMissedPlan(name, late))

        // Deliver the same WorkSpec through WorkManager, using a worker with no side effects.
        try {
            val driver = checkNotNull(WorkManagerTestInitHelper.getTestDriver(app))
            driver.setInitialDelayMet(plan.id)
            driver.setAllConstraintsMet(plan.id)
            val states = work.getWorkInfosForUniqueWorkFlow(name)
            withTimeout(5_000) { states.first { it.single().state == WorkInfo.State.RUNNING } }
            assertFalse(work.canRecoverMissedPlan(name, late))
            release.complete(Unit)
            val retry = withTimeout(5_000) {
                states.first { it.single().state == WorkInfo.State.ENQUEUED && it.single().runAttemptCount > 0 }.single()
            }
            assertFalse(work.canRecoverMissedPlan(name, retry.nextScheduleTimeMillis + 16 * 60_000L))
        } finally {
            release.complete(Unit)
            work.cancelUniqueWork(name).result.get(5, TimeUnit.SECONDS)
        }
        assertFalse(work.canRecoverMissedPlan(name, late))
    }

    @Test fun repeatedActivityAndNetworkSignalsShareOneUnfinishedMaintenanceRequest() {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val scheduler = AsyncTaskHealthScheduler(app)
        listOf(true, false, null, true).forEach {
            scheduler.request(it).result.get(5, TimeUnit.SECONDS)
        }
        val works = WorkManager.getInstance(app)
            .getWorkInfosForUniqueWork(AsyncTaskHealthScheduler.HEALTH_CHECK_WORK).get(5, TimeUnit.SECONDS)
        assertEquals(1, works.count { !it.state.isFinished })
    }
}
