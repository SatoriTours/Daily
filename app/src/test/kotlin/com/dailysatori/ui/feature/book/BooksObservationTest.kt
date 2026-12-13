package com.dailysatori.ui.feature.book

import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.ObservationTrackingDriver
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.BookRepository
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.service.book.BookIntelligenceService
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import kotlinx.serialization.json.JsonPrimitive
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BooksObservationTest {
    @Test
    fun emptyLibraryOpensWisdomAndSwitchesWithoutCreatingDatabaseRowsOrCallingAi() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val file = Files.createTempFile("offline-wisdom", ".db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:$file")
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val client = HttpClient(MockEngine {
            requests.incrementAndGet()
            error("Reading the built-in collection must be offline")
        })
        var model: BooksViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val books = BookRepository(db)
            val viewpoints = BookViewpointRepository(db)
            val ai = BookIntelligenceService(AiConfigService(AIConfigRepository(db)), AiService(client))
            model = BooksViewModel(books, viewpoints, ai, AsyncTaskRepository(db), AsyncTaskScheduler(unusedContext())) {
                parseWisdom(java.io.File("src/main/res/raw/daily_wisdom.json").readText()) { it.toInt() }
            }
            val initial = withTimeout(5000) { model.state.first { it.booksLoaded } }
            assertTrue(initial.showingWisdom)
            assertEquals(305, initial.pageCount)
            model.setPage(304)
            model.refreshCurrentBook()
            assertTrue(books.getAllSync().isEmpty())
            assertEquals(0L, viewpoints.count())

            val id = books.insertAndReturnId("本地书", "", "", "", "")
            viewpoints.insert(id, "个人观点", "解读", "故事")
            val updated = withTimeout(5000) { model.state.first { it.books.isNotEmpty() } }
            assertTrue(updated.showingWisdom)
            assertEquals(304, updated.currentPage)
            model.selectBook(id)
            val local = withTimeout(5000) { model.state.first { it.viewpointsLoadedFor == id } }
            assertTrue(!local.showingWisdom)
            assertEquals("个人观点", local.viewpoints.single().title)
            model.selectBook(null, 304)
            assertTrue(model.state.value.showingWisdom)
            assertEquals(304, model.state.value.currentPage)
            assertEquals(0, requests.get())
            assertTrue(model.state.value.viewpoints.isEmpty())
            assertEquals(listOf(id), books.getAllSync().map { it.id })
            assertEquals(1L, viewpoints.count())
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            client.close()
            driver.close()
            Files.deleteIfExists(file)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun retryUsesOnlyLocalTitleAndKeepsTheOriginalCardOnFailure() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val file = Files.createTempFile("book-retry", ".db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:$file")
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = HttpClient(MockEngine { request ->
            requests.add(request.body.toByteArray().decodeToString())
            val text = """{"title":"新标题","artTheme":"garden","content":"${"观点正文".repeat(15)}","example":"${"虚构故事".repeat(40)}"}"""
            respond("""{"choices":[{"message":{"content":${JsonPrimitive(text)}}}]}""")
        })
        var model: BooksViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val books = BookRepository(db)
            val viewpoints = BookViewpointRepository(db)
            val book = books.insertAndReturnId("小王子", "圣埃克苏佩里", "", "", "旧简介")
            viewpoints.insert(book, "用心才能看见", "旧正文", "旧故事", "failed", "旧错误", """{"outline":"旧提纲"}""", "旧摘录")
            val id = viewpoints.getByBookSync(book).single().id
            val config = AIConfigRepository(db)
            val ai = BookIntelligenceService(AiConfigService(config), AiService(client))
            model = BooksViewModel(books, viewpoints, ai, AsyncTaskRepository(db), AsyncTaskScheduler(unusedContext()))
            model.regenerateViewpoint(id)
            val failed = withTimeout(5000) {
                viewpoints.getByBook(book).first { it.single().error_message.contains("配置默认 AI") }.single()
            }
            assertEquals("旧正文", failed.content)
            assertEquals("旧故事", failed.example)
            assertEquals("""{"outline":"旧提纲"}""", failed.outline_json)
            assertEquals("旧摘录", failed.source_notes)
            assertTrue(requests.isEmpty())
            config.insert("openai", "https://ai.test/v1", "test", "test", 1)
            model.regenerateViewpoint(id)
            val ready = withTimeout(5000) { viewpoints.getByBook(book).first { it.single().status == "ready" }.single() }
            assertEquals("用心才能看见", ready.title)
            assertTrue(ready.source_notes.isEmpty())
            assertEquals("""{"outline":"旧提纲","readingArtTheme":"garden"}""", ready.outline_json)
            assertTrue(requests.single().let { "用心才能看见" in it && "旧" !in it && "tools" !in it })
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            client.close()
            driver.close()
            Files.deleteIfExists(file)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun switchingBooksKeepsOneObserverAndOldBookUpdatesCannotOverwriteSelection() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val databaseFile = Files.createTempFile("books-observation", ".db")
        val driver = ObservationTrackingDriver(JdbcSqliteDriver("jdbc:sqlite:$databaseFile"))
        val client = HttpClient(MockEngine { error("Observation must not invoke AI") })
        var viewModel: BooksViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val books = BookRepository(db)
            val viewpoints = BookViewpointRepository(db)
            val firstId = books.insertAndReturnId("first", "", "", "", "")
            val secondId = books.insertAndReturnId("second", "", "", "", "")
            viewpoints.insert(firstId, "first viewpoint", "content", "")
            viewpoints.insert(secondId, "second viewpoint", "content", "")
            val ai = BookIntelligenceService(AiConfigService(AIConfigRepository(db)), AiService(client))
            val model = BooksViewModel(books, viewpoints, ai, AsyncTaskRepository(db), AsyncTaskScheduler(unusedContext()))
            viewModel = model
            withTimeout(5_000) { model.state.first { it.viewpoints.isNotEmpty() } }
            repeat(10) { index ->
                val bookId = if (index % 2 == 0) firstId else secondId
                model.selectBook(bookId)
                withTimeout(5_000) { model.state.first { it.viewpoints.singleOrNull()?.book_id == bookId } }
                assertEquals(1, driver.activeSubscriptions("book_viewpoint"))
            }
            viewpoints.insert(firstId, "old book update", "content", "")
            viewpoints.insert(secondId, "current book update", "content", "")
            val state = withTimeout(5_000) { model.state.first { it.viewpoints.size == 2 } }
            assertEquals(secondId, state.currentBookId)
            assertEquals(setOf(secondId), state.viewpoints.map { it.book_id }.toSet())
            val subscriptions = driver.totalSubscriptions("book")
            repeat(10) { model.loadBooks() }
            assertEquals(subscriptions, driver.totalSubscriptions("book"))
            model.selectBook(null)
            withTimeout(5_000) {
                model.state.first { it.currentBookId == null && it.viewpoints.isEmpty() }
                // The state clears synchronously; flatMapLatest detaches its listener on IO.
                while (driver.activeSubscriptions("book_viewpoint") != 0) yield()
            }
            assertNull(model.state.value.currentBookId)
            assertTrue(model.state.value.viewpoints.isEmpty())
            assertEquals(0, driver.activeSubscriptions("book_viewpoint"))
        } finally {
            viewModel?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            client.close()
            driver.close()
            Files.deleteIfExists(databaseFile)
            Dispatchers.resetMain()
        }
    }

    private fun unusedContext(): ContextWrapper {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, ContextWrapper::class.java) as ContextWrapper
    }
}
