package com.dailysatori.service.articleai

import com.dailysatori.data.repository.ArticleAiRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A publisher summary is reading material, not a request: every automatic entry (new body, history batch,
 * re-ingest, retry/resume) must leave it alone. The Chinese fixture body is long enough that the normal
 * flow would plan a paid summary, so an empty request list is evidence and not an artefact.
 */
class PublisherSummaryReuseTest {

    @Test
    fun aPublishedSummaryWithoutALanguageMarkerCostsNoRequestOnAnyAutomaticEntry() = withArticleAiFixture {
        val summary = "本地新闻应用今天发布新版本，主要改动集中在同步与搜索，官方称旧数据全部保留。"
        val id = save("published-summary", chineseBody(), summary = summary, summaryLanguage = null, title = "今日简报")
        val article = articles.getById(id)!!

        assertEquals(summary, view(id).summary, "the published summary is the reading summary")
        assertTrue(view(id).sourceSummary, "it stays labelled as a publisher summary")

        // Ingest and incremental paths admit work through these two calls.
        queue.onNewBody(article)
        assertNull(repo.enqueue(article, null, ArticleAiRepository.NEW))
        // History backfill and the batch settings entry use the history candidate list.
        assertEquals(0, queue.historyStatus().pending)
        queue.startHistory()
        // Processing, resume and retry entries.
        tick()
        queue.resume()
        tick()

        assertEquals(0L, queuedJobCount())
        assertTrue(requests.isEmpty(), "no paid request for an article that already has a summary")
        assertEquals(summary, view(id).summary)
    }

    @Test
    fun anInlineTldrSectionIsReusedWhileTheBodyStillNeedsNoRequest() = withArticleAiFixture {
        val body = chineseBody()
        val inline = "平台宣布暂停相关服务，退款将在两周内完成；另有两条线路恢复运营；发布会改到下周三。"
        val id = save(
            "inline-tldr",
            body = body + "\n\n**TL;DR**\n" + inline + "\n\n" + chineseBody(prefix = "补充报道，"),
            summary = inline,
            summaryLanguage = null,
            title = "今日简报",
            // A section the publisher marked inside the body keeps its provenance.
            summarySource = "marked_in_body",
        )

        assertEquals(inline, view(id).summary)
        queue.onNewBody(articles.getById(id)!!)
        tick()

        assertEquals(0L, queuedJobCount())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun aCopiedOpeningParagraphIsNotASummaryAndKeepsTheNormalFlow() = withArticleAiFixture {
        val body = chineseBody()
        val id = save("lead-copy", body, summary = body.take(60), summaryLanguage = null, title = "今日简报")

        assertNull(view(id).summary, "the article's own opening is a lead, not a summary")

        queue.onNewBody(articles.getById(id)!!)
        assertTrue(queuedJobCount() > 0, "without a summary the normal flow still plans the summary")
        tick()

        assertEquals(listOf(ArticleAiMode.SUMMARY), requests.map { it.first })
    }

    @Test
    fun aTruncatedTeaserIsNotASummaryAndKeepsTheNormalFlow() = withArticleAiFixture {
        val id = save(
            "teaser",
            chineseBody(),
            summary = "新版本已经上线，快来看看有哪些变化… [阅读全文]",
            summaryLanguage = null,
            title = "今日简报",
        )

        assertNull(view(id).summary)
        queue.onNewBody(articles.getById(id)!!)
        tick()

        assertEquals(listOf(ArticleAiMode.SUMMARY), requests.map { it.first })
    }

    /** Long Chinese prose: the automatic flow would request a summary for it. */
    private fun chineseBody(prefix: String = ""): String =
        (1..40).joinToString("\n\n") { prefix + "这是关于本地新闻应用更新的报道，第" + it + "段继续说明同步与搜索的细节与影响。" }
}
