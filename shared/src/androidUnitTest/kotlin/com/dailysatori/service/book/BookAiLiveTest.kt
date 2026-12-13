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

class BookAiLiveTest {
    @Test
    fun realOutlinesAndSingleStoryWithoutBookLookup() = runBlocking {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val local = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("Missing or invalid local AI test configuration") }
        fun required(key: String) = local[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
            ?: error("Missing AI test field: $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val repo = AIConfigRepository(DailySatoriDatabase(driver))
            repo.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            HttpClient(OkHttp) { install(HttpTimeout) { requestTimeoutMillis = 90_000 } }.use { client ->
                val ai = BookIntelligenceService(AiConfigService(repo), AiService(client))
                val outlines = ai.generateOutlines(checkNotNull(repo.getDefault()), "小王子", "圣埃克苏佩里")
                assertTrue(outlines.map { it.title }.distinct().size == 10)
                val draft = ai.regenerate("小王子", "圣埃克苏佩里", outlines.first().title)
                println("outlines=${outlines.size} bodyValid=${draft.content.length >= 40} storyValid=${draft.example.length >= 120} validArtTheme=${draft.artTheme != null}")
                assertTrue(draft.artTheme != null && storedBookArtTheme(draft.outlineJson()) == draft.artTheme)
                assertTrue(draft.title == outlines.first().title && draft.content.length >= 40 && draft.example.length >= 120)
                assertTrue(listOf("https://", "原文如下", "微信读书").none { it in draft.content + draft.example })
            }
        }
    }
}
