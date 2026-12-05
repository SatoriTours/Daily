package com.dailysatori.ui.feature.settings.contentsources

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.ExternalSourceHealth
import com.dailysatori.service.externalfavorites.sourceHealth
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsService
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ContentSourceRowKind {
    X_FAVORITES,
    REMOTE_RSS,
    REMOTE_RSS_EMPTY,
    GITHUB_STARS,
    GITHUB_STARS_EMPTY,
}

data class ContentSourceRowUi(
    val key: String,
    val kind: ContentSourceRowKind,
    val sourceId: Long? = null,
    val title: String,
    val subtitle: String,
    val statusText: String,
    val needsAttention: Boolean = false,
)

data class ContentSourcesSettingsState(
    val rssRows: List<ContentSourceRowUi> = emptyList(),
    val directRows: List<ContentSourceRowUi> = emptyList(),
    val hotNewsEnabledCount: Int = 0,
    val hotNewsTotalCount: Int = HotNewsPlatform.entries.size,
    val hasExternalFavorites: Boolean = false,
    val snackbarMessage: String? = null,
)

class ContentSourcesSettingsViewModel(
    private val favoriteSourceRepo: ExternalFavoriteSourceRepository,
    private val favoriteItemRepo: ExternalFavoriteItemRepository,
    private val remoteNewsSourceRepo: RemoteNewsSourceRepository,
    private val hotNewsService: HotNewsService? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _state = MutableStateFlow(ContentSourcesSettingsState())
    val state: StateFlow<ContentSourcesSettingsState> = _state.asStateFlow()

    fun load() {
        viewModelScope.launch {
            val loaded = withContext(ioDispatcher) { buildState() }
            _state.update { current -> loaded.copy(snackbarMessage = current.snackbarMessage) }
        }
    }

    fun showNotice(message: String?) {
        val clean = message?.trim()?.takeIf { it.isNotBlank() } ?: return
        _state.update { it.copy(snackbarMessage = clean) }
    }

    fun consumeNotice() {
        _state.update { it.copy(snackbarMessage = null) }
    }

    private fun buildState(): ContentSourcesSettingsState {
        val favoriteSources = favoriteSourceRepo.getAll()
        val remoteSources = remoteNewsSourceRepo.getAll()

        val xSources = favoriteSources.filter { it.provider == ExternalFavoriteProvider.X.id }
        val githubSources = favoriteSources.filter { it.provider == ExternalFavoriteProvider.GITHUB.id }

        val rssRows = buildList {
            xSources.forEach { source ->
                add(if (source.usesXRssTransport()) {
                    buildSwitchedXRow(source, favoriteItemRepo.countBySource(source.id))
                } else buildLegacyXRow(source))
            }
            if (remoteSources.isEmpty()) {
                add(
                    ContentSourceRowUi(
                        key = "remote-rss-empty",
                        kind = ContentSourceRowKind.REMOTE_RSS_EMPTY,
                        title = "远程新闻订阅",
                        subtitle = "RSS / Atom · 新闻与博客",
                        statusText = "未配置",
                    ),
                )
            } else {
                remoteSources.forEach { source ->
                    // Never expose base_url or api_token in list rows (private feeds may embed secrets).
                    add(
                        ContentSourceRowUi(
                            key = "remote-rss-${source.id}",
                            kind = ContentSourceRowKind.REMOTE_RSS,
                            sourceId = source.id,
                            title = source.name.ifBlank { "RSS 订阅" },
                            subtitle = "RSS 订阅 · 新闻",
                            statusText = if (source.enabled == 1L) "已启用" else "未启用",
                        ),
                    )
                }
            }
        }

        val directRows = buildList {
            if (githubSources.isEmpty()) {
                add(
                    ContentSourceRowUi(
                        key = "github-stars-empty",
                        kind = ContentSourceRowKind.GITHUB_STARS_EMPTY,
                        title = "GitHub Stars",
                        subtitle = "GitHub API · 账号直连",
                        statusText = "未连接",
                    ),
                )
            } else {
                githubSources.forEach { source ->
                    add(buildGitHubRow(source, favoriteItemRepo.countBySource(source.id)))
                }
            }
        }

        val prefs = hotNewsService?.preferences?.value
        val enabledHotNews = prefs?.let { p -> HotNewsPlatform.entries.count { p.source(it).enabled } } ?: 0

        return ContentSourcesSettingsState(
            rssRows = rssRows,
            directRows = directRows,
            hotNewsEnabledCount = enabledHotNews,
            hotNewsTotalCount = HotNewsPlatform.entries.size,
            hasExternalFavorites = favoriteSources.isNotEmpty(),
        )
    }

    private fun buildSwitchedXRow(source: External_favorite_source, count: Long): ContentSourceRowUi {
        val health = sourceHealth(source.status, source.last_success_at, source.last_error_code)
        val statusText = when {
            source.enabled == 0L || health == ExternalSourceHealth.paused -> "已暂停"
            health == ExternalSourceHealth.failing || health == ExternalSourceHealth.needs_auth -> "需检查"
            else -> "已启用"
        }
        val subtitle = if (count > 0L) "私有 RSS · 已保留 $count 条" else "私有 RSS"
        return ContentSourceRowUi(
            key = "x-rss-${source.id}",
            kind = ContentSourceRowKind.X_FAVORITES,
            sourceId = source.id,
            title = source.display_name.ifBlank { "X 收藏" },
            subtitle = subtitle,
            statusText = statusText,
            needsAttention = health == ExternalSourceHealth.failing || health == ExternalSourceHealth.needs_auth,
        )
    }

    private fun buildLegacyXRow(source: External_favorite_source): ContentSourceRowUi =
        ContentSourceRowUi(
            key = "x-legacy-${source.id}",
            kind = ContentSourceRowKind.X_FAVORITES,
            sourceId = source.id,
            title = source.display_name.ifBlank { "X 收藏" },
            subtitle = "已有收藏保留 · 待配置 RSS",
            statusText = "切换 RSS",
            needsAttention = true,
        )

    private fun buildGitHubRow(source: External_favorite_source, count: Long): ContentSourceRowUi {
        val health = sourceHealth(source.status, source.last_success_at, source.last_error_code)
        val statusText = when {
            source.enabled == 0L || health == ExternalSourceHealth.paused -> "已暂停"
            health == ExternalSourceHealth.needs_auth -> "需重连"
            health == ExternalSourceHealth.failing -> "异常"
            health == ExternalSourceHealth.limited -> "限流中"
            else -> "已连接"
        }
        val subtitle = if (count > 0L) "GitHub API · 已同步 $count 条" else "GitHub API · 账号直连"
        return ContentSourceRowUi(
            key = "github-${source.id}",
            kind = ContentSourceRowKind.GITHUB_STARS,
            sourceId = source.id,
            title = source.display_name.ifBlank { "GitHub Stars" },
            subtitle = subtitle,
            statusText = statusText,
            needsAttention = health == ExternalSourceHealth.needs_auth || health == ExternalSourceHealth.failing,
        )
    }
}
