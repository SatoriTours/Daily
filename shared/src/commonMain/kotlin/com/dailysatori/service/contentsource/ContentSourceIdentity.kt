package com.dailysatori.service.contentsource

import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.githubFavoriteTransport
import com.dailysatori.service.externalfavorites.usesGitHubRssTransport
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.externalfavorites.xFavoriteTransport
import com.dailysatori.shared.db.External_favorite_source

/** What a logical content source actually is; the transport protocol is never part of this identity. */
enum class ContentSourceKind { X_FAVORITES, X_TIMELINE, GITHUB_STARS, NEWS_FEED, PLATFORM_FEED }

/** A protocol a logical source can pull content with. */
enum class ContentTransportMode { API, RSS }

/** One row of the content source list: a logical source, not a protocol. */
data class LogicalContentSource(
    val key: String,
    val kind: ContentSourceKind,
    val title: String,
    val accountLabel: String,
    val externalSourceId: Long?,
    val remoteSourceId: Long?,
    val transports: List<ContentTransportMode>,
    /** Null when the stored source never recorded a transport choice (legacy X without a marker). */
    val activeTransport: ContentTransportMode?,
    /** Items of the side that currently pulls; never the sum of both sides. */
    val itemCount: Long,
    /** Items kept by the linked twin that is not pulling right now. */
    val otherSideItemCount: Long? = null,
    /** Translation key of the row status; the UI resolves it with [statusArg]. */
    val statusKey: String,
    val statusArg: String? = null,
    val needsAttention: Boolean,
    val linkId: Long? = null,
    /** Which persisted subscription currently pulls; null when this source is not linked. */
    val linkActiveSide: String? = null,
    /** Name of the other persisted subscription of the same logical source, if linked. */
    val linkedLabel: String? = null,
    /** True when the external side is currently suppressed because the linked news side pulls. */
    val syncSuppressed: Boolean = false,
    /** Older content of this source is still missing: its first-import walk is not finished yet. */
    val historyIncomplete: Boolean = false,
    /** Hot-news platform key when this row is one platform feed; null for account and news rows. */
    val platformKey: String? = null,
)

fun externalSourceKind(provider: String): ContentSourceKind = when (provider) {
    ExternalFavoriteProvider.X.id -> ContentSourceKind.X_FAVORITES
    ExternalFavoriteProvider.GITHUB.id -> ContentSourceKind.GITHUB_STARS
    else -> ContentSourceKind.NEWS_FEED
}

/**
 * The stored transport of an external source, or null when it has never recorded an explicit choice.
 * A legacy X source is not silently reported as API: its sync is refused until a mode is chosen.
 */
fun externalTransportOrNull(source: External_favorite_source): ContentTransportMode? = when (source.provider) {
    ExternalFavoriteProvider.X.id -> when {
        source.usesXRssTransport() -> ContentTransportMode.RSS
        xFavoriteTransport(source.config_json) == "api" -> ContentTransportMode.API
        else -> null
    }
    ExternalFavoriteProvider.GITHUB.id -> when {
        source.usesGitHubRssTransport() -> ContentTransportMode.RSS
        githubFavoriteTransport(source.config_json) == "api" -> ContentTransportMode.API
        else -> ContentTransportMode.API
    }
    else -> ContentTransportMode.API
}

fun externalSourceTransport(source: External_favorite_source): ContentTransportMode =
    externalTransportOrNull(source) ?: ContentTransportMode.RSS

fun remoteTransportMode(transport: String?): ContentTransportMode =
    if (transport == REMOTE_NEWS_TRANSPORT_API) ContentTransportMode.API else ContentTransportMode.RSS

fun transportLabel(mode: ContentTransportMode): String = when (mode) {
    ContentTransportMode.API -> "API"
    ContentTransportMode.RSS -> "RSS"
}

/**
 * Comparable form of a stored article address. Only syntax is normalized (scheme/host case,
 * www prefix, twitter.com alias, query, fragment, trailing slash); no two different addresses are
 * ever treated as the same article, and a shared address never proves two sources are one account.
 */
fun normalizeContentUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (!trimmed.contains("://")) return null
    val withoutScheme = trimmed.substringAfter("://")
    val authorityAndPath = withoutScheme.substringBefore('#')
    val authority = authorityAndPath.substringBefore('/').lowercase()
    if (authority.isEmpty() || '.' !in authority) return null
    val path = authorityAndPath.substringAfter('/', missingDelimiterValue = "").substringBefore('?').trimEnd('/')
    val host = authority.removePrefix("www.").removePrefix("mobile.").let {
        if (it == "twitter.com") "x.com" else it
    }
    return "https://" + host + if (path.isEmpty()) "" else "/" + path
}
