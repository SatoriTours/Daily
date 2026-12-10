package com.dailysatori.service.parser

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleBodyText
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.hasUsableBody
import com.dailysatori.service.assistant.AssistantLinkLocator
import com.dailysatori.service.assistant.AssistantPrivacyRepository
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArticleBodyRefetchTest {
    private val reportBody = buildString {
        appendLine("## Introduction")
        appendLine()
        repeat(40) {
            appendLine("In 2026 the ecosystem processed about 3.1 quadrillion tokens, and this paragraph reports what changed in real deployments across the year.")
        }
    }

    private fun page(content: String?) = ExtractedContent(
        title = "State of AI 2026", content = content, htmlContent = null, coverImageUrl = null,
    )

    /** A single-candidate fetch, matching the previous behaviour of every single-page case. */
    private fun extracted(content: String?) = listOf(page(content))

    private fun env(block: suspend (ArticleRepository, JdbcSqliteDriver, DailySatoriDatabase) -> Unit) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            block(ArticleRepository(DailySatoriDatabase(driver)), driver, DailySatoriDatabase(driver))
        }
    }

    private fun metadataArticle(articles: ArticleRepository, url: String): Long =
        articles.insert(url = url, title = "State of AI, 2026", status = "completed")

    @Test
    fun fetchesTheArticleUrlIntoTheSameRecordWithoutTouchingOtherFields() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://openrouter.ai/state-of-ai/2026")
        driver.execute(null, "UPDATE article SET is_favorite=1, comment='我的笔记', original_markdown_content=" +
            "'Article URL: https://openrouter.ai/state-of-ai/2026\nComments URL: https://news.example.com/item?id=1\n" +
            "Points: 523 # Comments: 173' WHERE id=$id", 0)
        val before = articles.getById(id)!!
        val requested = mutableListOf<String>()
        val result = ArticleBodyRefetch(articles).fetch(id) { url ->
            requested += url
            extracted(reportBody)
        }
        assertEquals(ArticleBodyRefetchResult.Fetched(id), result)
        assertEquals(listOf("https://openrouter.ai/state-of-ai/2026"), requested, "只应抓文章链接，不抓评论链接")
        val after = articles.getById(id)!!
        assertEquals(id, after.id, "必须写回同一条记录")
        assertEquals(before.title, after.title)
        assertEquals(before.is_favorite, after.is_favorite)
        assertEquals(before.comment, after.comment, "笔记不能被覆盖")
        assertEquals(before.source_type, after.source_type)
        assertEquals(before.origin_cloud_denied, after.origin_cloud_denied, "抓取不得改变来源云权限")
        assertTrue(after.original_markdown_content!!.contains("3.1 quadrillion tokens"), "正文必须写入并含真实段落")
        assertTrue(after.hasUsableBody())
        assertEquals(0, com.dailysatori.service.assistant.AssistantStore(driver)
            .rows("SELECT 1 FROM async_task") { 1 }.size, "本地补抓不得创建 AI 任务")
        assertTrue(AssistantLinkLocator(driver, AssistantPrivacyRepository(driver))
            .facts("https://openrouter.ai/state-of-ai/2026").text.contains("正文可读"))
        val read = AssistantDataGateway(driver).read("article", id.toString())
        assertTrue(read["content"]!!.jsonPrimitive.content.contains("quadrillion"))
    }

    @Test
    fun previewOrVerificationPageNeverOverwritesAndReportsTheRealReason() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/preview-only")
        val metadata = "Article URL: https://example.com/preview-only\nComments URL: https://news.example.com/x\nPoints: 5"
        driver.execute(null, "UPDATE article SET original_markdown_content=?", 1) { bindString(0, metadata) }
        listOf(
            page("Article URL: https://example.com/preview-only\nComments URL: https://news.example.com/x\nPoints: 5 # Comments: 1"),
            page("Just a moment... Enable JavaScript and cookies to continue. Checking your browser before accessing."),
            page("<html><body>Verifying you are human</body></html>"),
        ).forEach { only ->
            val result = ArticleBodyRefetch(articles).fetch(id) { listOf(only) }
            assertTrue(result is ArticleBodyRefetchResult.Failed, result.toString())
            assertTrue((result as ArticleBodyRefetchResult.Failed).reason.contains("已保留原有内容"))
            assertEquals(metadata, articles.getById(id)!!.original_markdown_content, "失败不得覆盖旧内容")
        }
    }

    @Test
    fun repeatAndRaceAreIdempotent() = env { articles, _, _ ->
        val id = metadataArticle(articles, "https://example.com/repeat")
        var calls = 0
        val first = ArticleBodyRefetch(articles).fetch(id) { calls++; extracted(reportBody) }
        assertEquals(ArticleBodyRefetchResult.Fetched(id), first)
        val second = ArticleBodyRefetch(articles).fetch(id) { calls++; extracted(reportBody) }
        assertEquals(ArticleBodyRefetchResult.AlreadyHasBody, second)
        assertEquals(1, calls, "已有正文时不再抓取")
        val body = articles.getById(id)!!.original_markdown_content
        val third = ArticleBodyRefetch(articles).fetch(id) { extracted("Article URL: https://example.com/repeat") }
        assertTrue(third is ArticleBodyRefetchResult.AlreadyHasBody)
        assertEquals(body, articles.getById(id)!!.original_markdown_content)
    }

    @Test
    fun restrictedOriginKeepsCloudBlockedAfterASuccessfulFetch() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/restricted-refetch")
        driver.execute(null, "UPDATE article SET source_type='remote_news', origin_cloud_denied=1, " +
            "original_markdown_content='Article URL: https://example.com/restricted-refetch\nPoints: 2' WHERE id=$id", 0)
        assertEquals(ArticleBodyRefetchResult.Fetched(id), ArticleBodyRefetch(articles).fetch(id) { extracted(reportBody) })
        val stored = articles.getById(id)!!
        assertEquals(1L, stored.origin_cloud_denied, "抓取成功也不得放开云权限")
        assertFalse(ArticleBodyText.isMetadataOnly(stored.original_markdown_content))
        val gateway = AssistantDataGateway(driver)
        assertEquals("not_found", gateway.read("article", id.toString()).jsonObject["error"]!!.jsonPrimitive.content)
    }

    @Test
    fun concurrentWriteDuringTheFetchIsNeverOverwritten() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/race")
        driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/race' WHERE id=$id", 0)
        val winner = "## 原文\n\n" + "竞争写入的正文段落。".repeat(30)
        val result = ArticleBodyRefetch(articles).fetch(id) {
            articles.updateOriginalMarkdownContent(id, winner)
            extracted(reportBody)
        }
        assertEquals(ArticleBodyRefetchResult.AlreadyHasBody, result, "抢写不能被当成成功")
        assertEquals(winner, articles.getById(id)!!.original_markdown_content, "竞争写入的正文不能被覆盖")
    }

    @Test
    fun lostRaceWithoutUsableBodyReportsFailureAndKeepsTheNewValue() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/race-metadata")
        driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/race-metadata' WHERE id=$id", 0)
        val winner = "Points: 5 # Comments: 1"
        val result = ArticleBodyRefetch(articles).fetch(id) {
            articles.updateOriginalMarkdownContent(id, winner)
            extracted(reportBody)
        }
        assertTrue(result is ArticleBodyRefetchResult.Failed, result.toString())
        assertEquals(winner, articles.getById(id)!!.original_markdown_content)
    }

    @Test
    fun multiSectionStaticCandidateBeatsAnIntroOnlyMobileCandidate() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/multi-section")
        driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/multi-section' WHERE id=$id", 0)
        val intro = "It is trite to say there are decades where nothing happens and weeks where decades happen, but this year was full of decades."
        val mobileOnly = "## Introduction\n\n" + intro
        val staticSections = buildString {
            appendLine("## Introduction")
            appendLine(intro)
            appendLine("## The model race")
            appendLine("In the week of November 23 open-weight models handled 78 percent of all tokens routed through the platform, up sharply from 31 percent a year earlier.")
            appendLine("## Inference marketplace")
            appendLine("Providers competed on cache pricing and throughput, and the median blended price per million tokens fell by more than eighty percent across the year.")
            appendLine("## Data and methodology")
            appendLine("This analysis counts 3.13 quadrillion tokens and 209 billion requests, deduplicated per billing account and normalised across providers.")
        }
        val navigationOnly = "Models Rankings Docs Chat Pricing Dashboard Sign in Sign up Talk to sales"
        var fetchCalls = 0
        val result = ArticleBodyRefetch(articles).fetch(id) { requested ->
            fetchCalls++
            if (requested != "https://example.com/multi-section") error("unexpected url")
            listOf(page(mobileOnly), page(staticSections + "\n" + navigationOnly))
        }
        assertEquals(1, fetchCalls, "一次明确动作只应发起一次网页抽取")
        assertEquals(ArticleBodyRefetchResult.Fetched(id), result)
        val stored = articles.getById(id)!!.original_markdown_content!!
        assertTrue(stored.contains("open-weight models handled 78 percent"), "必须选入中段章节：" + stored)
        assertTrue(stored.contains("209 billion requests"), "必须选入末段章节")
        assertFalse(stored.contains("Sign in"), "导航噪声不得进入正文")
        assertTrue(stored.contains("\n\n"), "段落换行要保留")
    }

    @Test
    fun navigationOnlyOrIntroOnlyCandidatesDoNotBeatTheStoredBody() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/nav-only")
        val intro = "## Introduction\n\n" + "The opening paragraph of the report is long enough to be prose. ".repeat(2)
        driver.execute(null, "UPDATE article SET original_markdown_content=?", 1) { bindString(0, intro) }
        val navOnly = "Models Rankings Docs Chat Pricing Dashboard Sign in Sign up"
        val result = ArticleBodyRefetch(articles).fetch(id, ArticleBodyRefetchMode.RefreshExisting) {
            listOf(page(navOnly))
        }
        assertTrue(result is ArticleBodyRefetchResult.KeptExisting || result is ArticleBodyRefetchResult.Failed, result.toString())
        assertEquals(intro, articles.getById(id)!!.original_markdown_content, "导航噪声不得覆盖")
    }

    @Test
    fun explicitRecoveryReplacesATruncatedBodyButNeverShrinksACompleteOne() = env { articles, driver, _ ->
        val id = metadataArticle(articles, "https://example.com/recovery")
        val intro = "## 原文\n\n" + "Introduction only. ".repeat(20)
        driver.execute(null, "UPDATE article SET original_markdown_content=?", 1) { bindString(0, intro) }
        val full = ArticleBodyRefetch(articles).fetch(id, ArticleBodyRefetchMode.RefreshExisting) { extracted(reportBody) }
        assertEquals(ArticleBodyRefetchResult.Fetched(id), full)
        assertTrue(articles.getById(id)!!.original_markdown_content!!.contains("3.1 quadrillion tokens"))

        val complete = articles.getById(id)!!.original_markdown_content!!
        val shrunk = ArticleBodyRefetch(articles).fetch(id, ArticleBodyRefetchMode.RefreshExisting) {
            extracted("## Introduction\n\nIntroduction only. ".repeat(10))
        }
        assertTrue(shrunk is ArticleBodyRefetchResult.KeptExisting, shrunk.toString())
        assertEquals(complete, articles.getById(id)!!.original_markdown_content, "不得用更短内容覆盖完整正文")

        val preview = ArticleBodyRefetch(articles).fetch(id, ArticleBodyRefetchMode.RefreshExisting) {
            extracted("Just a moment... Enable JavaScript and cookies to continue.")
        }
        assertTrue(preview is ArticleBodyRefetchResult.KeptExisting, preview.toString())
        assertEquals(complete, articles.getById(id)!!.original_markdown_content)

        val same = ArticleBodyRefetch(articles).fetch(id, ArticleBodyRefetchMode.RefreshExisting) { extracted(reportBody) }
        assertTrue(same is ArticleBodyRefetchResult.KeptExisting, same.toString())
        assertEquals(complete, articles.getById(id)!!.original_markdown_content, "无收益内容不得覆盖")
    }

    @Test
    fun refreschExistingRequiresAnExistingBody() = env { articles, _, _ ->
        val id = metadataArticle(articles, "https://example.com/no-body-refresh")
        val result = ArticleBodyRefetch(articles).fetch(id, ArticleBodyRefetchMode.RefreshExisting) { extracted(reportBody) }
        assertTrue(result is ArticleBodyRefetchResult.Failed, result.toString())
    }

    @Test
    fun articleWithoutUrlOrWithExistingBodyIsNotFetched() = env { articles, driver, _ ->
        val noUrl = articles.insert(url = "https://example.com/temporary", title = "无链接", status = "completed")
        driver.execute(null, "UPDATE article SET url=NULL WHERE id=$noUrl", 0)
        var calls = 0
        assertEquals(ArticleBodyRefetchResult.Failed::class, ArticleBodyRefetch(articles)
            .fetch(noUrl) { calls++; extracted(reportBody) }::class)
        assertEquals(0, calls)

        val withBody = metadataArticle(articles, "https://example.com/with-body")
        driver.execute(null, "UPDATE article SET original_markdown_content='已有正文段落。' WHERE id=$withBody", 0)
        assertEquals(ArticleBodyRefetchResult.AlreadyHasBody,
            ArticleBodyRefetch(articles).fetch(withBody) { calls++; extracted(reportBody) })
        assertEquals(0, calls)
    }
}
