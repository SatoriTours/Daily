package com.dailysatori.ui.feature.settings.contentsources

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkResult
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.contentsource.ContentSourceKind
import com.dailysatori.service.contentsource.ContentSourceLinkService
import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.contentsource.LogicalContentSource
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.contentsource.transportLabel
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.hotnews.HotNewsBoard
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsSourcePreferences
import com.dailysatori.service.hotnews.HotNewsService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ContentSourcesSettingsState(
    /** News subscriptions and favorite accounts; platform feeds live in [platforms]. */
    val sources: List<LogicalContentSource> = emptyList(),
    /** Every hot-list platform, including ones never configured, so the menu needs no search. */
    val platforms: List<PlatformSourceUi> = emptyList(),
    val hotNewsEnabledCount: Int = 0,
    val hotNewsTotalCount: Int = HotNewsPlatform.entries.size,
    val hasExternalFavorites: Boolean = false,
    val notice: ContentSourceNotice? = null,
    /** Platform whose inline switch is being saved, so the row can show real progress. */
    val togglingPlatformKey: String? = null,
    /** Cheap row hints: whether an unlinked counterpart of this kind exists at all. */
    val canLinkAccountRow: Boolean = false,
    val canLinkNewsRow: Boolean = false,
    /** Platform feeds the user did not add yet; the single add entry offers exactly these. */
    val platformsToAdd: List<HotNewsPlatform> = emptyList(),
)

/** One hot-list platform row: its real configuration, never a placeholder for an unread board. */
data class PlatformSourceUi(
    val platformKey: String,
    val title: String,
    val enabled: Boolean,
    val hasFeed: Boolean,
    val itemCount: Long,
    val statusKey: String,
    val needsAttention: Boolean,
)

/** A user-facing message as a translation key, so the list stays language-agnostic. */
data class ContentSourceNotice(val key: String, val arg: String? = null)

/** One candidate the "关联到已有来源" dialog can offer for the selected logical source. */
data class LinkCandidateUi(
    val remoteSourceId: Long,
    val externalSourceId: Long,
    val label: String,
    val detail: String,
)

