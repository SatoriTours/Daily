package com.dailysatori.service.parser

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.ai.AiService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class ArticleAiProcessorTest {
    private val config = NormalizedAiConfigValues("https://example.com/v1", "test-key", "deepseek-flash", "deepseek")

    @Test fun aLongChineseIntroductionMustNotHideAnEnglishParagraph() {
        val mixed = "这是已经翻译完成的中文内容。".repeat(100) +
            "\n\nThe company has started mass production of new chips."
        assertTrue(articleNeedsTranslation(mixed))
        assertNull(articleTranslationMarkdown("The original article describes a new chip.", mixed))
    }

    @Test fun validFactsRemainUsableWhenChunkTitleIsNotADisplayTitle() = runBlocking {
        val source = ("资料段落记录开放日期及无障碍服务。".repeat(260) + "\n\n").repeat(3)
        withProcessor({ request ->
            if (system(request).contains("只提取资料中的事实")) {
                """{"title":"## GitHub 项目原始标题不适合直接当成最终展示标题","summary":"阅览室已开放，现场新增无障碍设施。"}"""
            } else briefResponse()
        }) { processor, requests, _ ->
            var final: ArticleAiOverview? = null
            processor.process(42, source, "图书馆改造", config, onOverview = { final = it })
            assertNotNull(final)
            assertTrue(requests.size > 1)
        }
    }

    @Test fun englishBriefFieldsAreRejectedEvenWithChineseLabelsAndTitle() = runBlocking {
        val english = "The company has started mass production of new chips."
        for (invalidFacts in listOf(english, "平台已经恢复。\n\n$english")) {
            withProcessor({ briefResponse().replace("平台宣布故障恢复，根因报告尚未发布。", invalidFacts.replace("\n", "\\n")) }) { processor, _, _ ->
                var published = false
                assertFailsWith<ArticleAiProcessingException> {
                    processor.process(40, "中文原文介绍芯片量产。", "芯片量产", config,
                        onOverview = { published = true })
                }
                assertFalse(published)
            }
        }
    }

    @Test fun untranslatedCheckpointIsRegeneratedRatherThanPublished() = runBlocking {
        val source = "The company has started mass production of new chips."
        val fingerprint = com.dailysatori.service.externalfavorites.sha256Hex(
            "article-v4-brief\n$source\n标题\n\n${config.apiAddress}\n${config.provider}\n${config.modelName}")
        withProcessor({ request ->
            if (system(request).contains("忠实翻译")) translationResponse("公司已经开始批量生产新芯片。")
            else overviewResponse()
        }, prepare = { settings ->
            settings.upsert("article.ai.v3:41", buildJsonObject {
                put("fingerprint", fingerprint)
                put("overview", buildJsonObject { put("title", "芯片量产"); put("summary", source) })
                put("translations", buildJsonObject {
                    put(com.dailysatori.service.externalfavorites.sha256Hex(source), source)
                })
            }.toString())
        }) { processor, _, _ ->
            var summary = ""
            var markdown = ""
            processor.process(41, source, "标题", config,
                onOverview = { summary = it.summary }, onMarkdown = { markdown = it })
            assertFalse(articleNeedsTranslation(summary))
            assertEquals("公司已经开始批量生产新芯片。", markdown)
        }
    }

    @Test fun translationOnlyRunAlsoPublishesTheChineseTitle() = runBlocking {
        withProcessor({ request ->
            when {
                system(request).contains("中文标题译者") -> """{"title":"可靠的软件处理流程"}"""
                system(request).contains("忠实翻译") -> translationResponse("可靠的软件处理流程译文。")
                else -> overviewResponse()
            }
        }) { processor, requests, _ ->
            val source = "This is an English article about reliable software processing and recovery."
            var title = ""
            var markdown = ""
            processor.process(30, source, "Reliable software processing", config,
                keepOverview = true, needsTitle = true, onTitle = { title = it }, onMarkdown = { markdown = it })
            assertEquals("可靠的软件处理流程", title)
            assertEquals("可靠的软件处理流程译文。", markdown)
            assertEquals(2, requests.size)
        }
    }

    @Test fun failedTitleRequestKeepsThePublishedTranslation() = runBlocking {
        withProcessor({ request ->
            if (system(request).contains("中文标题译者")) "invalid json"
            else translationResponse("可靠的软件处理流程译文。")
        }) { processor, _, _ ->
            var markdown = ""
            var title = ""
            assertFailsWith<ArticleAiProcessingException> {
                processor.process(31, "This is an English article about reliable software processing.",
                    "Reliable processing", config, keepOverview = true, needsTitle = true,
                    onTitle = { title = it }, onMarkdown = { markdown = it })
            }
            assertEquals("可靠的软件处理流程译文。", markdown)
            assertEquals("", title)
        }
    }

    @Test fun failedTitleCanBeRetriedWithoutRepeatingTheBodyTranslation() = runBlocking {
        var titleResponse = "invalid json"
        val source = "This is an English article about reliable software processing and recovery."
        withProcessor({ request ->
            if (system(request).contains("中文标题译者")) titleResponse
            else translationResponse("可靠的软件处理流程译文。")
        }) { processor, requests, _ ->
            var markdown = ""
            assertFailsWith<ArticleAiProcessingException> {
                processor.process(32, source, "Reliable software processing", config, keepOverview = true,
                    needsTitle = true, onTitle = {}, onMarkdown = { markdown = it })
            }
            assertEquals("可靠的软件处理流程译文。", markdown)
            titleResponse = """{"title":"可靠的软件处理流程"}"""
            var title = ""
            val paidBefore = requests.size
            processor.process(32, source, "Reliable software processing", config, keepOverview = true,
                needsTitle = true, onTitle = { title = it }, onMarkdown = { markdown = it })
            assertEquals("可靠的软件处理流程", title)
            assertEquals(paidBefore + 1, requests.size, "标题重试不应重复正文翻译")
        }
    }

    @Test fun translationDoesNotPublishRepeatedSeoulBiosysParagraphsOrAccidentalTitle() = runBlocking {
        val original = "Seoul Biosys has commenced the production of micro LEDs that generate white light without rare earth elements. " +
            "The technology enables chips smaller than 100 micrometers without additional packaging."
        val opening = "首尔伟傲世已开始量产白色微型 LED，无需使用稀土材料。"
        val size = "芯片尺寸可小于 100 微米。"
        val title = "无稀土白色微型 LED"
        val repeated = "# $title\n\n$opening\n\n$size # $title\n\n$opening\n\n$size"
        withProcessor({ translationResponse(repeated) }) { processor, _, _ ->
            var translation = ""
            processor.process(46, original, "Seoul Biosys", config,
                keepOverview = true, onMarkdown = { translation = it })
            assertEquals("$opening\n\n$size", translation)
        }
    }

    @Test fun factsOnlyBriefKeepsTheVerifiedSourceWithoutAnalysisColumns() = runBlocking {
        withProcessor({
            """{"title":"平台恢复服务","facts":"平台已恢复服务。根因报告尚未发布。","isNews":true,"eventTime":"10月5日"}"""
        }) { processor, requests, _ ->
            var summary = ""
            processor.process(45, "10月5日，平台已恢复服务。根因报告尚未发布。", "恢复服务", config,
                sourceUrl = "https://example.com/incident", onOverview = { summary = it.summary })
            assertEquals("10月5日\n\n**新闻事实：** 平台已恢复服务。根因报告尚未发布。\n\n来源：[原文](<https://example.com/incident>)", summary)
            assertEquals(1, requests.size)
        }
    }

    @Test fun legacyModelFieldsAreAcceptedWithoutPublishingTheAnalysisColumns() = runBlocking {
        withProcessor({ briefResponse() }) { processor, requests, _ ->
            var summary = ""
            processor.process(20, "10月5日，平台宣布故障恢复，根因报告尚未发布。", "平台故障恢复", config,
                sourceUrl = "https://example.com/incident", onOverview = { summary = it.summary })
            assertTrue(summary.startsWith("10月5日\n\n**新闻事实：**"))
            assertFalse(summary.contains("为什么重要"))
            assertFalse(summary.contains("技术决策"))
            assertTrue(summary.endsWith("来源：[原文](<https://example.com/incident>)"))
            assertTrue(summary.contains("根因报告尚未发布"))
            assertEquals(1, requests.size)
        }
    }

    @Test fun nonNewsBriefUsesCoreContentAndDoesNotInventEventTime() = runBlocking {
        withProcessor({ briefResponse(news = false, time = null) }) { processor, _, _ ->
            var summary = ""
            for (sourceUrl in listOf("", "javascript:alert(1)", "example.com/report")) {
                processor.process(21, "技术文章讲解可靠处理流程。", "可靠处理", config,
                    sourceUrl = sourceUrl, onOverview = { summary = it.summary })
                assertFalse(summary.contains("来源："), "没有合法原文地址时不能构造来源链接")
            }
            assertTrue(summary.startsWith("**核心内容：**"))
            assertFalse(summary.contains("新闻事实"))
            assertFalse(summary.contains("10月5日"))
            assertFalse(summary.contains("javascript:"))
        }
    }

    @Test fun incompleteBriefAndModelInventedLinksAreNotPublished() = runBlocking {
        for (response in listOf("""{"title":"平台恢复","facts":""}""",
            """{"title":"平台恢复","facts":"详情见 https://invented.example/report"}""")) {
            withProcessor({ response }) { processor, _, _ ->
                var published = false
                assertFailsWith<ArticleAiProcessingException> {
                    processor.process(22, "平台恢复服务，根因未披露。", "恢复服务", config,
                        onOverview = { published = true })
                }
                assertFalse(published)
            }
        }
    }

    @Test fun longArticleExtractsFactsBeforeProducingOneConciseSummary() = runBlocking {
        withProcessor({ request ->
            if (system(request).contains("只提取资料中的事实")) factsResponse() else briefResponse()
        }) { processor, requests, _ ->
            processor.process(23, "详细的技术事实。".repeat(1_000) + "\n\n末尾独有结论。", "长文", config)
            val summaries = requests.filter { system(it).contains("通常 2–3 句话") }
            assertEquals(1, summaries.size)
            assertFalse(system(summaries.single()).contains("\"decision\""))
            assertTrue(requests.count { system(it).contains("只提取资料中的事实") } >= 2)
        }
    }

    @Test fun translationKeepsCodeAndDestinationsAndRejectsMissingPlaceholders() {
        val source = "Read [docs](https://example.com/docs).\n\n```kotlin\nprintln(\"English code\")\n```\n\n![图](https://example.com/a.png)"
        val protected = protectArticleMarkdown(source)
        val restored = protected.restore(protected.text.replace("Read", "阅读"))
        assertTrue(restored.contains("println(\"English code\")"))
        assertTrue(restored.contains("https://example.com/docs"))
        assertFailsWith<IllegalArgumentException> { protected.restore("丢失了代码和链接") }
        assertFalse(articleNeedsTranslation("中文技术文章\n\n```kotlin\nThis is English inside code\n```"))
        assertTrue(articleNeedsTranslation("中文标题\n\n" + "This is English body text with many words. ".repeat(10)))
    }

    @Test fun chineseProseWithBareUrlsAndReferenceDefinitionsDoesNotNeedRetranslation() {
        val source = "# 工具说明\n\n使用工具检查项目。\n\n" +
            "https://developer.android.com/studio/command-line/android-skills\n\n" +
            "[documentation]: https://developer.android.com/reference/kotlin/androidx/compose/material3/package-summary"
        assertFalse(articleNeedsTranslation(source))
        assertTrue(articleNeedsTranslation("Install the tool and check your project.\n\n$source"))
        val protected = protectArticleMarkdown(source)
        assertFalse(protected.text.contains("https://"))
        assertEquals(source, protected.restore(protected.text))
    }

    @Test fun shortRepositoryReadmeKeepsCodeAndProseInOneTranslationChunk() {
        val source = "# Android skills\n\nInstall the tool.\n\n```sh\nandroid skills add --all\n```\n\nRead the documentation."
        val chunks = splitArticleTranslationChunks(source)
        assertEquals(1, chunks.size)
        assertTrue(chunks.single().contains("```sh\nandroid skills add --all\n```"))
        assertTrue(chunks.single().endsWith("Read the documentation."))
    }

    @Test fun oldIndexBasedTranslationCheckpointCannotBeAppliedToDifferentChunks() = runBlocking {
        val source = "This is an English article about reliable software processing."
        val fingerprint = com.dailysatori.service.externalfavorites.sha256Hex(
            "article-v4-brief\n$source\n标题\n\n${config.apiAddress}\n${config.provider}\n${config.modelName}")
        withProcessor({ request ->
            if (system(request).contains("忠实翻译")) translationResponse("可靠软件处理的文章译文。")
            else overviewResponse()
        }, prepare = { settings ->
            settings.upsert("article.ai.v3:26", buildJsonObject {
                put("fingerprint", fingerprint)
                put("overview", buildJsonObject { put("title", "已有中文标题"); put("summary", "已有中文摘要。") })
                put("translations", buildJsonObject { put("0", "不能复用的旧分块译文。") })
            }.toString())
        }) { processor, _, _ ->
            var markdown = ""
            processor.process(26, source, "标题", config, onMarkdown = { markdown = it })
            assertEquals("可靠软件处理的文章译文。", markdown)
        }
    }

    @Test fun tokenLimitResponseIsRejectedEvenWhenJsonLooksValid() = runBlocking {
        val response = buildJsonObject {
            put("choices", buildJsonArray { add(buildJsonObject {
                put("finish_reason", "length")
                put("message", buildJsonObject { put("content", "valid-looking content") })
            }) })
        }
        assertFailsWith<IllegalArgumentException> { com.dailysatori.service.ai.extractOpenAiTextCompletionContent(response) }
        Unit
    }

    @Test fun chineseArticleNeedsOnlyOverviewAndKeepsFullOriginal() = runBlocking {
        withProcessor({ overviewResponse() }) { processor, requests, _ ->
            val source = "# 原标题\n\n正文忠实保留。\n\n![图](https://example.com/a.png)"
            var markdown = ""
            processor.process(1, source, "标题", config, onMarkdown = { markdown = it })
            assertEquals(source, markdown)
            assertEquals(1, requests.size)
            assertEquals("disabled", requests.single()["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            assertTrue(prompt(requests.single()).contains("正文忠实保留"))
        }
    }

    @Test fun failedOverviewDoesNotTriggerThreeFallbackRequests() = runBlocking {
        withProcessor({ "invalid json" }) { processor, requests, _ ->
            assertFailsWith<ArticleAiProcessingException> {
                processor.process(2, "这是正文。", "标题", config)
            }
            assertEquals(1, requests.size)
        }
    }

    @Test fun summaryIsPublishedBeforeSlowTranslationAndRetryReusesSuccessfulStages() = runBlocking {
        var failTranslation = true
        var overviewPublished = false
        withProcessor({ request ->
            if (system(request).contains("忠实翻译")) {
                delay(30)
                assertTrue(overviewPublished)
                if (failTranslation) error("network failure")
                translationResponse("这是一段关于软件性能的英文文章译文。")
            } else overviewResponse()
        }) { processor, requests, createProcessor ->
            val source = "This is an English article about software performance and reliable processing."
            assertFailsWith<ArticleAiProcessingException> {
                processor.process(3, source, "English", config, onOverview = { overviewPublished = true })
            }
            assertEquals(2, requests.size)
            failTranslation = false
            val resumed = createProcessor()
            var translated = ""
            resumed.process(3, source, "English", config, onMarkdown = { translated = it })
            assertEquals(3, requests.size, "恢复不能重新生成已成功的摘要")
            assertTrue(translated.contains("译文"))
            assertFalse(translated.contains("DAILY_TRANSLATION_END"))
        }
    }

    @Test fun longArticleSummariesIncludeLastChunkAndResumeWithoutRepeatingSuccessfulChunks() = runBlocking {
        var failLast = true
        val seen = mutableListOf<String>()
        withProcessor({ request ->
            val input = prompt(request)
            seen += input
            if (input.contains("末尾独有结论") && failLast) error("network failure")
            if (system(request).contains("只提取资料中的事实")) factsResponse() else overviewResponse()
        }) { processor, _, createProcessor ->
            val source = "开始内容。".repeat(900) + "\n\n" + "中间内容。".repeat(900) + "\n\n末尾独有结论。"
            assertFailsWith<ArticleAiProcessingException> { processor.process(4, source, "长文", config) }
            val successfulFirstCalls = seen.count { it.contains("开始内容") }
            failLast = false
            createProcessor().process(4, source, "长文", config)
            assertEquals(successfulFirstCalls, seen.count { it.contains("开始内容") })
            assertTrue(seen.any { it.contains("末尾独有结论") })
        }
    }

    @Test fun forcedRunRepeatsRequestsForUnchangedSource() = runBlocking {
        withProcessor({ overviewResponse() }) { processor, requests, _ ->
            processor.process(28, "中文正文。", "标题", config)
            processor.process(28, "中文正文。", "标题", config)
            assertEquals(1, requests.size, "未变化的正文不应重复付费请求")
            processor.process(28, "中文正文。", "标题", config, force = true)
            assertEquals(2, requests.size, "手动刷新必须忽略同内容检查点")
        }
    }

    @Test fun changedSourceInvalidatesCheckpoint() = runBlocking {
        withProcessor({ overviewResponse() }) { processor, requests, _ ->
            processor.process(5, "旧版中文正文。", "标题", config)
            processor.process(5, "新版中文正文。", "标题", config)
            assertEquals(2, requests.size)
            assertTrue(prompt(requests.last()).contains("新版中文正文"))
        }
    }

    @Test fun oldOverviewCheckpointIsRegeneratedWithNewFormat() = runBlocking {
        val source = "中文正文。"
        val fingerprint = com.dailysatori.service.externalfavorites.sha256Hex(
            "article-v3\n$source\n标题\n${config.apiAddress}\n${config.provider}\n${config.modelName}")
        withProcessor({ overviewResponse() }, prepare = { settings ->
            settings.upsert("article.ai.v3:24", buildJsonObject {
                put("fingerprint", fingerprint)
                put("overview", buildJsonObject { put("title", "旧版标题"); put("summary", "旧版普通摘要。") })
            }.toString())
        }) { processor, requests, _ ->
            var summary = ""
            processor.process(24, source, "标题", config, onOverview = { summary = it.summary })
            assertEquals(1, requests.size)
            assertEquals("平台宣布故障恢复，根因报告尚未发布。", articleReaderSummary(summary))
            assertFalse(summary.contains("旧版普通摘要"))
        }
    }

    @Test fun changedSourceUrlDoesNotReuseTheOldSourceLink() = runBlocking {
        withProcessor({ overviewResponse() }) { processor, requests, _ ->
            var summary = ""
            for (url in listOf("https://example.com/old", "https://example.com/new")) {
                processor.process(25, "中文正文。", "标题", config, sourceUrl = url, onOverview = { summary = it.summary })
            }
            assertEquals(2, requests.size)
            assertTrue(summary.contains("https://example.com/new"))
            assertFalse(summary.contains("https://example.com/old"))
        }
    }

    @Test fun truncatedTranslationIsRejectedInsteadOfPublished() = runBlocking {
        withProcessor({ request -> if (system(request).contains("忠实翻译")) "截断的译文" else overviewResponse() }) { processor, _, _ ->
            var published = false
            assertFailsWith<ArticleAiProcessingException> {
                processor.process(6, "This article contains important facts about reliable software systems.", "English", config,
                    onMarkdown = { published = true })
            }
            assertFalse(published)
        }
    }

    @Test fun validJsonMarkedIncompleteCannotPublishPartialTranslation() = runBlocking {
        withProcessor({ request ->
            if (system(request).contains("忠实翻译")) """{"markdown":"只翻译了前半段。","complete":false}"""
            else overviewResponse()
        }) { processor, _, _ ->
            var published = false
            assertFailsWith<ArticleAiProcessingException> {
                processor.process(27, "This article contains important facts about reliable software systems.", "English", config,
                    onMarkdown = { published = true })
            }
            assertFalse(published)
        }
    }

    @Test fun cancellationIsPropagatedWithoutConvertingToFailure() = runBlocking {
        withProcessor({ throw CancellationException("cancelled") }) { processor, _, _ ->
            assertFailsWith<CancellationException> { processor.process(7, "中文正文。", "标题", config) }
        }
    }

    @Test fun goLongArticleRequestsShareOneSessionButOtherArticlesDoNot() = runBlocking {
        val sessions = java.util.Collections.synchronizedList(mutableListOf<String>())
        withProcessor({ request ->
            if (system(request).contains("只提取资料中的事实")) factsResponse() else briefResponse()
        }, observeRequest = { sessions += it.headers["x-opencode-session"].orEmpty() }) { processor, requests, _ ->
            val go = config.copy(apiAddress = "https://opencode.ai/zen/go/v1", provider = "opencode-go", modelName = "glm-5.2")
            processor.process(100, "详细的技术事实。".repeat(1_000), "长文", go)
            assertTrue(requests.size >= 3)
            assertEquals(1, sessions.distinct().size)
            val first = sessions.first()
            assertTrue(first.isNotBlank())
            processor.process(101, "另一篇文章。", "短文", go)
            assertNotEquals(first, sessions.last())
        }
    }

    private suspend fun withProcessor(
        respondText: suspend (JsonObject) -> String,
        prepare: (SettingRepository) -> Unit = {},
        observeRequest: (io.ktor.client.request.HttpRequestData) -> Unit = {},
        test: suspend (ArticleAiProcessor, MutableList<JsonObject>, () -> ArticleAiProcessor) -> Unit,
    ) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val settings = SettingRepository(DailySatoriDatabase(driver))
            prepare(settings)
            val requests = mutableListOf<JsonObject>()
            HttpClient(MockEngine { request ->
                observeRequest(request)
                val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                requests += body
                val content = respondText(body)
                respond(buildJsonObject {
                    put("choices", buildJsonArray { add(buildJsonObject {
                        put("message", buildJsonObject { put("content", content) })
                        put("finish_reason", "stop")
                    }) })
                }.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))
            }).use { client ->
                val ai = AiService(client)
                test(ArticleAiProcessor(ai, settings), requests) { ArticleAiProcessor(ai, settings) }
            }
        }
    }

    private fun overviewResponse() = briefResponse(news = false, time = null)
    private fun translationResponse(markdown: String) = buildJsonObject {
        put("markdown", markdown)
        put("complete", true)
    }.toString()
    private fun factsResponse() = """{"title":"软件性能优化","summary":"保留正文事实并改善处理效率。"}"""
    private fun briefResponse(news: Boolean = true, time: String? = "10月5日") = buildJsonObject {
        put("title", "平台故障已恢复，先检查失败任务")
        put("isNews", news)
        put("eventTime", time?.let(::JsonPrimitive) ?: JsonNull)
        put("facts", "平台宣布故障恢复，根因报告尚未发布。")
        put("importance", "平台故障可能影响任务执行，具体影响仍需核查。")
        put("decision", "建议检查失败任务。")
    }.toString()
    private fun prompt(request: JsonObject) = request["messages"]!!.jsonArray.last().jsonObject["content"]!!.jsonPrimitive.content
    private fun system(request: JsonObject) = request["messages"]!!.jsonArray.first().jsonObject["content"]!!.jsonPrimitive.content
}
