package com.dailysatori.data.repository

/**
 * One decision for "does this article have a usable body?", shared by the local assistant, the model
 * link locator and the model read path. Pure source metadata (Article URL / Comments URL / Points ...)
 * is not a body; real paragraphs stay readable even when metadata precedes them.
 */
object ArticleBodyText {
    private val METADATA_LINE = Regex(
        "^(?:[\\s>*_#`\\-\\u2022\\uFEFF\\[])*" +
            "(?:(?:article|comments?|discussion|item|source|story)\\s*url|points|#?\\s*comments?)" +
            "\\s*(?:[\\]：:()]|:)",
        RegexOption.IGNORE_CASE,
    )
    private val BARE_URL = Regex("^(?:[\\s>*_`\\-\\u2022\\uFEFF\\[])*https?://\\S+(?:[\\s*_`）)\\]]*)$",
        RegexOption.IGNORE_CASE)

    /**
     * True when every non-empty line is source metadata or a bare URL (or there is no line at all).
     * A single line of real prose makes it a body.
     */
    fun isMetadataOnly(text: String?): Boolean =
        text.orEmpty().lines().map(String::trim).filter(String::isNotEmpty)
            .all { METADATA_LINE.containsMatchIn(it) || BARE_URL.containsMatchIn(it) }

    private val CHALLENGE_PAGE = Regex(
        "(?is)\\b(just a moment|enable javascript|checking your browser|verifying you are human|" +
            "verify you are human|access denied|attention required|captcha|cf-chl|请稍候|正在验证|人机验证|验证您是人类)\\b",
    )

    /** Short pages that are a browser/verification gate rather than article prose. */
    fun isChallengeOrErrorPage(text: String?): Boolean {
        val value = text.orEmpty()
        if (value.isBlank()) return true
        if (value.length > 3000) return false
        return CHALLENGE_PAGE.containsMatchIn(value)
    }

    /**
     * True when a single candidate would be readable prose: non-blank, not source metadata and not a
     * challenge/error page. Used by the model read path, which walks candidates in the established
     * reader-visible order instead of collapsing them with one COALESCE.
     */
    fun isReadableBody(text: String?): Boolean =
        !text.isNullOrBlank() && !isMetadataOnly(text) && !isChallengeOrErrorPage(text)

    /** First column with real prose; null when every column is blank or only metadata. */
    fun usableBody(originalMarkdown: String?, aiMarkdown: String?, aiContent: String?): String? =
        listOf(originalMarkdown, aiMarkdown, aiContent)
            .firstOrNull { !it.isNullOrBlank() && !isMetadataOnly(it) }
}

/** Same decision, applied to a loaded article row. */
fun com.dailysatori.shared.db.Article.hasUsableBody(): Boolean =
    ArticleBodyText.usableBody(original_markdown_content, ai_markdown_content, ai_content) != null
