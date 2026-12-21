package com.dailysatori.ui.feature.reminder

import android.app.Application
import android.os.Looper
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.semantics.SemanticsActions
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.dailysatori.DailySatoriApplication
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.dailysatori.core.reminder.*
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.*
import com.dailysatori.service.reminder.ReminderScheduleEngine
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.theme.DailySatoriTheme
import kotlinx.coroutines.cancel
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h640dp-xhdpi")
class ReminderEntryRenderTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun saveAndAiClicksInOneFrameOnlySaveOnceAndEditingUpdatesTheSameRow() {
        val app = RuntimeEnvironment.getApplication()
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            val db = DailySatoriDatabase(driver)
            val repo = ReminderRepository(db, TimeZone.UTC)
            val vm = editorViewModel(db, app, repo)
            val saved = ConcurrentLinkedQueue<String>()
            var current = true
            try {
                compose.setContent {
                    var editing by remember { mutableStateOf<String?>(null) }
                    DailySatoriTheme {
                        key(editing) {
                            ReminderEditScreen(editing, {}, { id -> saved.add(id); editing = id }, {}, vm,
                                isCurrentEntry = { current })
                        }
                    }
                }
                compose.onAllNodes(hasSetTextAction())[0].performTextInput("明天去还书")
                compose.onAllNodes(hasSetTextAction())[1].performTextInput("还书")
                val save = clickAction("保存提醒")
                val ai = clickAction("AI 解析")
                compose.runOnIdle { save(); ai(); save() } // before recomposition disables either button
                compose.waitForIdle()
                assertEquals(0, vm.state.value.aiParse.submitCount, "manual save must exclude a competing AI submit")
                awaitUi { saved.size == 1 }
                compose.onNodeWithText("编辑提醒").assertExists()
                val id = saved.single()
                assertEquals("还书", repo.get(id)?.content)
                compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("归还两本书")
                compose.onNodeWithText("保存提醒").performClick()
                awaitUi { saved.size == 2 }
                assertEquals(listOf(id, id), saved.toList())
                assertEquals("归还两本书", repo.get(id)?.content)
                assertEquals(1, db.dailySatoriQueries.selectAllReminders().executeAsList().size)
                compose.onAllNodes(hasSetTextAction())[1].performTextReplacement("离开时保存")
                val pendingSave = clickAction("保存提醒")
                compose.runOnIdle { pendingSave(); current = false } // system Back already popped the entry
                awaitUi { repo.get(id)?.content == "离开时保存" }
                awaitUi { compose.onAllNodesWithText("保存提醒").fetchSemanticsNodes().isNotEmpty() }
                assertEquals(listOf(id, id), saved.toList())
            } finally {
                vm.viewModelScope.cancel()
            }
        }
    }

    @Test
    @Config(application = EditorTestApplication::class)
    fun aiSubmitNavigatesOnceButPoppingBeforeTheSecondCommitReturnsOnlyWakesTheTask() {
        val app = RuntimeEnvironment.getApplication() as EditorTestApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            // Keep the IO transaction pending until all clicks in this frame have run.
            val frame = Any()
            val db = DailySatoriDatabase(object : SqlDriver by driver {
                override fun newTransaction() = synchronized(frame) { driver.newTransaction() }
            })
            val tasks = AsyncTaskRepository(db)
            val vm = editorViewModel(db, app, ReminderRepository(db, TimeZone.UTC))
            val opened = ConcurrentLinkedQueue<String>()
            val owner = Any()
            var current = owner
            startKoin { modules(module { single { tasks } }) }
            try {
                compose.setContent {
                    DailySatoriTheme {
                        // Deliberately keep the outgoing editor composed after pop (animation window).
                        ReminderEditScreen(null, { current = Any() }, { error("competing manual save") },
                            { opened.add(it) }, vm, isCurrentEntry = { current === owner })
                    }
                }
                compose.onAllNodes(hasSetTextAction())[0].performTextInput("明天去开会")
                compose.onAllNodes(hasSetTextAction())[1].performTextInput("不应保存")
                val ai = clickAction("AI 解析")
                val save = clickAction("保存提醒")
                compose.runOnIdle { synchronized(frame) { ai(); ai(); save() } }
                awaitUi { opened.size == 1 }
                val first = requireNotNull(ReminderAiBatchRepository(db).getBatch(opened.single()))
                assertEquals("明天去开会", first.originalInput)
                compose.onAllNodes(hasSetTextAction())[0].performTextInput("后天去还书")
                val second = clickAction("AI 解析")
                val back = compose.onNodeWithContentDescription("返回").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
                compose.runOnIdle {
                    synchronized(frame) {
                        second()
                        assertTrue(vm.state.value.aiParse.isInterpreting)
                        back()
                        assertTrue(current !== owner)
                        second()
                        save()
                    }
                }
                awaitUi { vm.state.value.aiParse.prompt.isEmpty() && !vm.state.value.aiParse.isInterpreting }
                val id = db.dailySatoriQueries.selectActiveReminderAiBatch("后天去还书",
                    TimeZone.currentSystemDefault().id, kotlinx.datetime.Clock.System.todayIn(TimeZone.currentSystemDefault()).toString())
                    .executeAsOne().task_id!!
                awaitUi { WorkManager.getInstance(app).getWorkInfosForUniqueWork("async-task-$id").get(2, java.util.concurrent.TimeUnit.SECONDS).isNotEmpty() }
                compose.waitForIdle()
                assertEquals(listOf(first.id), opened.toList())
                assertTrue(db.dailySatoriQueries.selectAllReminders().executeAsList().isEmpty())
            } finally {
                vm.viewModelScope.cancel()
                app.applicationScope.cancel()
                stopKoin()
            }
        }
    }

    private fun clickAction(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!

    private fun awaitUi(ready: () -> Boolean) = compose.waitUntil(5_000) {
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        ready()
    }

    private fun editorViewModel(db: DailySatoriDatabase, app: Application, repo: ReminderRepository): ReminderViewModel {
        val coordinator = ReminderCoordinator(RepositoryReminderDeliveryStore(repo), ReminderScheduleEngine(),
            object : ReminderScheduler {
                override fun schedule(id: String, expectedVersion: Long, at: Instant) = Unit
                override fun cancel(id: String) = Unit
            }, AndroidReminderNotification(app), clock = object : kotlinx.datetime.Clock {
                override fun now() = Instant.parse("2000-01-01T00:00:00Z")
            })
        return ReminderViewModel(SavedStateHandle(), repo, coordinator, SettingRepository(db),
            ReminderAiBatchRepository(db), AsyncTaskRepository(db), AsyncTaskScheduler(app), app)
    }

    @Test
    fun firstOpenAcceptsAnAiPromptWithoutOpeningAnyOtherControls() {
        val app = RuntimeEnvironment.getApplication()
        val driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null)
        var vm: ReminderViewModel? = null
        try {
            DailySatoriDatabase(driver).dailySatoriQueries.selectAllReminderProfiles().executeAsList()
            val unexpectedReads = ConcurrentLinkedQueue<String>()
            val db = DailySatoriDatabase(object : SqlDriver by driver {
                override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                    if (sql.contains("FROM reminder_record ORDER BY", ignoreCase = true)) unexpectedReads.add("all reminders")
                    if (sql.contains("FROM reminder_profile", ignoreCase = true) && Thread.currentThread() == Looper.getMainLooper().thread) {
                        unexpectedReads.add("profiles on main")
                    }
                    return driver.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            })
            val repo = ReminderRepository(db, TimeZone.UTC)
            val coordinator = ReminderCoordinator(RepositoryReminderDeliveryStore(repo), ReminderScheduleEngine(),
                object : ReminderScheduler {
                    override fun schedule(id: String, expectedVersion: Long, at: Instant) = error("not saving")
                    override fun cancel(id: String) = Unit
                }, object : ReminderNotifier {
                    override fun post(post: ReminderNotificationPost) = false
                    override fun cancel(id: String) = Unit
                })
            var clickedAt = 0L
            compose.setContent {
                var open by remember { mutableStateOf(false) }
                DailySatoriTheme {
                    if (!open) Button(onClick = { clickedAt = System.nanoTime(); open = true }) { Text("添加提醒") }
                    else {
                        val editor = remember {
                            ReminderViewModel(SavedStateHandle(), repo, coordinator, SettingRepository(db),
                                ReminderAiBatchRepository(db), AsyncTaskRepository(db), AsyncTaskScheduler(app), app).also { vm = it }
                        }
                        ReminderEditScreen(null, {}, {}, {}, editor)
                    }
                }
            }
            compose.onNodeWithText("添加提醒").performClick()
            compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput("提醒我还书")
            compose.onNodeWithText("提醒我还书").assertExists()
            println("reminderEntryClickToTypedMs=" + (System.nanoTime() - clickedAt) / 1_000_000)
            assertTrue(unexpectedReads.isEmpty(), "Unnecessary reads opening a new reminder: $unexpectedReads")
        } finally {
            vm?.viewModelScope?.cancel()
            driver.close()
        }
    }
}

class EditorTestApplication : DailySatoriApplication() {
    override fun onCreate() = Unit // WorkManager test driver owns scheduling; do not start app services.
}
