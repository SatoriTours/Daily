package com.dailysatori.service.parser

import com.dailysatori.data.repository.ArticleBodyText
import com.dailysatori.service.articleai.ArticleBodyKind
import com.dailysatori.service.articleai.analyzeArticleBody

/**
 * Chooses between extraction candidates of the same public page (e.g. the mobile WebView/Readability
 * result and a static-HTML section pass). It keeps the candidate with the most continuous prose
 * paragraphs, drops navigation/menu lines from it, and rejects metadata-only, challenge or
 * navigation-only candidates. It never claims completeness: the chosen text is just the best extract
 * that could be read.
 */
/**
 * Candidates for one explicit refetch derived from the single existing extraction: the extraction
 * itself plus, when it carries the page HTML, a local no-script static section pass over that same
 * HTML. No additional network request and no wider page access.
 */
fun pageBodyCandidates(
    extracted: ExtractedContent,
    url: String,
    staticCandidate: (String, String) -> ExtractedContent?,
): List<ExtractedContent> {
    val candidates = mutableListOf(extracted)
    extracted.htmlContent?.takeIf { it.isNotBlank() }?.let { html ->
        runCatching { staticCandidate(html, url) }.getOrNull()?.let(candidates::add)
    }
    return candidates
}

internal object ArticleBodyCandidates {
    data class Candidate(val label: String, val content: String?)
    data class Scored(val candidate: Candidate, val paragraphs: Int, val proseChars: Int)

    fun score(candidate: Candidate, text: String?): Scored? {
        val value = sanitize(text) ?: return null
        if (ArticleBodyText.isMetadataOnly(value) || ArticleBodyText.isChallengeOrErrorPage(value)) return null
        if (analyzeArticleBody(value).kind != ArticleBodyKind.BODY) return null
        val paragraphs = value.lines().map(String::trim)
            .filter { it.length >= 40 && !it.startsWith("#") && !it.startsWith("[") && !it.startsWith("-") }
        if (paragraphs.isEmpty()) return null
        return Scored(candidate.copy(content = value), paragraphs.size, paragraphs.sumOf(String::length))
    }

    fun choose(candidates: List<Candidate>): Candidate? = candidates
        .mapNotNull { candidate -> score(candidate, candidate.content) }
        .maxWithOrNull(compareBy<Scored> { it.paragraphs }.thenBy { it.proseChars })
        ?.candidate

    /**
     * Drops site navigation/menu lines (many short tokens, no sentence punctuation) that a static HTML
     * pass may keep. Headings, lists and prose paragraphs are untouched.
     */
    fun sanitize(text: String?): String? {
        val lines = text?.lines() ?: return null
        val kept = lines.map(String::trim).filter(String::isNotEmpty).filterNot(::isNavigationLine)
        // Block-level lines: keep blank-line paragraph separation so readers render real paragraphs.
        val value = kept.joinToString("\n\n").trim()
        return value.ifBlank { null }
    }

    private fun isNavigationLine(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("- ") || trimmed.startsWith("```")) return false
        if (trimmed.length >= 200) return false
        if (trimmed.any { it in "。.！!？?；;，," }) return false
        val tokens = trimmed.split(Regex("\\s+")).filter(String::isNotBlank)
        return tokens.size >= 4 && tokens.all { it.length <= 20 }
    }
}
