package com.dailysatori.service.hotnews

import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.jsoup.nodes.Element
import com.dailysatori.service.parser.articleHtmlToMarkdown
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.SAXParserFactory

internal actual fun parseHotNewsFeed(body: String, feedUrl: String, platform: HotNewsPlatform): List<HotNewsItem> {
    validateWellFormedNewsFeed(body)
    val document = Jsoup.parse(body, feedUrl, Parser.xmlParser())
    require(document.children().any { it.tagName() in setOf("rss", "feed", "rdf:RDF") }) { "Invalid news feed" }
    return document.select("item, entry").mapIndexedNotNull { index, entry ->
        feedItem(entry, platform, index + 1)
    }.distinctBy { it.id }
}

/**
 * Jsoup's XML parser is deliberately recovery-oriented and accepts a truncated document. Reject
 * anything SAX cannot read to END_DOCUMENT before mapping entries, with DTD/external entities off.
 */
private fun validateWellFormedNewsFeed(body: String) {
    require(body.isNotBlank()) { "Invalid news feed" }
    val factory = SAXParserFactory.newInstance()
    factory.isNamespaceAware = true
    runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
    runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
    runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    val parser = factory.newSAXParser()
    val reader = parser.xmlReader
    reader.contentHandler = DefaultHandler()
    reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> InputSource(StringReader("")) }
    reader.parse(InputSource(StringReader(body)))
}

private fun feedItem(entry: Element, platform: HotNewsPlatform, rank: Int): HotNewsItem? {
    val title = entry.children().firstOrNull { it.tagName() == "title" }?.text()?.trim()
        ?.takeIf(String::isNotBlank) ?: return null
    val links = entry.children().filter { it.tagName() == "link" }
    val link = links.firstOrNull { it.attr("rel") == "alternate" }
        ?: links.firstOrNull { it.attr("rel").isBlank() } ?: return null
    val url = safeHotNewsUrl(if (link.hasAttr("href")) link.absUrl("href") else link.text().trim()) ?: return null
    val id = entry.children().firstOrNull { it.tagName() in setOf("guid", "id") }
        ?.text()?.trim()?.takeIf(String::isNotBlank) ?: url
    val content = listOf("content:encoded", "content", "description", "summary").firstNotNullOfOrNull { tag ->
        entry.children().firstOrNull { it.tagName() == tag }?.let { node ->
            (if (node.children().isEmpty()) node.text() else node.html()).takeIf(String::isNotBlank)
        }
    }.orEmpty()
    val markdown = articleHtmlToMarkdown(content, url).take(12_000)
    return HotNewsItem(id, platform, rank, title, url, description = markdown.take(1000), originalContent = markdown, fromFeed = true)
}
