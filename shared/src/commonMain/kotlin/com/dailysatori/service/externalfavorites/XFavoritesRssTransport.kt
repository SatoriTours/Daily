package com.dailysatori.service.externalfavorites

import com.dailysatori.service.remotenews.RemoteFeedPage
import com.dailysatori.service.remotenews.RemoteFeedPreview
import com.dailysatori.service.remotenews.RemoteNewsConfigValues
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.service.remotenews.remoteFeedFollowableUrl
import com.dailysatori.service.remotenews.remoteFeedOlderDocumentUrl
import com.dailysatori.service.remotenews.remoteFeedPagingMode
import com.dailysatori.service.remotenews.remoteFeedSameOrigin
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.datetime.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Values stored in the non-secret config_json of an external favorite source. */
const val X_FAVORITES_TRANSPORT_SCHEMA_KEY = "transport"
const val X_FAVORITES_RSS_TRANSPORT = "rss"
const val X_FAVORITES_RSS_SCOPE = "current_window"
const val X_FAVORITES_RSS_URL_SECRET_KEY = "rss_url"
const val X_FAVORITES_RSS_TOKEN_SECRET_KEY = "rss_token"

/** The private subscription is stored only in the encrypted auth_json column. */
data class XFavoritesRssSubscription(val url: String, val token: String) {
    override fun toString(): String = "XFavoritesRssSubscription(<redacted>)"
}

class XFavoritesRssAccessException(val entryDocument: Boolean) : FavoriteProviderException(
    401,
    if (entryDocument) "无法访问 X 收藏 RSS 订阅，请检查已保存的地址和凭据"
    else "X 收藏 RSS 的后续页面拒绝访问，已保存的收藏和同步进度已保留",
) {
    val code: String get() = if (entryDocument) "rss_auth_failed" else "rss_page_access_denied"
}

enum class XFavoritesRssErrorCode {
    source_not_found,
    source_not_x,
    invalid_url,
    insecure_url,
    auth_failed,
    rate_limited,
    not_found,
    not_feed,
    no_x_posts,
    too_large,
    timeout,
    server_error,
    network,
    redirect_refused,
    unverified_entries,
    feed_changed,
    duplicate_source,
    invalid_limit,
    sample_limit_changed,
    confirmation_required,
    preview_required,
    preview_expired,
    preview_mismatch,
    subscription_changed,
    stale_preview,
    not_rss,
    credential_missing,
    account_mismatch,
}

sealed interface XFavoritesRssReadResult {
    /**
     * [nextUrl] is the older document the feed itself declared (RFC 5005 "next" or "prev-archive"),
     * already resolved and origin-checked; null means this document ends the chain. The reader never
     * invents a page address, so a feed without relations is a single document per run.
     */
    data class Success(
        val entries: List<XFavoritesRssEntry>,
        val entryCount: Int,
        val inspectedEntries: Int,
        val unverifiedEntries: Int,
        val duplicateEntries: Int,
        val nextUrl: String? = null,
    ) : XFavoritesRssReadResult

    data class Failure(val code: XFavoritesRssErrorCode, val message: String) : XFavoritesRssReadResult
}

/** One X post recognized inside a private favorites feed. [canonicalUrl] is public, the feed URL is not. */
data class XFavoritesRssEntry(
    val statusId: String,
    val canonicalUrl: String,
    val title: String,
    val text: String,
    val publishedAt: String?,
) {
    fun toDraft(): ExternalFavoriteItemDraft = ExternalFavoriteItemDraft(
        provider = ExternalFavoriteProvider.X.id,
        externalId = statusId,
        canonicalUrl = canonicalUrl,
        title = title,
        text = text,
        authorName = canonicalUrl.authorHandle(),
        sourceCreatedAt = publishedAt?.let { runCatching { Instant.parse(it).toEpochMilliseconds() }.getOrNull() },
        // A feed never proves when the user favorited the post, so no synthetic time is invented.
        favoritedAt = null,
        normalizedJson = buildJsonObject {
            put("source", "x_rss")
            put("canonical_tweet_url", canonicalUrl)
            put("x_rss_scope", X_FAVORITES_RSS_SCOPE)
        }.toString(),
        // Deliberately no feed address, query, token, or raw document here.
        debugJson = "",
        contentHash = sha256Hex("x-rss|$statusId|$title|$text"),
        aiInputHash = sha256Hex("x-rss-ai|$statusId|$title|$text"),
    )
}

