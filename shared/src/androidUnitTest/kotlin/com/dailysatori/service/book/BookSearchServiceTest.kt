package com.dailysatori.service.book

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class BookSearchServiceTest {
    private val books = """[{"title":"三体","author":"刘慈欣","coverUrl":"https://fake.com/c","sourceUrl":"https://fake.com/x"},
        {"title":"《三体》","author":"刘慈欣"},{"title":"活着","author":"未知","introduction":null},{},{"title":"未知"}]"""
    private val source = """{"type":"url","url":"https://books.example.org/3","title":"《三体》 刘慈欣"}"""
    private val calls = """[{"calls":[{"type":"deepseek_web_search","status":"completed","sources":[$source]}]}]"""
    private val annotations = """[{"type":"url_citation","url_citation":{"title":"余华《活着》","url":"https://read.example.org/1"}}]"""

    @Test
    fun onlyOfficialFlashCanRequestSearchAndUseMatchingMetadata() = runBlocking {
        fixture { repo, service, requests ->
            assertFailsWith<BookSearchException> { service.search("三体") }
            assertTrue(requests.isEmpty())
            repo.insert("deepseek", "https://api.deepseek.com/v1", "test-secret", "deepseek-flash", 1)
            val response = service.search(" 三体 ")
            val body = requests.single()
            assertEquals("""[{"type":"deepseek_web_search"}]""", body["tools"].toString())
            assertEquals("""{"type":"disabled"}""", body["thinking"].toString())
            assertFalse(body.keys.any { it in setOf("tool_choice", "response_format", "web_search_options") })
            assertEquals("三体", body["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonPrimitive.content)
            assertEquals(BookSearchMode.Online, response.mode)
            assertEquals(2, response.books.size)
            assertEquals("https://books.example.org/3", response.books.first().sourceUrl)
            assertEquals("https://read.example.org/1", response.books.last().sourceUrl)
            assertEquals("", response.books.last().author)
            assertTrue(response.books.all { it.coverUrl.isEmpty() })
        }
    }

    @Test
    fun everyOtherModelOrEndpointUsesOrdinaryDefaultWithoutToolsOrGeneratedLinks() = runBlocking {
        for ((provider, host, model) in listOf(
            Triple("deepseek", "api.deepseek.com", "deepseek-v4-flash"),
            Triple("deepseek", "api.deepseek.com.other.org", "deepseek-flash"),
            Triple("openai", "api.deepseek.com", "deepseek-flash"),
        )) fixture { repo, service, requests ->
            repo.insert(provider, "https://$host", "test-secret", model, 1)
            val response = service.search("三体")
            assertNull(requests.single()["tools"])
            assertEquals(model, requests.single()["model"]!!.jsonPrimitive.content)
            assertEquals(BookSearchMode.ModelOnly, response.mode)
            assertEquals(2, response.books.size)
            assertTrue(response.books.all { it.coverUrl.isEmpty() && it.sourceUrl.isEmpty() })
        }
    }

    @Test
    fun failedMissingAndUnrelatedCallsDoNotVerifyWebSearch() {
        for (metadata in listOf("[]", calls.replace("completed", "failed"), calls.replace("web_search", "read_url"))) {
            val response = parseBookSearchResponse(books, message(metadata))
            assertEquals(BookSearchMode.Unverified, response.mode)
            assertTrue(response.books.all { it.sourceUrl.isEmpty() })
        }
        val mismatch = parseBookSearchResponse(books, message(calls.replace("三体", "三国演义")))
        assertTrue(mismatch.books.first().sourceUrl.isEmpty())
    }

    @Test
    fun sourceTitlesMatchAWholeWorkNotASimilarlyNamedSequel() {
        val sequel = calls.replace("《三体》 刘慈欣", "《三体Ⅱ》 刘慈欣")
        assertTrue(parseBookSearchResponse(books, message(sequel)).books.first().sourceUrl.isEmpty())
        val edition = calls.replace("《三体》 刘慈欣", "三体 - 图书馆").replace(
            """"type":"url"""", """"type":"url","snippet":"作者：刘慈欣"""",
        )
        assertEquals("https://books.example.org/3", parseBookSearchResponse(books, message(edition)).books.first().sourceUrl)
    }

    @Test
    fun rejectedToolIsOneSanitizedFailureNotASecondModelRequest() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val repo = AIConfigRepository(DailySatoriDatabase(driver))
            repo.insert("deepseek", "https://api.deepseek.com", "test-secret", "deepseek-flash", 1)
            var calls = 0
            HttpClient(MockEngine {
                calls++
                respond("do not show response or credentials", io.ktor.http.HttpStatusCode.BadRequest)
            }).use { client ->
                val service = BookSearchService(AiConfigService(repo), AiService(client))
                val error = assertFailsWith<BookSearchException> { service.search("三体") }
                assertEquals("AI 联网搜索失败，请稍后重试", error.message)
                assertNull(error.cause)
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun citationsAndFencesDoNotBreakJsonAndMalformedDataIsNotAnEmptyMatch() {
        val text = "```json\n" + books.replace("刘慈欣\"", "刘慈欣[1]\"[citation:2]") + "\n```"
        assertEquals("刘慈欣", parseBookSearchResponse(text).books.first().author)
        assertTrue(parseBookSearchResponse("[]").books.isEmpty())
        assertFailsWith<BookSearchException> { parseBookSearchResponse("secret: invalid response") }
    }

    @Test
    fun nonPublicOrAmbiguousLinksAreRejected() {
        for (bad in listOf("weread://reading", "javascript:alert(1)", "https://user:pass@host.org/",
            "https://localhost/foo", "http://127.0.0.1", "https://192.168.1.1", "http://[::1]/",
            "https://a.local", "http://0x7f000001", "https://foo.com\\@localhost", "https://foo.com\nbad",
            "http://foo.com:abc/", "https://bad%40host.org", "https://a.internal")) {
            assertNull(publicBookSource(bad), bad)
        }
        assertEquals("http://example.org/书", publicBookSource("http://example.org/书"))
    }

    private fun message(metadata: String) = Json.parseToJsonElement(
        """{"content":${JsonPrimitive(books)},"server_tool_calls":$metadata,"annotations":$annotations}"""
    ).jsonObject

    private suspend fun fixture(check: suspend (AIConfigRepository, BookSearchService, List<JsonObject>) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val repo = AIConfigRepository(DailySatoriDatabase(driver))
            val requests = mutableListOf<JsonObject>()
            HttpClient(MockEngine { request ->
                requests += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                assertEquals("Bearer test-secret", request.headers["Authorization"])
                respond("""{"choices":[{"message":${message(calls)}}]}""")
            }).use { client -> check(repo, BookSearchService(AiConfigService(repo), AiService(client)), requests) }
        }
    }
}
