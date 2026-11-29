package com.dailysatori.service.parser

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.platform.FileManager
import com.dailysatori.platform.WebViewLoader
import com.dailysatori.service.ai.*
import com.dailysatori.service.diagnostics.*
import com.dailysatori.service.externalfavorites.XBookmarksConnector
import com.dailysatori.service.externalfavorites.ExternalFavoriteAiOrganizer
import com.dailysatori.service.externalfavorites.ExternalFavoriteImporter
import com.dailysatori.service.externalfavorites.ExternalFavoriteItemDraft
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlin.test.*

class ArticlePipelineRepositoryTest {
    @Test fun failedAiKeepsTheLatestSuccessfulSummary() = runBlocking {
        withArticle { db, articles, id, _ ->
            HttpClient(MockEngine {
                articles.updateAiContent(id, "已经保存的成功摘要。", "已保存标题", null)
                respondCompletion("invalid json")
            }).use { client ->
                assertFailsWith<ArticleAiProcessingException> {
                    parser(db, client).saveWebpage("https://example.com/article", null, null, null, retryOnFailure = true)
                }
                assertEquals("已经保存的成功摘要。", articles.getById(id)?.ai_content)
                assertEquals("已保存标题", articles.getById(id)?.ai_title)
                assertEquals("retrying", articles.getById(id)?.status)
            }
        }
    }

    @Test fun concurrentSavesOfOneArticleShareOneOwner() = runBlocking {
        withArticle { db, articles, id, _ ->
            var requests = 0
            HttpClient(MockEngine {
                requests++
                delay(30)
                respondOverview("文章处理优化", "同一篇文章只处理一次。")
            }).use { client ->
                val service = parser(db, client)
                (1..3).map { async { service.saveWebpage("https://example.com/article", null, null, null) } }.awaitAll()
                assertEquals(1, requests)
                assertEquals("completed", articles.getById(id)?.status)
            }
        }
    }

