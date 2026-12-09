package com.dailysatori.service.hotnews

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The official trending entry is a public page with no credential. The reader follows the page's own
 * order and never invents a project; this sample is sanitized (invented repositories), not a capture.
 */
class GitHubTrendingPageTest {

    private val page = """
        <!DOCTYPE html><html><body>
        <article class="Box-row">
          <h2 class="h3 lh-condensed">
            <a href="/acme/rocket" data-view-component="true" class="Link">
              <svg class="octicon"></svg>
              <span class="text-normal">acme /</span>
              rocket
            </a>
          </h2>
          <p class="col-9 color-fg-muted my-1 pr-4">
            A tiny tool &amp; notes
          </p>
          <span itemprop="programmingLanguage">Kotlin</span>
          <span class="d-inline-block float-sm-right">1,234 stars today</span>
        </article>
        <article class="Box-row">
          <h2 class="h3 lh-condensed">
            <a href="/beta/orbit">orbit</a>
          </h2>
          <span itemprop="programmingLanguage">Rust</span>
          <span class="d-inline-block float-sm-right">56 stars this week</span>
        </article>
        <article class="Box-row">
          <h2 class="h3 lh-condensed">
            <a href="/login">not a project</a>
          </h2>
        </article>
        </body></html>
    """.trimIndent()

    @Test
    fun rankedProjectsFollowThePageOrderAndIdentity() {
        val items = GitHubTrendingPage.parse(page)

        assertEquals(listOf("acme/rocket", "beta/orbit"), items.map { it.id })
        assertEquals(listOf(1, 2), items.map { it.rank })
        assertEquals("acme / rocket", items.first().originalTitle)
        assertEquals("https://github.com/acme/rocket", items.first().url)
        assertEquals("1,234", items.first().heat)
        assertTrue(items.first().description.contains("Kotlin"))
        assertTrue(items.first().description.contains("A tiny tool & notes"))
        assertEquals(null, items.last().heat, "a weekly figure is not shown as today's growth")
        assertTrue(items.none { it.id.startsWith("login") }, "a non-project link is not a ranked project")
    }

    @Test
    fun aPageWithoutProjectMarkupYieldsNothingInsteadOfGuessing() {
        assertTrue(GitHubTrendingPage.parse("<html><body>Verify you are human</body></html>").isEmpty())
        assertTrue(GitHubTrendingPage.parse("").isEmpty())
    }

    @Test
    fun officialRankingIsOnlyOfferedWhereTheAppReallyReadsThePage() {
        assertTrue(HotNewsPlatform.GITHUB.supportsOfficialRanking)
        assertTrue(listOf(HotNewsPlatform.X, HotNewsPlatform.ZHIHU, HotNewsPlatform.V2EX)
            .none { it.supportsOfficialRanking }, "no official reader, so no official option")
    }
}
