package com.dailysatori.service.remotenews

import com.dailysatori.service.articleai.ArticleBodyKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fixtures modelled on a real Chinese news-brief feed: every item carries a description, only some carry
 * content:encoded, the two often repeat each other, attachments are not bodies, and a few articles write
 * a TL;DR section inside their own body. The reuse decision must be made from the text itself, so the
 * fixtures never set xml:lang unless a case is specifically about the marker.
 */
class RemoteFeedPublisherSummaryTest {

    @Test
    fun aDedicatedSummaryElementBesideARealBodyBecomesTheSummary() {
        val summary = "本地新闻应用今天发布新版本，主要改动集中在同步与搜索，官方称旧数据全部保留。"
        val body = paragraph("应用商店今天上架了这次更新", 6)

        val article = singleItem(description = null, content = body, dedicated = summary)

        assertEquals(ArticleBodyKind.BODY, article.bodyKind)
        assertEquals(summary, article.summary)
        assertTrue(
            plainText(article.content.orEmpty()).contains("应用商店今天上架了这次更新"),
            "the whole body stays stored beside the summary",
        )
        assertNull(article.summaryLanguage, "the fixture proves reuse never depends on xml:lang")
    }

    /**
     * The same words as an RSS description are a lead, not a summary, and wording is never the test:
     * a differently phrased description beside a real body stays out as well.
     */
    @Test
    fun anOrdinaryDescriptionIsNeverASummaryHoweverItIsWorded() {
        val body = paragraph("应用商店今天上架了这次更新", 6)
        val summaryLike = "本地新闻应用今天发布新版本，主要改动集中在同步与搜索，官方称旧数据全部保留。"
        val differentWording = "这次更新重点解决同步与搜索的体验问题，开发团队表示历史数据不会受到影响。"

        assertNull(singleItem(description = summaryLike, content = body).summary)
        assertNull(singleItem(description = differentWording, content = body).summary)
    }

    @Test
    fun aDescriptionThatRepeatsTheWholeBodyIsNotASummary() {
        val body = plainText(paragraph("这次更新修复了同步失败的问题", 6))

        val article = singleItem(description = body, content = paragraph("这次更新修复了同步失败的问题", 6))

        assertNull(article.summary, "a full-text copy is the article, not a summary of it")
        assertEquals(ArticleBodyKind.BODY, article.bodyKind)
    }

    @Test
    fun aDescriptionThatRepeatsTheOpeningParagraphIsALeadNotASummary() {
        val lead = "这次更新的重点是同步速度，其次是搜索结果排序，开发团队称其余功能保持原样。"
        val body = plainText(paragraph(lead, 1) + paragraph("更新说明还提到", 8))

        val article = singleItem(description = lead, content = body)

        assertNull(article.summary, "a copied opening paragraph is the article's lead")
    }

    @Test
    fun aTruncatedTeaserDescriptionIsNotASummary() {
        val teaser = "新版本已经上线，快来看看有哪些变化… [阅读全文]"
        val body = paragraph("版本说明列出了完整的改动", 6)

        assertNull(singleItem(description = teaser, content = body).summary)
    }

    @Test
    fun anOrdinaryPreviewStaysAPreviewWithoutInventingASummary() {
        val article = singleItem(description = "简讯：图书馆下周一恢复开放，具体时间见官网通知。", content = null)

        assertEquals(ArticleBodyKind.PREVIEW, article.bodyKind)
        assertNull(article.summary)
    }

    @Test
    fun anAttachmentAloneIsNotABody() {
        val document = """<rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/"><channel>""" +
            """<item><title>图片新闻</title><link>$LINK</link><guid>id-media</guid>""" +
            """<media:content url="https://feed.test/assets/photo.jpg" type="image/jpeg"/></item>""" +
            "</channel></rss>"

        val article = parseRemoteFeedArticles(document, FEED, 10).single()

        assertEquals(ArticleBodyKind.MISSING, article.bodyKind, "an attachment is not article text")
        assertNull(article.content)
    }