/**
 * Reads one bounded private RSS/Atom document as an X favorites window. It never guesses pages, never
 * invents history, never writes, and suppresses the raw response body from task HTTP capture.
 */
class XFavoritesRssReader(private val remoteNews: RemoteNewsService) {
    /**
     * Reads one document of the private subscription. [pageUrl] must be a link this feed declared
     * earlier; the returned [XFavoritesRssReadResult.Success.nextUrl] is the next declared document, so
     * the caller walks the chain the feed defines instead of guessing page numbers.
     */
    suspend fun read(
        subscription: XFavoritesRssSubscription,
        limit: Int = X_RSS_MAX_ENTRIES,
        timeoutMillis: Long = X_RSS_TIMEOUT_MS,
        maxBytes: Int = X_RSS_MAX_BYTES,
        pageUrl: String? = null,
    ): XFavoritesRssReadResult {
        val url = subscription.url.trim()
        if (url.isBlank() || url.any(Char::isWhitespace)) {
            return XFavoritesRssReadResult.Failure(XFavoritesRssErrorCode.invalid_url, "请填写有效的 X 收藏 RSS 地址")
        }
        if (!url.startsWith("https://")) {
            return XFavoritesRssReadResult.Failure(XFavoritesRssErrorCode.insecure_url, "私有收藏订阅必须使用 HTTPS 地址")
        }
        val boundedLimit = limit.coerceIn(1, X_RSS_MAX_ENTRIES)
        return when (val result = remoteNews.fetchPrivateFeedPage(
            config = RemoteNewsConfigValues(url, subscription.token.trim()),
            pageUrl = pageUrl,
            limit = boundedLimit,
            timeoutMillis = timeoutMillis,
            maxBytes = maxBytes,
        )) {
            is RemoteNewsResult.Success -> fromPreview(result.value, entryUrl = url)
            is RemoteNewsResult.Failure -> XFavoritesRssReadResult.Failure(
                code = result.code.toRssErrorCode(),
                message = result.code.toRssErrorMessage(),
            )
        }
    }

    private fun fromPreview(preview: RemoteFeedPreview, entryUrl: String): XFavoritesRssReadResult {
        val seen = HashSet<String>()
        val entries = ArrayList<XFavoritesRssEntry>()
        var unverified = 0
        var duplicates = 0
        // Validate every raw entry before any GUID-based article deduplication. Two different X
        // status ids that share a GUID must both survive; only the stable status id deduplicates.
        for (entry in preview.entries) {
            val statusUrl = entry.link?.trim()?.takeIf { xPostIdFromStatusUrl(it) != null }
            val statusId = statusUrl?.let(::xPostIdFromStatusUrl)
            if (statusUrl == null || statusId == null) {
                unverified += 1
                continue
            }
            if (!seen.add(statusId)) {
                duplicates += 1
                continue
            }
            val article = entry.article
            entries += XFavoritesRssEntry(
                statusId = statusId,
                canonicalUrl = canonicalizeXStatusUrl(statusUrl) ?: "https://x.com/i/status/$statusId",
                title = article?.title?.trim().orEmpty(),
                text = article?.content?.trim()?.takeIf(String::isNotBlank)
                    ?: article?.summary?.trim().orEmpty(),
                publishedAt = article?.publishedAt,
            )
        }
        if (entries.isEmpty()) {
            return XFavoritesRssReadResult.Failure(
                XFavoritesRssErrorCode.no_x_posts,
                "订阅中没有可识别的 X 帖子链接，未切换",
            )
        }
        return XFavoritesRssReadResult.Success(
            entries = entries,
            entryCount = preview.entryCount,
            inspectedEntries = preview.entries.size,
            unverifiedEntries = unverified,
            duplicateEntries = duplicates,
            nextUrl = nextDocumentUrl(preview, entryUrl),
        )
    }

