package com.dailysatori.service.externalfavorites

import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.shared.db.External_favorite_item
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class XArticleRepairBatch(val queued: Int, val nextCursor: Long)

class ExternalFavoriteImporter(
    private val itemRepo: ExternalFavoriteItemRepository,
    private val articleRepo: ArticleRepository,
) {
    fun importPending(limit: Long = 50): Int =
        importItems(itemRepo.pendingImport(limit))

    fun importPendingForSource(sourceId: Long, limit: Long = 50): Int =
        importItems(itemRepo.pendingImportBySource(sourceId, limit))

    fun repairIncompleteXArticles(sourceId: Long, afterId: Long = 0, limit: Long = 50): XArticleRepairBatch {
        val batch = itemRepo.importedXArticleRepairBatch(sourceId, afterId, limit)
        var queued = 0
        batch.forEach { item ->
            val cache = cachedFavoriteContent(item)
            val expired = cachedFavoriteContent(item, allowExpired = true)?.articleContentComplete == true && cache == null
            if (!expired && (!xArticleNeedsBody(item.canonical_url, item.normalized_json) || cache != null ||
                !xArticleItemContainsOnlyMetadata(item))) return@forEach
            val changed = itemRepo.saveAiResultIfUnchanged(item) {
                val article = item.article_id?.let(articleRepo::getById) ?: return@saveAiResultIfUnchanged false
                val placeholder = xArticleOriginalIsPlaceholder(article.original_markdown_content, item)
                if (!expired && !placeholder) return@saveAiResultIfUnchanged false
                if (expired) itemRepo.markContentRefreshPending(item)
                else itemRepo.markAiState(item.id, ExternalItemAiStatus.pending.name)
                true
            }
            if (changed) queued++
        }
        return XArticleRepairBatch(queued, if (batch.size.toLong() < limit) 0 else batch.last().id)
    }

    fun repairImportedArticleCovers(limit: Long = 50): Int {
        var repaired = 0
        itemRepo.importedWithMissingArticleCover(limit).forEach { item ->
            val articleId = item.article_id ?: return@forEach
            val coverImageUrl = item.coverImageUrlFromNormalizedJson() ?: return@forEach
            if (articleRepo.fillCoverImageUrlIfMissing(articleId, coverImageUrl)) {
                repaired += 1
            }
        }
        return repaired
    }

    fun repairImportedPlaceholderArticles(limit: Long = 50): Int {
        var repaired = 0
        itemRepo.importedWithPlaceholderArticle(limit).forEach { item ->
            val articleId = item.article_id ?: return@forEach
            articleRepo.updateStatus(articleId, "completed")
            itemRepo.markAiState(item.id, ExternalItemAiStatus.pending.name)
            repaired += 1
        }
        return repaired
    }

    fun repairImportedXLongArticlePendingArticles(limit: Long = 50): Int {
        var repaired = 0
        itemRepo.importedXLongArticlePending(limit).forEach { item ->
            val articleId = item.article_id ?: return@forEach
            val article = articleRepo.getById(articleId) ?: return@forEach
            val sourceUrl = item.canonical_url?.trim().orEmpty()
            if (!isXArticleUrl(sourceUrl) || item.text.isBlank()) return@forEach
            val url = item.importArticleUrl(sourceUrl)
            articleRepo.update(
                id = article.id,
                title = item.importTitle(),
                aiTitle = article.ai_title,
                aiContent = item.importBody(sourceUrl),
                aiMarkdownContent = item.toDeterministicMarkdown(url, sourceUrl),
                url = article.url,
                isFavorite = article.is_favorite ?: 0L,
                comment = article.comment,
                status = "completed",
                coverImage = article.cover_image,
                coverImageUrl = item.coverImageUrlFromNormalizedJson() ?: article.cover_image_url,
                pubDate = article.pub_date ?: item.source_created_at ?: item.favorited_at,
            )
            itemRepo.markAiState(item.id, ExternalItemAiStatus.pending.name)
            repaired += 1
        }
        return repaired
    }

    private fun importItems(items: List<External_favorite_item>): Int {
        var importedCount = 0
        items.forEach { item ->
            val sourceUrl = item.canonical_url?.trim().orEmpty()
            if (sourceUrl.isBlank()) {
                itemRepo.markImportFailed(item.id, "missing_url", "External favorite item has no canonical URL.")
                return@forEach
            }
            val url = item.importArticleUrl(sourceUrl)

            val linkedArticle = item.article_id?.let { articleRepo.getById(it) }
            val existingArticle = linkedArticle ?: articleRepo.getByUrl(url)
            val existedBeforeImport = existingArticle != null
            val importedStatus = externalFavoriteImportedArticleStatus(item, sourceUrl)
            val github = item.provider == ExternalFavoriteProvider.GITHUB.id
            val summary = if (github) githubImportedSummary(item.text) else item.importBody(sourceUrl)
            val shouldOrganizeArticle = importedStatus == "completed" &&
                (existingArticle == null || articleRepo.isExternalFavoritePlaceholder(existingArticle))
            if (linkedArticle != null) {
                if (github) {
                    val canOrganize = legacyGitHubFavoriteBody(linkedArticle.ai_markdown_content) != null ||
                        linkedArticle.ai_markdown_content == item.importMarkdown(url, sourceUrl, importedStatus)
                    itemRepo.markImported(item.id, linkedArticle.id, duplicateLinked = false,
                        aiStatus = if (canOrganize) ExternalItemAiStatus.pending else ExternalItemAiStatus.not_needed)
                    importedCount += 1
                    return@forEach
                }
                articleRepo.updateImportedFavoriteArticle(
                    id = linkedArticle.id,
                    title = linkedArticle.title?.takeIf { it.isNotBlank() } ?: item.importTitle(),
                    aiTitle = linkedArticle.ai_title,
                    aiContent = item.importBody(sourceUrl),
                    aiMarkdownContent = item.importMarkdown(url, sourceUrl, importedStatus),
                    url = url,
                    isFavorite = linkedArticle.is_favorite ?: 0L,
                    comment = linkedArticle.comment,
                    status = importedStatus,
                    coverImage = linkedArticle.cover_image,
                    coverImageUrl = linkedArticle.cover_image_url ?: item.coverImageUrlFromNormalizedJson(),
                    pubDate = linkedArticle.pub_date ?: item.source_created_at ?: item.favorited_at,
                )
                itemRepo.markImported(
                    itemId = item.id,
                    articleId = linkedArticle.id,
                    duplicateLinked = false,
                    aiStatus = if (importedStatus == "completed") ExternalItemAiStatus.pending else ExternalItemAiStatus.not_needed,
                )
                importedCount += 1
                return@forEach
            }
            val article = articleRepo.saveExternalFavoriteArticle(
                title = item.importTitle(),
                url = url,
                summary = summary,
                markdown = item.importMarkdown(url, sourceUrl, importedStatus),
                pubDate = item.source_created_at ?: item.favorited_at,
                coverImageUrl = item.coverImageUrlFromNormalizedJson(),
                status = importedStatus,
            )
            itemRepo.markImported(
                itemId = item.id,
                articleId = article.id,
                duplicateLinked = existedBeforeImport,
                aiStatus = if (shouldOrganizeArticle) ExternalItemAiStatus.pending else ExternalItemAiStatus.not_needed,
            )
            importedCount += 1
        }
        return importedCount
    }

    private fun External_favorite_item.importTitle(): String =
        canonical_url.takeIf { provider == ExternalFavoriteProvider.GITHUB.id }?.let(::githubProjectName)
            ?: title.trim().ifBlank { providerLabel(provider) }

    private fun External_favorite_item.importArticleUrl(sourceUrl: String): String {
        if (provider != ExternalFavoriteProvider.X.id || !isXArticleUrl(sourceUrl)) return sourceUrl
        return normalizedJsonString("canonical_tweet_url")
            ?.trim()
            ?.takeIf { isXStatusLikeUrl(it) }
            ?: sourceUrl
    }

    private fun externalFavoriteImportedArticleStatus(item: External_favorite_item, url: String): String =
        if (item.provider == ExternalFavoriteProvider.X.id && !isXStatusLikeUrl(url) && !isXArticleUrl(url)) {
            "pending"
        } else {
            "completed"
        }

    private fun External_favorite_item.importMarkdown(url: String, sourceUrl: String, status: String): String =
        if (status == "pending") "" else toDeterministicMarkdown(url, sourceUrl)

    private fun External_favorite_item.toDeterministicMarkdown(url: String, sourceUrl: String): String {
        if (provider == ExternalFavoriteProvider.GITHUB.id) {
            val name = githubProjectName(url)
            val body = importBody(sourceUrl)
            return listOfNotNull(name?.let { "[GitHub 仓库](https://github.com/$it)" }, body.takeIf(String::isNotBlank))
                .joinToString("\n\n")
        }
        val author = author_name.trim().ifBlank { "未知" }
        val created = source_created_at?.let { Instant.fromEpochMilliseconds(it).toString() } ?: "未知"
        val body = importBody(sourceUrl).ifBlank { "（无正文）" }
        val tweetUrl = normalizedJsonString("canonical_tweet_url")
        val articleUrl = normalizedJsonString("primary_url")
            ?.trim()
            ?.takeIf(::isXArticleUrl)
            ?: sourceUrl.takeIf(::isXArticleUrl)
        val sourceLinks = if (!tweetUrl.isNullOrBlank() && tweetUrl != url) {
            listOf("- X 链接：$tweetUrl", "- 文章链接：${articleUrl ?: url}")
        } else if (!articleUrl.isNullOrBlank() && articleUrl != url) {
            listOf("- 链接：$url", "- 文章链接：$articleUrl")
        } else {
            listOf("- 链接：$url")
        }
        return listOf(
            "# ${providerLabel(provider)}",
            "## 原文",
            (listOf("- 作者：$author", "- 时间：$created") + sourceLinks).joinToString("\n"),
            body,
            "## AI 整理",
            "待整理",
        ).joinToString("\n\n")
    }

    private fun External_favorite_item.importBody(url: String): String {
        val metadata = normalizedJsonObject()
        val directText = text.trim().takeUnless { isXArticleUrl(url) && isOnlyLinkText(it) }
        return listOf(
            metadata?.stringValue("note_text"),
            directText,
            metadata?.stringValue("url_title"),
            metadata?.stringValue("url_description"),
        )
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .distinct()
            .joinToString("\n\n")
    }

    private fun External_favorite_item.coverImageUrlFromNormalizedJson(): String? =
        runCatching {
            val root = normalizedJsonObject() ?: return@runCatching null
            (root["url_images"] as? JsonArray)
                ?.firstNotNullOfOrNull { it.jsonPrimitive.contentOrNull?.takeIf { value -> value.isNotBlank() } }
                ?: (root["media"] as? JsonArray)
                    ?.mapNotNull { it as? JsonObject }
                    ?.firstNotNullOfOrNull { media ->
                        media.stringValue("url") ?: media.stringValue("preview_image_url")
                    }
                    ?.takeIf { it.isNotBlank() }
        }.getOrNull()

    private fun External_favorite_item.normalizedJsonString(key: String): String? =
        normalizedJsonObject()?.stringValue(key)

    private fun External_favorite_item.normalizedJsonObject(): JsonObject? =
        runCatching { json.parseToJsonElement(normalized_json).jsonObject }.getOrNull()

    private fun isOnlyLinkText(value: String): Boolean {
        val link = value.trim()
            .removePrefix("链接：")
            .removePrefix("链接:")
            .removePrefix("Link:")
            .removePrefix("link:")
            .trim()
        return Regex("""^https?://(?:t\.co/[A-Za-z0-9_%-]+|(?:mobile\.)?(?:twitter\.com|x\.com)/i/article/\d+)/?$""", RegexOption.IGNORE_CASE)
            .matches(link)
    }

    private fun JsonObject.stringValue(key: String): String? =
        this[key]?.jsonPrimitive?.contentOrNull

    private companion object {
        val json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        }
    }
}

private fun providerLabel(provider: String): String = when (provider) {
    ExternalFavoriteProvider.GITHUB.id -> "GitHub Star"
    ExternalFavoriteProvider.X.id -> "X 收藏"
    else -> "外部收藏"
}
