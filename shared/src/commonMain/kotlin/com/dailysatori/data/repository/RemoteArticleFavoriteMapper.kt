package com.dailysatori.data.repository

import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.externalfavorites.sha256Hex
import kotlinx.datetime.Instant

data class LocalFavoriteArticleFields(
    val title: String?,
    val aiTitle: String?,
    val aiContent: String?,
    val aiMarkdownContent: String?,
    val url: String?,
    val isFavorite: Long = 1L,
    val comment: String? = null,
    val status: String = "completed",
    val coverImage: String? = null,
    val coverImageUrl: String?,
    val pubDate: Long?,
)

fun RemoteArticle.toLocalFavoriteArticleFields(): LocalFavoriteArticleFields {
    val cleanTitle = cleanRemoteArticleText(title)
    return LocalFavoriteArticleFields(
        title = cleanTitle,
        aiTitle = cleanTitle,
        aiContent = remoteArticleSummaryForLocalFavorite(summary ?: description, viewpoints),
        aiMarkdownContent = cleanRemoteArticleText(content),
        url = cleanRemoteArticleText(url),
        coverImageUrl = cleanRemoteArticleText(coverUrl),
        pubDate = remoteArticleTimeMillis(publishedAt) ?: remoteArticleTimeMillis(processedAt) ?: remoteArticleTimeMillis(createdAt),
    )
}

internal fun RemoteArticle.canonicalOriginalMarkdown(): String? = buildList {
    cleanRemoteArticleText(summary)?.let { add("## 摘要\n\n$it") }
    cleanRemoteArticleText(description)?.let { add("## 来源简介\n\n$it") }
    remoteArticleViewpointMarkdown(viewpoints)?.let(::add)
    cleanRemoteArticleText(content)?.let { add("## 原文\n\n$it") }
}.joinToString("\n\n").takeIf(String::isNotBlank)

/** Unwrap the saved remote snapshot without presenting its generated summary as original text. */
fun articleOriginalMarkdown(
    storedOriginal: String?,
    processedOriginal: String?,
    isRemoteSnapshot: Boolean = false,
): String? = (if (isRemoteSnapshot) originalBodyFromSnapshot(storedOriginal) else cleanRemoteArticleText(storedOriginal))
    ?: cleanRemoteArticleText(processedOriginal)

private fun originalBodyFromSnapshot(value: String?): String? {
    val content = cleanRemoteArticleText(value) ?: return null
    val headings = listOf("## 摘要", "## 来源简介", "## 关键观点", "## 原文")
    if (content.lineSequence().first() !in headings) return content
    val originalHeading = Regex("(?m)^## 原文\\s*$").find(content) ?: return null
    return cleanRemoteArticleText(content.substring(originalHeading.range.last + 1))
}

/** In a remote snapshot the introductory text is readable source material, never a full body. */
fun articleSourceExcerpt(snapshot: String?): String? {
    val source = snapshot?.trim() ?: return null
    if (source.substringBefore('\n') !in setOf("## 摘要", "## 来源简介")) return null
    return cleanRemoteArticleText(source.substringAfter('\n', "").substringBefore("\n## 来源简介\n")
        .substringBefore("\n## 关键观点\n").substringBefore("\n## 原文\n"))
}

internal fun RemoteArticle.sourceContentHash(): String = sha256Hex(
    listOf(
        cleanRemoteArticleText(title).orEmpty(),
        cleanRemoteArticleText(url).orEmpty(),
        canonicalOriginalMarkdown().orEmpty(),
    ).joinToString("\n"),
)

fun RemoteArticle.needsLocalAiReprocessingForChineseOutput(): Boolean {
    if (cleanRemoteArticleText(content) == null) return false
    if (url.isNullOrBlank()) return false
    // Metadata in Chinese does not prove that the body (or summary) was translated.
    return listOfNotNull(title, summary, content).plus(viewpoints).any(::needsChineseReprocessing)
}

/** Generated summaries are not a substitute for the source document. */
fun com.dailysatori.shared.db.Article.reusableOriginalBody(): String? = articleOriginalMarkdown(
    original_markdown_content, ai_markdown_content.takeUnless { source_type == "remote_news" },
    isRemoteSnapshot = source_type == "remote_news",
)

internal fun remoteArticleSummaryForLocalFavorite(summary: String?, viewpoints: List<String>): String? = listOfNotNull(
    cleanRemoteArticleText(summary),
    remoteArticleViewpointMarkdown(viewpoints),
).joinToString("\n\n").takeIf { it.isNotBlank() }

internal fun remoteArticleTimeMillis(value: String?): Long? = try {
    value?.trim()?.takeIf { it.isNotBlank() }?.let { Instant.parse(it).toEpochMilliseconds() }
} catch (_: Exception) {
    null
}
