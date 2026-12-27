package com.dailysatori.ui.feature.settings.remotenews

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import com.dailysatori.core.task.RemoteArticleSyncTaskHandler
import com.dailysatori.core.task.remoteArticleSyncTaskPayloadJson
import com.dailysatori.core.task.remoteArticleSyncHistoryTaskKey
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteFeedHistoryRepository
import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ContentSourceLinkSide
import com.dailysatori.data.repository.RemoteFeedSyncStateRepository
import com.dailysatori.data.repository.RemoteNewsTransportCapability
import com.dailysatori.data.repository.transportCapability
import com.dailysatori.data.repository.RemoteNewsSaveResult
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.diagnostics.TaskHttpRedaction
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.remotenews.RemoteFeedHistoryPolicy
import com.dailysatori.service.remotenews.RemoteFeedHistoryState
import com.dailysatori.service.remotenews.RemoteFeedHistoryStatus
import com.dailysatori.service.remotenews.RemoteFeedHistoryStrategy
import com.dailysatori.service.remotenews.RemoteNewsApiSyncService
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_RSS
import com.dailysatori.service.remotenews.RemoteNewsConfigValues
import com.dailysatori.service.remotenews.RemoteNewsResult
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.service.remotenews.activeNewsConfig
import com.dailysatori.shared.db.Async_task
import com.dailysatori.shared.db.Remote_news_source
import com.dailysatori.ui.feature.settings.SettingsSyncWorkUi
import com.dailysatori.ui.feature.settings.nextSettingsSyncWorkMap
import com.dailysatori.ui.feature.settings.nextSettingsSyncingSourceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.Clock

data class RemoteNewsDraft(
    val name: String = "",
    val baseUrl: String = "",
    val enabled: Boolean = true,
    /** First-import range of a new subscription; an existing subscription keeps its stored one. */
    val historyStrategy: RemoteFeedHistoryStrategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
)

/** Add-entry marker of a plain custom feed: RSS/Atom only, never the documented JSON API. */
internal const val CUSTOM_FEED_TRANSPORT = "custom-rss"

/**
 * Add-entry marker of a personal X timeline subscription. The timeline is its own source: it is not the
 * same account's bookmarks and not the X hot list, and the stored purpose is what keeps them apart.
 */
internal const val X_TIMELINE_TRANSPORT = "x-timeline-rss"

/** Timeline creation through the account's own authorization, no feed address required. */
internal const val X_TIMELINE_API_TRANSPORT = "x-timeline-api"

/** Editor-owned state kept separate from source lists and background sync state. */
data class RemoteNewsEditorState(
    val isEditing: Boolean = false,
    val editingId: Long? = null,
    val name: String = "",
    val baseUrl: String = "",
    val legacyApiToken: String = "",
    val enabled: Boolean = true,
    val isSaving: Boolean = false,
    val isTesting: Boolean = false,
    val isDeleting: Boolean = false,
    val savedDraft: RemoteNewsDraft = RemoteNewsDraft(),
    val historyStrategy: RemoteFeedHistoryStrategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
    val transport: String = REMOTE_NEWS_TRANSPORT_RSS,
    val savedTransport: String = REMOTE_NEWS_TRANSPORT_RSS,
    val apiToken: String = "",
    val rssToken: String = "",
    val savedModeAddress: String = "",
    val savedModeToken: String = "",
    val apiOptionAvailable: Boolean = true,
    val purpose: String = com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS,
    val timelineAccount: String? = null,
    val xOAuthClientId: String = "",
) {
    val busy: Boolean get() = isSaving || isTesting || isDeleting
    val apiTransport: Boolean get() = transport == REMOTE_NEWS_TRANSPORT_API
    val activeModeToken: String get() = if (apiTransport) apiToken else rssToken
    val draft: RemoteNewsDraft get() = RemoteNewsDraft(name, baseUrl, enabled, historyStrategy)
    val hasChanges: Boolean get() = isEditing && (
        draft != savedDraft || transport != savedTransport || activeModeToken != savedModeToken
        )
}

/** Background work and imported-content state, kept separate from the editor facade. */
data class RemoteNewsSyncState(
    val syncedArticleCount: Long = 0,
    val syncedArticleCountBySourceId: Map<Long, Long> = emptyMap(),
    val syncingSourceId: Long? = null,
    val workBySourceId: Map<Long, RemoteNewsSyncWorkUi> = emptyMap(),
    val historyBySourceId: Map<Long, RemoteNewsHistoryUi> = emptyMap(),
    val incrementalBySourceId: Map<Long, RemoteNewsIncrementalUi> = emptyMap(),
) {
    val active: Boolean get() = syncingSourceId != null || workBySourceId.values.any { it.active }
}

data class RemoteNewsSettingsState(
    val sources: List<Remote_news_source> = emptyList(),
    val message: String? = null,
    val isError: Boolean = false,
    val editor: RemoteNewsEditorState = RemoteNewsEditorState(),
    val sync: RemoteNewsSyncState = RemoteNewsSyncState(),
)

private fun RemoteNewsSettingsState.withEditor(editor: RemoteNewsEditorState) = copy(editor = editor)

private inline fun RemoteNewsSettingsState.updateEditor(
    transform: (RemoteNewsEditorState) -> RemoteNewsEditorState,
) = withEditor(transform(editor))

private inline fun RemoteNewsSettingsState.updateSync(
    transform: (RemoteNewsSyncState) -> RemoteNewsSyncState,
) = withSync(transform(sync))

private fun RemoteNewsSettingsState.withSync(sync: RemoteNewsSyncState) = copy(sync = sync)

private fun RemoteNewsSettingsState.clearEditor(
    message: String? = null,
    isError: Boolean = false,
    resetHistory: Boolean = false,
) = withEditor(
    editor.copy(
        isEditing = false,
        editingId = null,
        name = "",
        baseUrl = "",
        legacyApiToken = "",
        enabled = true,
        isSaving = false,
        isTesting = false,
        isDeleting = false,
        historyStrategy = if (resetHistory) RemoteFeedHistoryStrategy.ALL_HISTORY else editor.historyStrategy,
        transport = REMOTE_NEWS_TRANSPORT_RSS,
        savedTransport = REMOTE_NEWS_TRANSPORT_RSS,
        apiToken = "",
        rssToken = "",
        savedModeAddress = "",
        savedModeToken = "",
    ),
).copy(message = message, isError = isError)

private fun RemoteNewsSettingsState.afterSourceDeleted(id: Long, message: String) =
    withEditor(editor.takeUnless { it.editingId == id } ?: editor.copy(
        isEditing = false,
        editingId = null,
        name = "",
        baseUrl = "",
        legacyApiToken = "",
        enabled = true,
    ))
        .withSync(sync.copy(historyBySourceId = sync.historyBySourceId - id))
        .copy(message = message)

