package com.dailysatori.service.parser

import com.dailysatori.data.repository.ArticleBodyText
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.hasUsableBody
import com.dailysatori.service.articleai.ArticleBodyKind
import com.dailysatori.service.articleai.analyzeArticleBody

/** Result of an explicit local "get the body from the original page" action. */
sealed interface ArticleBodyRefetchResult {
    data class Fetched(val articleId: Long) : ArticleBodyRefetchResult
    data object AlreadyHasBody : ArticleBodyRefetchResult
    /** The fetch produced nothing better than what is stored; the stored body is untouched. */
    data class KeptExisting(val reason: String) : ArticleBodyRefetchResult
    data class Failed(val reason: String) : ArticleBodyRefetchResult
}

enum class ArticleBodyRefetchMode {
    /** Only for a record whose persisted body columns are empty/metadata-only. */
    FillMissing,

    /** Explicit recovery for a body that may be truncated (e.g. only the introduction). */
    RefreshExisting,
}

/**
 * Local-only body fetch for an existing record. It opens the article's own URL through the caller's
 * fetcher (never the discussion link), validates the extraction with the shared body analysis and
 * writes onto the same row through a compare-and-set, so a concurrent write is never overwritten.
 *
 * It never enqueues AI/cloud work, never changes title/status/source/cloud flags, and never shrinks a
 * stored body: a shorter, preview-only or failed extraction leaves the existing content untouched.
 */
class ArticleBodyRefetch(private val articles: ArticleRepository) {
    suspend fun fetch(
        articleId: Long,
        mode: ArticleBodyRefetchMode = ArticleBodyRefetchMode.FillMissing,
        fetch: suspend (String) -> List<ExtractedContent>,
    ): ArticleBodyRefetchResult {
        val article = articles.getById(articleId)
            ?: return ArticleBodyRefetchResult.Failed("文章已删除，无法补抓")
        val existingBody = storedBody(article)
        if (mode == ArticleBodyRefetchMode.FillMissing && article.hasUsableBody()) {
            return ArticleBodyRefetchResult.AlreadyHasBody
        }
        if (mode == ArticleBodyRefetchMode.RefreshExisting && existingBody == null) {
            return ArticleBodyRefetchResult.Failed("这篇文章还没有可用的原文，无法判断重取是否有收益")
        }
        val url = article.url?.trim().orEmpty()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ArticleBodyRefetchResult.Failed("这篇文章没有可用的来源链接，无法从原网页补抓")
        }
        val candidates = try {
            fetch(url)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            emptyList()
        }
        if (candidates.isEmpty()) {
            return keepOrFail(existingBody, "打开原网页失败（网络或渲染受限）")
        }
        // Prefer the extraction with the most continuous prose; navigation-only text loses.
        val chosen = ArticleBodyCandidates.choose(candidates.map { ArticleBodyCandidates.Candidate("page", it.content) })
            ?.content
            ?: return keepOrFail(existingBody, "原网页没有读到连续的正文段落")
        val body = analyzeArticleBody(chosen)
        if (body.kind != ArticleBodyKind.BODY) {
            return keepOrFail(existingBody, "原网页只返回了预览、错误或验证页面，没有可保存的正文")
        }
        if (ArticleBodyText.isChallengeOrErrorPage(body.markdown)) {
            return keepOrFail(existingBody, "原网页返回了验证或错误页面，没有可保存的正文")
        }
        if (ArticleBodyText.isMetadataOnly(body.markdown)) {
            return keepOrFail(existingBody, "原网页只返回了链接或讨论信息，没有可保存的正文")
        }
        // Remote snapshots are displayed from their 原文 section, so store the same shape.
        val stored = if (article.source_type == "remote_news") "## 原文\n\n" + body.markdown else body.markdown
        if (ArticleBodyText.usableBody(stored, null, null) == null) {
            return keepOrFail(existingBody, "原网页没有可保存的正文")
        }
        // Never replace a stored body with something shorter or identical: that is a truncation or no gain.
        if (mode == ArticleBodyRefetchMode.RefreshExisting && existingBody != null && stored.length <= existingBody.length) {
            return ArticleBodyRefetchResult.KeptExisting(
                "原网页这次返回的正文（" + stored.length + " 字符）不比已保存的（" + existingBody.length +
                    " 字符）更完整，已保留现有正文",
            )
        }
        val written = articles.updateBodyIfUnchanged(
            id = articleId,
            expectedUrl = article.url,
            expectedOriginal = article.original_markdown_content,
            expectedAiMarkdown = article.ai_markdown_content,
            expectedAiContent = article.ai_content,
            body = stored,
        )
        if (!written) {
            // Someone wrote while the request was in flight: never claim success, never overwrite.
            val current = articles.getById(articleId)
            return if (current?.hasUsableBody() == true) ArticleBodyRefetchResult.AlreadyHasBody
            else ArticleBodyRefetchResult.Failed("文章内容在处理期间已更新，请重试；已保留现有内容")
        }
        return ArticleBodyRefetchResult.Fetched(articleId)
    }

    private fun keepOrFail(existingBody: String?, reason: String): ArticleBodyRefetchResult =
        if (existingBody != null) ArticleBodyRefetchResult.KeptExisting(reason + "；已保留现有正文")
        else ArticleBodyRefetchResult.Failed(reason + "；已保留原有内容")

    /** The persisted body the reader would show, using the shared column precedence. */
    private fun storedBody(article: com.dailysatori.shared.db.Article): String? =
        ArticleBodyText.usableBody(
            article.original_markdown_content, article.ai_markdown_content, article.ai_content,
        )
}
