package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskCancellationSnapshot
import com.dailysatori.data.repository.AsyncTaskCancellationTarget
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The UI confirmation must go through the scheduler's snapshot stop path, never write cancellation itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class TaskCenterArticleAiCancelPathTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        WorkManager.getInstance(app)
    }

    @Test
    fun confirmationCallsTheSchedulerSnapshotPathAndDoesNotWriteCancellationTwice() = runBlocking {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            val wake = repository.enqueueArticleAiWakeup()
            val other = repository.enqueue("save_article", "{}")
            val calls = mutableListOf<AsyncTaskCancellationSnapshot>()
            val model = viewModel(db, repository) { snapshot ->
                calls += snapshot
                listOf(AsyncTaskCancellationTarget(wake, "article_ai", "queued"))
            }

            model.requestArticleAiCancel()
            val confirm = withTimeout(5_000) {
                model.articleAiCancel.first { it is TaskCenterArticleAiCancelState.Confirm }
            } as TaskCenterArticleAiCancelState.Confirm
            assertEquals(listOf(wake), confirm.snapshot.tasks.map { it.id })

            model.confirmArticleAiCancel()
            withTimeout(5_000) { model.articleAiCancel.first { it == TaskCenterArticleAiCancelState.Idle } }

            assertEquals(1, calls.size, "exactly one scheduler stop call")
            assertEquals(listOf(wake), calls.single().tasks.map { it.id })
            assertEquals("queued", repository.getById(wake)?.status, "the view model never writes cancellation itself")
            assertEquals("queued", repository.getById(other)?.status)
        }
    }

    @Test
    fun theRealSchedulerSnapshotCancelReturnsTargetsAndLeavesOtherTasks() = runBlocking {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            val wake = repository.enqueueArticleAiWakeup()
            val other = repository.enqueue("save_article", "{}")
            val snapshot = repository.articleAiCancellationSnapshot()

            org.koin.core.context.startKoin {
                modules(org.koin.dsl.module { single { repository } })
            }
            val cancelled = try {
                AsyncTaskScheduler(app).cancelSnapshot(snapshot)
            } finally {
                org.koin.core.context.stopKoin()
            }

            assertEquals(listOf(wake), cancelled.map { it.id })
            assertEquals("cancelled", repository.getById(wake)?.status)
            assertEquals("queued", repository.getById(other)?.status)
        }
    }

    @Test
    fun aSchedulerNoopIsReportedAsNothingCancelled() = runBlocking {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            repository.enqueueArticleAiWakeup()
            val other = repository.enqueue("save_article", "{}")
            var calls = 0
            val model = viewModel(db, repository) {
                calls++
                emptyList()
            }

            model.requestArticleAiCancel()
            withTimeout(5_000) { model.articleAiCancel.first { it is TaskCenterArticleAiCancelState.Confirm } }
            model.confirmArticleAiCancel()
            withTimeout(5_000) { model.articleAiCancel.first { it == TaskCenterArticleAiCancelState.Noop } }

            assertEquals(1, calls)
            assertEquals("queued", repository.getById(other)?.status)
        }
    }

    private fun viewModel(
        db: DailySatoriDatabase,
        repository: AsyncTaskRepository,
        cancelSnapshot: (AsyncTaskCancellationSnapshot) -> List<AsyncTaskCancellationTarget>,
    ): TaskCenterViewModel {
        val storeRoot = File.createTempFile("task-centre-ai-cancel", "dir").also {
            it.delete(); it.mkdirs(); it.deleteOnExit()
        }
        return TaskCenterViewModel(
            repository = repository,
            logStore = AsyncTaskLogStore(storeRoot),
            scheduler = AsyncTaskScheduler(app),
            remoteSourceRepository = RemoteNewsSourceRepository(db),
            favoriteSourceRepository = ExternalFavoriteSourceRepository(db),
            cancelSnapshot = cancelSnapshot,
        )
    }
}
