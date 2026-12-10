package com.dailysatori

internal fun extractFirstUrl(text: String?): String? {
    if (text.isNullOrBlank()) return null
    return Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
        .find(text)
        ?.value
        ?.trimEnd('.', ',', ';', '，', '。', ')', '）')
}

internal fun normalizeArticleUrl(url: String?): String {
    return url.orEmpty().trim().trimEnd('/')
}

internal fun articleUrlExists(url: String, existingUrls: List<String>): Boolean {
    val normalized = normalizeArticleUrl(url)
    return existingUrls.any { normalizeArticleUrl(it) == normalized }
}

internal fun shouldRetryExistingSharedArticle(status: String?): Boolean = when (status) {
    // Sharing the same URL again resumes from the saved body; it never needs a new page fetch.
    "error", com.dailysatori.service.parser.ARTICLE_STATUS_PAUSED_CONFIGURATION -> true
    else -> false
}

internal fun shouldCheckClipboardOnForeground(launchedFromShare: Boolean): Boolean = !launchedFromShare

internal fun articleTitleLabel(title: String?): String {
    val clean = title.orEmpty().replace(Regex("\\s+"), " ").trim().take(60)
    return if (clean.isBlank()) "" else "《" + clean + "》"
}

/** Explains where the duplicate record lives instead of a bare "already exists". */
internal fun duplicateInLibraryMessage(match: com.dailysatori.data.repository.ArticleIntakeMatch): String {
    val label = articleTitleLabel(match.title)
    return when {
        match.inMyArticles -> "链接已存在" + label
        label.isBlank() -> "链接已在" + match.originLabel
        else -> "链接已在" + match.originLabel + "：" + label
    }
}

internal fun duplicateProcessingMessage(match: com.dailysatori.data.repository.ArticleIntakeMatch?): String =
    "链接正在处理" + articleTitleLabel(match?.title)

internal fun savedToMyArticlesMessage(match: com.dailysatori.data.repository.ArticleIntakeMatch): String =
    "已保存到我的文章" + articleTitleLabel(match.title)

internal fun duplicateIntakeMessage(match: com.dailysatori.data.repository.ArticleIntakeMatch): String =
    if (match.isProcessing) duplicateProcessingMessage(match) else duplicateInLibraryMessage(match)

/** A record already listed under 我的文章 opens directly; one owned by another view is saved first. */
internal fun duplicateOpensArticle(match: com.dailysatori.data.repository.ArticleIntakeMatch): Boolean = match.inMyArticles

internal fun duplicateActionLabel(match: com.dailysatori.data.repository.ArticleIntakeMatch): String =
    if (match.inMyArticles) "打开" else "保存到我的文章"

internal fun shareSaveStartedToastMessage(): String = "已开始保存文章"

internal fun shareInvalidUrlToastMessage(): String = "未找到链接"

internal fun clipboardPromptTitle(): String = "检测到剪切板链接"

internal fun shouldScrollToTopAfterArticleAdded(scrollRequest: Long): Boolean = scrollRequest > 0

internal fun countNewLeadingArticles(articleIds: List<Long>, rememberedTopArticleId: Long?): Int {
    if (rememberedTopArticleId == null) return 0
    val rememberedIndex = articleIds.indexOf(rememberedTopArticleId)
    return if (rememberedIndex > 0) rememberedIndex else 0
}

internal fun shouldShowNewArticlesIndicator(newCount: Int, isAtTop: Boolean): Boolean {
    return newCount > 0 && !isAtTop
}

internal class ClipboardUrlPromptState {
    private var handledUrl: String = ""

    fun shouldPrompt(url: String): Boolean {
        return normalizeArticleUrl(url).isNotBlank() && normalizeArticleUrl(url) != handledUrl
    }

    fun markHandled(url: String) {
        handledUrl = normalizeArticleUrl(url)
    }
}

internal class ClipboardCheckGate {
    private var suppressNext = false

    fun suppressNextCheck() {
        suppressNext = true
    }

    fun shouldCheck(): Boolean {
        if (!suppressNext) return true
        suppressNext = false
        return false
    }
}

internal class ClipboardReadGate {
    private var lastReadTimestamp: Long? = null

    fun shouldRead(timestamp: Long): Boolean = lastReadTimestamp != timestamp

    fun markRead(timestamp: Long) {
        lastReadTimestamp = timestamp
    }
}
