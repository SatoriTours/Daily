package com.dailysatori.service.contentsource

import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.usesGitHubPublicTransport
import com.dailysatori.service.externalfavorites.ExternalSourceHealth
import com.dailysatori.service.externalfavorites.effectiveFavoriteSyncStatus
import com.dailysatori.service.externalfavorites.sourceHealth
import com.dailysatori.shared.db.Content_source_link
import com.dailysatori.shared.db.External_favorite_source
import com.dailysatori.shared.db.Remote_news_source

/**
 * Read-only projection of the content sources the user configured. One row is one logical source:
 * a platform account (or one independent news subscription), never a protocol.
 *
 * Two persisted subscriptions are shown as one row only when the user explicitly linked them; there
 * is no automatic matching by URL, name, host or author. A link never deletes or rewrites either
 * side, and only the side recorded in the link pulls.
 */
class ContentSourceRegistry(
    private val favoriteSources: ExternalFavoriteSourceRepository,
    private val favoriteItems: ExternalFavoriteItemRepository,
    private val remoteSources: RemoteNewsSourceRepository,
    private val remoteItems: RemoteArticleSyncRepository,
    private val links: ContentSourceLinkRepository,
    /** First-import history; null keeps the projection free of it in tests that do not need it. */
    private val history: RemoteFeedHistoryRepository? = null,
) {

    fun load(): List<LogicalContentSource> {
        val external = favoriteSources.getAll()
        val remote = remoteSources.getAll()
        val remoteById = remote.associateBy { it.id }
        // A stored association only counts between an account and a real news subscription. A timeline
        // is its own source, so a legacy or hand-made link can never fold it into another row.
        val linkRows = links.validLinks().filter { link ->
            remoteById[link.remote_source_id]?.let { twin -> !twin.isXTimelineSource() } == true
        }
        val linkByExternal = linkRows.associateBy { it.external_source_id }
        val linkByRemote = linkRows.associateBy { it.remote_source_id }

        val rows = mutableListOf<LogicalContentSource>()
        external.forEach { source ->
            val link = linkByExternal[source.id]
            val twin = link?.let { l -> remote.firstOrNull { it.id == l.remote_source_id } }
            rows += externalRow(source, link, twin)
        }
        remote.forEach { source ->
            if (linkByRemote.containsKey(source.id)) return@forEach
            rows += remoteRow(source)
        }
        return rows.sortedWith(compareBy<LogicalContentSource>({ kindOrder(it.kind) }, { it.title.lowercase() }))
    }

    private fun externalRow(
        source: External_favorite_source,
        link: Content_source_link?,
        twin: Remote_news_source?,
    ): LogicalContentSource {
        val health = sourceHealth(source.effectiveFavoriteSyncStatus(), source.last_success_at, source.last_error_code)
        val ownTransport = externalTransportOrNull(source)
        val remoteActive = link != null && twin != null &&
            link.active_side == ContentSourceLinkSide.REMOTE.value
        val transports = linkedSetOf<ContentTransportMode>()
        ownTransport?.let(transports::add)
        if (twin != null) transports += remoteTransportMode(twin.transport)
        if (transports.isEmpty()) transports += ContentTransportMode.RSS
        val activeTransport = when {
            remoteActive -> remoteTransportMode(twin?.transport)
            else -> ownTransport
        }
        // A linked row reports the state of the side that pulls, never "synced by <name>": the
        // counterpart's name belongs to the menu and the detail page, not to the list line.
        val statusKey = when {
            remoteActive && twin != null -> if (twin.enabled == 1L) STATUS_ENABLED else STATUS_DISABLED
            link != null && twin == null -> STATUS_LINK_TARGET_MISSING
            ownTransport == null -> STATUS_PICK_TRANSPORT
            source.enabled == 0L || health == ExternalSourceHealth.paused -> STATUS_PAUSED
            health == ExternalSourceHealth.needs_auth -> STATUS_NEEDS_AUTH
            health == ExternalSourceHealth.failing -> STATUS_FAILING
            health == ExternalSourceHealth.limited -> STATUS_LIMITED
            health == ExternalSourceHealth.never_synced -> STATUS_NEVER_SYNCED
            else -> STATUS_CONNECTED
        }
        return LogicalContentSource(
            key = "external-" + source.id,
            kind = externalSourceKind(source.provider),
            title = source.display_name.ifBlank { if (source.provider == ExternalFavoriteProvider.X.id) "X 收藏" else "GitHub Stars" },
            accountLabel = externalAccountLabel(source),
            externalSourceId = source.id,
            remoteSourceId = twin?.id,
            transports = transports.toList(),
            activeTransport = activeTransport,
            itemCount = if (remoteActive && twin != null) remoteItems.countBySource(twin.id) else favoriteItems.countBySource(source.id),
            otherSideItemCount = when {
                twin == null -> null
                remoteActive -> favoriteItems.countBySource(source.id)
                else -> remoteItems.countBySource(twin.id)
            },
            statusKey = statusKey,
            statusArg = null,
            needsAttention = when {
                remoteActive -> twin?.enabled == 0L
                ownTransport == null -> true
                else -> statusKey == STATUS_NEEDS_AUTH || statusKey == STATUS_FAILING
            },
            linkId = link?.id,
            linkActiveSide = link?.active_side,
            linkedLabel = twin?.name,
            syncSuppressed = remoteActive,
            historyIncomplete = historyIncomplete(if (remoteActive) twin?.id else null),
            // A public star list is the official endpoint without a token, not a token-backed API source.
            modeLabel = if (source.usesGitHubPublicTransport()) "官方公开 · 无需 Token" else null,
        )
    }

    private fun remoteRow(source: Remote_news_source): LogicalContentSource {
        val enabled = source.enabled == 1L
        val timeline = source.isXTimelineSource()
        return LogicalContentSource(
            key = "remote-" + source.id,
            kind = if (timeline) ContentSourceKind.X_TIMELINE else ContentSourceKind.NEWS_FEED,
            title = source.name.ifBlank { if (timeline) "X 时间轴" else "新闻订阅" },
            accountLabel = "",
            externalSourceId = null,
            remoteSourceId = source.id,
            transports = listOf(remoteTransportMode(source.transport)),
            activeTransport = remoteTransportMode(source.transport),
            itemCount = remoteItems.countBySource(source.id),
            statusKey = if (enabled) STATUS_ENABLED else STATUS_DISABLED,
            needsAttention = false,
            historyIncomplete = historyIncomplete(source.id),
        )
    }

    /**
     * A walk that exists and is not finished means older articles of this source are still missing. An
     * absent walk is not a gap: such a source is incremental on purpose, not half imported.
     */
    private fun historyIncomplete(remoteSourceId: Long?): Boolean {
        val state = remoteSourceId?.let { history?.find(it) } ?: return false
        return !state.status.finished && state.status != RemoteFeedHistoryStatus.OFF
    }

    /** A locally created RSS subscription has no remote account name; its "RSS" placeholder is not repeated. */
    private fun externalAccountLabel(source: External_favorite_source): String {
        val localRss = source.account_id.startsWith("x-rss-local-") || source.account_id.startsWith("github-rss-local-")
        if (localRss) return ""
        return source.account_name.ifBlank { source.account_id }
    }

    companion object {
        const val STATUS_LINKED_FROM = "content_sources.status.linked_from"
        const val STATUS_LINK_DISABLED = "content_sources.status.link_disabled"
        const val STATUS_LINK_TARGET_MISSING = "content_sources.status.link_target_missing"
        const val STATUS_PICK_TRANSPORT = "content_sources.status.pick_transport"
        const val STATUS_PAUSED = "content_sources.status.paused"
        const val STATUS_NEEDS_AUTH = "content_sources.status.needs_auth"
        const val STATUS_FAILING = "content_sources.status.failing"
        const val STATUS_LIMITED = "content_sources.status.limited"
        const val STATUS_NEVER_SYNCED = "content_sources.status.never_synced"
        const val STATUS_CONNECTED = "content_sources.status.connected"
        const val STATUS_ENABLED = "content_sources.status.enabled"
        const val STATUS_DISABLED = "content_sources.status.disabled"
        const val STATUS_NEEDS_FEED = "content_sources.status.needs_feed"

        /** Statuses that only restate "this source works"; the list keeps them out of the row. */
        val NORMAL_STATUSES = setOf(STATUS_ENABLED, STATUS_CONNECTED)

        /** Rank of a row kind in the unified list; platforms come last, after feeds. */
        fun kindOrder(kind: ContentSourceKind): Int = when (kind) {
            ContentSourceKind.X_FAVORITES -> 0
            ContentSourceKind.GITHUB_STARS -> 1
            ContentSourceKind.X_TIMELINE -> 2
            ContentSourceKind.NEWS_FEED -> 3
            ContentSourceKind.PLATFORM_FEED -> 4
        }
    }

}