    /**
     * The older document this feed declares, or null when it declares none, when the reference is not a
     * usable http(s) address, when following it would downgrade the transport, or when it leaves the
     * subscription origin: the private credential is only ever sent to the address the user configured.
     */
    private fun nextDocumentUrl(preview: RemoteFeedPreview, entryUrl: String): String? {
        val page = RemoteFeedPage(
            url = entryUrl,
            articles = emptyList(),
            links = preview.links,
            isArchive = preview.isArchive,
            isComplete = preview.isComplete,
        )
        val declared = remoteFeedOlderDocumentUrl(page, remoteFeedPagingMode(page)) ?: return null
        val followable = remoteFeedFollowableUrl(declared, entryUrl) ?: return null
        // The private subscription is always https, so a followed document must be https and stay on
        // the entry origin: the token is only ever sent there.
        return followable.takeIf { it.startsWith("https://") && remoteFeedSameOrigin(it, entryUrl) }
    }
}

fun xTransportGeneration(configJson: String): Long = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[X_FAVORITES_TRANSPORT_GENERATION_KEY]
        ?.jsonPrimitive?.contentOrNull?.toLongOrNull()
}.getOrNull() ?: 0L

fun xFavoriteTransport(configJson: String): String? = runCatching {
    Json.parseToJsonElement(configJson).jsonObject[X_FAVORITES_TRANSPORT_SCHEMA_KEY]
        ?.jsonPrimitive?.contentOrNull
}.getOrNull()

/** True when the source still holds a usable official X access token, whatever other keys exist. */
fun hasXOAuthAccessToken(authJson: String): Boolean {
    val root = runCatching { Json.parseToJsonElement(authJson).jsonObject }.getOrNull() ?: return false
    return listOf("access_token", "bearer_token", "token").any { key ->
        root[key]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true
    }
}

