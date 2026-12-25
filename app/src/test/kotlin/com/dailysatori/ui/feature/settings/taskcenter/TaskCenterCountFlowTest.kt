package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.articleai.ArticleAiInput
import com.dailysatori.service.articleai.ArticleAiMode
import com.dailysatori.service.articleai.ArticleAiOutput
import com.dailysatori.service.articleai.ArticleAiQueue
import com.dailysatori.service.articleai.ArticleAiRemote
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class TaskCenterCountFlowTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        runCatching { stopKoin() }
    }

    @Test
    fun wakeExcludedIdleIgnoredPausedNotRunningAndStateChangesStaySeparate() = runBlocking {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            val settings = SettingRepository(db)
            val queries = db.articleAiQueries
            val storeRoot = File.createTempFile("task-count-flow", "dir").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
            val queue = ArticleAiQueue(
                repo = ArticleAiRepository(db, settings),
                articles = ArticleRepository(db),
                tasks = repository,
                remote = object : ArticleAiRemote {
                    override fun config(): Ai_config? = null
                    override suspend fun request(config: Ai_config, mode: ArticleAiMode, input: ArticleAiInput): ArticleAiOutput =
                        error("unused")
                },
                schedule = {},
            )
            startKoin { modules(module { single { repository } }) }
            val viewModel = TaskCenterViewModel(
                repository = repository,
                logStore = AsyncTaskLogStore(storeRoot),
                scheduler = AsyncTaskScheduler(app),
                remoteSourceRepository = RemoteNewsSourceRepository(db),
                favoriteSourceRepository = ExternalFavoriteSourceRepository(db),
                articleAiQueue = queue,
            )

            // Idle queue with a lingering pause flag and a wake task still shows nothing.
            settings.upsert("article_ai_blocked", "configuration")
            repository.enqueueArticleAiWakeup()
            val idle = awaitState(viewModel) { it.activeTotal == 0L }
            assertEquals(TaskCountBreakdown(), idle.currentCountBreakdown)
            assertEquals(0, idle.currentItems.size, "wake tasks and idle paused queues are not rows")

            // A paused queue counts once as paused, never as executing or queued.
            queries.addArticleAiJob(101L, "hash-101", "", "BOTH", 1L, "zh-Hans", 2L)
            val jobId = queries.articleAiLastId().executeAsOne()
            val paused = awaitState(viewModel) { it.pausedTotal == 1L && it.activeTotal == 1L }
            assertEquals(TaskCountBreakdown(running = 0, queued = 0, paused = 1), paused.currentCountBreakdown)
            assertTrue(paused.currentItems.single() is TaskCenterCurrentItem.Queue)

            // Removing the pause makes the same single queue row queued.
            settings.delete("article_ai_blocked")
            val queued = awaitState(viewModel) { it.queuedTotal == 1L && it.pausedTotal == 0L }
            assertEquals(TaskCountBreakdown(running = 0, queued = 1, paused = 0), queued.currentCountBreakdown)

            // Starting the queue job moves the row to running.
            queries.beginArticleAiAttempt(jobId)
            val running = awaitState(viewModel) { it.runningTotal == 1L && it.queuedTotal == 0L }
            assertEquals(TaskCountBreakdown(running = 1, queued = 0, paused = 0), running.currentCountBreakdown)
            assertEquals(1L, running.activeTotal)

            // A real queued task joins the running queue; the old wake is still excluded.
            val taskId = repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "count-real-task")
            val mixed = awaitState(viewModel) {
                it.runningTotal == 1L && it.queuedTotal == 1L &&
                    it.currentItems.any { item -> item is TaskCenterCurrentItem.Task && item.item.id == taskId }
            }
            assertEquals(2L, mixed.activeTotal)
            assertTrue(mixed.currentItems.any { it is TaskCenterCurrentItem.Queue })
            assertTrue(mixed.currentItems.any { it is TaskCenterCurrentItem.Task && it.item.id == taskId })

            // Claiming the real task moves it from queued to running.
            repository.claimForRun(taskId, "owner", Long.MAX_VALUE)
            val bothRunning = awaitState(viewModel) { it.runningTotal == 2L && it.queuedTotal == 0L }
            assertEquals(2L, bothRunning.activeTotal)
            assertEquals(TaskCountBreakdown(running = 2, queued = 0, paused = 0), bothRunning.currentCountBreakdown)
        }
    }

    private suspend fun awaitState(
        viewModel: TaskCenterViewModel,
        ready: (TaskCenterState) -> Boolean,
    ): TaskCenterState = assertNotNull(
        withTimeoutOrNull(5_000) {
            viewModel.state.first { it.tasksLoaded && ready(it) }
        },
        "task center state did not settle: ${viewModel.state.value}",
    )
}
