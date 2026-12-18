package com.dailysatori.service.externalfavorites

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals

class ExternalFavoriteOrganizationAiLiveTest {
    @Test fun configuredProviderCanCompleteOneSyntheticFavorite() = runBlocking {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val path = File("../.local/ai-test.json")
        require(path.isFile) { "缺少 .local/ai-test.json，未运行收藏整理真实测试" }
        val local = runCatching { Json.parseToJsonElement(path.readText()).jsonObject }
            .getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = local[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), isDefault = 1)
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val sourceId = sources.save(provider = "x", displayName = "fixture", accountId = "fixture",
                accountName = "fixture", authJson = "{}")
            items.upsertDraft(sourceId, ExternalFavoriteItemDraft("x", "1", "https://x.com/fixture/status/1",
                "本地阅读笔记整理方法", "先按主题给阅读笔记分类，再记录出处和摘要。导出时保留 Markdown 标题，便于以后查找。",
                "fixture", null, null, "{}", contentHash = "fixture-content", aiInputHash = "fixture-input"))
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId)
            assertEquals(1, items.pendingAiBySource(sourceId, 1).size, "local fixture must be imported before real AI")
            HttpClient(OkHttp).use { client ->
                val organizer = ExternalFavoriteAiOrganizer(items, articles, AiConfigService(configs), AiService(client))
                assertEquals(1, organizer.organizePendingForSource(sourceId))
                assertEquals("completed", items.getBySource(sourceId).single().ai_status)
            }
        }
    }
}
