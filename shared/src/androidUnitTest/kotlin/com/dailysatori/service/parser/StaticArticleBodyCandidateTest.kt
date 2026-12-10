package com.dailysatori.service.parser

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Synthetic local HTML fixture: mobile readable pass may stop at the intro, the static pass must not. */
class StaticArticleBodyCandidateTest {
    private val intro = "It is trite to say there are decades where nothing happens and weeks where decades happen, but this past year was full of decades."
    private val mid = "In the week of November 23 open-weight models handled 78 percent of all tokens routed through the platform, up sharply from 31 percent a year earlier."
    private val late = "This analysis counts 3.13 quadrillion tokens and 209 billion requests, deduplicated per billing account and normalised across providers."

    private fun html() = """
        <html><head><title>Fixture report</title><script>window.__PRIVATE__ = {token:'x'}</script></head>
        <body>
          <nav><a>Models</a><a>Rankings</a><a>Docs</a><a>Pricing</a></nav>
          <header>Sign in Sign up Talk to sales</header>
          <main>
            <ul class="toc"><li><a href="#intro">Introduction</a></li><li><a href="#race">The model race</a></li></ul>
            <section id="intro"><h2>Introduction</h2><p>$intro</p></section>
            <section id="race"><h2>The model race</h2><p>$mid</p></section>
            <section id="market"><h2>Inference marketplace</h2><p>$late</p></section>
          </main>
          <footer>Copyright notice and marketing shell</footer>
        </body></html>
    """.trimIndent()

    @Test
    fun keepsReportSectionsAndDropsNavigationScriptsAndDirectory() {
        val candidate = staticArticleBodyCandidate(html(), "https://example.com/report")
        val markdown = candidate?.content
        assertTrue(markdown != null && markdown.contains(mid), "中段章节必须被保留：" + markdown?.take(200))
        assertTrue(markdown!!.contains(late), "末段章节必须被保留")
        assertFalse(markdown.contains("Pricing"), "导航不得进入正文")
        assertFalse(markdown.contains("Sign up"), "页头不得进入正文")
        assertFalse(markdown.contains("__PRIVATE__"), "脚本不得进入正文")
        assertFalse(markdown.lines().any { it.trim() == "Introduction" && !it.startsWith("#") && it.length < 20 },
            "目录项不应作为独立正文行")
    }

    @Test
    fun oneExtractionFeedsTheLocalStaticCandidateWithoutAnotherRequest() {
        var extractorCalls = 0
        var receivedHtml: String? = null
        val mobileOnly = ExtractedContent(
            title = "Fixture report", content = "## Introduction\n\n" + intro, htmlContent = html(),
            coverImageUrl = null, readableHtmlContent = null,
        )
        val candidates = pageBodyCandidates(mobileOnly, "https://example.com/report") { html, _ ->
            extractorCalls++
            receivedHtml = html
            staticArticleBodyCandidate(html, "https://example.com/report")
        }
        assertEquals(1, extractorCalls, "静态分节只应基于同一次抽取的 HTML 解析一次")
        assertEquals(mobileOnly.htmlContent, receivedHtml)
        val chosen = ArticleBodyCandidates.choose(candidates.map { ArticleBodyCandidates.Candidate("page", it.content) })
        assertTrue(chosen?.content?.contains(mid) == true, "多节正文应被选用：" + chosen?.content?.take(120))
        assertTrue(chosen?.content?.contains(late) == true)
    }

    @Test
    fun candidateSelectionPrefersTheStaticSectionsOverTheIntroOnlyText() {
        val mobile = "## Introduction\n\n$intro"
        val static = staticArticleBodyCandidate(html(), "https://example.com/report")?.content
        val chosen = ArticleBodyCandidates.choose(listOf(
            ArticleBodyCandidates.Candidate("mobile", mobile),
            ArticleBodyCandidates.Candidate("static", static),
        ))
        assertTrue(chosen?.content?.contains(mid) == true, chosen?.label ?: "none")
        assertTrue(chosen?.content?.contains(late) == true)
    }
}
