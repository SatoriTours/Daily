package com.dailysatori.service.articleai

import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.parseRemoteFeedArticles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An anonymized fixture shaped like a real Chinese news-brief subscription the reviewer inspected: all
 * 200 entries carry a description (some empty), only 31 carry content:encoded, many descriptions just
 * repeat that content, attachments appear as media:content, three articles write a TL;DR section inside
 * their own body, one body only mentions a summary feature, and no entry sets xml:lang or an AI field.
 *
 * Publisher summaries suppress generation, not translation. The marked-only English preview and
 * its extracted summary represent one source text, while the other reused summaries are Chinese.
 */
class BriefSourceSummaryFixtureTest {

    @Test
    fun aRealBriefShapedFeedReusesChineseSummariesAndTranslatesTheEnglishPreviewOnce() = withArticleAiFixture {
        val parsed = parseRemoteFeedArticles(BRIEF_FEED, FEED_URL, limit = 500)
        assertEquals(ENTRY_COUNT, parsed.size, "the fixture keeps the real document scale")

        val stored = parsed.map { remote -> remote to persist(remote) }
        val withSummary = stored.filter { it.first.summary != null }
        val (english, englishId) = stored[ENGLISH_SUMMARY_INDEX]
        assertEquals(REUSABLE_SUMMARIES, withSummary.size, "only entries that really carry a summary are reused")
        for ((remote, id) in withSummary) {
            assertEquals(remote.summary, view(id).summary, "the published summary is what the reader sees")
            assertTrue(view(id).sourceSummary, "it stays labelled as coming from the publisher")
            val row = articles.getById(id)!!
            assertEquals(ArticleAiMode.TRANSLATION.takeIf { id == englishId }, repo.plan(row),
                "only the English source still needs translation: ${remote.url}")
        }

        // A full-text copy, an ordinary or differently worded description beside a body, a truncated
        // teaser and a copied opening paragraph are not summaries; a summary feature mention proves
        // nothing either. Only explicit provenance (a dedicated element or a marked section) counts.
        for (index in NOT_SUMMARIES) {
            assertNull(parsed[index].summary, "entry $index has no usable summary")
        }
        assertEquals(ArticleBodyKind.MISSING, parsed[MEDIA_ONLY_INDEX].bodyKind, "an attachment is not a body")
        assertNull(parsed[MEDIA_ONLY_INDEX].summary)

        // A "Size:" line is a generation parameter, not part of the summary, and the body stays whole.
        val tldr = parsed[TLDR_INDEX]
        assertEquals(TLDR_SUMMARY, tldr.summary)
        assertTrue(tldr.content.orEmpty().contains("记者在随后的采访中了解到"), "the body is never cut")
        // The description-only entry keeps its marked summary even though it has no separate body.
        assertEquals(MARKED_ONLY_SUMMARY, parsed[MARKED_ONLY_INDEX].summary)
        assertEquals(ArticleBodyKind.PREVIEW, parsed[MARKED_ONLY_INDEX].bodyKind)

        withSummary.forEach { (_, id) -> queue.onNewBody(articles.getById(id)!!, listFirst = true) }
        tick()
        tick()
        assertEquals(0L, queuedJobCount())
        assertEquals(listOf(ArticleAiMode.TRANSLATION to english.summary), requests.map { it.first to it.second.body },
            "the English preview and its extracted summary must not be sent twice")
        assertNull(requests.single().second.title, "the existing Chinese title needs no request")
        assertEquals("中文翻译", view(englishId).summary)
        assertEquals(english.content, view(englishId).original)
        assertEquals(ArticleBodyKind.PREVIEW, view(englishId).kind)
        assertTrue(view(englishId).sourceSummary)
        assertFalse(view(englishId).translationPending)
        for ((remote, id) in withSummary.filter { it.second != englishId }) {
            assertEquals(remote.summary, view(id).summary)
            assertNull(view(id).translation)
        }

        // The control article has no summary: the normal automatic flow still runs for it.
        val control = stored[CONTROL_INDEX].second
        queue.onNewBody(articles.getById(control)!!)
        val controlStart = requests.size
        tick()
        val controlRequests = requests.drop(controlStart)
        assertTrue(controlRequests.isNotEmpty(), "an article without a summary is still processed")
        assertTrue(controlRequests.all { it.first == ArticleAiMode.SUMMARY && it.second.body.contains("控制样本") },
            "only the source text of the Chinese control is sent to generate a summary")
    }

    private fun ArticleAiQueueFixture.persist(remote: RemoteArticle): Long {
        val id = articles.saveRemoteArticleForSync(remote)!!.article.id
        repo.record(articles.getById(id)!!, remote)
        return id
    }


    private companion object {
        const val FEED_URL = "https://brief.example/daily-brief.xml"
        const val ENTRY_COUNT = 200
        // TL;DR sections (2) and description-only marked summaries (4). An RSS description beside a
        // real body is a lead by convention and never counts, however summary-like it reads.
        const val REUSABLE_SUMMARIES = 6
        const val MEDIA_ONLY_INDEX = 32
        const val TLDR_INDEX = 24
        const val MARKED_ONLY_INDEX = 30
        const val ENGLISH_SUMMARY_INDEX = 34
        // The only entry with a full body and no summary at all: the control for the normal flow.
        const val CONTROL_INDEX = 29
        // Copies, summary-like descriptions beside a body, a teaser, a copied opening, previews.
        val NOT_SUMMARIES = listOf(0, 5, 19, 20, 21, 22, 23, 26, 27, 28, 31, 36)
    }
}