/**
 * Stored incremental catch-up of one subscription: the bounded RFC 5005 gap that continues across runs.
 * [pending] can always be continued by another sync, [blocked] needs the publisher or the user first.
 */
data class RemoteNewsIncrementalUi(
    val pending: Boolean = false,
    val blocked: Boolean = false,
    val pagesRead: Int = 0,
    val reason: String = "",
    /** The same rule the view model enforces when a round is really started. */
    val canContinue: Boolean = false,
) {
    val visible: Boolean get() = pending || blocked
}

data class RemoteNewsSyncWorkUi(
    override val taskId: Long? = null,
    override val createdAt: Long? = null,
    override val state: WorkInfo.State,
    val current: Int,
    val total: Int,
    val message: String,
    val inserted: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
) : SettingsSyncWorkUi {
    override val active: Boolean get() = state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.RUNNING
}

class RemoteNewsSettingsViewModel(
    private val sourceRepo: RemoteNewsSourceRepository,
    private val syncRepo: RemoteArticleSyncRepository,
    private val asyncTaskRepo: AsyncTaskRepository,
    private val asyncTaskScheduler: AsyncTaskScheduler,
    private val remoteNewsService: RemoteNewsService,
    private val historyRepo: RemoteFeedHistoryRepository,
    private val syncStateRepo: RemoteFeedSyncStateRepository,
    /** Link knowledge for the current pull side; null in tests that do not model a link. */
    private val linkRepo: ContentSourceLinkRepository? = null,
    /** One-sided removal: unlink this subscription atomically and keep the account side untouched. */
    private val removalService: ContentSourceRemovalService,
    /** Timeline authorization entry; null only in hosts that do not offer it (tests). */
    private val xOAuthCoordinator: com.dailysatori.service.externalfavorites.XOAuthCoordinator? = null,
    private val timelineCredentials: com.dailysatori.data.repository.XTimelineCredentialRepository? = null,
    /** The same public OAuth app configuration the rest of the app uses; no secret is shown. */
    private val settings: com.dailysatori.data.repository.SettingRepository? = null,
) : ViewModel() {
    private val _state = MutableStateFlow(RemoteNewsSettingsState())
    val state: StateFlow<RemoteNewsSettingsState> = _state.asStateFlow()
    private val observedSyncKeys = mutableSetOf<String>()
    private val observedTaskIds = mutableSetOf<Long>()
    private val observedHistorySourceIds = mutableSetOf<Long>()

    init {
        load()
        _state.update {
            it.updateEditor { editor ->
                editor.copy(xOAuthClientId = settings?.get(com.dailysatori.config.SettingKeys.xOAuthClientId).orEmpty())
            }
        }
        // A timeline authorization returns here with its own request id; the editor then shows the bound
        // account and, for a draft, becomes the row the callback created.
        viewModelScope.launch {
            com.dailysatori.core.auth.ExternalAuthEvents.completions.collect { event ->
                if (event.purpose != "timeline") return@collect
                if (pendingTimelineRequestId == null || event.requestId != pendingTimelineRequestId) return@collect
                pendingTimelineRequestId = null
                if (!event.applied) {
                    _state.update { it.copy(message = "授权未完成或来源已变更，原配置未改动", isError = true) }
                    return@collect
                }
                _state.update {
                    it.updateEditor { editor ->
                        editor.copy(
                            editingId = event.sourceId,
                            purpose = com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE,
                            transport = REMOTE_NEWS_TRANSPORT_API,
                            savedTransport = REMOTE_NEWS_TRANSPORT_API,
                            timelineAccount = timelineAccountOf(event.sourceId),
                        )
                    }.copy(message = "X 账号已授权", isError = false)
                }
                load()
            }
        }
    }

    /** The request id this editor started; only its own callback may update this page. */
    private var pendingTimelineRequestId: String? = null

    /** Optional display name: a blank draft falls back to the feed channel title, then the host. */
    /** Opens this timeline's own browser authorization; the draft case creates the row in the callback. */
    fun startTimelineAuthorization(): String? {
        val coordinator = xOAuthCoordinator ?: return null
        val snapshot = _state.value
        val editor = snapshot.editor
        val start = runCatching {
            if (editor.editingId != null) {
                val row = sourceRepo.getById(editor.editingId)
                coordinator.startTimelineAuthorization(editor.editingId, row?.config_generation ?: -1L)
            } else {
                coordinator.startTimelineDraftAuthorization(editor.name)
            }
        }.onFailure { error ->
            _state.update { it.copy(message = error.message.orEmpty().ifBlank { "无法启动 X 授权" }, isError = true) }
        }.getOrNull()
        pendingTimelineRequestId = start?.requestId
        return start?.url
    }

    /** Reads this timeline's own bound account for the editor; other rows keep the field null. */
    private fun timelineAccountOf(id: Long?): String? = id?.let { rowId ->
        val row = sourceRepo.getById(rowId) ?: return@let null
        if (row.purpose != com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE) return@let null
        timelineCredentials?.get(rowId)?.let { credential ->
            credential.account_name.ifBlank { credential.account_id }
        }
    }

    fun showMessage(text: String) = _state.update { it.copy(message = text, isError = true) }

    private fun mutateEditor(transform: (RemoteNewsEditorState) -> RemoteNewsEditorState) = _state.update {
        if (it.editor.busy) it else it.updateEditor(transform).copy(message = null, isError = false)
    }

    fun updateName(value: String) = mutateEditor { it.copy(name = value) }

    fun updateXClientId(value: String) =
        _state.update { it.updateEditor { editor -> editor.copy(xOAuthClientId = value) }.copy(message = null, isError = false) }

    /** The public client id is app configuration, never a secret; saving it does not authorize anything. */
    fun saveXClientId() {
        val repo = settings ?: return
        val value = _state.value.editor.xOAuthClientId.trim()
        runCatching { repo.upsert(com.dailysatori.config.SettingKeys.xOAuthClientId, value) }
            .onSuccess { _state.update { it.copy(message = "X OAuth Client ID 已保存", isError = false) } }
            .onFailure { _state.update { it.copy(message = "保存 Client ID 失败", isError = true) } }
    }

    fun updateBaseUrl(value: String) = mutateEditor { it.copy(baseUrl = value) }

    fun updateEnabled(value: Boolean) = mutateEditor { it.copy(enabled = value) }

    fun openAdd(transport: String? = null) = _state.update {
        // A plain custom feed and a timeline subscription are read as RSS only: neither may claim a
        // documented JSON API it does not have.
        val timeline = transport == X_TIMELINE_TRANSPORT || transport == X_TIMELINE_API_TRANSPORT
        val timelineApi = transport == X_TIMELINE_API_TRANSPORT
        val customFeed = transport == CUSTOM_FEED_TRANSPORT || transport == X_TIMELINE_TRANSPORT
        val chosen = if (timelineApi) REMOTE_NEWS_TRANSPORT_API
        else if (transport == REMOTE_NEWS_TRANSPORT_API) REMOTE_NEWS_TRANSPORT_API else REMOTE_NEWS_TRANSPORT_RSS
        it.updateEditor { editor -> editor.copy(
            isEditing = true, editingId = null,
            // The user can replace this name before saving; it only pre-fills what the source is.
            name = if (timeline) "X 时间轴" else "",
            baseUrl = "", legacyApiToken = "", enabled = true,
            historyStrategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
            transport = chosen, savedTransport = chosen, apiToken = "",
            savedModeAddress = "", savedModeToken = "", apiOptionAvailable = if (timeline) true else !customFeed,
            purpose = if (timeline) {
                com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
            } else {
                com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_NEWS
            },
            timelineAccount = null,
            savedDraft = RemoteNewsDraft(),
        ) }.copy(message = null, isError = false)
    }

    /** A protocol change is a new pull path, so it always starts from a fresh test/save. */
    /**
     * Switches the form to the other protocol and loads that protocol's own stored draft. Switching
     * itself only happens on a validated save; cancelling keeps the stored mode untouched.
     */
    fun updateTransport(value: String) = _state.update {
        if (it.editor.busy) return@update it
        // A custom feed address has no documented API form, so the unsupported choice is never taken.
        if (!it.editor.apiOptionAvailable && value == REMOTE_NEWS_TRANSPORT_API) return@update it
        val mode = if (value == REMOTE_NEWS_TRANSPORT_API) {
            com.dailysatori.service.contentsource.ContentTransportMode.API
        } else {
            com.dailysatori.service.contentsource.ContentTransportMode.RSS
        }
        // A new subscription starts empty. An existing one loads only the selected protocol's draft.
        val stored = it.editor.editingId?.let { id -> sourceRepo.modeConfig(id, mode) }
        it.updateEditor { editor ->
            editor.copy(
                transport = value,
                baseUrl = stored?.address.orEmpty(),
                apiToken = stored?.token?.takeIf { mode == com.dailysatori.service.contentsource.ContentTransportMode.API }.orEmpty(),
                rssToken = stored?.token?.takeIf { mode == com.dailysatori.service.contentsource.ContentTransportMode.RSS }.orEmpty(),
                savedModeAddress = stored?.address.orEmpty(),
                savedModeToken = stored?.token.orEmpty(),
            )
        }.copy(message = null, isError = false)
    }

    fun updateApiToken(value: String) = mutateEditor { it.copy(apiToken = value) }

    fun updateRssToken(value: String) = mutateEditor { it.copy(rssToken = value) }

    /** Only a new subscription may choose its first-import range; editing never restarts a walk. */
    fun updateHistoryStrategy(value: RemoteFeedHistoryStrategy) =
        _state.update {
            if (it.editor.busy || it.editor.editingId != null) it
            else it.updateEditor { editor -> editor.copy(historyStrategy = value) }
                .copy(message = null, isError = false)
        }

    fun openEdit(source: Remote_news_source) = _state.update {
        it.updateEditor { editor -> editor.copy(
            isEditing = true,
            editingId = source.id,
            purpose = source.purpose,
            timelineAccount = timelineAccountOf(source.id),
            name = source.name,
            baseUrl = source.activeNewsConfig().baseUrl,
            legacyApiToken = "",
            enabled = source.enabled == 1L,
            transport = source.transport,
            savedTransport = source.transport,
            // The stored source owns this fact: a plain custom feed stays RSS-only across view models.
            apiOptionAvailable = source.purpose == com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE || source.transportCapability() != RemoteNewsTransportCapability.RSS_ONLY,
            apiToken = if (source.transport == REMOTE_NEWS_TRANSPORT_API) source.activeNewsConfig().token else "",
            rssToken = if (source.transport != REMOTE_NEWS_TRANSPORT_API) source.activeNewsConfig().token else "",
            savedModeAddress = source.activeNewsConfig().baseUrl,
            savedModeToken = source.activeNewsConfig().token,
            // The stored range of an existing subscription stays untouched by an edit.
            savedDraft = RemoteNewsDraft(source.name, source.activeNewsConfig().baseUrl, source.enabled == 1L, it.editor.historyStrategy),
        ) }.copy(message = null, isError = false)
    }

    fun closeEditor() {
        // Closing on purpose (or replacing the draft) makes the pending intent unusable; a browser round
        // trip never calls this, so a normal return is not treated as a cancellation.
        pendingTimelineRequestId?.let { requestId ->
            xOAuthCoordinator?.cancelTimelineAuthorization(requestId)
            pendingTimelineRequestId = null
        }
        _state.update { if (it.editor.busy) it else it.clearEditor() }
    }

    fun load() {
        viewModelScope.launch(Dispatchers.IO) {
            _state.update { it.copyRemoteNewsSyncCounts() }
            _state.value.sources.forEach { observeSource(it.id) }
        }
    }

    fun save() {
        val form = state.value
        val editor = form.editor
        if (editor.busy || !editor.hasChanges) return
        // The timeline's API transport exists only through its own authorization; the generic news save
        // must never fabricate or overwrite that credential.
        if (editor.purpose == com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE &&
            editor.apiTransport
        ) {
            // Renaming an authorized timeline is a label change: it must not be blocked by the guard that
            // protects the authorization, and it never rewrites the transport or the credential.
            val nameOnly = editor.editingId != null &&
                editor.transport == editor.savedTransport &&
                editor.activeModeToken == editor.savedModeToken &&
                editor.draft.copy(name = editor.savedDraft.name) == editor.savedDraft
            val editing = editor.editingId
            if (nameOnly) {
                val editingId = requireNotNull(editing)
                val trimmed = editor.name.trim()
                if (trimmed.isNotBlank()) sourceRepo.rename(editingId, trimmed)
                _state.update {
                    it.clearEditor("名称已更新")
                }
                load()
                return
            }
            _state.update { it.copy(message = "X 时间轴通过账号授权保存，请使用上方的授权按钮", isError = true) }
            return
        }
        val editingId = editor.editingId
        // The RSS address is stored exactly as typed: a feed URL may carry its own query and token.
        val baseUrl = editor.baseUrl.trim()
        if (baseUrl.isBlank()) {
            _state.update { it.copy(message = if (editor.apiTransport) "请填写 API Base URL" else "请填写 RSS 地址", isError = true) }
            return
        }
        // A typed name wins; only a blank name may adopt the feed's own channel title.
        val typedName = editor.name.trim()
        val mode = if (editor.apiTransport) {
            com.dailysatori.service.contentsource.ContentTransportMode.API
        } else {
            com.dailysatori.service.contentsource.ContentTransportMode.RSS
        }
        // Each protocol keeps its own credential. A stored token is only reused inside its own origin;
        // a first-time configuration of that mode may carry a freshly typed secret.
        val savedMode = editor.editingId?.let { sourceRepo.modeConfig(it, mode) }
        val modeToken = com.dailysatori.service.remotenews.newsTokenForAddress(
            savedAddress = savedMode?.address.orEmpty(),
            savedToken = savedMode?.token.orEmpty(),
            typedToken = editor.activeModeToken,
            targetAddress = baseUrl,
        )
        val enabled = editor.enabled
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            _state.update { it.copy(message = "URL 必须以 http:// 或 https:// 开头", isError = true) }
            return
        }
        _state.update { it.updateEditor { editor -> editor.copy(isSaving = true) }.copy(message = null, isError = false) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // The target protocol must really answer before the row is written or switched.
                val config = remoteNewsService.configOrFailure(baseUrl, modeToken)
                val configValues = when (config) {
                    is RemoteNewsResult.Success -> config.value
                    is RemoteNewsResult.Failure -> {
                        _state.update { it.updateEditor { editor -> editor.copy(isSaving = false) }.copy(message = config.message, isError = true) }
                        return@launch
                    }
                }
                val validationMessage = when (mode) {
                    com.dailysatori.service.contentsource.ContentTransportMode.API -> when (
                        val probe = remoteNewsService.fetchArticles(configValues, 1, 1)
                    ) {
                        is RemoteNewsResult.Success -> null
                        is RemoteNewsResult.Failure -> "API 校验失败：" + probe.message
                    }
                    com.dailysatori.service.contentsource.ContentTransportMode.RSS -> when (
                        val probe = remoteNewsService.probeSourceFeed(configValues)
                    ) {
                        is RemoteNewsResult.Success -> null
                        is RemoteNewsResult.Failure -> "RSS 校验失败：" + probe.message
                    }
                }
                if (validationMessage != null) {
                    _state.update { it.updateEditor { editor -> editor.copy(isSaving = false) }.copy(message = validationMessage, isError = true) }
                    return@launch
                }
                val name = remoteNewsSavedName(typedName, baseUrl) {
                    if (mode == com.dailysatori.service.contentsource.ContentTransportMode.API) null
                    else remoteNewsEntryTitle(baseUrl, modeToken)
                }
                // The range travels with a new subscription only; an edit keeps the stored policy.
                val saved = sourceRepo.saveModeChecked(
                    id = editingId,
                    name = name,
                    mode = mode,
                    address = baseUrl,
                    token = modeToken,
                    enabled = enabled,
                    purpose = editor.purpose.takeIf { editingId == null },
                    historyPolicy = editor.historyStrategy.dbValue,
                    // A new plain custom feed is RSS/Atom only; edits keep whatever the row stores.
                    capability = if (editingId == null && !editor.apiOptionAvailable) {
                        RemoteNewsTransportCapability.RSS_ONLY
                    } else {
                        null
                    },
                )
                if (saved is RemoteNewsSaveResult.Duplicate) {
                    // The identity key (purpose + transport + address + that mode's credential) is already
                    // stored; nothing is created and no second pull is scheduled.
                    _state.update {
                        it.updateEditor { editor -> editor.copy(isSaving = false) }.copy(
                            message = "已存在同一用途、地址和凭据的来源「" + saved.name + "」，未重复添加",
                            isError = true,
                        )
                    }
                    return@launch
                }
                _state.update {
                    it.copyRemoteNewsSyncCounts().clearEditor("远程新闻设置已保存", resetHistory = true)
                }
                // A brand-new source starts unobserved, so its walk state has no subscriber yet.
                load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(message = "远程新闻设置保存失败", isError = true) }
            } finally {
                _state.update { it.updateEditor { editor -> editor.copy(isSaving = false) } }
            }
        }
    }

    /** Reads only the entry document for its channel title; paging/archive documents are not probed. */
    private suspend fun remoteNewsEntryTitle(baseUrl: String, legacyApiToken: String): String? {
        val config = remoteNewsService.configOrFailure(baseUrl, legacyApiToken)
        if (config !is RemoteNewsResult.Success) return null
        val page = remoteNewsService.fetchFeedPage(
            config.value,
            baseUrl,
            timeoutMillis = REMOTE_NEWS_TITLE_TIMEOUT_MS,
        )
        return (page as? RemoteNewsResult.Success)?.value?.title
    }

    fun deleteSource(id: Long) {
        if (_state.value.editor.busy) return
        _state.update { it.updateEditor { editor -> editor.copy(isDeleting = true) }.copy(message = null, isError = false) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Only this subscription: its link is released in the same transaction and the account
                // side keeps its own configuration and content.
                removalService.remove(externalSourceId = null, remoteSourceId = id)
                _state.update {
                    it.copyRemoteNewsSyncCounts().afterSourceDeleted(id, "远程新闻已删除，已导入的文章保留")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(message = "删除失败，请重试", isError = true) }
            } finally {
                _state.update { it.updateEditor { editor -> editor.copy(isDeleting = false) } }
            }
        }
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    fun syncSource(id: Long) {
        if (!canStartSync(id)) return
        viewModelScope.launch(Dispatchers.IO) { enqueueSourceSync(id) }
    }

    /**
     * A manual round is only legal for a source that really pulls right now: a disabled subscription or
     * the paused side of one link must be refused here instead of starting a round that cannot progress.
     */
    private fun legitimateContinuation(id: Long): Boolean {
        val source = _state.value.sources.firstOrNull { it.id == id } ?: return false
        if (source.enabled != 1L) {
            _state.update { it.copy(message = "来源已停用，先启用后再继续", isError = true) }
            return false
        }
        if (!isCurrentSyncSide(id)) {
            _state.update { it.copy(message = "当前由关联的收藏账号同步，先切换同步侧", isError = true) }
            return false
        }
        return true
    }

    /** The linked favorites side owns the pull: this subscription is paused and cannot continue by itself. */
    private fun isCurrentSyncSide(id: Long): Boolean {
        // Same effective view as the background: a legacy invalid link never blocks an independent source.
        val linked = linkRepo?.validByRemote(id) ?: return true
        return linked.active_side == ContentSourceLinkSide.REMOTE.value
    }

    /**
     * Explicit history backfill: the walk is persisted first so the queued sync run finds its intent,
     * then the ordinary source sync task carries it. Nothing here rewrites stored articles or AI state.
     */
    fun startHistory(id: Long) = launchHistoryWalk(id, restart = true)

    /** Continues a paused or blocked walk from its stored cursor. */
    fun resumeHistory(id: Long) = launchHistoryWalk(id, restart = false)

    private fun launchHistoryWalk(id: Long, restart: Boolean) {
        if (!canStartSync(id, rejectApiHistory = true)) return
        viewModelScope.launch(Dispatchers.IO) {
            val accepted = try {
                if (restart) {
                    historyRepo.start(id, RemoteFeedHistoryStrategy.ALL_HISTORY, nowMillis())
                    true
                } else {
                    historyRepo.resume(id, nowMillis())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (!accepted) {
                _state.update {
                    it.copy(
                        message = if (restart) "历史补全启动失败" else "当前没有可继续的历史补全",
                        isError = true,
                    )
                }
                return@launch
            }
            val walk = historyRepo.find(id) ?: return@launch
            enqueueSourceSync(id, historyEpoch = walk.controlEpoch)
        }
    }

    private fun canStartSync(id: Long, rejectApiHistory: Boolean = false): Boolean {
        if (rejectApiHistory) {
            val source = _state.value.sources.firstOrNull { it.id == id }
            if (source != null && RemoteNewsApiSyncService.isApiTransport(source.transport)) {
                _state.update { it.copy(message = "API 接入没有可补全的订阅文档", isError = true) }
                return false
            }
        }
        if (!legitimateContinuation(id)) return false
        if (rejectApiHistory || !remoteNewsHasActiveSync(_state.value, id)) return true
        _state.update { it.copy(message = remoteNewsDuplicateSyncMessage()) }
        return false
    }

    /**
     * Pauses the walk after the page in flight. It never deletes stored articles, read flags or AI
     * results, and a paused walk is not continued by the background task.
     */
    fun pauseHistory(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val paused = try {
                historyRepo.pause(id, nowMillis())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            _state.update {
                it.copy(
                    message = if (paused) "历史补全已暂停，当前分页结束后停止" else "当前没有进行中的历史补全",
                    isError = !paused,
                )
            }
        }
    }

    private suspend fun enqueueSourceSync(id: Long, historyEpoch: Long? = null) {
        try {
            sourceRepo.getById(id) ?: return
            val task = asyncTaskRepo.enqueueWithResult(
                type = AsyncTaskType.remote_article_sync.name,
                payloadJson = remoteArticleSyncTaskPayloadJson(
                    mode = if (historyEpoch == null) RemoteArticleSyncTaskHandler.MODE_MANUAL_SOURCE
                        else RemoteArticleSyncTaskHandler.MODE_HISTORY,
                    sourceId = id,
                    controlEpoch = historyEpoch,
                ),
                uniqueKey = historyEpoch?.let { remoteArticleSyncHistoryTaskKey(id, it) } ?: remoteNewsSyncUniqueKey(id),
            )
            val taskId = task.taskId
            val stored = asyncTaskRepo.getById(taskId) ?: return
            if (!isSourceScopedSync(id, stored.unique_key)) {
                _state.update { it.copy(message = "该来源已有批次同步任务") }
                return
            }
            observeSource(id)
            applySyncWorkState(id, remoteNewsSyncWorkFromAsyncTask(stored))
            if (task.created) asyncTaskScheduler.enqueue(taskId)
            observeExactSyncTask(id, taskId)
            _state.update { it.copy(message = null) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            _state.update {
                it.updateSync { sync ->
                    sync.copy(syncingSourceId = null, workBySourceId = sync.workBySourceId - id)
                }.copy(message = "远程新闻同步任务创建失败")
            }
        }
    }

    fun cancelSync(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val task = _state.value.sync.workBySourceId[id]?.taskId?.let(asyncTaskRepo::getById)
                ?.takeIf { it.status in asyncTaskRepo.activeStatusNames() && isSourceScopedSync(id, it.unique_key) }
                ?: asyncTaskRepo.activeRemoteSourceTask(id) ?: return@launch
            if (!isSourceScopedSync(id, task.unique_key)) return@launch
            asyncTaskScheduler.cancel(task.id)
            _state.update {
                it.updateSync { sync ->
                    sync.copy(syncingSourceId = if (sync.syncingSourceId == id) null else sync.syncingSourceId)
                }.copy(message = "已取消本次同步")
            }
        }
    }

    private fun isSourceScopedSync(sourceId: Long, key: String?): Boolean {
        val exact = remoteNewsSyncUniqueKey(sourceId)
        return key == exact || key?.startsWith("$exact:") == true || key?.startsWith("remote_article_sync:history:$sourceId:") == true
    }

    fun testConnection() {
        val editor = state.value.editor
        if (editor.purpose == com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE &&
            editor.apiTransport
        ) {
            _state.update { it.copy(message = "X 时间轴通过账号授权校验，请使用上方的授权按钮", isError = true) }
            return
        }
        if (editor.busy) return
        val baseUrl = editor.baseUrl.trim()
        val mode = if (editor.apiTransport) {
            com.dailysatori.service.contentsource.ContentTransportMode.API
        } else {
            com.dailysatori.service.contentsource.ContentTransportMode.RSS
        }
        val savedMode = editor.editingId?.let { sourceRepo.modeConfig(it, mode) }
        val legacyApiToken = com.dailysatori.service.remotenews.newsTokenForAddress(
            savedAddress = savedMode?.address.orEmpty(),
            savedToken = savedMode?.token.orEmpty(),
            typedToken = editor.activeModeToken,
            targetAddress = baseUrl,
        )
        if (baseUrl.isBlank()) {
            _state.update { it.copy(message = "请先配置远程新闻 RSS 地址", isError = true) }
            return
        }
        _state.update { it.updateEditor { editor -> editor.copy(isTesting = true) }.copy(message = null, isError = false) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val config = remoteNewsService.configOrFailure(baseUrl, legacyApiToken)
                val message = when (config) {
                    is RemoteNewsResult.Failure -> config.message to true
                    is RemoteNewsResult.Success<RemoteNewsConfigValues> -> if (_state.value.editor.apiTransport) {
                        // API transport: read one bounded page of the documented JSON endpoint.
                        when (val result = remoteNewsService.fetchArticles(config.value, 1, 1)) {
                            is RemoteNewsResult.Success -> "API 连接成功，返回 " + result.value.articles.size + " 篇示例文章" to false
                            is RemoteNewsResult.Failure -> result.message to true
                        }
                    } else {
                        // Read-only compatibility check: it detects RFC 5005 paging/archive support, verifies a
                        // bounded number of declared follow-up documents and never stores, queues or syncs anything.
                        when (val result = remoteNewsService.probeSourceFeed(config.value)) {
                            is RemoteNewsResult.Success -> result.value.message to false
                            is RemoteNewsResult.Failure -> result.message to true
                        }
                    }
                }
                _state.update { it.copy(message = message.first, isError = message.second) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(message = "无法连接远程新闻服务", isError = true) }
            } finally {
                _state.update { it.updateEditor { editor -> editor.copy(isTesting = false) } }
            }
        }
    }

    private fun nowMillis(): Long = Clock.System.now().toEpochMilliseconds()

    private fun RemoteNewsSettingsState.copyRemoteNewsSyncCounts(): RemoteNewsSettingsState {
        val loadedSources = sourceRepo.getAll()
        return copy(sources = loadedSources).updateSync { sync ->
            sync.copy(
                syncedArticleCount = syncRepo.count(),
                syncedArticleCountBySourceId = remoteNewsSyncedArticleCountBySourceId(loadedSources, syncRepo),
                incrementalBySourceId = loadedSources
                    .filterNot { RemoteNewsApiSyncService.isApiTransport(it.transport) }
                    .associate { source ->
                        source.id to remoteNewsIncrementalUi(
                            state = syncStateRepo.find(source.id),
                            sourceEnabled = source.enabled == 1L,
                            currentSide = isCurrentSyncSide(source.id),
                        )
                    },
            )
        }
    }

    private fun observeSyncWork(sourceId: Long) {
        val key = remoteNewsSyncUniqueKey(sourceId)
        if (!observedSyncKeys.add(key)) return
        observeTask(sourceId, asyncTaskRepo.observeLatestByUniqueKey(key))
    }

    /** A source added on this screen must be observed at once; a new id was never subscribed before. */
    private fun observeSource(sourceId: Long) {
        observeSyncWork(sourceId)
        observeHistory(sourceId)
    }

    private fun observeHistory(sourceId: Long) {
        if (!observedHistorySourceIds.add(sourceId)) return
        viewModelScope.launch {
            historyRepo.observe(sourceId).collect { stored ->
                val ui = remoteNewsHistoryUi(stored)
                _state.update { current ->
                    current.updateSync { sync ->
                        sync.copy(historyBySourceId = sync.historyBySourceId + (sourceId to ui))
                    }
                }
            }
        }
    }

    private fun observeExactSyncTask(sourceId: Long, taskId: Long) {
        if (!observedTaskIds.add(taskId)) return
        observeTask(sourceId, asyncTaskRepo.observeTaskById(taskId))
    }

    private fun observeTask(sourceId: Long, tasks: Flow<Async_task?>) {
        viewModelScope.launch {
            tasks.collect { task ->
                val workUi = task?.let(::remoteNewsSyncWorkFromAsyncTask)
                applySyncWorkState(sourceId, workUi)
                if (workUi?.state in remoteNewsFinishedWorkStates) load()
            }
        }
    }

    private fun applySyncWorkState(sourceId: Long, workUi: RemoteNewsSyncWorkUi?) {
        _state.update { state -> remoteNewsApplySyncWorkState(state, sourceId, workUi) }
    }
}

