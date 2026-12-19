package com.dailysatori.service.remotenews

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder

@Serializable
data class RemoteNewsPagination(
    val page: Int = 1,
    @SerialName("per_page") val perPage: Int = 20,
    val total: Int = 0,
    @SerialName("total_pages") val totalPages: Int = 0,
    val next: Int? = null,
)

@Serializable
data class RemoteArticle(
    val id: Long,
    val title: String? = null,
    val url: String? = null,
    val summary: String? = null,
    @Serializable(with = RemoteArticleViewpointsSerializer::class)
    val viewpoints: List<String> = emptyList(),
    val status: String? = null,
    @SerialName("source_type") val sourceType: String? = null,
    @SerialName("feed_id") val feedId: Long? = null,
    @SerialName("feed_name") val feedName: String? = null,
    val domain: String? = null,
    @SerialName("importance_score") val importanceScore: Double? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("processed_at") val processedAt: String? = null,
    val content: String? = null,
    @SerialName("body_kind") val bodyKind: com.dailysatori.service.articleai.ArticleBodyKind =
        com.dailysatori.service.articleai.ArticleBodyKind.BODY,
    @SerialName("summary_language") val summaryLanguage: String? = null,
    /** Provenance of [summary]; null means the pair carries no summary at all. */
    @SerialName("summary_source") val summarySource: String? = null,
    @kotlinx.serialization.Transient val originalListText: String = "",
    /** Publisher's list description, not a verified summary. */
    val description: String? = null,
)

@Serializable
data class RemoteDigest(
    val id: Long,
    val date: String? = null,
    val title: String? = null,
    val summary: String? = null,
    val highlights: List<String> = emptyList(),
    val sections: List<RemoteDigestSection> = emptyList(),
    @SerialName("article_count") val articleCount: Int = 0,
    @SerialName("manual_count") val manualCount: Int = 0,
    @SerialName("feed_count") val feedCount: Int = 0,
    @SerialName("generated_at") val generatedAt: String? = null,
    @SerialName("started_at") val startedAt: String? = null,
    val articles: List<RemoteArticle> = emptyList(),
)

@Serializable
data class RemoteDigestSection(
    val topic: String? = null,
    val title: String? = null,
    val highlights: List<String> = emptyList(),
    val summary: String? = null,
)

@Serializable
data class RemoteFeed(
    val id: Long,
    val name: String? = null,
    val url: String? = null,
    @SerialName("feed_type") val feedType: String? = null,
    val category: String? = null,
    val status: String? = null,
    @SerialName("is_enabled") val isEnabled: Boolean = false,
    @SerialName("is_global") val isGlobal: Boolean = false,
    @SerialName("refresh_interval") val refreshInterval: Int? = null,
    @SerialName("last_fetched_at") val lastFetchedAt: String? = null,
    @SerialName("next_fetch_at") val nextFetchAt: String? = null,
    @SerialName("health_score") val healthScore: Double? = null,
)

@Serializable
data class RemoteArticlesResponse(
    val articles: List<RemoteArticle> = emptyList(),
    val pagination: RemoteNewsPagination = RemoteNewsPagination(),
)

@Serializable
data class RemoteArticleResponse(val article: RemoteArticle)

@Serializable
data class RemoteDigestsResponse(
    val digests: List<RemoteDigest> = emptyList(),
    val pagination: RemoteNewsPagination = RemoteNewsPagination(),
)

@Serializable
data class RemoteDigestResponse(val digest: RemoteDigest)

@Serializable
data class RemoteFeedsResponse(
    val feeds: List<RemoteFeed> = emptyList(),
    val pagination: RemoteNewsPagination = RemoteNewsPagination(),
)

data class RemoteNewsConfigValues(
    val baseUrl: String,
    val token: String,
)

/** One raw feed entry and its mapped article (null when title and body are both missing). */
data class RemoteFeedPreviewEntry(
    val link: String?,
    val article: RemoteArticle?,
)

/** One preview read: every parsed entry up to the bound plus the full parsed entry count. */
data class RemoteFeedPreview(
    val entries: List<RemoteFeedPreviewEntry>,
    val entryCount: Int,
    /** RFC 5005 relations of this document's head, already resolved against its final address. */
    val links: RemoteFeedLinks = RemoteFeedLinks(),
    val isArchive: Boolean = false,
    val isComplete: Boolean = false,
    /** Decoded size of the document, used by a run budget that reads more than one document. */
    val bytes: Int = 0,
)

sealed class RemoteNewsResult<out T> {
    data class Success<T>(val value: T) : RemoteNewsResult<T>()

    /**
     * [transient] is the retry authority: an address that answers 404 or a body that is not an RSS/Atom
     * document cannot heal by waiting, so the owning task ends instead of retrying in the background.
     */
    data class Failure(
        val message: String,
        val transient: Boolean = true,
        /** Stable, displayable reason; never contains the subscription address or a credential. */
        val code: String = "unknown",
    ) : RemoteNewsResult<Nothing>()
}

private object RemoteArticleViewpointsSerializer : KSerializer<List<String>> {
    private val delegate = ListSerializer(String.serializer())
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun deserialize(decoder: Decoder): List<String> {
        if (decoder !is JsonDecoder) return delegate.deserialize(decoder)
        return remoteArticleViewpointsFromJsonElement(decoder.decodeJsonElement())
    }

    override fun serialize(encoder: Encoder, value: List<String>) = delegate.serialize(encoder, value)
}
