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
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.contentsource.LogicalContentSource
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.contentsource.transportLabel
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.hotnews.HotNewsBoard
import com.dailysatori.service.hotnews.HotNewsClient
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsSourcePreferences
import com.dailysatori.service.hotnews.HotNewsService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ContentSourcesSettingsState(
    /** News subscriptions and favorite accounts; platform feeds live in [platforms]. */
    val sources: List<LogicalContentSource> = emptyList(),
    /** Only the hot-list platforms the user added; an unadded platform is never a row. */
    val platforms: List<PlatformSourceUi> = emptyList(),
    val notice: ContentSourceNotice? = null,
    val testingPlatformKey: String? = null,
    val togglingPlatformKey: String? = null,
    /** Cheap row hints: whether an unlinked counterpart of this kind exists at all. */
    val canLinkAccountRow: Boolean = false,
    val canLinkNewsRow: Boolean = false,
    /** Platform feeds the user did not add yet; the single add entry offers exactly these. */
    val platformsToAdd: List<HotNewsPlatform> = emptyList(),
)

/** One added hot-list platform row: its real configuration, never a placeholder for an unread board. */
data class PlatformSourceUi(
    val platformKey: String,
    /** The name the user gave this source; the platform name is only the fallback. */
    val title: String,
    val enabled: Boolean,
    /** True when this row already knows how to read its platform (a feed address or official ranking). */
    val hasFeed: Boolean,
    /** RSS or the platform's official public ranking; the row never hides which one is active. */
    val modeKey: String,
    val itemCount: Long,
    val statusKey: String,
    val needsAttention: Boolean,
)

