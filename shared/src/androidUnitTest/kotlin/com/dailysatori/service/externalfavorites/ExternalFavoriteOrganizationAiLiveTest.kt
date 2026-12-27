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
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExternalFavoriteOrganizationAiLiveTest {
    @Test fun configuredProviderCanCompleteOneSyntheticFavorite() = runBlocking { runFavorite(github = false) }

    @Test fun configuredProviderExplainsOnePublicGitHubProject() = runBlocking { runFavorite(github = true) }

    private suspend fun runFavorite(github: Boolean) {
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
            val provider = if (github) "github" else "x"
            val sourceId = sources.save(provider = provider, displayName = "fixture", accountId = "fixture",
                accountName = "fixture", authJson = "{}")
            val draft = if (github) ExternalFavoriteItemDraft("github", "1", "https://github.com/AChep/keyguard-app",
                "AChep/keyguard-app", "Feed-only text must stay out of the AI request.", "", null, null,
                """{"source":"github_rss"}""", contentHash = "fixture-content", aiInputHash = "fixture-input")
            else ExternalFavoriteItemDraft("x", "1", "https://x.com/fixture/status/1", "本地阅读笔记整理方法",
                "先按主题给阅读笔记分类，再记录出处和摘要。导出时保留 Markdown 标题，便于以后查找。", "fixture", null, null,
                "{}", contentHash = "fixture-content", aiInputHash = "fixture-input")
            items.upsertDraft(sourceId, draft)
            ExternalFavoriteImporter(items, articles).importPendingForSource(sourceId)
            assertEquals(1, items.pendingAiBySource(sourceId, 1).size, "local fixture must be imported before real AI")
            HttpClient(MockEngine { request ->
                assertEquals(null, request.headers[HttpHeaders.Authorization])
                assertTrue(request.url.encodedPath.endsWith("/readme"))
                respond(readmeResponse("AChep/keyguard-app", """
                    # Keyguard

                    A password manager supporting Bitwarden and KeePass.

                    ## Highlights
                    - Autofill website logins.
                    - Create and use passkeys.
                    - View your vault offline.
                    - Check for leaked and reused passwords.
                """.trimIndent()))
            }).use { githubHttp ->
                HttpClient(OkHttp).use { client ->
                    val organizer = ExternalFavoriteAiOrganizer(items, articles, AiConfigService(configs), AiService(client),
                        githubConnector = GitHubStarsConnector(githubHttp))
                    assertEquals(1, organizer.organizePendingForSource(sourceId))
                    val item = items.getBySource(sourceId).single()
                    assertEquals("completed", item.ai_status)
                    if (github) {
                        val article = articles.getById(checkNotNull(item.article_id))!!
                        val summary = article.ai_content.orEmpty()
                        assertTrue(summary.contains("Bitwarden", ignoreCase = true))
                        assertTrue(summary.contains("登录") || summary.contains("密码"))
                        assertTrue(article.original_markdown_content.orEmpty().contains("Autofill website logins."))
                        val features = githubProjectFeatures(article.original_markdown_content)
                        assertTrue(features.size in 3..4)
                        assertTrue(features.all { text -> text.count { it in '\u4e00'..'\u9fff' } >= 3 })
                    }
                }
            }
        }
    }
}