class ContentSourcesSettingsViewModel(
    private val favoriteSourceRepo: ExternalFavoriteSourceRepository,
    private val favoriteItemRepo: ExternalFavoriteItemRepository,
    private val remoteNewsSourceRepo: RemoteNewsSourceRepository,
    private val remoteArticleRepo: RemoteArticleSyncRepository,
    private val linkRepo: ContentSourceLinkRepository,
    private val linkService: ContentSourceLinkService,
    private val historyRepo: RemoteFeedHistoryRepository,
    private val hotNewsService: HotNewsService? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val registry = ContentSourceRegistry(
        favoriteSources = favoriteSourceRepo,
        favoriteItems = favoriteItemRepo,
        remoteSources = remoteNewsSourceRepo,
        remoteItems = remoteArticleRepo,
        links = linkRepo,
        history = historyRepo,
    )
    private val _state = MutableStateFlow(ContentSourcesSettingsState())
    val state: StateFlow<ContentSourcesSettingsState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) { buildState() }
            _state.update { current -> loaded.copy(notice = current.notice) }
        }
    }

    fun showNotice(key: String, arg: String? = null) {
        if (key.isBlank()) return
        _state.update { it.copy(notice = ContentSourceNotice(key, arg?.takeIf(String::isNotBlank))) }
    }

    fun consumeNotice() {
        _state.update { it.copy(notice = null) }
    }

    /** News subscriptions that are not linked yet, offered for the selected account. */
    fun linkCandidates(row: LogicalContentSource): List<LinkCandidateUi> = runCatching {
        val linkedRemote = linkRepo.all().map { it.remote_source_id }.toSet()
        val linkedExternal = linkRepo.all().map { it.external_source_id }.toSet()
        val externalId = row.externalSourceId
        if (externalId != null) {
            if (externalId in linkedExternal) return emptyList()
            remoteNewsSourceRepo.getAll()
                .filter { it.id !in linkedRemote }
                .map { source ->
                    LinkCandidateUi(
                        remoteSourceId = source.id,
                        externalSourceId = externalId,
                        label = source.name.ifBlank { "新闻订阅 #" + source.id },
                        detail = "新闻订阅 · " + remoteArticleRepo.countBySource(source.id) + " 篇",
                    )
                }
        } else {
            val remoteId = row.remoteSourceId ?: return emptyList()
            if (remoteId in linkedRemote) return emptyList()
            favoriteSourceRepo.getAll()
                .filter { it.id !in linkedExternal }
                .map { source ->
                    LinkCandidateUi(
                        remoteSourceId = remoteId,
                        externalSourceId = source.id,
                        label = source.account_name.ifBlank { source.account_id } + " · " +
                            if (source.provider == ExternalFavoriteProvider.X.id) "X 收藏" else "GitHub Stars",
                        detail = "已保存 " + favoriteItemRepo.countBySource(source.id) + " 条 · " +
                            (if (source.provider == ExternalFavoriteProvider.X.id) "X" else "GitHub"),
                    )
                }
        }
    }.getOrDefault(emptyList())

    /**
     * Links the two persisted subscriptions of one logical source. The side that already has content
     * stays the current transport, so linking never starts a second pull of the same articles.
     */
    /** Item counts of both sides, so the user can see which one currently has content. */
    fun linkSideCounts(candidate: LinkCandidateUi): Pair<Long, Long> = runCatching {
        remoteArticleRepo.countBySource(candidate.remoteSourceId) to favoriteItemRepo.countBySource(candidate.externalSourceId)
    }.getOrDefault(0L to 0L)

    /**
     * Links two subscriptions once the user explicitly chose which side keeps pulling. Linking is
     * never inferred from shared URLs, names or authors, and the other side is only paused from
     * pulling: its items, cursors and credentials stay.
     */
    fun link(candidate: LinkCandidateUi, side: ContentSourceLinkSide) {
        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                linkService.link(candidate.externalSourceId, candidate.remoteSourceId, side)
            }
            val notice = when (result) {
                is ContentSourceLinkResult.Linked -> ContentSourceNotice(
                    if (side == ContentSourceLinkSide.REMOTE) "content_sources.notice.linked_remote"
                    else "content_sources.notice.linked_external",
                )
                is ContentSourceLinkResult.Rejected -> ContentSourceNotice("content_sources.notice.link_rejected", result.reason)
                ContentSourceLinkResult.NotFound -> ContentSourceNotice("content_sources.notice.link_failed")
            }
            load()
            _state.update { it.copy(notice = notice) }
        }
    }

    fun setActiveSide(row: LogicalContentSource, side: ContentSourceLinkSide) {
        val linkId = row.linkId ?: return
        viewModelScope.launch {
            withContext(ioDispatcher) { linkService.setActiveSide(linkId, side) }
            load()
            showNotice(
                if (side == ContentSourceLinkSide.REMOTE) "content_sources.notice.active_remote"
                else "content_sources.notice.active_external",
            )
        }
    }

    /**
     * Platform feeds are configured in the hot-news preferences, not in the article store. Every platform
     * stays visible, configured or not, so the content menu can find and open it without searching; a
     * row only claims a saved feed when one really exists.
     */
    private fun platformRows(): List<PlatformSourceUi> = platformSourceRows(
        platforms = HotNewsPlatform.entries,
        preferences = hotNewsService?.preferences?.value ?: HotNewsSourcePreferences(),
        boards = hotNewsService?.boards?.value.orEmpty(),
    )

    /**
     * Enables or disables one platform in place. The saved feed address is never rewritten, and the
     * result is reported only after the preference really changed.
     */
    fun setPlatformEnabled(platformKey: String, enabled: Boolean) {
        val service = hotNewsService ?: return
        val platform = HotNewsPlatform.entries.firstOrNull { it.key == platformKey } ?: return
        val config = service.preferences.value.source(platform)
        if (config.feedUrl.isBlank()) {
            showNotice("content_sources.status.needs_feed")
            return
        }
        if (_state.value.togglingPlatformKey != null) return
        _state.update { it.copy(togglingPlatformKey = platformKey) }
        viewModelScope.launch {
            val saved = runCatching {
                withContext(ioDispatcher) { service.configure(platform, enabled, config.feedUrl) }
            }.isSuccess
            _state.update {
                it.copy(
                    togglingPlatformKey = null,
                    notice = ContentSourceNotice(
                        when {
                            !saved -> "content_sources.notice.platform_failed"
                            enabled -> "content_sources.notice.platform_enabled"
                            else -> "content_sources.notice.platform_disabled"
                        },
                        platform.displayName.takeIf { saved },
                    ),
                )
            }
            load()
        }
    }

    /** Platforms that are not in the list yet, so the add entry never offers a duplicate row. */
    fun platformsToAdd(): List<HotNewsPlatform> {
        val configured = hotNewsService?.preferences?.value?.sources.orEmpty()
        return HotNewsPlatform.entries.filter { platform ->
            val config = configured[platform.key] ?: return@filter true
            !config.enabled && config.feedUrl.isBlank()
        }
    }

    fun unlink(row: LogicalContentSource) {
        val linkId = row.linkId ?: return
        viewModelScope.launch {
            withContext(ioDispatcher) { linkRepo.unlink(linkId) }
            load()
            showNotice("content_sources.notice.unlinked")
        }
    }

    private fun buildState(): ContentSourcesSettingsState {
        val sources = registry.load()
            .sortedWith(compareBy({ ContentSourceRegistry.kindOrder(it.kind) }, { it.title.lowercase() }))
        val platforms = platformRows()
        val links = linkRepo.all()
        val linkedExternal = links.map { it.external_source_id }.toSet()
        val linkedRemote = links.map { it.remote_source_id }.toSet()
        val unlinkedExternal = favoriteSourceRepo.getAll().count { it.id !in linkedExternal }
        val unlinkedRemote = remoteNewsSourceRepo.getAll().count { it.id !in linkedRemote }
        val prefs = hotNewsService?.preferences?.value
        val enabledHotNews = prefs?.let { p -> HotNewsPlatform.entries.count { p.source(it).enabled } } ?: 0
        return ContentSourcesSettingsState(
            sources = sources,
            platforms = platforms,
            hotNewsEnabledCount = enabledHotNews,
            hotNewsTotalCount = HotNewsPlatform.entries.size,
            hasExternalFavorites = sources.any { it.externalSourceId != null },
            canLinkAccountRow = unlinkedRemote > 0,
            canLinkNewsRow = unlinkedExternal > 0,
            platformsToAdd = platformsToAdd(),
            togglingPlatformKey = _state.value.togglingPlatformKey,
        )
    }
}

