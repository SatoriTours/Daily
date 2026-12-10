package com.dailysatori.service.parser

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * Static-HTML candidate for explicit public refetches: keeps semantic sections/paragraphs of the page
 * and drops scripts, navigation, marketing shells and directory-only link lists. It never runs the
 * fetched page's scripts; the result still goes through the shared body/candidate validation.
 */
fun staticArticleBodyCandidate(html: String, baseUrl: String): ExtractedContent? {
    val document = Jsoup.parse(html, baseUrl)
    document.select(
        "script,style,noscript,iframe,svg,form,nav,header,footer,aside,template," +
            "[role=navigation],[role=banner],[role=contentinfo],[aria-hidden=true]",
    ).remove()
    val containers = buildList {
        addAll(document.select("article"))
        addAll(document.select("main"))
        addAll(document.select("[role=main]"))
    }
    val container = containers.maxByOrNull { it.text().length } ?: document.body() ?: return null
    val seen = HashSet<String>()
    val blocks = container.select("h1,h2,h3,h4,p,blockquote,pre,li")
        .filter { element -> isSemanticBlock(element) && seen.add(element.text().trim()) }
    if (blocks.isEmpty()) return null
    val selectedHtml = buildString { blocks.forEach { append(it.outerHtml()); append('\n') } }
    val markdown = articleHtmlToMarkdown(selectedHtml, baseUrl).trim()
    if (markdown.isBlank()) return null
    return ExtractedContent(
        title = document.title().takeIf(String::isNotBlank),
        content = markdown,
        htmlContent = html,
        coverImageUrl = null,
        readableHtmlContent = selectedHtml,
    )
}

private fun isSemanticBlock(element: Element): Boolean {
    if (element.hasAttr("hidden")) return false
    if (element.parents().any { it.tagName() in setOf("nav", "header", "footer", "aside", "form") }) return false
    val text = element.text().trim()
    val heading = element.tagName() in setOf("h1", "h2", "h3", "h4")
    if (!heading && text.length < 15) return false
    if (element.tagName() == "li") {
        val links = element.select("a")
        // Directory/table-of-contents entries are link lists, not report paragraphs.
        if (links.isNotEmpty() && links.text().trim() == text) return false
        if (text.length < 40) return false
    }
    return true
}
