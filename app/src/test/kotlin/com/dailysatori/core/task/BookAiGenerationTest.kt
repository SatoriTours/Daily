package com.dailysatori.core.task

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.ai.AiRequestCoordinator
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.book.*
import com.dailysatori.ui.feature.book.BookSearchViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import java.util.concurrent.CopyOnWriteArrayList
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class BookAiGenerationTest {
    @Test
    fun searchRequiresSubmitAndIgnoresLateResultsEvenAfterEditingBack() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val release = kotlinx.coroutines.CompletableDeferred<Unit>()
            val calls = CopyOnWriteArrayList<String>()
            val engine = BookSearchEngine { query ->
                calls.add(query)
                val first = calls.size == 1
                if (first) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    started.complete(Unit)
                    release.await()
                }
                BookSearchResponse(listOf(BookSearchResult(if (first) "旧" else "新")), BookSearchMode.ModelOnly)
            }
            HttpClient(MockEngine { fail("generation must not run") }).use { client ->
                val ai = BookIntelligenceService(AiConfigService(AIConfigRepository(db)), AiService(client))
                val vm = BookSearchViewModel(engine, ai, BookRepository(db), BookViewpointRepository(db))
                vm.updateQuery("三体")
                assertTrue(calls.isEmpty())
                vm.search()
                vm.search()
                withTimeout(3000) { started.await() }
                vm.updateQuery("活着")
                vm.updateQuery("三体")
                vm.search()
                withTimeout(3000) { vm.state.first { !it.isLoading } }
                release.complete(Unit)
                assertEquals(listOf("三体", "三体"), calls.toList())
                assertEquals("新", vm.state.value.results.single().title)
                vm.updateQuery(" ")
                vm.search()
                assertTrue(vm.state.value.results.isEmpty())
                assertEquals(2, calls.size)
            }
        }
    }

    @Test
    fun refreshIsRetryableWithoutAiAndKeepsHistoricalViewpoints() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val books = BookRepository(db)
            val viewpoints = BookViewpointRepository(db)
            val id = books.insertAndReturnId("三体", "刘慈欣", "", "", "旧资料")
            viewpoints.insert(id, "旧标题", "旧正文", "旧故事", sourceNotes = "旧摘录")
            val old = viewpoints.getByBookSync(id)
            HttpClient(MockEngine { fail("Missing AI config should not trigger HTTP") }).use { client ->
                val ai = BookIntelligenceService(AiConfigService(AIConfigRepository(db)), AiService(client))
                val handler = BookViewpointGenerateTaskHandler(books, viewpoints, ai)
                val result = handler.execute(1, bookViewpointGenerateTaskPayloadJson(id), "", reporter)
                assertEquals(old, viewpoints.getByBookSync(id))
                assertEquals("请先配置默认 AI 模型后重试", assertIs<AsyncTaskExecutionResult.RetryableFailure>(result).message)
            }
        }
    }

    @Test
    fun failedAddRetriesOnlyGenerationAndRefreshAndSingleRetryNeverReadRemoteMaterial() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val engine = MockEngine { request ->
            assertEquals("ai.test", request.url.host)
            val body = request.body.toByteArray().decodeToString()
            requests.add(body)
            val text = when {
                requests.size == 1 -> "not JSON"
                "只返回 JSON 数组" in body -> {
                    val range = if ("选择也意味着" in body) 6..10 else 1..5
                    range.joinToString(",", "[", "]") {
                        """{"title":"选择也意味着放弃第$it","brief":"每次选择都有代价，需要明确取舍。"}"""
                    }
                }
                else -> """{"artTheme":"sea","content":"${"一段解释。".repeat(16)}","example":"${"虚构故事。".repeat(32)}"}"""
            }
            respond("""{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}""")
        }
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val config = AIConfigRepository(db)
            config.insert("openai", "https://ai.test/v1", "local-test", "test", 1)
            val books = BookRepository(db)
            val viewpoints = BookViewpointRepository(db)
            HttpClient(engine).use { client ->
                val ai = BookIntelligenceService(AiConfigService(config), AiService(client, AiRequestCoordinator(backgroundIntervalMs = 0)))
                val search = BookSearchService(AiConfigService(config), AiService(client))
                val model = BookSearchViewModel(search, ai, books, viewpoints)
                model.updateQuery("三体")
                model.addAndAnalyzeBook(BookSearchResult("三体", "刘慈欣", "旧分类", "旧简介", sourceUrl = "旧链接"))
                val failure = withTimeout(5000) { model.state.first { it.failedAnalysis != null } }
                assertEquals("AI 返回的观点不完整，请重新生成", failure.error)
                assertTrue(books.getAllSync().isEmpty())
                model.retry()
                val added = withTimeout(5000) { model.state.first { !it.isAnalyzing } }
                val id = assertNotNull(added.addedBookId, added.error)
                val initial = viewpoints.getByBookSync(id)
                assertEquals(10, initial.size)
                assertTrue(initial.all { it.outline_json == """{"readingArtTheme":"sea"}""" && it.source_notes.isEmpty() })
                val draft = ai.regenerate("三体", "刘慈欣", "原有的标题")
                assertEquals("原有的标题", draft.title)
                viewpoints.insert(id, "原有的标题", "旧正文", "旧故事", outlineJson = """{"info":{"bookId":"旧链接"}}""", sourceNotes = "旧摘录")
                val handler = BookViewpointGenerateTaskHandler(books, viewpoints, ai)
                val refreshed = handler.execute(1, bookViewpointGenerateTaskPayloadJson(id), "", reporter)
                assertIs<AsyncTaskExecutionResult.Success>(refreshed)
                val rows = viewpoints.getByBookSync(id)
                assertEquals(10, rows.size)
                assertTrue(rows.all { it.example.isNotBlank() && it.source_notes.isBlank() && it.outline_json == """{"readingArtTheme":"sea"}""" })
            }
        }
        assertEquals(26, requests.size)
        assertEquals(21, requests.count { "artTheme" in it })
        requests.forEach { body ->
            assertTrue("三体" in body && "刘慈欣" in body)
            assertTrue("禁止联网" in body && "原话" in body && "出处" in body)
            assertFalse(listOf("旧", "MCP", "searchQuery", "tools", "微信读书").any { it in body })
        }
    }

    private val reporter = object : AsyncTaskProgressReporter {
        override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) = Unit
    }
}
