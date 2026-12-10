package com.dailysatori.data.repository

internal fun String.toFtsPhraseQuery(): String =
    trim()
        .replace("\"", "\"\"")
        .let { "\"$it\"" }

private val URL_IN_QUERY = Regex("https?://[^\\s<>\"，。；、）)]+", RegexOption.IGNORE_CASE)

/**
 * A pasted link (or a whole share sentence containing one) must match the article by its normalized
 * URL, because the URL is usually absent from title and body. Returns "" when no URL is present, so
 * the SQL branch stays disabled and ordinary keyword search is unchanged.
 */
internal fun String.toArticleUrlQuery(): String =
    URL_IN_QUERY.find(this)?.value
        ?.trimEnd('.', ',', ';', '!', '?', '/')
        ?.trim()
        .orEmpty()
