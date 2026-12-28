package com.dailysatori.service.hotnews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.unifiednews.UnifiedNewsSourceItem
import com.dailysatori.service.unifiednews.UnifiedNewsSourceType
import com.dailysatori.service.unifiednews.prepareUnifiedNewsSources
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.Clock
import kotlin.test.*

class HotNewsServiceTest {
    @Test fun manualRefreshDuringMaintenanceDoesNotQueueASecondFetch() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var requests = 0
            HttpClient(MockEngine {
                requests++
                started.complete(Unit)
                release.await()
                respond("""<rss version="2.0"><channel><title>榜单</title></channel></rss>""")
            }).use { http ->
                val settings = SettingRepository(DailySatoriDatabase(driver)).apply {
                    addHotNewsSourcesForTesting(HotNewsPlatform.V2EX)
                }
                val store = HotNewsStore(settings)
                store.configure(HotNewsPlatform.V2EX, true, HotNewsPlatform.V2EX.defaultFeedUrl)
                val service = HotNewsService(HotNewsClient(http), store, { it })
                val owner = async { service.refreshStale(30 * 60_000L) }
                try {
                    withTimeout(3_000) { started.await() }
                    withTimeout(3_000) { service.refresh(HotNewsPlatform.V2EX, force = true) }
                    assertEquals(1, requests)
                    assertFalse(owner.isCompleted)
                } finally {
                    release.complete(Unit)
                }
                owner.await()
                assertEquals(1, requests)
            }
        }
    }

    @Test fun hackerNewsConfiguredRssKeepsSubscriptionOrderAndNoDirectApi() = runBlocking {
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            requests += request.url.toString()
            respond("""<rss version="2.0"><channel>
                <item><guid>11</guid><title>A document tool</title><link>https://example.com/a</link><description>Body 11</description></item>
                <item><guid>13</guid><title>Ask HN: Reading tools</title><link>https://news.ycombinator.com/item?id=13</link><description>Body 13</description></item>
            </channel></rss>""")
        })
        val items = HotNewsClient(client).fetch(
            HotNewsPlatform.HACKER_NEWS,
            "https://feed.example/hackernews.rss",
        )
        assertEquals(listOf(1, 2), items.map { it.rank })
        assertTrue(items.all { it.fromFeed })
        assertEquals(listOf("https://feed.example/hackernews.rss"), requests)
        client.close()
    }

    @Test fun failedRefreshRetainsChineseCacheAndUnchangedContentIsNotTranslatedAgain() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            var fail = false
            var translations = 0
            val http = HttpClient(MockEngine {
                if (fail) respond("unavailable", HttpStatusCode.ServiceUnavailable)
                else respond("""<rss version="2.0"><channel><item><guid>8</guid>
                    <title>A personal reading tool</title><link>https://v2ex.com/t/8</link>
                    <description>Body</description></item></channel></rss>""")
            })
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            store.configure(HotNewsPlatform.V2EX, true, HotNewsPlatform.V2EX.defaultFeedUrl)
            val service = HotNewsService(HotNewsClient(http), store, { items ->
                translations++
                items.map { it.copy(chineseTitle = "一个个人阅读工具", chineseSummary = "整理个人阅读资料") }
            })
            service.refresh(HotNewsPlatform.V2EX, force = true)
            service.refresh(HotNewsPlatform.V2EX, force = true)
            assertEquals(1, translations)
            fail = true
            service.refresh(HotNewsPlatform.V2EX, force = true)
            val board = service.boards.value.first { it.platform == HotNewsPlatform.V2EX }
            assertEquals("一个个人阅读工具", board.items.single().chineseTitle)
            assertEquals(HotNewsError.FETCH_FAILED, board.error)
            assertFalse(board.refreshing)
            assertEquals("一个个人阅读工具", store.load(HotNewsPlatform.V2EX)!!.items.single().chineseTitle)
            http.close()
        }
    }

    @Test fun translationCannotReplaceIdentityAndMustContainChinese() {
        val items = listOf(HotNewsItem("1", HotNewsPlatform.HACKER_NEWS, 1, "Reading tools", "https://example.com"))
        val result = parseHotNewsTranslations("""[{"id":"hackernews:1","title":"中文阅读工具","summary":""}]""", items)
        assertEquals("https://example.com", result.single().url)
        assertEquals("中文阅读工具", result.single().chineseTitle)
        assertFailsWith<IllegalArgumentException> {
            parseHotNewsTranslations("""[{"id":"hackernews:1","title":"Still English","summary":""}]""", items)
        }
        assertFailsWith<IllegalArgumentException> {
            parseHotNewsTranslations("""[{"id":"2","title":"错误条目","summary":""}]""", items)
        }
    }

    @Test fun repositoryWithoutDescriptionGetsAFactualChineseLabelWithoutAi() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val configs = com.dailysatori.data.repository.AIConfigRepository(DailySatoriDatabase(driver))
            HttpClient(MockEngine { error("Repository metadata does not need an AI request") }).use { http ->
                val input = HotNewsItem("android/skills", HotNewsPlatform.GITHUB, 1, "android/skills",
                    "https://github.com/android/skills")
                val translator = HotNewsTranslator(com.dailysatori.service.ai.AiService(http),
                    com.dailysatori.service.ai.AiConfigService(configs))
                val result = translator.translate(listOf(input)).single()
                assertEquals("android/skills：代码仓库", result.chineseTitle)
                assertEquals("", result.chineseSummary)
                assertEquals(input.identity, result.identity)
                assertEquals(input.url, result.url)
            }
        }
    }

    @Test fun versionedNameWithOnlyReferencesGetsAFactualLabelWithoutInventingFacts() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val configs = com.dailysatori.data.repository.AIConfigRepository(DailySatoriDatabase(driver))
            HttpClient(MockEngine { error("A versioned name and reference links need no AI request") }).use { http ->
                val input = HotNewsItem("50129045", HotNewsPlatform.HACKER_NEWS, 1, "DeepSeek-v4.1-Flash-1017",
                    "https://example.com/model", "[https://example.com/source](https://example.com/source)")
                val translator = HotNewsTranslator(com.dailysatori.service.ai.AiService(http),
                    com.dailysatori.service.ai.AiConfigService(configs))
                val result = translator.translate(listOf(input)).single()
                assertEquals("热榜条目：DeepSeek-v4.1-Flash-1017", result.chineseTitle)
                assertEquals(input.description, result.chineseSummary)
                assertEquals(input.identity, result.identity)
                assertEquals(input.url, result.url)
                val prose = input.copy(originalTitle = "Why DeepSeek-v4.1 matters")
                assertFailsWith<HotNewsAiNotConfigured> { translator.translate(listOf(prose)) }
                val described = input.copy(description = "A model for solving reasoning tasks")
                assertFailsWith<HotNewsAiNotConfigured> { translator.translate(listOf(described)) }
            }
        }
    }

    @Test fun standaloneProductNameGetsNeutralLabelButProseStillRequiresTranslation() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val configs = com.dailysatori.data.repository.AIConfigRepository(DailySatoriDatabase(driver))
            HttpClient(MockEngine { error("A standalone name supplies no prose to translate") }).use { http ->
                val translator = HotNewsTranslator(com.dailysatori.service.ai.AiService(http),
                    com.dailysatori.service.ai.AiConfigService(configs))
                val input = HotNewsItem("1", HotNewsPlatform.HACKER_NEWS, 1, "RepRapmicron", "https://example.com/project")
                for (description in listOf("", "https://example.com/reference")) {
                    val result = translator.translate(listOf(input.copy(description = description))).single()
                    assertEquals("热榜条目：RepRapmicron", result.displayTitle)
                    assertEquals(description, result.chineseSummary)
                    assertEquals(input.url, result.url)
                }
                assertFailsWith<HotNewsAiNotConfigured> {
                    translator.translate(listOf(input.copy(originalTitle = "Why RepRapmicron matters")))
                }
                assertFailsWith<HotNewsAiNotConfigured> {
                    translator.translate(listOf(input.copy(description = "An open source printing platform")))
                }
                assertFailsWith<HotNewsAiNotConfigured> {
                    translator.translate(listOf(input.copy(originalTitle = "Superconductivity")))
                }
            }
        }
    }

    @Test fun chineseTechnologyTitlesCanRetainRepositoryAndProductNames() {
        assertTrue(isChineseHotNewsText("microsoft/markitdown：将文档转成 Markdown"))
        assertTrue(isChineseHotNewsText("用 Python 实现本地阅读工具"))
        assertFalse(isChineseHotNewsText("Building a local-first reading tool"))
        assertFalse(isChineseHotNewsText("Reading tools for organizing documents 中文"))
    }

    @Test fun hotNewsAndExistingNewsMergeWhenOnlyTheUrlFragmentOrTrailingSlashDiffers() {
        val news = UnifiedNewsSourceItem("R1", UnifiedNewsSourceType.REMOTE_ARTICLE,
            sourceUrl = "https://example.com/article/", title = "文档整理工具", summary = "原有新闻摘要", content = "原有新闻提供的完整正文。".repeat(10))
        val hot = UnifiedNewsSourceItem("H1", UnifiedNewsSourceType.HOT_NEWS,
            sourceUrl = "https://example.com/article#discussion", title = "同一工具登上热榜", summary = "热点简介", content = "热榜中的简短介绍。".repeat(5))
        val result = prepareUnifiedNewsSources(listOf(news, hot))
        assertEquals(listOf(news), result)
    }

    @Test fun summaryUsesRecentReadableSourcesAndExcludesTitleOnlyOrStaleEntries() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            store.configure(HotNewsPlatform.V2EX, true, HotNewsPlatform.V2EX.defaultFeedUrl)
            store.configure(HotNewsPlatform.HACKER_NEWS, true, HotNewsPlatform.HACKER_NEWS.defaultFeedUrl)
            val now = Clock.System.now().toEpochMilliseconds()
            val body = "这是来源中真实可阅读的文章正文，说明了工具如何保存资料，以及整理阅读内容和导出文档的具体方式。"
            val readable = HotNewsItem("8", HotNewsPlatform.V2EX, 1, "本地阅读工具", "https://v2ex.com/t/8", originalContent = body)
            store.save(HotNewsBoard(HotNewsPlatform.V2EX, listOf(readable), now))
            store.save(HotNewsBoard(HotNewsPlatform.GITHUB, listOf(
                HotNewsItem("acme/docs", HotNewsPlatform.GITHUB, 1, "只有标题的文档工具", "https://github.com/acme/docs")), now))
            store.save(HotNewsBoard(HotNewsPlatform.HACKER_NEWS, listOf(
                readable.copy(id = "9", platform = HotNewsPlatform.HACKER_NEWS)), now - 25 * 60 * 60_000L))
            HttpClient(MockEngine { respond("unavailable", HttpStatusCode.ServiceUnavailable) }).use { http ->
                val service = HotNewsService(HotNewsClient(http), store, { it })
                val sources = service.summarySources()
                assertEquals(listOf("v2ex:8"), sources.map { it.sourceFilename })
                assertTrue(sources.single().content.contains(body))
                assertEquals(body, sources.single().summary)
                assertEquals(HotNewsError.FETCH_FAILED, service.boards.value.first { it.platform == HotNewsPlatform.HACKER_NEWS }.error)
            }
        }
    }

    @Test fun cancellationIsPropagatedAndDoesNotMarkTheCacheAsFailed() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            store.configure(HotNewsPlatform.V2EX, true, HotNewsPlatform.V2EX.defaultFeedUrl)
            val cached = HotNewsItem("8", HotNewsPlatform.V2EX, 1, "阅读工具", "https://v2ex.com/t/8")
            store.save(HotNewsBoard(HotNewsPlatform.V2EX, listOf(cached), 1000))
            HttpClient(MockEngine { throw CancellationException("cancelled") }).use { http ->
                val service = HotNewsService(HotNewsClient(http), store, { it })
                assertFailsWith<CancellationException> { service.refresh(HotNewsPlatform.V2EX, force = true) }
                val board = service.boards.value.first { it.platform == HotNewsPlatform.V2EX }
                assertEquals(listOf(cached), board.items)
                assertNull(board.error)
                assertFalse(board.refreshing)
            }
        }
    }
}
