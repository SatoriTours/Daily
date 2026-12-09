package com.dailysatori.service.hotnews

/**
 * GitHub publishes no trending API. Its own public page, github.com/trending, is the official,
 * unauthenticated entry for "projects trending today", and this reader follows the page's own order.
 *
 * The page markup is the contract: one <article class="Box-row"> per project. Nothing is inferred and
 * nothing is invented — if the markup stops carrying projects, the caller gets an empty list and the
 * board reports a fetch failure instead of showing made-up rankings. This is a project-trend ranking,
 * never a "most stars" list and never the user's own starred repositories.
 */
internal object GitHubTrendingPage {
    const val URL = "https://github.com/trending?since=daily"

    private val ARTICLE = Regex("""<article\b[^>]*class="[^"]*\bBox-row\b[^"]*"[^>]*>""", RegexOption.IGNORE_CASE)
    private val PROJECT = Regex("""<h2\b[^>]*>\s*<a\b[^>]*href="/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)"""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val DESCRIPTION = Regex("""<p\b[^>]*class="[^"]*\bcol-9\b[^"]*"[^>]*>(.*?)</p>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val LANGUAGE = Regex("""<span\b[^>]*itemprop="programmingLanguage"[^>]*>(.*?)</span>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val STARS = Regex("""([0-9][0-9,]*)\s+stars?\s+(today|this week|this month)""", RegexOption.IGNORE_CASE)
    private val TAG = Regex("""<[^>]+>""")
    private val RESERVED_OWNERS = setOf("login", "signup", "sponsors", "features", "topics", "collections", "trending", "settings")

    fun parse(body: String, platform: HotNewsPlatform = HotNewsPlatform.GITHUB): List<HotNewsItem> {
        val starts = ARTICLE.findAll(body).map { it.range.first }.toList()
        if (starts.isEmpty()) return emptyList()
        val items = mutableListOf<HotNewsItem>()
        starts.forEachIndexed { index, start ->
            val end = starts.getOrNull(index + 1) ?: body.length
            val block = body.substring(start, end)
            val project = PROJECT.find(block) ?: return@forEachIndexed
            val owner = project.groupValues[1]
            val repo = project.groupValues[2]
            if (owner.lowercase() in RESERVED_OWNERS) return@forEachIndexed
            val id = owner + "/" + repo
            val description = DESCRIPTION.find(block)?.groupValues?.get(1)?.let(::plainText).orEmpty()
            val language = LANGUAGE.find(block)?.groupValues?.get(1)?.let(::plainText).orEmpty()
            // Only the daily figure the page shows for today; the row already labels it as today's
            // growth, and a different period would be mislabelled, so it is omitted instead.
            val stars = STARS.find(block)?.takeIf { it.groupValues[2].equals("today", ignoreCase = true) }
                ?.groupValues?.get(1)
            items += HotNewsItem(
                id = id,
                platform = platform,
                rank = items.size + 1,
                originalTitle = owner + " / " + repo,
                url = "https://github.com/" + id,
                description = listOf(language, description).filter { it.isNotBlank() }.joinToString(" · "),
                heat = stars,
                fromFeed = false,
            )
        }
        return items.distinctBy { it.id }
    }

    /** The page's text content only: tags removed, the few entities the page actually uses decoded. */
    private fun plainText(html: String): String = TAG.replace(html, " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
}
