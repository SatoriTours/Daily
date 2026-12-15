package com.dailysatori.ui.feature.book

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.task.bookViewpointGenerateTaskPayloadJson
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiConversationSessionStore
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.book.BookIntelligenceService
import com.dailysatori.service.book.BookReflectionService
import com.dailysatori.service.book.BookSearchService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class LibraryReaderInteractionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun afterSwipingTheActualCoverAllActionsBelongToTheDisplayedBook() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null).use { driver ->
            HttpClient(MockEngine { error("The reader test must stay offline") }).use { client ->
                val db = DailySatoriDatabase(driver)
                val books = BookRepository(db)
                val points = BookViewpointRepository(db)
                val first = books.insertAndReturnId("群山", "李一", "", "", "")
                val second = books.insertAndReturnId("渡口", "程二", "", "", "")
                points.insert(first, "看见远山", "沿着山路缓缓走下去。", "")
                points.insert(second, "让河水慢下来再回头看见岸边的树和远方的村庄", "先找准方向，再踏实前行。".repeat(20), "")
                val firstHit = points.getByBookSync(first).single().id
                val secondHit = points.getByBookSync(second).single().id
                exerciseReader(app, db, client, first, firstHit, second, secondHit)
            }
        }
    }

    private fun exerciseReader(
        app: Application, db: DailySatoriDatabase, client: HttpClient,
        first: Long, firstHit: Long, second: Long, secondHit: Long,
    ) {
        val tasks = AsyncTaskRepository(db)
        val reflections = BookViewpointAiRepository(db)
        startKoin { modules(bindings(app, db, client, tasks, reflections)) }
        try {
            compose.setContent {
                DailySatoriTheme(darkTheme = true) { BooksScreen(selectedBookId = first, selectedViewpointId = firstHit) }
            }
            waitForText("《群山》 · 李一")
            compose.onRoot().performTouchInput { swipeLeft() }
            waitForText("《渡口》 · 程二")
            compose.onNodeWithText("上滑阅读", useUnmergedTree = true).performTouchInput { click() }
            compose.onNodeWithText("想一想").performClick()
            compose.waitUntil(5_000) { reflections.getSessionsByViewpoint(secondHit).isNotEmpty() }
            assertTrue(reflections.getSessionsByViewpoint(firstHit).isEmpty())
            compose.runOnIdle { ShadowDialog.getLatestDialog().onBackPressed() }
            compose.onNodeWithContentDescription("收起阅读").performClick()
            openAction("刷新此书")
            val refreshKey = "book_viewpoint_generate:$second"
            compose.waitUntil(5_000) { tasks.getLatestByUniqueKey(refreshKey) != null }
            assertEquals(bookViewpointGenerateTaskPayloadJson(second), tasks.getLatestByUniqueKey(refreshKey)?.payload_json)
            assertNull(tasks.getLatestByUniqueKey("book_viewpoint_generate:$first"))
            compose.onNodeWithText("《渡口》 · 程二").assertIsDisplayed()
            openAction("删除")
            compose.onNodeWithText("确定要删除《渡口》及其所有观点吗？").assertIsDisplayed()
            compose.onNodeWithText("确定").performClick()
            val books = BookRepository(db)
            compose.waitUntil(5_000) { books.getById(second) == null }
            waitForText("《群山》 · 李一")
            assertEquals(listOf(first), books.getAllSync().map { it.id })
            compose.onRoot().performTouchInput { swipeRight() }
            compose.onNodeWithText("观点 1 / 1").assertIsDisplayed()
        } finally {
            stopKoin()
        }
    }

    private fun bindings(
        app: Application, db: DailySatoriDatabase, client: HttpClient,
        tasks: AsyncTaskRepository, reflections: BookViewpointAiRepository,
    ) = module {
        val books = BookRepository(db)
        val points = BookViewpointRepository(db)
        val config = AiConfigService(AIConfigRepository(db))
        val ai = AiService(client)
        val intelligence = BookIntelligenceService(config, ai)
        single { tasks }
        viewModel { BooksViewModel(books, points, intelligence, tasks, AsyncTaskScheduler(app)) }
        viewModel { BookSearchViewModel(BookSearchService(config, ai), intelligence, books, points) }
        viewModel { BookContentSearchViewModel(points) }
        viewModel { BookReflectionViewModel(reflections, BookReflectionService(ai, config, AiConversationSessionStore(SettingRepository(db)))) }
    }

    private fun openAction(label: String) {
        compose.onNodeWithContentDescription("更多").performClick()
        compose.onNodeWithText(label).performClick()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text).assertIsDisplayed()
    }
}