    @Test
    fun aMarkedSummaryInsideTheDescriptionSurvivesARealBody() {
        // The publisher marked the summary in the description and also shipped a full body.
        val body = paragraph("应用商店今天上架了这次更新", 6)
        val marked = "平台宣布暂停相关服务，退款将在两周内完成；另有两条线路恢复运营；发布会改到下周三。"
        val article = singleItem(description = "TL;DR：" + marked + "\n\n" + plainText(paragraph("编辑部提示", 2)), content = body)

        assertEquals(marked, article.summary, "a description-level mark is not hidden by the body")
        assertEquals("marked_in_description", article.summarySource)
        assertTrue(plainText(article.content.orEmpty()).contains("应用商店今天上架了这次更新"), "the body stays whole")
    }

    @Test
    fun aPlainDescriptionBesideARealBodyStaysUnmarkedAndUnused() {
        val body = paragraph("应用商店今天上架了这次更新", 6)
        val article = singleItem(
            description = "这次更新重点解决同步与搜索的体验问题，开发团队表示历史数据不会受到影响。",
            content = body,
        )

        assertNull(article.summary)
        assertNull(article.summarySource)
    }

    @Test
    fun aMarkedDescriptionThatOnlyRepeatsTheBodyIsRejected() {
        val body = paragraph("应用商店今天上架了这次更新", 6)
        val article = singleItem(description = "TL;DR：" + plainText(body), content = body)

        assertNull(article.summary, "a copy of the body is not a summary, however it is marked")
    }

    @Test
    fun aStructuredTldrSectionBecomesTheSummaryWhileTheBodyStaysWhole() {
        val summary = "平台宣布暂停相关服务，退款将在两周内完成；另有两条线路恢复运营；发布会改到下周三。"
        val body = "<p><strong>今日要闻</strong></p>" + paragraph("编辑部梳理了今天的事件", 4) +
            "<p><strong>TL;DR</strong><br/>Size: 3 sentences</p><p>" + summary + "</p>" +
            paragraph("记者在随后的采访中了解到", 5)

        val article = singleItem(description = null, content = body)

        assertEquals(ArticleBodyKind.BODY, article.bodyKind, "the article keeps its whole body")
        assertEquals(summary, article.summary)
        assertTrue(plainText(article.content.orEmpty()).contains("记者在随后的采访中了解到"), "the body is never cut")
    }

    @Test
    fun aTldrWrittenInlineAfterTheMarkerCounts() {
        val inline = "平台宣布暂停相关服务，退款将在两周内完成；另有两条线路恢复运营；发布会改到下周三。"
        val body = paragraph("编辑部梳理了今天的事件", 3) + "<p><strong>TL;DR:</strong> " + inline + "</p>" +
            paragraph("补充报道", 5)

        assertEquals(inline, singleItem(description = null, content = body).summary)
    }

    @Test
    fun proseThatOnlyMentionsASummaryProductIsNeverASummary() {
        val body = paragraph("这篇报道介绍了产品的AI总结等功能", 8) + paragraph("随后记者联系了厂商", 4)

        assertNull(singleItem(description = null, content = body).summary)
    }

    @Test
    fun aTldrThatSwallowsTheWholeArticleIsRejected() {
        val body = "<p><strong>TL;DR</strong></p><p>平台今天宣布暂停服务，退款两周内完成，发布会改到下周三，编辑部会继续跟进。</p>"

        assertNull(singleItem(description = null, content = body).summary, "the article is never its own summary")
    }

    private fun singleItem(description: String?, content: String?, dedicated: String? = null): RemoteArticle {
        val entry = buildString {
            append("""<item><title>今日简报</title><link>$LINK</link><guid>id-1</guid>""")
            description?.let { append("<description><![CDATA[").append(it).append("]]></description>") }
            dedicated?.let { append("<summary><![CDATA[").append(it).append("]]></summary>") }
            content?.let {
                append("<content:encoded><![CDATA[").append(it).append("]]></content:encoded>")
            }
            append("</item>")
        }
        val document = """<rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/">""" +
            "<channel>" + entry + "</channel></rss>"
        return parseRemoteFeedArticles(document, FEED, 10).single()
    }

    private fun paragraph(line: String, times: Int): String =
        (1..times).joinToString("") { "<p>$line，第" + it + "段：内容继续展开，说明细节与影响。</p>" }

    private fun plainText(markdown: String): String = markdown.replace(Regex("\\s+"), " ").trim()

    private companion object {
        const val FEED = "https://feed.test/x.xml"
        const val LINK = "https://feed.test/a/1"
    }
}