    @Test fun externalChineseFavoriteUsesOverviewOnlyAndPreservesOriginal() = runBlocking {
        withArticle { db, articles, _, _ ->
            assignBackgroundModel(db)
            val sources = ExternalFavoriteSourceRepository(db)
            val sourceId = sources.save(provider = "x", displayName = "X", accountId = "test", accountName = "test", authJson = "{}")
            val items = ExternalFavoriteItemRepository(db)
            val original = "中文收藏先保存原文，再用一次 AI 请求生成标题和摘要。"
            items.upsertDraft(sourceId, ExternalFavoriteItemDraft("x", "123", "https://x.com/test/status/123",
                "中文收藏", original, "作者", null, null, "{}", contentHash = "a", aiInputHash = "a"))
            ExternalFavoriteImporter(items, articles).importPending()
            var requests = 0
            HttpClient(MockEngine { request ->
                requests++
                val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                assertEquals("background.example", request.url.host)
                assertEquals("deepseek-v4-flash", body["model"]!!.jsonPrimitive.content)
                assertEquals("disabled", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                val system = body["messages"]!!.jsonArray.first().jsonObject["content"]!!.jsonPrimitive.content
                assertFalse(system.contains("\"markdown\""))
                respondOverview("中文收藏处理优化", "先保存完整正文，然后生成标题和摘要。")
            }).use { client ->
                val organizer = ExternalFavoriteAiOrganizer(items, articles, AiConfigService(AIConfigRepository(db)),
                    AiService(client), settingRepo = SettingRepository(db))
                assertEquals(1, organizer.organizePending())
                assertEquals(1, requests)
                val item = items.getBySourceExternalId(sourceId, "123")!!
                assertEquals(original, articles.getById(item.article_id!!)?.ai_markdown_content?.substringAfter("## AI 整理")?.trim())
                val summary = articles.getById(item.article_id!!)?.ai_content.orEmpty()
                assertTrue(summary.contains("**核心内容：**"))
                assertTrue(summary.contains("https://x.com/test/status/123"))
            }
        }
    }

    @Test fun translationOnlyReprocessAddsAChineseDisplayTitle() = runBlocking {
        withArticle { db, articles, _, _ ->
            val body = "The city library reopens on May 13 after repairs.\n\n" +
                "The children's room is on the second floor."
            val translation = "市立图书馆在翻修后于五月十三日重新开放。\n\n儿童阅览室位于二楼。"
            var titleRequests = 0
            HttpClient(MockEngine {
                val request = it.body.toByteArray().decodeToString()
                when {
                    request.contains("中文标题译者") -> {
                        titleRequests++
                        respondCompletion("""{"title":"市立图书馆重新开放"}""")
                    }
                    request.contains("忠实翻译") ->
                        respondCompletion(buildJsonObject { put("complete", true); put("markdown", translation) }.toString())
                    else -> respondOverview("市立图书馆", "图书馆重新开放。")
                }
            }).use { client ->
                val legacy = articles.insert(title = "Historical library notice for readers",
                    url = "https://example.com/historical-title", aiContent = "图书馆将在五月重新开放。",
                    aiMarkdownContent = "图书馆将在五月重新开放。", status = "completed")
                articles.updateOriginalMarkdownContent(legacy, body)
                parser(db, client).reprocessArticle(legacy)
                val saved = assertNotNull(articles.getById(legacy))
                assertEquals("市立图书馆重新开放", saved.ai_title)
                assertEquals(1, titleRequests)
                assertEquals(translation, articleTranslationMarkdown(body, saved.ai_markdown_content))
                assertEquals("图书馆将在五月重新开放。", saved.ai_content)
            }
        }
    }

    @Test fun storedForeignAiTitleIsNotMistakenForAChineseTitle() = runBlocking {
        withArticle { db, articles, _, _ ->
            val body = "The city library reopens on May 13 after repairs.\n\n" +
                "The children's room is on the second floor."
            val translation = "市立图书馆在翻修后于五月十三日重新开放。\n\n儿童阅览室位于二楼。"
            var titleRequests = 0
            HttpClient(MockEngine {
                val request = it.body.toByteArray().decodeToString()
                when {
                    request.contains("中文标题译者") -> {
                        titleRequests++
                        respondCompletion("""{"title":"市立图书馆重新开放"}""")
                    }
                    request.contains("忠实翻译") ->
                        respondCompletion(buildJsonObject { put("complete", true); put("markdown", translation) }.toString())
                    else -> respondOverview("市立图书馆", "图书馆重新开放。")
                }
            }).use { client ->
                val legacy = articles.insert(title = "Historical library notice for readers",
                    aiTitle = "Historical library notice for readers",
                    url = "https://example.com/foreign-ai-title", aiContent = "图书馆将在五月重新开放。",
                    aiMarkdownContent = "图书馆将在五月重新开放。", status = "completed")
                articles.updateOriginalMarkdownContent(legacy, body)
                parser(db, client).reprocessArticle(legacy)
                assertEquals("市立图书馆重新开放", assertNotNull(articles.getById(legacy)).ai_title)
                assertEquals(1, titleRequests)
            }
        }
    }

    @Test fun shortForeignProseTitleIsTranslatedInTheLocalPath() = runBlocking {
        withArticle { db, articles, _, _ ->
            val body = "The city library reopens on May 13 after repairs.\n\n" +
                "The children's room is on the second floor."
            val translation = "市立图书馆在翻修后于五月十三日重新开放。\n\n儿童阅览室位于二楼。"
            var titleRequests = 0
            var translationRequests = 0
            HttpClient(MockEngine {
                val request = it.body.toByteArray().decodeToString()
                when {
                    request.contains("中文标题译者") -> {
                        titleRequests++
                        respondCompletion("""{"title":"市立图书馆今日重新开放"}""")
                    }
                    request.contains("忠实翻译") -> {
                        translationRequests++
                        respondCompletion(buildJsonObject { put("complete", true); put("markdown", translation) }.toString())
                    }
                    else -> respondOverview("市立图书馆", "图书馆重新开放。")
                }
            }).use { client ->
                val article = articles.insert(title = "Library Reopens Today",
                    url = "https://example.com/short-title", status = "completed")
                articles.updateOriginalMarkdownContent(article, body)
                parser(db, client).reprocessArticle(article)
                val saved = assertNotNull(articles.getById(article))
                assertEquals("市立图书馆今日重新开放", saved.ai_title)
                assertEquals(translation, saved.ai_markdown_content)
                assertEquals(1, translationRequests)
                assertEquals(1, titleRequests)
            }
        }
    }

    @Test fun completedTranslationWithForeignDisplayTitleOnlyRequestsTheTitle() = runBlocking {
        withArticle { db, articles, _, _ ->
            val body = "The city library reopens on May 13 after repairs.\n\n" +
                "The children's room is on the second floor."
            val translation = "市立图书馆在翻修后于五月十三日重新开放。\n\n儿童阅览室位于二楼。"
            var titleRequests = 0
            var translationRequests = 0
            HttpClient(MockEngine {
                val request = it.body.toByteArray().decodeToString()
                when {
                    request.contains("中文标题译者") -> {
                        titleRequests++
                        respondCompletion("""{"title":"市立图书馆重新开放"}""")
                    }
                    request.contains("忠实翻译") -> {
                        translationRequests++
                        respondCompletion(buildJsonObject { put("complete", true); put("markdown", translation) }.toString())
                    }
                    else -> respondOverview("市立图书馆", "图书馆重新开放。")
                }
            }).use { client ->
                val legacy = articles.insert(title = "Historical library notice for readers",
                    aiTitle = "Historical library notice for readers",
                    url = "https://example.com/title-only", aiContent = "图书馆将在五月重新开放。",
                    aiMarkdownContent = translation, status = "completed")
                articles.updateOriginalMarkdownContent(legacy, body)
                parser(db, client).reprocessArticle(legacy)
                val saved = assertNotNull(articles.getById(legacy))
                assertEquals("市立图书馆重新开放", saved.ai_title)
                assertEquals(translation, saved.ai_markdown_content)
                assertEquals(1, titleRequests)
                assertEquals(0, translationRequests, "已有译文时只补标题")
            }
        }
    }

    @Test fun importedXBookmarkTranslatesProseWithoutRejectingEnglishAttribution() = runBlocking {
        withArticle { db, articles, _, _ ->
            val id = importMixedXBookmark(db)
            val initial = assertNotNull(articles.getById(id))
            val original = assertNotNull(initial.ai_markdown_content).trim()
            val translated = original
                .replace(xRepositoryDescription, "这款浏览器工具以本地 Markdown 文件保存网页注释，可离线阅读。")
            assertFalse(articleNeedsTranslation(translated), "作者、时间与来源链接不是待翻译的正文")
            var requests = 0
            HttpClient(MockEngine {
                requests++
                val request = it.body.toByteArray().decodeToString()
                assertTrue(request.contains("忠实翻译"))
                respondCompletion(buildJsonObject {
                    val protected = protectArticleMarkdown(original)
                    put("complete", true)
                    put("markdown", protected.values.fold(translated) { text, (marker, value) -> text.replace(value, marker) })
                }.toString())
            }).use { client ->
                val service = parser(db, client)
                assertTrue(articleNeedsTranslation(original))
                service.reprocessArticle(id)
                val saved = assertNotNull(articles.getById(id))
                assertEquals("completed", saved.status)
                assertEquals(original, saved.original_markdown_content)
                assertEquals(translated, articleTranslationMarkdown(original, saved.ai_markdown_content))
                assertEquals(initial.ai_content, saved.ai_content)
                service.reprocessArticle(id)
                assertEquals(1, requests)
            }
        }
    }

    @Test fun mixedXBookmarkTranslatesThroughTheLiveArticlePipeline() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = java.io.File("../.local/ai-test.json")
        require(file.isFile) { "Missing local AI test configuration" }
        val settings = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }
            .getOrElse { error("Invalid local AI test configuration") }
        fun required(key: String): String = settings[key]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: error("Missing AI test setting: $key")
        withArticle { db, articles, _, _ ->
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"))
            configs.setPurposeConfig(AiPurpose.EXTERNAL_CONTENT, configs.getAllSync().maxOf { it.id })
            val id = importMixedXBookmark(db)
            val original = assertNotNull(articles.getById(id)?.ai_markdown_content).trim()
            HttpClient(io.ktor.client.engine.okhttp.OkHttp) {
                install(io.ktor.client.plugins.HttpTimeout) {
                    connectTimeoutMillis = 15_000
                    requestTimeoutMillis = 60_000
                }
            }.use { client ->
                val events = java.util.Collections.synchronizedList(mutableListOf<SafeDiagnosticEvent>())
                val previous = DiagnosticLog.diagnostics
                DiagnosticLog.diagnostics = Diagnostics(DiagnosticSink { events.add(it) })
                try {
                    parser(db, client).reprocessArticle(id)
                } catch (e: Exception) {
                    val status = (e as? AiHttpFailure)?.status ?: "n/a"
                    val failures = events.filter { it.source == DiagnosticSource.PARSER && it.eventCode == DiagnosticCode.OPERATION_FAILED }
                        .map { "${it.attributes["articleStage"]}: ${it.exception.take(4)}" }
                    error("X bookmark processing failed: ${e::class.simpleName}, HTTP $status, stages=$failures")
                } finally {
                    DiagnosticLog.diagnostics = previous
                }
                val saved = assertNotNull(articles.getById(id))
                assertEquals("completed", saved.status)
                assertEquals(original, saved.original_markdown_content)
                val result = assertNotNull(articleTranslationMarkdown(original, saved.ai_markdown_content))
                assertTrue(result.contains(">") && result.contains("https://github.com/example/reading-notes"))
                assertTrue(result.contains("Markdown") && result.contains("离线"))
                assertTrue(result.contains("- 作者：Library Tools Maintainer Team"))
                assertTrue(result.contains(xRepositoryTitle))
            }
        }
    }

    private fun importMixedXBookmark(db: DailySatoriDatabase): Long {
        val source = ExternalFavoriteSourceRepository(db)
            .save(provider = "x", displayName = "X fixture", accountId = "fixture", accountName = "fixture", authJson = "{}")
        val items = ExternalFavoriteItemRepository(db)
        val note = "推荐这个开源阅读工具。\n\n> 说明见 [项目主页](https://github.com/example/reading-notes)。"
        val metadata = buildJsonObject {
            put("url_title", xRepositoryTitle)
            put("url_description", xRepositoryDescription)
        }.toString()
        items.upsertDraft(source, ExternalFavoriteItemDraft("x", "987", "https://x.com/fixture/status/987",
            "开源阅读工具", note, "Library Tools Maintainer Team", 1_700_000_000_000, null, metadata,
            contentHash = "mixed-x", aiInputHash = "mixed-x"))
        ExternalFavoriteImporter(items, ArticleRepository(db)).importPending()
        return assertNotNull(items.getBySourceExternalId(source, "987")?.article_id)
    }

    private val xRepositoryTitle = "GitHub - example/reading-notes"
    private val xRepositoryDescription =
        "The browser tool saves page annotations in local Markdown files so readers can use them offline."

    @Test fun deletingArticleRemovesItsAiCheckpoint() = runBlocking {
        withArticle { db, articles, id, _ ->
            val settings = SettingRepository(db)
            settings.upsert("article.ai.v3:$id", "private generated data")
            articles.delete(id)
            assertNull(settings.get("article.ai.v3:$id"))
            assertNull(articles.getById(id))
        }
    }
    @Test fun queuedSaveWaitsForItsOwnAiCompletion() = runBlocking {
        withArticle { db, articles, firstId, original ->
            val ids = listOf(firstId) + (2..3).map { index ->
                articles.createPendingFromUrl("https://example.com/article$index").also {
                    articles.updateOriginalMarkdownContent(it, original)
                }
            }
            HttpClient(MockEngine {
                delay(60)
                respondOverview("文章处理优化", "排队的文章也必须完成 AI 处理。")
            }).use { client ->
                val service = parser(db, client)
                ids.map { id -> async {
                    service.saveWebpage(articles.getById(id)!!.url!!, null, null, null)
                } }.awaitAll()
                ids.forEach { assertEquals("completed", articles.getById(it)?.status, "save 返回时该文章必须已经完成") }
            }
        }
    }
    @Test fun savesFullOriginalAndOverviewWithoutWaitingForCover() = runBlocking {
        withArticle { db, articles, id, original ->
            assignBackgroundModel(db)
            var scheduled = 0
            var requests = 0
            HttpClient(MockEngine {
                requests++
                assertEquals("/v1/chat/completions", it.url.encodedPath)
                assertEquals("background.example", it.url.host)
                val body = Json.parseToJsonElement(it.body.toByteArray().decodeToString()).jsonObject
                assertEquals("deepseek-v4-flash", body["model"]!!.jsonPrimitive.content)
                assertEquals("disabled", body["thinking"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                respondOverview("文章处理优化", "全文先保存，再生成标题和摘要。")
            }).use { client ->
                articles.fillCoverImageUrlIfMissing(id, "https://example.com/cover.jpg")
                parser(db, client, ArticleCoverScheduler { scheduled++ }).saveWebpage("https://example.com/article", null, null, null)
                val saved = articles.getById(id)!!
                assertEquals("completed", saved.status)
                assertEquals(original, saved.original_markdown_content)
                assertEquals(original, saved.ai_markdown_content)
                assertTrue(saved.ai_content.orEmpty().startsWith("**核心内容：** 全文先保存，再生成标题和摘要。"))
                assertTrue(saved.ai_content.orEmpty().endsWith("来源：[原文](<https://example.com/article>)"))
                assertEquals(1, requests)
                assertEquals(1, scheduled)
                assertNull(saved.cover_image)
            }
        }
    }

    @Test fun englishBodyIsTranslatedOnSaveAndLegacySummaryIsKeptDuringBackfill() = runBlocking {
        withArticle { db, articles, id, _ ->
            val body = "The city library reopens on May 13.\n\nThe children's room is on the second floor."
            val translation = "市立图书馆将于五月十三日重新开放。\n\n儿童阅览室位于二楼。"
            val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
            var translationResponse = translation
            HttpClient(MockEngine {
                val request = it.body.toByteArray().decodeToString()
                when {
                    request.contains("中文标题译者") -> {
                        calls.add("title")
                        respondCompletion("""{"title":"历史图书馆公告"}""")
                    }
                    request.contains("忠实翻译") -> {
                        calls.add("translation")
                        if (translationResponse.isBlank()) respondCompletion("invalid json")
                        else respondCompletion(buildJsonObject { put("complete", true); put("markdown", translationResponse) }.toString())
                    }
                    else -> {
                        calls.add("overview")
                        respondOverview("市立图书馆", "图书馆即将重新开放。")
                    }
                }
            }).use { client ->
                val service = parser(db, client)
                articles.updateOriginalMarkdownContent(id, body)
                service.saveWebpage("https://example.com/article", null, "市立图书馆", null)
                val saved = assertNotNull(articles.getById(id))
                assertEquals(body, saved.original_markdown_content)
                assertEquals(translation, saved.ai_markdown_content)
                assertNull(saved.ai_content)
                assertEquals(listOf("translation"), calls.toList())

                val legacy = articles.insert(title = "Historical library notice", url = "https://example.com/historical",
                    aiContent = "图书馆将在五月重新开放。", aiMarkdownContent = "图书馆将在五月重新开放。", status = "completed")
                articles.updateOriginalMarkdownContent(legacy, body)
                calls.clear()
                service.reprocessArticle(legacy)
                val repaired = assertNotNull(articles.getById(legacy))
                assertEquals("completed", repaired.status)
                assertEquals("图书馆将在五月重新开放。", repaired.ai_content)
                assertEquals(body, repaired.original_markdown_content)
                assertEquals(translation, articleTranslationMarkdown(body, repaired.ai_markdown_content))
                assertEquals(listOf("translation", "title"), calls.toList())
                service.reprocessArticle(legacy)
                assertEquals(listOf("translation", "title"), calls.toList())

                translationResponse = "市立图书馆将于五月十三日恢复开放。儿童阅览室设在二层。"
                service.reprocessArticle(legacy, retranslate = true)
                val replacement = translationResponse
                assertEquals(replacement, articles.getById(legacy)?.ai_markdown_content)
                translationResponse = ""
                assertFailsWith<ArticleAiProcessingException> { service.reprocessArticle(legacy, retranslate = true) }
                val failed = assertNotNull(articles.getById(legacy))
                assertEquals(replacement, failed.ai_markdown_content)
                assertEquals(repaired.ai_content, failed.ai_content)
                assertEquals(body, failed.original_markdown_content)
                assertEquals(listOf("translation", "title", "translation", "translation"), calls.toList())
            }
        }
    }

    @Test fun shortChineseBodyNeedsNoAiAndKeepsFullText() = runBlocking {
        withArticle { db, articles, id, _ ->
            val body = "市立图书馆将于五月十三日重新开放，现有借书证继续有效。"
            articles.updateOriginalMarkdownContent(id, body)
            HttpClient(MockEngine { error("Short Chinese does not need payment") }).use { client ->
                parser(db, client).saveWebpage("https://example.com/article", null, "English title", null)
                val saved = assertNotNull(articles.getById(id))
                assertEquals("completed", saved.status)
                assertNull(saved.ai_content)
                assertEquals(body, saved.ai_markdown_content)
            }
        }
    }

    @Test fun missingArticleAiConfigPausesTheSaveInsteadOfRetrying() = runBlocking {
        withArticleWithoutAiConfig { db, articles, id, original ->
            HttpClient(MockEngine { error("No AI request is sent without configuration") }).use { client ->
                assertEquals(id, parser(db, client).saveWebpage(
                    "https://example.com/article", null, null, null, retryOnFailure = true))
                val saved = assertNotNull(articles.getById(id))
                assertEquals(ARTICLE_STATUS_PAUSED_CONFIGURATION, saved.status)
                assertEquals(original, saved.original_markdown_content)
                assertEquals(original, saved.ai_markdown_content)
                assertNull(saved.ai_content)
                assertNull(saved.ai_title)
            }
        }
    }

    @Test fun explicitReprocessWithoutConfigDoesNotReportSuccessOrLeaveMappingRunning() = runBlocking {
        withArticleWithoutAiConfig { db, articles, id, original ->
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "Technology", "https://example.com/feed", "", true)
            val mappings = RemoteArticleSyncRepository(db)
            mappings.upsertMapping(sources.getEnabled().single().id, 1, id, "https://example.com/article", "2026-11-29", 1)
            mappings.recordSourceSnapshot(id, "source-hash", requiresProcessing = true)
            HttpClient(MockEngine { error("No AI request is sent without configuration") }).use { client ->
                assertFailsWith<ArticleAiConfigurationMissingException> {
                    parser(db, client, remoteSync = mappings).reprocessArticle(id)
                }
            }
            assertEquals(REMOTE_PROCESSING_FAILED, mappings.findByArticleId(id)?.processing_state)
            assertEquals(ARTICLE_STATUS_PAUSED_CONFIGURATION, articles.getById(id)?.status)
            assertEquals(original, articles.getById(id)?.original_markdown_content)
        }
    }

    @Test fun configuredArticleAiResumesTheSavedBodyWithoutFetchingAgain() = runBlocking {
        withArticleWithoutAiConfig { db, articles, id, _ ->
            val body = "The kido runtime boots a Linux VM in under a second."
            val translation = "kido 运行时能在一秒内启动 Linux 虚拟机。"
            articles.updateOriginalMarkdownContent(id, body)
            articles.update(id, "Kido Runtime Preview", null, null, body, "https://example.com/article",
                0L, null, "pending", null, null, null)
            HttpClient(MockEngine { error("No AI request is sent without configuration") }).use { client ->
                parser(db, client).saveWebpage("https://example.com/article", null, null, null, retryOnFailure = true)
            }
            assertEquals(ARTICLE_STATUS_PAUSED_CONFIGURATION, articles.getById(id)?.status)

            AIConfigRepository(db).insert("deepseek", "https://example.com/v1", "test-key", "deepseek-flash", isDefault = 1)
            HttpClient(MockEngine { request ->
                val text = request.body.toByteArray().decodeToString()
                when {
                    text.contains("中文标题译者") -> respondCompletion("""{"title":"kido 运行时预览"}""")
                    text.contains("忠实翻译") -> respondCompletion(
                        buildJsonObject { put("complete", true); put("markdown", translation) }.toString())
                    else -> respondCompletion("""{"title":"kido 运行时","facts":"kido 运行时可在不到一秒内启动 Linux 虚拟机。"}""")
                }
            }).use { client ->
                // The reading entry reprocesses the saved body; it must not fetch the page again.
                parser(db, client).reprocessArticle(id)
                val saved = assertNotNull(articles.getById(id))
                assertEquals("completed", saved.status)
                assertEquals(translation, saved.ai_markdown_content)
                assertEquals("kido 运行时预览", saved.ai_title)
                assertEquals(body, saved.original_markdown_content)
            }
        }
    }

    @Test fun aiFailureKeepsOriginalAndDoesNotPretendToBeCompleted() = runBlocking {
        withArticle { db, articles, id, original ->
            HttpClient(MockEngine { respondCompletion("invalid json") }).use { client ->
                assertFailsWith<ArticleAiProcessingException> {
                    parser(db, client).saveWebpage("https://example.com/article", null, null, null, retryOnFailure = true)
                }
                val saved = articles.getById(id)!!
                assertEquals("retrying", saved.status)
                assertEquals(original, saved.original_markdown_content)
                assertEquals(original, saved.ai_markdown_content)
                assertNull(saved.ai_content)
            }
        }
    }

    @Test fun changedOriginalCancelsStaleResultBeforeItCanOverwriteNewContent() = runBlocking {
        withArticle { db, articles, id, _ ->
            HttpClient(MockEngine {
                articles.updateOriginalMarkdownContent(id, "新版正文，旧任务不能覆盖。")
                respondOverview("旧版标题", "旧版摘要。")
            }).use { client ->
                assertFailsWith<CancellationException> {
                    parser(db, client).saveWebpage("https://example.com/article", null, null, null)
                }
                assertEquals("新版正文，旧任务不能覆盖。", articles.getById(id)?.original_markdown_content)
                assertNull(articles.getById(id)?.ai_content)
            }
        }
    }

    @Test fun coverWriteNeverChangesAiStatusAndIgnoresOutdatedUrl() = runBlocking {
        withArticle { _, articles, id, _ ->
            articles.fillCoverImageUrlIfMissing(id, "https://example.com/new.jpg")
            articles.updateStatus(id, "completed")
            articles.updateCoverIfUrlMatches(id, "https://example.com/old.jpg", "old.png")
            assertNull(articles.getById(id)?.cover_image)
            articles.updateCoverIfUrlMatches(id, "https://example.com/new.jpg", "new.png")
            assertEquals("new.png", articles.getById(id)?.cover_image)
            assertEquals("completed", articles.getById(id)?.status)
        }
    }

    private suspend fun withArticleWithoutAiConfig(
        test: suspend (DailySatoriDatabase, ArticleRepository, Long, String) -> Unit,
    ) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val id = articles.createPendingFromUrl("https://example.com/article")
            val original = "# 中文文章\n\n" + "完整保存正文。".repeat(500) + "\n\n末尾结论。"
            articles.updateOriginalMarkdownContent(id, original)
            test(db, articles, id, original)
        }
    }

    private suspend fun withArticle(test: suspend (DailySatoriDatabase, ArticleRepository, Long, String) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val id = articles.createPendingFromUrl("https://example.com/article")
            val original = "# 中文文章\n\n" + "完整保存正文。".repeat(500) + "\n\n末尾结论。"
            articles.updateOriginalMarkdownContent(id, original)
            val configs = AIConfigRepository(db)
            configs.insert("deepseek", "https://example.com/v1", "test-key", "deepseek-flash", isDefault = 1)
            test(db, articles, id, original)
        }
    }

    private fun parser(
        db: DailySatoriDatabase, client: HttpClient, covers: ArticleCoverScheduler = ArticleCoverScheduler {},
        remoteSync: RemoteArticleSyncRepository? = null,
    ) =
        WebpageParserService(ArticleRepository(db), TagRepository(db), ImageRepository(db), AiService(client),
            AiConfigService(AIConfigRepository(db)), WebViewLoader(), FileManager(), client,
            ExternalFavoriteSourceRepository(db), XBookmarksConnector(),
            settingRepo = SettingRepository(db), coverScheduler = covers, remoteArticleSyncRepo = remoteSync)

    private fun MockRequestHandleScope.respondCompletion(content: String) = respond(buildJsonObject {
        put("choices", buildJsonArray { add(buildJsonObject {
            put("message", buildJsonObject { put("content", content) })
            put("finish_reason", "stop")
        }) })
    }.toString(), headers = headersOf(HttpHeaders.ContentType, "application/json"))

    private fun MockRequestHandleScope.respondOverview(title: String, facts: String) = respondCompletion(buildJsonObject {
        put("title", title)
        put("facts", facts)
        put("importance", "保存的原文可在处理过程中阅读。")
        put("decision", "可先阅读原文，再查看处理结果。")
        put("isNews", false)
    }.toString())

    private fun assignBackgroundModel(db: DailySatoriDatabase) {
        val configs = AIConfigRepository(db)
        configs.insert("opencode-go", "https://background.example/v1", "test-token", "deepseek-v4-flash")
        val id = configs.getAllSync().single { it.model_name == "deepseek-v4-flash" }.id
        configs.setPurposeConfig(AiPurpose.EXTERNAL_CONTENT, id)
    }

    private object PlainCipher : SecretValueCipher {
        override fun encrypt(value: String) = value
        override fun decrypt(value: String) = value
        override fun isEncrypted(value: String) = false
    }
}