/** A user-facing message as a translation key, so the list stays language-agnostic. */
data class ContentSourceNotice(val key: String, val arg: String? = null, val intArg: Int? = null)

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
    private val removalService: ContentSourceRemovalService,
    private val historyRepo: RemoteFeedHistoryRepository,
    private val hotNewsService: HotNewsService? = null,
    private val hotNewsClient: HotNewsClient? = null,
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
    private var loadJob: Job? = null
    private var loadPending = false

    fun load() {
        if (loadJob?.isActive == true) {
            loadPending = true
            return
        }
        loadJob = viewModelScope.launch {
            do {
                loadPending = false
                val loaded = withContext(ioDispatcher) { buildState() }
                _state.update { current ->
                    loaded.copy(
                        notice = current.notice,
                        testingPlatformKey = current.testingPlatformKey,
                        togglingPlatformKey = current.togglingPlatformKey,
                    )
                }
            } while (loadPending)
        }
    }

    // Count a linked subscription only once, just as the management list does.
    internal suspend fun homeCounts(): Pair<Int, Int> = withContext(ioDispatcher) {
        val sources = registry.load()
        val favorites = sources.count {
            it.kind == ContentSourceKind.X_FAVORITES || it.kind == ContentSourceKind.GITHUB_STARS
        }
        val platforms = hotNewsService?.preferences?.value ?: HotNewsSourcePreferences()
        val added = platforms.addedPlatforms(HotNewsPlatform.entries).size
        (sources.size - favorites + added) to favorites
    }

    fun showNotice(key: String, arg: String? = null, intArg: Int? = null) {
        if (key.isBlank()) return
        _state.update {
            it.copy(notice = ContentSourceNotice(key, arg?.takeIf(String::isNotBlank), intArg))
        }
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
                // Only a real news subscription can be the other side of a link; never a timeline.
                .filter { it.purpose == REMOTE_SOURCE_PURPOSE_NEWS }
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
        launchMutation(
            noticeKey = if (side == ContentSourceLinkSide.REMOTE) "content_sources.notice.active_remote"
            else "content_sources.notice.active_external",
        ) { linkService.setActiveSide(linkId, side) }
    }

    /**
     * Platform feeds are configured in the hot-news preferences, not in the article store. Only a
     * platform the user added is a row: an unadded platform has no configuration, is never fetched, and
     * must not appear as a placeholder.
     */
    private fun platformRows(): List<PlatformSourceUi> {
        val preferences = hotNewsService?.preferences?.value ?: HotNewsSourcePreferences()
        return platformSourceRows(
            platforms = preferences.addedPlatforms(HotNewsPlatform.entries),
            preferences = preferences,
            boards = hotNewsService?.boards?.value.orEmpty(),
        )
    }

    /** Enables or disables one added platform through the same hot-news service the editor uses. */
    fun setPlatformEnabled(platformKey: String, enabled: Boolean) {
        val service = hotNewsService ?: return
        val platform = HotNewsPlatform.entries.firstOrNull { it.key == platformKey } ?: return
        if (_state.value.togglingPlatformKey != null || _state.value.testingPlatformKey != null) return
        val snapshot = service.preferences.value
        if (!snapshot.isAdded(platform)) return
        val current = snapshot.source(platform)
        val official = current.usesOfficialRanking(platform)
        val title = current.name.ifBlank { platform.displayName }
        if (enabled && !official && current.feedUrl.isBlank()) {
            showNotice("news_sources.feed_required")
            return
        }
        _state.update { it.copy(togglingPlatformKey = platformKey, notice = null) }
        viewModelScope.launch {
            try {
                if (enabled) {
                    val readable = hotNewsClient?.let { client ->
                        runCatching {
                            withContext(ioDispatcher) {
                                if (official) client.fetchOfficial(platform).isNotEmpty()
                                else client.fetch(platform, current.feedUrl).isNotEmpty()
                            }
                        }.getOrDefault(false)
                    } ?: true
                    if (!readable) {
                        showNotice("news_sources.test_failed")
                        return@launch
                    }
                }
                val saved = withContext(ioDispatcher) {
                    runCatching {
                        service.configureIfUnchanged(
                            platform = platform,
                            expected = current,
                            enabled = enabled,
                            feedUrl = current.feedUrl,
                            name = current.name,
                            mode = current.mode,
                        )
                    }.getOrDefault(false)
                }
                load()
                showNotice(
                    if (saved) {
                        if (enabled) "content_sources.notice.platform_enabled"
                        else "content_sources.notice.platform_disabled"
                    } else "content_sources.notice.platform_failed",
                    title.takeIf { saved },
                )
            } finally {
                _state.update { it.copy(togglingPlatformKey = null) }
            }
        }
    }

    /** Tests an added platform's current feed or official ranking without storing anything. */
    fun testPlatform(platformKey: String) {
        val service = hotNewsService ?: return
        val client = hotNewsClient ?: return
        val platform = HotNewsPlatform.entries.firstOrNull { it.key == platformKey } ?: return
        if (_state.value.testingPlatformKey != null || _state.value.togglingPlatformKey != null) return
        val config = service.preferences.value.source(platform)
        val official = config.usesOfficialRanking(platform)
        if (!official && config.feedUrl.isBlank()) {
            showNotice("news_sources.feed_required")
            return
        }
        _state.update { it.copy(testingPlatformKey = platformKey, notice = null) }
        viewModelScope.launch {
            val result = runCatching {
                withContext(ioDispatcher) {
                    if (official) client.fetchOfficial(platform).size
                    else client.fetch(platform, config.feedUrl).size
                }
            }
            _state.update { it.copy(testingPlatformKey = null) }
            result.onSuccess { count ->
                showNotice("news_sources.test_success", platform.displayName, count)
            }.onFailure {
                showNotice("news_sources.test_failed")
            }
        }
    }

    /** Removes one added platform: its configuration goes, the sync stops, cached content stays. */
    fun removePlatform(platformKey: String) {
        val service = hotNewsService ?: return
        val platform = HotNewsPlatform.entries.firstOrNull { it.key == platformKey } ?: return
        launchResultMutation(
            successKey = "content_sources.notice.platform_removed",
            failureKey = "content_sources.notice.platform_failed",
            successArg = platform.displayName,
        ) { service.remove(platform) }
    }

    /** The label is only a display name: it never takes part in identifying the source. */
    fun renamePlatform(platformKey: String, name: String) {
        val service = hotNewsService ?: return
        val platform = HotNewsPlatform.entries.firstOrNull { it.key == platformKey } ?: return
        val trimmed = name.trim().takeIf { it.isNotBlank() } ?: return
        launchMutation("content_sources.notice.renamed") {
            val config = service.preferences.value.source(platform)
            // Renaming is a label change only: the stored way of reading the platform is kept.
            service.configure(platform, config.enabled, config.feedUrl, trimmed, config.mode)
        }
    }

    /** Platforms that are not in the list yet, so the add entry never offers a duplicate row. */
    fun platformsToAdd(): List<HotNewsPlatform> {
        val preferences = hotNewsService?.preferences?.value ?: return HotNewsPlatform.entries
        return HotNewsPlatform.entries.filter { !preferences.isAdded(it) }
    }

    /**
     * Renames one logical source. A linked pair keeps one name, so both stored sides are renamed; the
     * account, its credentials and every collected item stay as they are.
     */
    fun rename(row: LogicalContentSource, name: String) {
        val trimmed = name.trim().takeIf { it.isNotBlank() } ?: return
        launchMutation("content_sources.notice.renamed") {
            row.externalSourceId?.let { favoriteSourceRepo.rename(it, trimmed) }
            row.remoteSourceId?.let { remoteNewsSourceRepo.rename(it, trimmed) }
        }
    }

    /**
     * Removes one logical source from the list and stops its sync. Both persisted sides of a linked row
     * are marked, and every stored article and favorite item stays; nothing is revived later.
     */
    fun remove(row: LogicalContentSource) {
        launchMutation("content_sources.notice.removed") {
            // One transaction: the association and both stored sides change together.
            removalService.remove(row.externalSourceId, row.remoteSourceId)
        }
    }

    fun unlink(row: LogicalContentSource) {
        val linkId = row.linkId ?: return
        launchMutation("content_sources.notice.unlinked") { linkRepo.unlink(linkId) }
    }

    private fun launchMutation(noticeKey: String, block: suspend () -> Unit) = viewModelScope.launch {
        withContext(ioDispatcher) { block() }
        load()
        showNotice(noticeKey)
    }

    private fun launchResultMutation(successKey: String, failureKey: String, successArg: String, block: suspend () -> Unit) =
        viewModelScope.launch {
            val success = runCatching { withContext(ioDispatcher) { block() } }.isSuccess
            load()
            showNotice(if (success) successKey else failureKey, successArg.takeIf { success })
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
        return ContentSourcesSettingsState(
            sources = sources,
            platforms = platforms,
            canLinkAccountRow = unlinkedRemote > 0,
            canLinkNewsRow = unlinkedExternal > 0,
            platformsToAdd = platformsToAdd(),
        )
    }
}

