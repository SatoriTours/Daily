package com.dailysatori.service.book

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

class BookSearchLiveTest {
    @Test
    fun publicBookTitleReturnsCandidatesWithServerEvidence() = runBlocking {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val local = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("Missing or invalid local AI test configuration") }
        fun required(key: String) = local[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
            ?: error("Missing AI test field: $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val repo = AIConfigRepository(DailySatoriDatabase(driver))
            repo.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            HttpClient(OkHttp) {
                followRedirects = false
                engine { config { retryOnConnectionFailure(false) } }
                install(HttpTimeout) { requestTimeoutMillis = 90_000 }
            }.use { client ->
                val search = BookSearchService(AiConfigService(repo), AiService(client))
                val response = search.search("三体")
                val books = response.books
                val matches = books.count { "三体" in it.title && "刘慈欣" in it.author }
                val linked = books.count { publicBookSource(it.sourceUrl) != null }
                println("mode=${response.mode} completedSearches=${response.completedSearches} " +
                    "sources=${response.sourceCount} citations=${response.citationCount} " +
                    "candidates=${books.size} matched=$matches linked=$linked")
                assertTrue(books.size >= 2 && matches > 0)
                assertTrue(books.distinctBy { it.title }.size == books.size)
                assertTrue(books.all { it.coverUrl.isEmpty() })
                assertTrue(response.mode == BookSearchMode.Online && response.completedSearches > 0)
                assertTrue(response.sourceCount + response.citationCount > 0)
            }
        }
    }
}