/**
 * Every platform becomes a row, whatever its configuration state, so the content menu can find and open
 * an unused or disabled board without + or search. A feed counts only when a real address exists, either
 * the stored one or the platform's built-in default.
 */
internal fun platformSourceRows(
    platforms: List<HotNewsPlatform>,
    preferences: HotNewsSourcePreferences,
    boards: List<HotNewsBoard>,
): List<PlatformSourceUi> {
    val byPlatform = boards.associateBy { it.platform }
    return platforms.map { platform ->
        val config = preferences.source(platform)
        val board = byPlatform[platform]
        PlatformSourceUi(
            platformKey = platform.key,
            title = platform.displayName,
            enabled = config.enabled,
            hasFeed = config.feedUrl.isNotBlank(),
            itemCount = board?.items?.size?.toLong() ?: 0L,
            statusKey = when {
                config.feedUrl.isBlank() -> ContentSourceRegistry.STATUS_NEEDS_FEED
                config.enabled -> ContentSourceRegistry.STATUS_ENABLED
                else -> ContentSourceRegistry.STATUS_DISABLED
            },
            needsAttention = config.feedUrl.isBlank() || board?.error != null,
        )
    }
}

/** Protocol label of a row, shown as secondary metadata instead of a grouped section title. */
internal fun LogicalContentSource.protocolLabel(): String =
    transports.joinToString(" / ") { transportLabel(it) }

/** Protocol names worded exactly like the add picker, so both places never disagree. */
internal fun LogicalContentSource.protocolChoiceText(i18n: I18nService): String =
    transports.joinToString(" / ") { i18n.t(it.choiceTitleKey) }

internal fun LogicalContentSource.activeTransportText(i18n: I18nService): String =
    activeTransport?.let { i18n.t(it.choiceTitleKey) } ?: i18n.t("content_sources.status.pick_transport")

/** Rows without a recorded mode must say so instead of claiming a protocol they never used. */
internal fun LogicalContentSource.activeTransportLabel(): String =
    activeTransport?.let(::transportLabel) ?: "待选择接入"

/** The row opens the subscription that currently pulls; the other one stays listed in its detail. */
internal fun LogicalContentSource.opensExternalDetail(): Boolean = when {
    externalSourceId == null -> false
    remoteSourceId != null && linkActiveSide == ContentSourceLinkSide.REMOTE.value -> false
    else -> true
}

internal fun LogicalContentSource.kindLabel(): String = when (kind) {
    ContentSourceKind.X_FAVORITES -> "X 收藏"
    ContentSourceKind.X_TIMELINE -> "时间线"
    ContentSourceKind.GITHUB_STARS -> "GitHub Stars"
    ContentSourceKind.NEWS_FEED -> "新闻"
    ContentSourceKind.PLATFORM_FEED -> "平台 RSS"
}
