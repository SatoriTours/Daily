package com.dailysatori.service.articleai

import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArticleAiQueueLiveTest {
    @Test fun configuredQueueTranslatesPublisherMetadataAndAStandaloneWord() = withArticleAiFixture {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少本地 AI 测试配置" }
        val value = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }
            .getOrElse { error("本地 AI 测试配置格式无效") }
        fun required(key: String) = value[key]?.jsonPrimitive?.content?.takeIf(String::isNotBlank)
            ?: error("本地 AI 测试配置缺少 $key")
        val configs = AIConfigRepository(db)
        configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), isDefault = 1)
        HttpClient(OkHttp).use { client ->
            val remote = ConfiguredArticleAiRemote(AiConfigService(configs), AiService(client))
            val actual = ArticleAiQueue(repo, articles, tasks, remote, {})
            val id = save("article-ai-live-fixture", "", summary = "Readers can borrow books this Friday.",
                title = "City Library Reopens Friday")
            actual.onNewBody(articles.getById(id)!!, listFirst = true)
            val wake = pendingWakeIds().single()
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(actual)))
            assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(wake))
            assertTrue(view(id).translatedTitle?.isNotBlank() == true)
            assertTrue(view(id).excerptTranslation?.isNotBlank() == true)
            assertEquals(null, view(id).translation)

            val titleOnly = save("article-ai-live-title-only", "", title = "Earthquake")
            actual.onNewBody(articles.getById(titleOnly)!!, listFirst = true)
            assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(pendingWakeIds().single()))
            assertTrue(view(titleOnly).translatedTitle?.contains("地震") == true)
            assertEquals(null, view(titleOnly).translation)
        }
    }
}