/** Marks the source as API-backed again; the private subscription stays stored but inactive. */
internal fun xFavoritesApiConfigJson(existingConfigJson: String, generation: Long): String {
    val values = runCatching { Json.parseToJsonElement(existingConfigJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[X_FAVORITES_TRANSPORT_SCHEMA_KEY] = JsonPrimitive("api")
    values[X_FAVORITES_TRANSPORT_GENERATION_KEY] = JsonPrimitive(generation)
    values.remove("x_rss_scope")
    X_RSS_OLD_CURSOR_KEYS.forEach(values::remove)
    return JsonObject(values).toString()
}

fun External_favorite_source.usesXRssTransport(): Boolean =
    provider == ExternalFavoriteProvider.X.id && xFavoriteTransport(config_json) == X_FAVORITES_RSS_TRANSPORT

/** Old snapshots may store an OAuth restore flag or an auth error from any RSS document. */
fun External_favorite_source.effectiveFavoriteSyncStatus(): String {
    if (!usesXRssTransport() || status !in setOf("auth_required", "auth_check_required")) return status
    val subscription = xFavoritesRssSubscription(auth_json) ?: return "auth_required"
    return when (last_error_code) {
        "rss_auth_failed" -> "auth_required"
        "auth_failed" -> {
            val entry = sha256Hex(subscription.url)
            // Old runs recorded the document before reading it. An unknown or later page gets a retry.
            val pending = runCatching { readRssWalkCheckpoint(config_json, entry)?.pendingDocument }.getOrNull()
            if (pending == entry) "auth_required" else "failed"
        }
        "rate_limited" -> "rate_limited"
        "" -> if (status == "auth_check_required") "idle" else "failed"
        else -> "failed"
    }
}

fun xFavoritesRssSubscription(authJson: String): XFavoritesRssSubscription? {
    val root = runCatching { Json.parseToJsonElement(authJson) as? JsonObject }.getOrNull() ?: return null
    val url = (root[X_FAVORITES_RSS_URL_SECRET_KEY] as? JsonPrimitive)
        ?.takeIf { it.isString }?.contentOrNull?.trim().orEmpty()
    if (url.isBlank()) return null
    return XFavoritesRssSubscription(
        url = url,
        token = (root[X_FAVORITES_RSS_TOKEN_SECRET_KEY] as? JsonPrimitive)
            ?.takeIf { it.isString }?.contentOrNull?.trim().orEmpty(),
    )
}

/** Adds the private subscription to auth_json while preserving unrelated existing credentials. */
internal fun xFavoritesRssAuthJson(existingAuthJson: String, url: String, token: String): String {
    val values = runCatching { Json.parseToJsonElement(existingAuthJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[X_FAVORITES_RSS_URL_SECRET_KEY] = JsonPrimitive(url.trim())
    if (token.isBlank()) values.remove(X_FAVORITES_RSS_TOKEN_SECRET_KEY)
    else values[X_FAVORITES_RSS_TOKEN_SECRET_KEY] = JsonPrimitive(token.trim())
    return JsonObject(values).toString()
}

/**
 * Marks the source as an RSS-backed X favorites window and drops every cursor/history fact that
 * belongs to the old Bookmarks API. Items, articles and unrelated config keys are untouched.
 */
internal fun xFavoritesRssConfigJson(existingConfigJson: String, generation: Long): String {
    val values = runCatching { Json.parseToJsonElement(existingConfigJson).jsonObject }
        .getOrNull()
        ?.toMutableMap()
        ?: mutableMapOf()
    values[X_FAVORITES_TRANSPORT_SCHEMA_KEY] = JsonPrimitive(X_FAVORITES_RSS_TRANSPORT)
    values["x_rss_scope"] = JsonPrimitive(X_FAVORITES_RSS_SCOPE)
    values[X_FAVORITES_TRANSPORT_GENERATION_KEY] = JsonPrimitive(generation)
    X_RSS_OLD_SYNC_KEYS.forEach(values::remove)
    return JsonObject(values).toString()
}

private fun String.toRssErrorCode(): XFavoritesRssErrorCode = when (this) {
    "auth_failed" -> XFavoritesRssErrorCode.auth_failed
    "rate_limited" -> XFavoritesRssErrorCode.rate_limited
    "not_found" -> XFavoritesRssErrorCode.not_found
    "not_feed" -> XFavoritesRssErrorCode.not_feed
    "too_large" -> XFavoritesRssErrorCode.too_large
    "timeout" -> XFavoritesRssErrorCode.timeout
    "server_error" -> XFavoritesRssErrorCode.server_error
    "redirect" -> XFavoritesRssErrorCode.redirect_refused
    else -> XFavoritesRssErrorCode.network
}

private fun String.toRssErrorMessage(): String = when (this) {
    "auth_failed" -> "订阅需要有效凭据或当前凭据已失效，未切换，也未回退到 X 官方接口"
    "rate_limited" -> "订阅服务请求过于频繁，请稍后重试"
    "not_found" -> "订阅地址不存在，请检查完整地址"
    "not_feed" -> "返回内容不是有效的 RSS/Atom 订阅，未切换"
    "too_large" -> "订阅文档超过读取上限，未切换"
    "timeout" -> "读取订阅超时，请稍后重试"
    "server_error" -> "订阅服务暂时不可用，请稍后重试"
    "redirect" -> "私有订阅返回了重定向，已拒绝，未发送到其他地址"
    else -> "无法读取订阅，请检查地址与网络后重试"
}

private fun String.authorHandle(): String {
    val path = removePrefix("https://x.com/").removePrefix("http://x.com/")
    val handle = path.substringBefore("/status/")
    return handle.takeIf { it.isNotBlank() && it != "i" }.orEmpty()
}

const val X_FAVORITES_TRANSPORT_GENERATION_KEY = "x_transport_generation"

internal const val X_RSS_MAX_ENTRIES = 200
internal const val X_RSS_TIMEOUT_MS = 20_000L
internal const val X_RSS_MAX_BYTES = 2_000_000

internal val X_RSS_PROTECTED_CONFIG_KEYS = setOf(
    X_FAVORITES_TRANSPORT_SCHEMA_KEY,
    "x_rss_scope",
    X_FAVORITES_TRANSPORT_GENERATION_KEY,
)

internal val X_RSS_OLD_CURSOR_KEYS = setOf(
    "x_latest_cursor",
    "x_latest_boundary",
    "x_latest_candidate",
    "x_latest_order",
    "history_cursor",
    "history_complete",
    "history_complete_anchor_cursor",
    "x_article_repair_cursor",
    // A plaintext address field of an unreleased build: dropped on every config write.
    "rss_resume_url",
)

internal val X_RSS_OLD_SYNC_KEYS = X_RSS_OLD_CURSOR_KEYS + setOf(
    "last_added_items",
    "last_existing_items",
    "latest_check_complete",
    "last_latest_added_items",
)