/**
 * Resolves the name saved with a subscription. A typed name always wins and never touches the network.
 * A blank draft adopts the entry document's channel title behind a short total cap; a slow, failed or
 * cancelled-before-title fetch still saves with the host fallback. Caller cancellation is rethrown.
 */
internal suspend fun remoteNewsSavedName(
    typedName: String,
    baseUrl: String,
    timeoutMillis: Long = REMOTE_NEWS_TITLE_TIMEOUT_MS,
    fetchFeedTitle: suspend () -> String?,
): String {
    val trimmed = typedName.trim()
    if (trimmed.isNotEmpty()) return remoteNewsSourceName(trimmed, baseUrl)
    val feedTitle = try {
        withTimeoutOrNull(timeoutMillis) { fetchFeedTitle() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    return remoteNewsSourceName(trimmed, baseUrl, feedTitle)
}

internal const val REMOTE_NEWS_TITLE_TIMEOUT_MS = 5_000L

private val remoteNewsFinishedWorkStates = setOf(
    WorkInfo.State.SUCCEEDED,
    WorkInfo.State.FAILED,
    WorkInfo.State.CANCELLED,
)

/**
 * A source name only has to be human readable: a name the user typed always wins, then the feed's own
 * channel title, and only then the feed host so a single URL field is enough.
 */
internal fun remoteNewsSourceName(existingName: String, url: String, feedTitle: String? = null): String =
    existingName.trim()
        .ifBlank { feedTitle?.trim().orEmpty() }
        .ifBlank { remoteNewsSourceNameFromUrl(url) }

internal fun remoteNewsSourceNameFromUrl(url: String): String {
    val trimmed = url.trim()
    val authority = trimmed.substringAfter("://", trimmed)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    val host = authority.substringAfter('@').substringBefore(':')
    return host.ifBlank { DEFAULT_REMOTE_NEWS_SOURCE_NAME }
}

/**
 * Old records may still carry a separately saved token. It is kept only for the exact origin the
 * feed was saved with: switching host, scheme or port must never forward that credential to a new
 * destination, so the token is dropped instead of being rebound.
 */
internal fun remoteNewsLegacyTokenFor(url: String, legacyToken: String, savedUrl: String): String {
    val token = legacyToken.trim()
    if (token.isEmpty()) return ""
    val origin = remoteNewsUrlOrigin(url) ?: return ""
    return token.takeIf { origin == remoteNewsUrlOrigin(savedUrl) }.orEmpty()
}

/** Canonical `scheme://host:port` origin, or null when the address is not a usable http(s) URL. */
internal fun remoteNewsUrlOrigin(url: String): String? {
    val trimmed = url.trim()
    val scheme = trimmed.substringBefore("://", missingDelimiterValue = "").lowercase()
    if (scheme != "http" && scheme != "https") return null
    val authority = trimmed.substringAfter("://")
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    if (authority.isBlank()) return null
    val hostPort = authority.substringAfterLast('@')
    val host: String
    val portText: String
    if (hostPort.startsWith("[")) {
        val end = hostPort.indexOf(']')
        if (end <= 0) return null
        host = hostPort.substring(0, end + 1).lowercase()
        portText = hostPort.substring(end + 1).removePrefix(":")
    } else {
        host = hostPort.substringBefore(':').lowercase().trimEnd('.')
        portText = hostPort.substringAfter(':', "")
    }
    if (host.isBlank() || host.any { it.isWhitespace() }) return null
    val defaultPort = if (scheme == "https") "443" else "80"
    val port = when {
        portText.isEmpty() -> defaultPort
        portText.length <= 5 && portText.all(Char::isDigit) && portText.toInt() in 1..65535 -> portText.toInt().toString()
        else -> return null
    }
    return "$scheme://$host:$port"
}

/** The stored URL may carry credentials in its query; lists only ever show the masked form. */
internal fun remoteNewsDisplayUrl(url: String): String = TaskHttpRedaction.url(url)

private const val DEFAULT_REMOTE_NEWS_SOURCE_NAME = "远程新闻"

internal fun remoteNewsSyncUniqueKey(sourceId: Long): String =
    "remote_article_sync:source:$sourceId"

internal fun remoteNewsHasActiveSync(state: RemoteNewsSettingsState, sourceId: Long? = null): Boolean =
    if (sourceId == null) state.sync.active
    else state.sync.syncingSourceId == sourceId || state.sync.workBySourceId[sourceId]?.active == true

internal fun remoteNewsDuplicateSyncMessage(): String =
    "远程新闻同步任务正在执行，请稍后再试"

internal fun remoteNewsApplySyncWorkState(
    state: RemoteNewsSettingsState,
    sourceId: Long,
    workUi: RemoteNewsSyncWorkUi?,
): RemoteNewsSettingsState {
    val sync = state.sync
    val nextMap = nextSettingsSyncWorkMap(
        current = sync.workBySourceId,
        sourceId = sourceId,
        incoming = workUi,
        finishedStates = remoteNewsFinishedWorkStates,
    )
    return state.withSync(sync.copy(
        workBySourceId = nextMap,
        syncingSourceId = nextSettingsSyncingSourceId(sync.syncingSourceId, sourceId, nextMap),
    ))
}

fun remoteNewsSyncWorkFromAsyncTask(task: Async_task): RemoteNewsSyncWorkUi? {
    val status = AsyncTaskStatus.entries.firstOrNull { it.name == task.status } ?: return null
    return RemoteNewsSyncWorkUi(
        taskId = task.id,
        createdAt = task.created_at,
        state = status.toRemoteNewsWorkInfoState(),
        current = task.progress_current.toInt(),
        total = task.progress_total.toInt().coerceAtLeast(1),
        message = task.progress_message,
        inserted = remoteNewsTaskCheckpointInt(task.checkpoint_json, "inserted") ?: 0,
        updated = remoteNewsTaskCheckpointInt(task.checkpoint_json, "updated") ?: 0,
        skipped = remoteNewsTaskCheckpointInt(task.checkpoint_json, "skipped") ?: 0,
    )
}

private fun AsyncTaskStatus.toRemoteNewsWorkInfoState(): WorkInfo.State = when (this) {
    AsyncTaskStatus.queued,
    AsyncTaskStatus.retrying -> WorkInfo.State.ENQUEUED
    AsyncTaskStatus.running -> WorkInfo.State.RUNNING
    AsyncTaskStatus.succeeded -> WorkInfo.State.SUCCEEDED
    AsyncTaskStatus.failed -> WorkInfo.State.FAILED
    AsyncTaskStatus.cancelled -> WorkInfo.State.CANCELLED
}

private fun remoteNewsTaskCheckpointInt(json: String, key: String): Int? =
    Regex(""""${Regex.escape(key)}"\s*:\s*(\d+)""")
        .find(json)
        ?.groupValues
        ?.getOrNull(1)
        ?.toIntOrNull()

private fun remoteNewsSyncedArticleCountBySourceId(
    sources: List<Remote_news_source>,
    syncRepo: RemoteArticleSyncRepository,
): Map<Long, Long> =
    sources.associate { source -> source.id to syncRepo.countBySource(source.id) }

data class RemoteNewsSummaryMetric(
    val value: String,
    val label: String,
)

fun remoteNewsSummaryMetrics(state: RemoteNewsSettingsState): List<RemoteNewsSummaryMetric> = listOf(
    RemoteNewsSummaryMetric(state.sources.size.toString(), "已连接来源"),
    RemoteNewsSummaryMetric(state.sync.syncedArticleCount.coerceAtLeast(0).toString(), "一共同步"),
)

fun remoteNewsSummarySubtitle(state: RemoteNewsSettingsState): String =
    if (state.sources.isEmpty()) {
        "尚未连接远程新闻源"
    } else {
        "已同步 ${state.sync.syncedArticleCount.coerceAtLeast(0)} 篇远程文章"
    }

fun remoteNewsSourceSyncedCountText(source: Remote_news_source, state: RemoteNewsSettingsState): String =
    "一共同步 ${state.sync.syncedArticleCountBySourceId[source.id]?.coerceAtLeast(0) ?: 0} 条"

/** Compact, per-subscription view of the older-document walk. Unknown totals never become a percentage. */
data class RemoteNewsHistoryUi(
    val strategy: RemoteFeedHistoryStrategy = RemoteFeedHistoryStrategy.ALL_HISTORY,
    val status: RemoteFeedHistoryStatus = RemoteFeedHistoryStatus.OFF,
    val importedCount: Int = 0,
    val targetCount: Int = 0,
    val pagesRead: Int = 0,
    val lastError: String = "",
    val blockedReason: String = "",
) {
    /** A zero target means "the whole chain", so no progress fraction can be promised. */
    val target: Int? get() = targetCount.takeIf { it > 0 }
}

enum class RemoteNewsHistoryAction { NONE, START, PAUSE, RESUME }

internal fun remoteNewsHistoryUi(state: RemoteFeedHistoryState?): RemoteNewsHistoryUi =
    if (state == null) {
        RemoteNewsHistoryUi()
    } else {
        RemoteNewsHistoryUi(
            strategy = state.strategy,
            status = state.status,
            importedCount = state.importedCount,
            targetCount = state.targetCount,
            pagesRead = state.pagesRead,
            lastError = state.lastError,
            blockedReason = state.blockedReason,
        )
    }

fun remoteNewsHistoryRangeText(strategy: RemoteFeedHistoryStrategy): String = when (strategy) {
    RemoteFeedHistoryStrategy.ALL_HISTORY -> "全部历史"
    RemoteFeedHistoryStrategy.LATEST_500 -> "最近 500 条"
}

/** Stored first-import range of a subscription; a stored none keeps it incremental only. */
fun remoteNewsSourceHistoryRangeText(source: Remote_news_source): String =
    RemoteFeedHistoryPolicy.strategyOf(source.history_policy)?.let(::remoteNewsHistoryRangeText) ?: "仅增量"

fun remoteNewsHistoryStatusText(ui: RemoteNewsHistoryUi?): String = when (ui?.status ?: RemoteFeedHistoryStatus.OFF) {
    RemoteFeedHistoryStatus.OFF -> "未补全历史"
    RemoteFeedHistoryStatus.PENDING -> "等待补全"
    RemoteFeedHistoryStatus.RUNNING -> "补全中"
    RemoteFeedHistoryStatus.PAUSED -> "已暂停"
    RemoteFeedHistoryStatus.BLOCKED -> "补全受阻"
    // One document is above the single-document ceiling: nothing this app can do continues it.
    RemoteFeedHistoryStatus.OVERSIZE -> "单页超出上限"
    // A single-window subscription never claims full history.
    RemoteFeedHistoryStatus.COMPLETE_WINDOW -> "仅近期窗口"
    RemoteFeedHistoryStatus.COMPLETE -> when (ui?.strategy ?: RemoteFeedHistoryStrategy.ALL_HISTORY) {
        RemoteFeedHistoryStrategy.LATEST_500 -> "最近 500 条已导入"
        RemoteFeedHistoryStrategy.ALL_HISTORY -> "全部历史已导入"
    }
}

/**
 * Stored incremental gap mapped for the detail card. [canContinue] carries the same condition the view
 * model enforces when a round is started, so the card never offers an action the source cannot run.
 */
internal fun remoteNewsIncrementalUi(
    state: com.dailysatori.service.remotenews.RemoteFeedSyncState?,
    sourceEnabled: Boolean = true,
    currentSide: Boolean = true,
): RemoteNewsIncrementalUi =
    if (state == null) {
        RemoteNewsIncrementalUi()
    } else {
        val pending = state.gapOpen && !state.blocked
        RemoteNewsIncrementalUi(
            pending = pending,
            blocked = state.blocked,
            pagesRead = state.scanPages,
            reason = state.blockedReason,
            canContinue = pending && sourceEnabled && currentSide,
        )
    }

/**
 * Whether the stored incremental gap may be continued from the UI right now. The stored cursor is kept
 * for a disabled or non-pulling source; only the action is withheld.
 */
internal fun remoteNewsIncrementalContinuable(
    ui: RemoteNewsIncrementalUi?,
    sourceEnabled: Boolean,
    currentSide: Boolean,
): Boolean = ui != null && ui.pending && !ui.blocked && sourceEnabled && currentSide

fun remoteNewsHistoryProgressText(ui: RemoteNewsHistoryUi?): String {
    if (ui == null || ui.status == RemoteFeedHistoryStatus.OFF) return ""
    val imported = ui.importedCount.coerceAtLeast(0)
    if (imported <= 0 && ui.pagesRead <= 0) return ""
    // Factual wording: the counter is what this walk stored (a restart resets it), never a total.
    // The walk's counter spans every bounded round, so it is labelled as a running total, not "this run".
    val count = ui.target?.let { "累计已新增 $imported/$it 篇" } ?: "累计已新增 $imported 篇"
    val pages = if (ui.pagesRead > 0) " · 已读 ${ui.pagesRead} 页" else ""
    // An unfinished walk says so on the same line, so the counts are never read as the whole history.
    val incomplete = if (ui.status.finished) "" else " · 历史未补全"
    return count + pages + incomplete
}

fun remoteNewsHistoryErrorText(ui: RemoteNewsHistoryUi?): String? =
    ui?.lastError?.trim().orEmpty()
        .ifBlank { ui?.blockedReason?.trim().orEmpty() }
        .ifBlank { null }

fun remoteNewsHistoryAction(ui: RemoteNewsHistoryUi?, sourceEnabled: Boolean): RemoteNewsHistoryAction {
    val status = ui?.status ?: RemoteFeedHistoryStatus.OFF
    // An open walk stays pausable even when the subscription itself is disabled.
    if (status.open) return RemoteNewsHistoryAction.PAUSE
    if (!sourceEnabled) return RemoteNewsHistoryAction.NONE
    return when (status) {
        RemoteFeedHistoryStatus.PAUSED, RemoteFeedHistoryStatus.BLOCKED -> RemoteNewsHistoryAction.RESUME
        // An unreadable document would fail the same way again, so no continuation is offered.
        RemoteFeedHistoryStatus.OVERSIZE -> RemoteNewsHistoryAction.NONE
        RemoteFeedHistoryStatus.OFF,
        RemoteFeedHistoryStatus.COMPLETE,
        RemoteFeedHistoryStatus.COMPLETE_WINDOW,
        -> RemoteNewsHistoryAction.START
        else -> RemoteNewsHistoryAction.NONE
    }
}

fun remoteNewsHistoryActionLabel(action: RemoteNewsHistoryAction, ui: RemoteNewsHistoryUi?): String = when (action) {
    RemoteNewsHistoryAction.NONE -> ""
    RemoteNewsHistoryAction.START -> if (ui?.status?.finished == true) "重新补全历史" else "补全历史"
    RemoteNewsHistoryAction.PAUSE -> "暂停补全"
    // Resuming a stored walk is a different action from fetching new articles.
    RemoteNewsHistoryAction.RESUME -> "继续补全历史"
}

fun remoteNewsSyncActionLabel(work: RemoteNewsSyncWorkUi?): String =
    if (work?.active == true) "取消同步" else "同步最新"

fun remoteNewsSyncActionEnabled(source: Remote_news_source, work: RemoteNewsSyncWorkUi?): Boolean =
    work?.active == true || source.enabled == 1L

fun remoteNewsEffectiveStatusLabel(source: Remote_news_source, work: RemoteNewsSyncWorkUi?): String =
    if (work?.active == true) "同步中" else if (source.enabled == 1L) "已启用" else "已停用"

fun remoteNewsSyncProgressTitle(work: RemoteNewsSyncWorkUi): String = when (work.state) {
    WorkInfo.State.ENQUEUED -> "等待同步"
    WorkInfo.State.RUNNING -> work.message.takeIf { it.isNotBlank() } ?: "正在同步远程文章"
    else -> "同步结束"
}

fun remoteNewsSyncProgressText(work: RemoteNewsSyncWorkUi): String =
    "${work.current.coerceAtLeast(0)} / ${work.total.coerceAtLeast(1)} 个来源"

fun remoteNewsSyncProgressFraction(work: RemoteNewsSyncWorkUi): Float =
    (work.current.toFloat() / work.total.coerceAtLeast(1)).coerceIn(0.04f, 1f)

fun remoteNewsProgressMetrics(work: RemoteNewsSyncWorkUi): List<RemoteNewsSummaryMetric> = listOf(
    RemoteNewsSummaryMetric(work.inserted.coerceAtLeast(0).toString(), "新增"),
    RemoteNewsSummaryMetric(work.updated.coerceAtLeast(0).toString(), "更新"),
    RemoteNewsSummaryMetric(work.skipped.coerceAtLeast(0).toString(), "跳过"),
)