private const val TLDR_SUMMARY =
    "平台宣布暂停相关服务，退款将在两周内完成；另有两条线路恢复运营；发布会改到下周三。"

private const val MARKED_ONLY_SUMMARY =
    "编辑部提示：本次更新只涉及同步与搜索，旧数据全部保留，其他功能没有变化。"

/**
 * The anonymized document: 200 entries in feed order. Indexes are the contract of the test above.
 */
private val BRIEF_FEED: String = buildString {
    append("""<?xml version="1.0" encoding="UTF-8"?>""")
    append("""<rss version="2.0" xmlns:content="http://purl.org/rss/1.0/modules/content/" """)
    append("""xmlns:media="http://search.yahoo.com/mrss/"><channel><title>每日简报</title>""")
    for (index in 0 until 200) {
        append("<item><title>简报 " + index + "</title><guid>brief-" + index + "</guid>")
        append("<link>https://brief.example/a/" + (index + 1) + "</link>")
        when (index) {
            in 0..19 -> {
                // The description simply repeats the real content: a copy, never a summary.
                val line = "第" + index + "条：这次更新修复了同步失败的问题，并调整了搜索排序。"
                append("<description><![CDATA[" + line + "]]></description>")
                append("<content:encoded><![CDATA[<p>" + line + "</p>]]></content:encoded>")
            }
            20, 21 -> {
                append(
                    "<description><![CDATA[本地新闻应用今天发布新版本，主要改动集中在同步与搜索，" +
                        "官方称旧数据全部保留。]]></description>",
                )
                append("<content:encoded><![CDATA[" + longChinese("第" + index + "篇") + "]]></content:encoded>")
            }
            22, 23 -> {
                append(
                    "<description><![CDATA[The operator said refunds will be completed within two weeks " +
                        "and both lines resumed service on Monday.]]></description>",
                )
                append("<content:encoded><![CDATA[" + longEnglish("第" + index + "篇") + "]]></content:encoded>")
            }
            24 -> {
                append("<content:encoded><![CDATA[")
                append("<p>编辑部梳理了今天的事件，并按顺序整理如下。</p>")
                append("<p><strong>TL;DR</strong><br/>Size: 3 sentences</p>")
                append("<p>" + TLDR_SUMMARY + "</p>")
                append("<p>记者在随后的采访中了解到，后续处理仍在进行中。</p>")
                append("]]></content:encoded>")
            }
            25 -> {
                append("<content:encoded><![CDATA[")
                append("<p>今天的另一条要闻如下。</p>")
                append("<p><strong>TL;DR Size: 320 words</strong></p>")
                append("<p>两家公司宣布合并计划，交易预计在下季度完成，员工与客户合同保持不变。</p>")
                append("<p>相关细节仍在披露中。</p>")
                append("]]></content:encoded>")
            }
            26 -> append(
                "<content:encoded><![CDATA[<p>这篇报道介绍了产品的AI总结等功能，" +
                    "随后记者联系了厂商。</p>]]></content:encoded>",
            )
            27 -> {
                append("<description><![CDATA[新版本已经上线，快来看看有哪些变化… [阅读全文]]]></description>")
                append("<content:encoded><![CDATA[<p>版本说明列出了完整的改动，修复了两处同步问题。</p>]]></content:encoded>")
            }
            28 -> {
                val lead = "这次更新的重点是同步速度，其次是搜索结果排序，开发团队称其余功能保持原样。"
                append("<description><![CDATA[" + lead + "]]></description>")
                append(
                    "<content:encoded><![CDATA[<p>" + lead +
                        "</p><p>补充：更新说明还提到同步与搜索。</p>]]></content:encoded>",
                )
            }
            29 -> append("<content:encoded><![CDATA[" + longChinese("控制样本", 40) + "]]></content:encoded>")
            30 -> append("<description><![CDATA[摘要：" + MARKED_ONLY_SUMMARY + "]]></description>")
            31 -> append("<description><![CDATA[简讯：图书馆下周一恢复开放，具体时间见官网通知。]]></description>")
            32 -> append("""<media:content url="https://brief.example/assets/photo.jpg" type="image/jpeg"/>""")
            33 -> append(
                "<description><![CDATA[TL;DR：平台今天只调整了同步与搜索，其他功能保持不变，" +
                    "旧数据全部保留。]]></description>",
            )
            34 -> append(
                "<description><![CDATA[Summary: The publisher only changed sync and search; " +
                    "everything else stays as it is.]]></description>",
            )
            35 -> append("<description><![CDATA[总结：本次更新范围很小，只涉及同步与搜索，旧数据保留。]]></description>")
            else -> if (index % 17 != 0) {
                append("<description><![CDATA[简讯：" + index + " 号来源的日常更新，详见原文。]]></description>")
            }
        }
        append("</item>")
    }
    append("</channel></rss>")
}

private fun longChinese(prefix: String, count: Int = 40): String =
    (1..count).joinToString("") {
        "<p>" + prefix + "，第" + it + "段：报道继续说明同步与搜索的细节和影响。</p>"
    }

private fun longEnglish(prefix: String): String =
    (1..40).joinToString("") {
        "<p>" + prefix + " paragraph " + it + ": the article keeps explaining the change in detail.</p>"
    }