/**
 * One row per platform the user added. The title is the name the user gave it and only falls back to the
 * platform's own name; a row without a stored address is a real row the user must still finish, not a
 * placeholder for an unused platform.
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
        val official = config.usesOfficialRanking(platform)
        val configured = official || config.feedUrl.isNotBlank()
        PlatformSourceUi(
            platformKey = platform.key,
            // A default name still says what the row is ("GitHub 热点"); a user name is never rewritten.
            title = config.name.ifBlank { platform.hotListTitle },
            enabled = config.enabled,
            hasFeed = configured,
            modeKey = if (official) "content_sources.type_official" else "content_sources.type_rss",
            itemCount = board?.items?.size?.toLong() ?: 0L,
            statusKey = when {
                !configured -> ContentSourceRegistry.STATUS_NEEDS_FEED
                config.enabled -> ContentSourceRegistry.STATUS_ENABLED
                else -> ContentSourceRegistry.STATUS_DISABLED
            },
            needsAttention = !configured || board?.error != null,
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
    ContentSourceKind.X_TIMELINE -> "X 时间轴"
    ContentSourceKind.GITHUB_STARS -> "GitHub Stars"
    ContentSourceKind.NEWS_FEED -> "新闻"
    ContentSourceKind.PLATFORM_FEED -> "平台 RSS"
}
