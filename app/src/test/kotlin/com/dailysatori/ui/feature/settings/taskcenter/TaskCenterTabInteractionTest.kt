package com.dailysatori.ui.feature.settings.taskcenter

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.articleai.ArticleAiInput
import com.dailysatori.service.articleai.ArticleAiMode
import com.dailysatori.service.articleai.ArticleAiOutput
import com.dailysatori.service.articleai.ArticleAiQueue
import com.dailysatori.service.articleai.ArticleAiRemote
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.ui.theme.DailySatoriTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.koin.androidx.viewmodel.dsl.viewModel as koinViewModelDef
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class TaskCenterTabInteractionTest {
    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
    }

    @After
    fun tearDown() {
        runCatching { stopKoin() }
    }

    @Test
    fun tabTouchSwitchesEmptyPanelsAndReturnsToCurrent() {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            val settings = SettingRepository(db)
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
            val storeRoot = File.createTempFile("task-centre-tabs", "dir").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
            val viewModel = TaskCenterViewModel(
                repository = repository,
                logStore = AsyncTaskLogStore(storeRoot),
                scheduler = AsyncTaskScheduler(app),
                remoteSourceRepository = RemoteNewsSourceRepository(db),
                favoriteSourceRepository = ExternalFavoriteSourceRepository(db),
                articleAiQueue = queue,
            )
            val i18n = I18nService(settings)
            startKoin {
                modules(module {
                    single { i18n }
                    koinViewModelDef { viewModel }
                })
            }
            compose.setContent {
                DailySatoriTheme(darkTheme = false) {
                    TaskCenterScreen(onBack = {})
                }
            }
            awaitUi { viewModel.state.value.tasksLoaded }
            compose.onNodeWithText("当前任务").assertIsDisplayed()

            compose.onNodeWithText("待处理", substring = true).performClick()
            awaitUi { viewModel.state.value.tab == TaskCenterTab.Pending && viewModel.state.value.tasksLoaded }
            compose.onNodeWithText("需要处理").assertIsDisplayed()

            compose.onNodeWithText("历史", substring = true).performClick()
            awaitUi { viewModel.state.value.tab == TaskCenterTab.History && viewModel.state.value.tasksLoaded }
            compose.onNodeWithText("已结束").assertIsDisplayed()

            compose.onNodeWithText("当前", substring = true).performClick()
            awaitUi { viewModel.state.value.tab == TaskCenterTab.Current && viewModel.state.value.tasksLoaded }
            compose.onNodeWithText("当前任务").assertIsDisplayed()
            assertEquals(TaskCenterTab.Current, viewModel.state.value.tab)
        }
    }

    @Test
    fun headlineShowsItsOwnSyncAndRecentTasksStayOutOfActiveCounts() {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val sync = tasks.enqueue("remote_article_sync", "{}")
            val news = tasks.enqueue("remote_news_fetch", "{}")
            tasks.linkSequentialTasks(listOf(sync, news))
            check(tasks.claimForRun(sync, "test", Long.MAX_VALUE))
            tasks.finishSuccess(sync, """{"successfulSources":2,"inserted":7}""")
            check(tasks.claimForRun(news, "test", Long.MAX_VALUE))
            tasks.finishSuccess(news, "")
            val settings = SettingRepository(db)
            settings.upsert("headline_task:$news", "8:123")
            val store = AsyncTaskLogStore(java.io.File(app.cacheDir, "test-briefing"))
            val model = TaskCenterViewModel(tasks, store,
                AsyncTaskScheduler(app), RemoteNewsSourceRepository(db), ExternalFavoriteSourceRepository(db))
            startKoin { modules(module {
                single { I18nService(settings) }
                single { com.dailysatori.core.diagnostics.TaskDiagnosticsExportService(tasks, store) }
                koinViewModelDef { model }
            }) }
            compose.setContent { DailySatoriTheme(darkTheme = false) { TaskCenterScreen(onBack = {}) } }
            awaitUi { model.state.value.recentTasks.size == 2 }
            assertEquals(0L, model.state.value.activeTotal)
            compose.onNodeWithText("最近完成").assertExists()
            assertTrue(kotlinx.coroutines.runBlocking { model.openHeadlineTask(8, 123) })
            awaitUi { model.state.value.relatedSync?.id == sync }
            compose.onNodeWithText("同步 2 个来源 · 新增 7 篇", substring = true).assertExists()
            compose.onNodeWithText("查看本次文章同步").performClick()
            awaitUi { model.state.value.selectedTask?.id == sync }
            model.closeTask()
            awaitUi { model.state.value.selectedTask?.id == news }
            model.closeTask()
            assertTrue(!kotlinx.coroutines.runBlocking { model.openHeadlineTask(8, 124) })
            awaitUi { model.state.value.tab == TaskCenterTab.History && model.state.value.historyItems.size == 1 }
        }
    }

    @Test
    fun tabTouchSwitchesImmediatelyWhileInitialReadIsBlocked() {
        val gate = CountDownLatch(1)
        val blocking = java.util.concurrent.atomic.AtomicBoolean(false)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { raw ->
            val driver = object : SqlDriver by raw {
                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    if (blocking.get() && sql.contains("FROM async_task")) {
                        gate.await(5, TimeUnit.SECONDS)
                    }
                    return raw.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            (1..9).forEach { index ->
                repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "blocked-active-$index")
            }
            (1..3).forEach { index ->
                val id = repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "blocked-failed-$index")
                kotlin.test.assertTrue(repository.claimForRun(id, "owner", Long.MAX_VALUE))
                repository.finishFailure(id, "boom", "失败")
            }
            val settings = SettingRepository(db)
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
            val storeRoot = File.createTempFile("task-centre-tabs-slow", "dir").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
            val viewModel = TaskCenterViewModel(
                repository = repository,
                logStore = AsyncTaskLogStore(storeRoot),
                scheduler = AsyncTaskScheduler(app),
                remoteSourceRepository = RemoteNewsSourceRepository(db),
                favoriteSourceRepository = ExternalFavoriteSourceRepository(db),
                articleAiQueue = queue,
            )
            val i18n = I18nService(settings)
            startKoin {
                modules(module {
                    single { i18n }
                    koinViewModelDef { viewModel }
                })
            }
            try {
                blocking.set(true)
                compose.setContent {
                    DailySatoriTheme(darkTheme = false) {
                        TaskCenterScreen(onBack = {})
                    }
                }
                compose.onNodeWithText("待处理", substring = true).performClick()
                awaitUi(2_000) {
                    viewModel.state.value.tab == TaskCenterTab.Pending &&
                        viewModel.state.value.pendingItems.isEmpty()
                }
                compose.onNodeWithText("需要处理").assertIsDisplayed()

                compose.onNodeWithText("历史", substring = true).performClick()
                awaitUi(2_000) {
                    viewModel.state.value.tab == TaskCenterTab.History &&
                        viewModel.state.value.historyItems.isEmpty()
                }
                compose.onNodeWithText("已结束").assertIsDisplayed()

                compose.onNodeWithText("待处理", substring = true).performClick()
                awaitUi(2_000) { viewModel.state.value.tab == TaskCenterTab.Pending }
            } finally {
                blocking.set(false)
                gate.countDown()
            }
            awaitUi(5_000) {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.Pending && state.tasksLoaded &&
                    state.pendingItems.size == 3 && state.activeTotal == 9L && state.pendingTotal == 3L
            }
            compose.onNodeWithText("需要处理").assertIsDisplayed()
            compose.onNodeWithText("当前 9").assertExists()
            compose.onNodeWithText("待处理 3").assertExists()
        }
    }

    private fun awaitUi(timeoutMs: Long = 5_000, ready: () -> Boolean) = compose.waitUntil(timeoutMs) {
        shadowOf(Looper.getMainLooper()).idle()
        ready()
    }

    @Test
    fun tabTouchesWithDataShowRealCountsAndRapidSwitchesEndOnLastTab() {
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            (1..9).forEach { index ->
                repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "data-active-$index")
            }
            (1..3).forEach { index ->
                val id = repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "data-failed-$index")
                assertTrue(repository.claimForRun(id, "owner", Long.MAX_VALUE))
                repository.finishFailure(id, "boom", "失败")
            }
            val settings = SettingRepository(db)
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
            val storeRoot = File.createTempFile("task-centre-tabs-data", "dir").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
            val viewModel = TaskCenterViewModel(
                repository = repository,
                logStore = AsyncTaskLogStore(storeRoot),
                scheduler = AsyncTaskScheduler(app),
                remoteSourceRepository = RemoteNewsSourceRepository(db),
                favoriteSourceRepository = ExternalFavoriteSourceRepository(db),
                articleAiQueue = queue,
            )
            val i18n = I18nService(settings)
            startKoin {
                modules(module {
                    single { i18n }
                    koinViewModelDef { viewModel }
                })
            }
            compose.setContent {
                DailySatoriTheme(darkTheme = false) {
                    TaskCenterScreen(onBack = {})
                }
            }
            awaitUi { viewModel.state.value.tasksLoaded }
            compose.onNodeWithText("当前 9").assertExists()
            compose.onNodeWithText("待处理 3").assertExists()
            compose.onNodeWithText("排队中 9").assertExists()
            assertEquals(9, viewModel.state.value.currentItems.size)

            compose.onNodeWithText("待处理", substring = true).performClick()
            awaitUi {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.Pending && state.tasksLoaded && state.pendingItems.size == 3
            }
            compose.onNodeWithText("需要处理").assertIsDisplayed()

            compose.onNodeWithText("历史", substring = true).performClick()
            awaitUi {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.History && state.tasksLoaded && state.historyItems.size == 3
            }
            compose.onNodeWithText("已结束").assertIsDisplayed()

            compose.onNodeWithText("当前", substring = true).performClick()
            compose.onNodeWithText("待处理", substring = true).performClick()
            compose.onNodeWithText("历史", substring = true).performClick()
            compose.onNodeWithText("当前", substring = true).performClick()
            awaitUi {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.Current && state.tasksLoaded && state.currentItems.size == 9
            }
            val settled = viewModel.state.value
            assertTrue(settled.pendingItems.isEmpty(), "Current must not keep Pending rows")
            assertTrue(settled.historyItems.isEmpty(), "Current must not keep History rows")
            compose.onNodeWithText("当前任务").assertIsDisplayed()
            compose.onNodeWithText("排队中 9").assertExists()

            viewModel.toggleType(AsyncTaskType.remote_news_fetch.name)
            compose.onNodeWithText("待处理", substring = true).performClick()
            awaitUi { viewModel.state.value.tab == TaskCenterTab.Pending && viewModel.state.value.tasksLoaded }
            compose.onNodeWithText("当前", substring = true).performClick()
            awaitUi {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.Current && state.tasksLoaded &&
                    state.types == setOf(AsyncTaskType.remote_news_fetch.name)
            }
            assertEquals(setOf(AsyncTaskType.remote_news_fetch.name), viewModel.state.value.types)
        }
    }

    @Test
    fun queryFailureDoesNotFreezeTabSwitching() {
        val failHistory = java.util.concurrent.atomic.AtomicBoolean(false)
        val failedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { raw ->
            val driver = object : SqlDriver by raw {
                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    if (failHistory.get() && sql.contains("j.requests")) {
                        failedOnce.set(true)
                        throw IllegalStateException("simulated history query failure")
                    }
                    return raw.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
            val db = DailySatoriDatabase(driver)
            val repository = AsyncTaskRepository(db)
            (1..9).forEach { index ->
                repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "fail-active-$index")
            }
            (1..3).forEach { index ->
                val id = repository.enqueue(AsyncTaskType.remote_news_fetch.name, "{}", "fail-failed-$index")
                assertTrue(repository.claimForRun(id, "owner", Long.MAX_VALUE))
                repository.finishFailure(id, "boom", "失败")
            }
            val settings = SettingRepository(db)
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
            val storeRoot = File.createTempFile("task-centre-tabs-fail", "dir").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
            val viewModel = TaskCenterViewModel(
                repository = repository,
                logStore = AsyncTaskLogStore(storeRoot),
                scheduler = AsyncTaskScheduler(app),
                remoteSourceRepository = RemoteNewsSourceRepository(db),
                favoriteSourceRepository = ExternalFavoriteSourceRepository(db),
                articleAiQueue = queue,
            )
            val i18n = I18nService(settings)
            startKoin {
                modules(module {
                    single { i18n }
                    koinViewModelDef { viewModel }
                })
            }
            compose.setContent {
                DailySatoriTheme(darkTheme = false) {
                    TaskCenterScreen(onBack = {})
                }
            }
            awaitUi { viewModel.state.value.tasksLoaded }
            failHistory.set(true)
            compose.onNodeWithText("历史", substring = true).performClick()
            awaitUi { failedOnce.get() && viewModel.state.value.tab == TaskCenterTab.History }
            failHistory.set(false)
            compose.onNodeWithText("待处理", substring = true).performClick()
            awaitUi {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.Pending && state.tasksLoaded && state.pendingItems.size == 3
            }
            compose.onNodeWithText("需要处理").assertIsDisplayed()
            compose.onNodeWithText("当前", substring = true).performClick()
            awaitUi {
                val state = viewModel.state.value
                state.tab == TaskCenterTab.Current && state.tasksLoaded && state.currentItems.size == 9
            }
        }
    }
}
