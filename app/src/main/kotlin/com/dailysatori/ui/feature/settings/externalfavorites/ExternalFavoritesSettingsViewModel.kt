package com.dailysatori.ui.feature.settings.externalfavorites

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import com.dailysatori.core.worker.externalFavoriteSyncUniqueKey
import com.dailysatori.config.SettingKeys
import com.dailysatori.core.worker.ExternalFavoriteSyncWorker
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.asynctask.AsyncTaskStatus
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.contentsource.ContentSourceRemovalService
import com.dailysatori.service.externalfavorites.ExternalSourceHealth
import com.dailysatori.service.externalfavorites.ExternalSourceStatus
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.GitHubStarsConnector
import com.dailysatori.service.externalfavorites.GitHubStarsRssSwitchService
import com.dailysatori.service.externalfavorites.githubAuthJson
import com.dailysatori.service.externalfavorites.XOAuthCoordinator
import com.dailysatori.service.externalfavorites.sourceHealth
import com.dailysatori.service.externalfavorites.effectiveFavoriteSyncStatus
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.shared.db.Async_task
import com.dailysatori.shared.db.External_favorite_source
import com.dailysatori.ui.feature.settings.SettingsSyncWorkUi
import com.dailysatori.ui.feature.settings.nextSettingsSyncWorkMap
import com.dailysatori.ui.feature.settings.nextSettingsSyncingSourceId
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.datetime.toLocalDateTime

data class ExternalFavoritesSettingsState(
    val sources: List<ExternalFavoriteSourceUi> = emptyList(),
    val syncedItemCount: Long = 0,
    val message: String? = null,
    val syncingSourceId: Long? = null,
    val syncWorkBySourceId: Map<Long, ExternalFavoriteSyncWorkUi> = emptyMap(),
    val xOAuthClientId: String = "",
    /** Name the user typed before saving a new source; it never replaces an existing row's name. */
    val sourceName: String = "",
    /** Login of a public GitHub account whose starred repositories are read without a token. */
    val gitHubPublicLogin: String = "",
    val connectingGitHubPublic: Boolean = false,
    val gitHubToken: String = "",
    val connectingGitHub: Boolean = false,
    val editingSourceId: Long? = null,
    /** "x", "github" or "github-rss": which transport the add form starts in. */
    val addPlatform: String? = null,
    val gitHubRssUrl: String = "",
    val gitHubRssToken: String = "",
    val gitHubRssPreview: GitHubRssPreviewUi? = null,
    val switchingTransport: Boolean = false,
    /** Request id of an X authorization started here; only its own callback may close the form. */
    val pendingXRequestId: String? = null,
    /** Set only when the user explicitly confirms a local RSS row is the same GitHub account. */
    val claimLocalAccount: Boolean = false,
)

/** A validated, still-unconfirmed GitHub stars subscription preview. */
data class GitHubRssPreviewUi(
    val token: String,
    val newItems: Int,
    val existingItems: Int,
    val message: String,
)

data class ExternalFavoriteSourceUi(
    val source: External_favorite_source,
    val health: ExternalSourceHealth,
    val syncedItemCount: Long = 0,
) {
    val id: Long get() = source.id
    val enabled: Boolean get() = source.enabled == 1L
}

private data class ExternalFavoritesLoadSnapshot(
    val sources: List<ExternalFavoriteSourceUi>,
    val syncedItemCount: Long,
    val xOAuthClientId: String,
)

data class ExternalFavoriteSummaryMetric(
    val value: String,
    val label: String,
)

data class ExternalFavoriteProgressMetric(
    val value: String,
    val label: String,
)

data class ExternalFavoriteDetailLine(
    val label: String,
    val value: String,
)

data class ExternalFavoriteSyncWorkUi(
    override val taskId: Long? = null,
    override val createdAt: Long? = null,
    override val state: WorkInfo.State,
    val pagesSeen: Int,
    val maxPages: Int,
    val itemsSeen: Int,
    val phase: String,
    val historyComplete: Boolean = false,
    val taskStatus: AsyncTaskStatus? = null,
    val addedItems: Int = 0,
    val existingItems: Int = 0,
    val latestComplete: Boolean = false,
    val resultMessage: String = "",
    /** The feed declares its own further documents, so this run has no fixed total page count. */
    val pagesUnbounded: Boolean = false,
) : SettingsSyncWorkUi {
    override val active: Boolean get() = state == WorkInfo.State.ENQUEUED || state == WorkInfo.State.RUNNING
}

class ExternalFavoritesSettingsViewModel(
    private val sourceRepo: ExternalFavoriteSourceRepository,
    private val itemRepo: ExternalFavoriteItemRepository,
    private val scheduler: ExternalFavoriteSyncScheduler,
    private val asyncTaskRepo: AsyncTaskRepository,
    private val xOAuthCoordinator: XOAuthCoordinator,
    private val settingRepo: SettingRepository,
    private val gitHubConnector: GitHubStarsConnector,
    private val gitHubRssSwitchService: GitHubStarsRssSwitchService? = null,
    private val gitHubAuthService: com.dailysatori.service.externalfavorites.ExternalAccountAuthService =
        com.dailysatori.service.externalfavorites.ExternalAccountAuthService(sourceRepo),
    /** One-sided removal: unlink this account atomically and keep the news side untouched. */
    private val removalService: ContentSourceRemovalService,
) : ViewModel() {
    private val _state = MutableStateFlow(ExternalFavoritesSettingsState())
    val state: StateFlow<ExternalFavoritesSettingsState> = _state.asStateFlow()
    private val observedSyncKeys = mutableSetOf<String>()
    private val observedTaskIds = mutableSetOf<Long>()
    private var loadJob: kotlinx.coroutines.Job? = null
    private var loadPending = false
    private var initialResumeHandled = false

    init { load() }

    fun shouldRefreshOnResume(): Boolean {
        if (!initialResumeHandled) {
            initialResumeHandled = true
            return false
        }
        return true
    }

    fun load() {
        if (loadJob?.isActive == true) {
            loadPending = true
            return
        }
        loadJob = viewModelScope.launch {
            do {
                loadPending = false
                val snapshot = withContext(Dispatchers.IO) {
                    ExternalFavoritesLoadSnapshot(
                        sources = loadUiSources(),
                        syncedItemCount = itemRepo.count(),
                        xOAuthClientId = settingRepo.get(SettingKeys.xOAuthClientId).orEmpty(),
                    )
                }
                _state.update {
                    it.copy(
                        sources = snapshot.sources,
                        syncedItemCount = snapshot.syncedItemCount,
                        xOAuthClientId = snapshot.xOAuthClientId,
                    )
                }
                _state.value.sources.forEach {
                    FavoriteSyncMode.entries.forEach { mode -> observeSyncWork(it.id, mode) }
                }
            } while (loadPending)
        }
    }

    fun updateXOAuthClientId(value: String) =
        _state.update { it.copy(xOAuthClientId = value, message = null) }

    fun saveXOAuthClientIdForConnect(): Boolean {
        val clientId = _state.value.xOAuthClientId.trim()
        if (clientId.isBlank()) {
            _state.update { it.copy(message = "请先填写 X OAuth Client ID") }
            return false
        }
        return runCatching {
            settingRepo.upsert(SettingKeys.xOAuthClientId, clientId)
            _state.update { it.copy(xOAuthClientId = clientId, message = null) }
        }.onFailure {
            _state.update { state -> state.copy(message = "X OAuth Client ID 保存失败") }
        }.isSuccess
    }

    fun createXAuthorizationUrl(): String? = runCatching {
        val editing = _state.value.editingSourceId?.let(sourceRepo::getById)
        xOAuthCoordinator.beginAuthorization(editing?.takeIf { it.provider == ExternalFavoriteProvider.X.id }?.id)
    }.onFailure {
        _state.update { state -> state.copy(message = "请先配置 X OAuth Client ID") }
    }.getOrNull()

    fun updateGitHubToken(value: String) =
        _state.update { it.copy(gitHubToken = value, message = null) }

    fun updateGitHubPublicLogin(value: String) =
        _state.update { it.copy(gitHubPublicLogin = value, message = null) }

    /**
     * Adds a public GitHub account's starred repositories. The account is resolved through the official
     * public endpoint without a credential; nothing private is requested and no token is stored.
     */
    fun connectGitHubPublic(onConnected: () -> Unit) {
        val snapshot = _state.value
        if (snapshot.connectingGitHubPublic) return
        val login = snapshot.gitHubPublicLogin.trim().removePrefix("@")
        if (login.isBlank()) {
            _state.update { it.copy(message = "请填写 GitHub 用户名") }
            return
        }
        _state.update { it.copy(connectingGitHubPublic = true, message = null) }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val account = gitHubConnector.resolvePublicAccount(login)
                    // Create only. An account that already has a source keeps its token/RSS settings: the
                    // user is sent to that source's detail to switch it there.
                    when (val created = sourceRepo.createGithubPublicOnly(
                        displayName = snapshot.sourceName.trim().ifBlank { "GitHub Stars" },
                        accountId = account.id,
                        accountName = account.login,
                        configJson = com.dailysatori.service.externalfavorites.githubPublicConfigJson("", account.login),
                    )) {
                        is ExternalFavoriteSourceRepository.CreateOnlyResult.Created -> {
                            sourceRepo.getById(created.id)?.let { saved ->
                                scheduler.enqueue(saved.id, FavoriteSyncMode.sync.name)
                                scheduler.enqueuePeriodic(saved)
                            }
                            account.login to null
                        }
                        is ExternalFavoriteSourceRepository.CreateOnlyResult.Existing ->
                            account.login to created.id
                    }
                }
            }.onSuccess { (accountLogin, existingId) ->
                _state.update {
                    it.copy(
                        sources = loadUiSources(),
                        connectingGitHubPublic = false,
                        editingSourceId = null,
                        gitHubPublicLogin = "",
                        // An existing account is never overwritten and gets no new sync: open that source.
                        message = if (existingId != null) {
                            "@" + accountLogin + " 已有来源，请在列表打开它并在详情中切换读取方式"
                        } else {
                            "正在读取 @" + accountLogin + " 的公开 Stars"
                        },
                    )
                }
                if (existingId == null) onConnected()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _state.update {
                    it.copy(
                        connectingGitHubPublic = false,
                        message = error.message.orEmpty().ifBlank { "公开 Stars 读取失败" },
                    )
                }
            }
        }
    }

    /** The row name the user chooses before saving; blank keeps the account-derived default. */
    fun updateSourceName(value: String) =
        _state.update { it.copy(sourceName = value, message = null) }

    fun updateClaimLocalAccount(value: Boolean) =
        _state.update { it.copy(claimLocalAccount = value, message = null) }

    /** Starts the X authorization for this entry; returns the URL and request id it must be matched by. */
    fun startXAuthorization(
        intent: com.dailysatori.service.externalfavorites.ExternalAuthIntent =
            com.dailysatori.service.externalfavorites.ExternalAuthIntent.create,
        claimLocalAccount: Boolean = false,
    ): com.dailysatori.service.externalfavorites.XOAuthStart? = runCatching {
        xOAuthCoordinator.startAuthorization(
            sourceId = _state.value.editingSourceId,
            intent = intent,
            transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
            claimLocalAccount = claimLocalAccount,
            displayName = _state.value.sourceName,
        )
    }.onSuccess { start ->
        _state.update { it.copy(pendingXRequestId = start.requestId, message = null) }
    }.onFailure {
        _state.update { state -> state.copy(message = "请先配置 X OAuth Client ID") }
    }.getOrNull()

    /** True only for the authorization this form started; the screen then closes on its own event. */
    fun onXAuthCompleted(requestId: String, message: String): Boolean {
        if (_state.value.pendingXRequestId != requestId) return false
        _state.update {
            it.copy(
                pendingXRequestId = null,
                gitHubToken = "",
                gitHubRssUrl = "",
                gitHubRssToken = "",
                gitHubRssPreview = null,
                claimLocalAccount = false,
                editingSourceId = null,
                addPlatform = null,
                sources = loadUiSources(),
                message = message,
            )
        }
        return true
    }

    fun updateGitHubRssUrl(value: String) =
        _state.update { it.copy(gitHubRssUrl = value, gitHubRssPreview = null, message = null) }

    fun updateGitHubRssToken(value: String) =
        _state.update { it.copy(gitHubRssToken = value, gitHubRssPreview = null, message = null) }

    /** Opens the add form in one transport; "github-rss" preselects the RSS subscription fields. */
    fun beginAdd(platform: String?) = _state.update {
        it.copy(
            editingSourceId = null,
            addPlatform = platform,
            gitHubToken = "",
            sourceName = "",
            gitHubPublicLogin = "",
            gitHubRssUrl = "",
            gitHubRssToken = "",
            gitHubRssPreview = null,
            message = null,
        )
    }

    fun previewGitHubRss(sourceId: Long? = null) {
        val service = gitHubRssSwitchService ?: return
        val snapshot = _state.value
        val url = snapshot.gitHubRssUrl.trim()
        val token = snapshot.gitHubRssToken.trim()
        if (url.isBlank()) {
            _state.update { it.copy(message = "请先填写 GitHub Stars 订阅地址") }
            return
        }
        _state.update { it.copy(switchingTransport = true, message = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                // A focused source keeps its own id, so its RSS preview is bound to that row and the
                // confirmation switches it instead of creating a second subscription.
                val targetId = sourceId ?: snapshot.editingSourceId
                if (targetId == null) service.previewNew(url, token) else service.preview(targetId, url, token)
            }
            when (result) {
                is com.dailysatori.service.externalfavorites.GitHubRssPreviewResult.Success -> _state.update {
                    it.copy(
                        switchingTransport = false,
                        gitHubRssPreview = GitHubRssPreviewUi(
                            token = result.confirmationToken,
                            newItems = result.newItems,
                            existingItems = result.existingItems,
                            message = result.message,
                        ),
                        message = result.message,
                    )
                }
                is com.dailysatori.service.externalfavorites.GitHubRssPreviewResult.Failure -> _state.update {
                    it.copy(switchingTransport = false, gitHubRssPreview = null, message = result.message)
                }
            }
        }
    }

    fun confirmGitHubRss(sourceId: Long? = null, onSwitched: () -> Unit = {}) {
        val service = gitHubRssSwitchService ?: return
        val snapshot = _state.value
        val preview = snapshot.gitHubRssPreview ?: return
        val url = snapshot.gitHubRssUrl.trim()
        val token = snapshot.gitHubRssToken.trim()
        _state.update { it.copy(switchingTransport = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val editingId = sourceId ?: snapshot.editingSourceId
                if (editingId == null) {
                    service.createFromPreview(preview.token, url, token, confirmed = true)
                } else {
                    service.switchToRss(editingId, url, token, confirmed = true, previewToken = preview.token)
                }
            }
            val message = when (result) {
                is com.dailysatori.service.externalfavorites.GitHubRssCreateResult.Created -> {
                    (sourceRepo.getById(result.sourceId))?.let { source ->
                        if (source.enabled == 1L) {
                            scheduler.enqueue(source.id, FavoriteSyncMode.sync.name)
                            scheduler.enqueuePeriodic(source)
                        }
                    }
                    "GitHub Stars 已改用 RSS 订阅，正在同步"
                }
                is com.dailysatori.service.externalfavorites.GitHubRssCreateResult.Failure -> result.message
                is com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult.Success -> "已切换为 RSS 订阅，正在同步"
                is com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult.Failure -> result.message
                else -> "切换未完成，请重试"
            }
            val failed = when (result) {
                is com.dailysatori.service.externalfavorites.GitHubRssCreateResult.Failure,
                is com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult.Failure,
                -> true
                else -> false
            }
            _state.update {
                it.copy(
                    switchingTransport = false,
                    gitHubRssPreview = if (failed) it.gitHubRssPreview else null,
                    sources = loadUiSources(),
                    message = message,
                    editingSourceId = if (failed) it.editingSourceId else null,
                    addPlatform = if (failed) it.addPlatform else null,
                )
            }
            if (!failed) onSwitched()
        }
    }

    /** Switches a GitHub source back to the REST API; the stored token is required and kept. */
    fun switchGitHubToApi(
        sourceId: Long,
        claimLocalAccount: Boolean = false,
        onSwitched: () -> Unit = {},
        apiToken: String? = null,
    ) {
        val service = gitHubRssSwitchService ?: return
        val source = sourceRepo.getById(sourceId)
        _state.update { it.copy(switchingTransport = true) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                service.switchToApi(
                    sourceId,
                    confirmed = true,
                    claimLocalAccount = claimLocalAccount,
                    verifiedAccountName = source?.account_name?.takeIf { !it.equals("RSS", true) },
                    apiToken = apiToken ?: _state.value.gitHubToken.trim().takeIf { it.isNotEmpty() },
                )
            }
            val message = when (result) {
                is com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult.Success -> {
                    sourceRepo.getById(sourceId)?.let { source ->
                        if (source.enabled == 1L) {
                            scheduler.enqueue(source.id, FavoriteSyncMode.sync.name)
                            scheduler.enqueuePeriodic(source)
                        }
                    }
                    "已切换为 GitHub API，正在同步"
                }
                is com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult.Failure -> result.message
            }
            _state.update { it.copy(switchingTransport = false, sources = loadUiSources(), message = message) }
            if (result is com.dailysatori.service.externalfavorites.GitHubTransportSwitchResult.Success) onSwitched()
        }
    }

    fun beginEdit(sourceId: Long) {
        val source = sourceRepo.getById(sourceId) ?: return
        _state.update {
            it.copy(
                editingSourceId = source.id,
                addPlatform = if (source.provider == ExternalFavoriteProvider.GITHUB.id) "github" else "x",
                gitHubToken = "",
                gitHubRssUrl = "",
                gitHubRssToken = "",
                gitHubRssPreview = null,
                message = null,
            )
        }
    }

    fun finishEditing() = _state.update {
        it.copy(
            editingSourceId = null,
            addPlatform = null,
            gitHubToken = "",
            gitHubRssUrl = "",
            gitHubRssToken = "",
            gitHubRssPreview = null,
            message = null,
        )
    }

    fun connectGitHub(
        intent: com.dailysatori.service.externalfavorites.ExternalAuthIntent =
            com.dailysatori.service.externalfavorites.ExternalAuthIntent.create,
        claimLocalAccount: Boolean = false,
        onConnected: () -> Unit,
    ) {
        val snapshot = _state.value
        val token = snapshot.gitHubToken.trim()
        if (token.isBlank()) {
            _state.update { it.copy(message = "请先填写 GitHub Personal Access Token") }
            return
        }
        val editing = snapshot.editingSourceId?.let(sourceRepo::getById)
        if (snapshot.editingSourceId != null && editing?.provider != ExternalFavoriteProvider.GITHUB.id) {
            _state.update { it.copy(message = "正在编辑的 GitHub 来源不存在") }
            return
        }
        val effectiveIntent = if (snapshot.editingSourceId == null) {
            com.dailysatori.service.externalfavorites.ExternalAuthIntent.create
        } else {
            intent
        }
        _state.update { it.copy(connectingGitHub = true, message = null) }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    // The credential is verified against GitHub before anything is written.
                    val account = gitHubConnector.resolveAccount(token)
                    val outcome = gitHubAuthService.apply(
                        intent = effectiveIntent,
                        provider = ExternalFavoriteProvider.GITHUB.id,
                        sourceId = editing?.id,
                        verifiedAccountId = account.id,
                        verifiedAccountName = account.login,
                        authJson = githubAuthJson(token),
                        transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
                        claimLocalAccount = claimLocalAccount,
                        displayName = snapshot.sourceName,
                    )
                    val sourceId = when (outcome) {
                        is com.dailysatori.service.externalfavorites.ExternalAuthOutcome.Completed -> outcome.sourceId
                        is com.dailysatori.service.externalfavorites.ExternalAuthOutcome.Rejected -> error(outcome.message)
                    }
                    val savedSource = requireNotNull(sourceRepo.getById(sourceId))
                    if (savedSource.enabled == 1L) {
                        scheduler.enqueue(sourceId, FavoriteSyncMode.sync.name)
                        scheduler.enqueuePeriodic(savedSource)
                        true
                    } else {
                        scheduler.cancelPeriodic(sourceId)
                        false
                    }
                }
            }.onSuccess { syncing ->
                _state.update {
                    it.copy(
                        sources = loadUiSources(),
                        gitHubToken = "",
                        connectingGitHub = false,
                        editingSourceId = null,
                        message = if (syncing) "GitHub 凭据验证成功，正在同步 Stars" else "GitHub 凭据验证成功，来源仍保持暂停",
                    )
                }
                onConnected()
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _state.update {
                    it.copy(
                        connectingGitHub = false,
                        message = error.message.orEmpty().ifBlank { "GitHub 连接失败" },
                    )
                }
            }
        }
    }

    fun syncNow(sourceId: Long) {
        enqueueManualSync(sourceId, FavoriteSyncMode.sync)
    }

    fun fullSyncNow(sourceId: Long) {
        enqueueManualSync(sourceId, FavoriteSyncMode.full_rescan)
    }

    fun cancelSync(sourceId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val source = sourceRepo.getById(sourceId) ?: return@launch
            scheduler.cancelSync(source)
            _state.update {
                it.copy(
                    syncingSourceId = if (it.syncingSourceId == sourceId) null else it.syncingSourceId,
                    message = "已取消本次同步",
                )
            }
        }
    }

    fun toggleEnabled(sourceId: Long, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val source = sourceRepo.getById(sourceId) ?: return@launch
            sourceRepo.save(
                id = source.id,
                provider = source.provider,
                displayName = source.display_name,
                accountId = source.account_id,
                accountName = source.account_name,
                authJson = source.auth_json,
                enabled = enabled,
                syncIntervalMinutes = source.sync_interval_minutes,
                status = externalFavoriteStatusAfterToggle(source.status, enabled),
                configJson = source.config_json,
                capabilitiesJson = source.capabilities_json,
            )
            if (enabled) {
                sourceRepo.getById(sourceId)?.let(scheduler::enqueuePeriodic)
            } else {
                scheduler.cancelPeriodic(sourceId)
            }
            _state.update {
                it.copy(
                    sources = loadUiSources(),
                    syncedItemCount = itemRepo.count(),
                    message = if (enabled) "外部收藏同步已启用" else "外部收藏同步已停用",
                )
            }
        }
    }

    fun deleteSource(sourceId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            // Only this account: its link is released in the same transaction and a linked news side
            // keeps its own configuration and content.
            removalService.remove(externalSourceId = sourceId, remoteSourceId = null)
            scheduler.cancelPeriodic(sourceId)
            _state.update {
                it.copy(
                    sources = loadUiSources(),
                    syncedItemCount = itemRepo.count(),
                    message = "外部收藏来源已删除，已保存的收藏保留",
                    syncingSourceId = if (it.syncingSourceId == sourceId) null else it.syncingSourceId,
                )
            }
        }
    }

    fun markRestoredSourcesAuthCheckRequired() {
        viewModelScope.launch(Dispatchers.IO) {
            sourceRepo.markAuthCheckRequiredAfterRestore()
            _state.update {
                it.copy(
                    sources = loadUiSources(),
                    message = "已标记需要重新验证授权",
                )
            }
        }
    }

    fun showMessage(message: String) {
        _state.update { it.copy(message = message) }
    }

    private fun enqueueManualSync(sourceId: Long, mode: FavoriteSyncMode) {
        if (externalFavoriteHasActiveSync(_state.value, sourceId)) {
            _state.update { it.copy(message = externalFavoriteDuplicateSyncMessage()) }
            return
        }
        _state.update { state ->
            state.copy(
                syncingSourceId = sourceId,
                message = null,
                syncWorkBySourceId = state.syncWorkBySourceId + (sourceId to externalFavoriteQueuedSyncWork()),
            )
        }
        observeSyncWork(sourceId, mode)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (mode == FavoriteSyncMode.full_rescan) resetSyncCursors(sourceId)
                val taskId = scheduler.enqueue(sourceId, mode.name)
                if (taskId != null) observeExactSyncTask(sourceId, taskId)
                _state.update {
                    it.copy(
                        syncingSourceId = sourceId,
                        message = externalFavoriteSyncQueuedMessage(mode),
                        syncWorkBySourceId = if (taskId == null) {
                            it.syncWorkBySourceId
                        } else {
                            val current = it.syncWorkBySourceId[sourceId] ?: externalFavoriteQueuedSyncWork()
                            it.syncWorkBySourceId + (sourceId to current.copy(taskId = taskId))
                        },
                        sources = loadUiSources(),
                        syncedItemCount = itemRepo.count(),
                    )
                }
            } catch (_: Exception) {
                _state.update {
                    it.copy(
                        syncingSourceId = null,
                        syncWorkBySourceId = it.syncWorkBySourceId - sourceId,
                        message = "同步任务创建失败",
                    )
                }
            }
        }
    }

    private fun observeSyncWork(sourceId: Long, mode: FavoriteSyncMode) {
        val key = externalFavoriteSyncUniqueKey(sourceId, mode.name)
        if (!observedSyncKeys.add(key)) return
        observeTask(sourceId, asyncTaskRepo.observeLatestByUniqueKey(externalFavoriteSyncUniqueKey(sourceId, mode.name)))
    }

    private fun resetSyncCursors(sourceId: Long) {
        val source = sourceRepo.getById(sourceId) ?: return
        val config = runCatching { Json.parseToJsonElement(source.config_json).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        val retained = config.filterKeys { !it.startsWith("x_latest_") && !it.startsWith("history_") }
        sourceRepo.updateConfigJson(sourceId, JsonObject(retained + ("history_complete" to JsonPrimitive(false))).toString())
    }

    private fun observeExactSyncTask(sourceId: Long, taskId: Long) {
        if (!observedTaskIds.add(taskId)) return
        observeTask(sourceId, asyncTaskRepo.observeTaskById(taskId))
    }

    private fun observeTask(sourceId: Long, tasks: Flow<Async_task?>) {
        viewModelScope.launch {
            tasks.collect { task ->
                val workUi = task?.let(::externalFavoriteSyncWorkFromAsyncTask)
                applySyncWorkState(sourceId, workUi)
                if (workUi?.state in finishedWorkStates) load()
            }
        }
    }

    private fun applySyncWorkState(sourceId: Long, workUi: ExternalFavoriteSyncWorkUi?) {
        _state.update { state -> externalFavoriteApplySyncWorkState(state, sourceId, workUi) }
    }

    private fun loadUiSources(): List<ExternalFavoriteSourceUi> =
        sourceRepo.getAll().map { source ->
            ExternalFavoriteSourceUi(
                source = source,
                health = sourceHealth(
                    status = source.effectiveFavoriteSyncStatus(),
                    lastSuccessAt = source.last_success_at,
                    lastErrorCode = source.last_error_code,
                ),
                syncedItemCount = itemRepo.countBySource(source.id),
            )
        }
}

private val finishedWorkStates = setOf(
    WorkInfo.State.SUCCEEDED,
    WorkInfo.State.FAILED,
    WorkInfo.State.CANCELLED,
)

internal fun externalFavoriteHasActiveSync(
    state: ExternalFavoritesSettingsState,
    sourceId: Long? = null,
): Boolean = if (sourceId == null) {
    state.syncingSourceId != null || state.syncWorkBySourceId.values.any { it.active }
} else {
    state.syncingSourceId == sourceId || state.syncWorkBySourceId[sourceId]?.active == true
}

internal fun externalFavoriteDuplicateSyncMessage(): String =
    "该来源已有同步任务，请等待完成或先取消"

internal fun externalFavoriteApplySyncWorkState(
    state: ExternalFavoritesSettingsState,
    sourceId: Long,
    workUi: ExternalFavoriteSyncWorkUi?,
): ExternalFavoritesSettingsState {
    val nextMap = nextSettingsSyncWorkMap(
        current = state.syncWorkBySourceId,
        sourceId = sourceId,
        incoming = workUi,
        finishedStates = finishedWorkStates,
    )
    return state.copy(
        syncWorkBySourceId = nextMap,
        syncingSourceId = nextSettingsSyncingSourceId(state.syncingSourceId, sourceId, nextMap),
    )
}

fun externalFavoriteSyncWorkFromAsyncTask(task: Async_task): ExternalFavoriteSyncWorkUi? {
    val status = AsyncTaskStatus.entries.firstOrNull { it.name == task.status } ?: return null
    return ExternalFavoriteSyncWorkUi(
        taskId = task.id,
        createdAt = task.created_at,
        state = status.toWorkInfoState(),
        pagesSeen = externalFavoriteTaskCheckpointLong(task.checkpoint_json, "pagesSeen")
            ?.toInt()
            ?: task.progress_current.toInt(),
        maxPages = task.progress_total.toInt().coerceAtLeast(1),
        itemsSeen = externalFavoriteTaskCheckpointLong(task.checkpoint_json, "itemsSeen")?.toInt() ?: 0,
        phase = externalFavoriteTaskCheckpointString(task.checkpoint_json, "phase").orEmpty(),
        historyComplete = externalFavoriteTaskCheckpointBoolean(task.checkpoint_json, "historyComplete") ?: false,
        taskStatus = status,
        addedItems = externalFavoriteTaskCheckpointLong(task.checkpoint_json, "addedItems")?.toInt() ?: 0,
        existingItems = externalFavoriteTaskCheckpointLong(task.checkpoint_json, "existingItems")?.toInt() ?: 0,
        latestComplete = externalFavoriteTaskCheckpointBoolean(task.checkpoint_json, "latestComplete") ?: false,
        resultMessage = task.progress_message,
        pagesUnbounded = externalFavoriteTaskCheckpointBoolean(task.checkpoint_json, "unbounded") ?: false,
    )
}

private fun externalFavoriteQueuedSyncWork(): ExternalFavoriteSyncWorkUi =
    ExternalFavoriteSyncWorkUi(
        createdAt = Clock.System.now().toEpochMilliseconds(),
        state = WorkInfo.State.ENQUEUED,
        pagesSeen = 0,
        maxPages = PENDING_PAGES_PLACEHOLDER,
        itemsSeen = 0,
        phase = "",
        pagesUnbounded = true,
    )

private fun AsyncTaskStatus.toWorkInfoState(): WorkInfo.State = when (this) {
    AsyncTaskStatus.queued,
    AsyncTaskStatus.retrying -> WorkInfo.State.ENQUEUED
    AsyncTaskStatus.running -> WorkInfo.State.RUNNING
    AsyncTaskStatus.succeeded -> WorkInfo.State.SUCCEEDED
    AsyncTaskStatus.failed -> WorkInfo.State.FAILED
    AsyncTaskStatus.cancelled -> WorkInfo.State.CANCELLED
}

private fun externalFavoriteTaskCheckpointLong(json: String, key: String): Long? =
    Regex(""""${Regex.escape(key)}"\s*:\s*(\d+)""")
        .find(json)
        ?.groupValues
        ?.getOrNull(1)
        ?.toLongOrNull()

private fun externalFavoriteTaskCheckpointString(json: String, key: String): String? =
    Regex(""""${Regex.escape(key)}"\s*:\s*"([^"]*)"""")
        .find(json)
        ?.groupValues
        ?.getOrNull(1)

private fun externalFavoriteTaskCheckpointBoolean(json: String, key: String): Boolean? =
    Regex(""""${Regex.escape(key)}"\s*:\s*(true|false)""")
        .find(json)
        ?.groupValues
        ?.getOrNull(1)
        ?.toBooleanStrictOrNull()

fun externalFavoriteSettingsRowTitle(): String = "外部收藏同步"

fun externalFavoriteSettingsRowSubtitle(): String = "同步 X 等平台收藏到本地文章库"

fun externalFavoriteManagementSummaryTitle(sources: List<ExternalFavoriteSourceUi>): String {
    if (sources.isEmpty()) return "还没有连接外部收藏来源"
    if (sources.all { !it.enabled || it.health == ExternalSourceHealth.paused }) return "外部收藏同步已暂停"
    val attentionCount = sources.count {
        it.health in setOf(ExternalSourceHealth.needs_auth, ExternalSourceHealth.limited, ExternalSourceHealth.failing)
    }
    return if (attentionCount > 0) "${attentionCount} 个来源需要处理" else "所有外部收藏来源同步正常"
}

fun externalFavoriteManagementSummarySubtitle(): String =
    "同步会先检查最新收藏，并逐步补全较早收藏。"

fun externalFavoriteShouldShowAuthCheckNotice(sources: List<ExternalFavoriteSourceUi>): Boolean =
    sources.any { it.source.effectiveFavoriteSyncStatus() == ExternalSourceStatus.auth_check_required.name }

fun externalFavoriteAuthCheckNoticeText(): String = "已恢复的授权需要重新连接后才能继续同步。"

fun externalFavoriteEmptyStateTitle(): String = "连接外部收藏"

fun externalFavoriteEmptyStateSubtitle(message: String? = null): String =
    listOfNotNull(
        "支持 X 收藏与 GitHub Stars。连接后，内容会同步到本地文章库，并在后台逐步补全历史。",
        message?.takeIf { it.isNotBlank() },
    ).joinToString("\n")

fun externalFavoriteAddServiceActionLabel(hasSources: Boolean = false): String =
    if (hasSources) "连接新来源" else "连接外部收藏"

fun externalFavoriteAddPageTitle(): String = "新增外部收藏"
fun externalFavoriteFormPageTitle(editing: Boolean): String = if (editing) "编辑外部收藏" else externalFavoriteAddPageTitle()

fun externalFavoriteAddPageHelperTitle(): String = "选择要连接的平台"

fun externalFavoriteAddPageHelperText(): String =
    "GitHub Stars 会保存仓库信息与 README，交给 AI 整理后可在本地文章和 AI 记忆中搜索。"

fun externalFavoriteAddPageSyncNoteTitle(): String = "授权成功后启用定期同步"

fun externalFavoriteAddPageSyncNoteText(): String =
    "授权成功后，新来源会出现在来源列表，也会作为新闻汇总页的来源筛选。"

fun externalFavoriteAddPageOrganizeNoteText(): String =
    "导入到本地文章库后，再交给本地配置的 AI 整理内容。"

fun externalFavoriteShouldCloseAddPageAfterConnect(
    clientIdSaved: Boolean,
    authorizationLaunched: Boolean,
): Boolean = clientIdSaved && authorizationLaunched

fun externalFavoriteXClientIdLabel(): String = "X OAuth Client ID"

fun externalFavoriteConnectXActionLabel(): String = "保存并打开 X 授权"

fun externalFavoriteXOAuthRedirectUriLabel(): String = "回调地址"

fun externalFavoriteXOAuthRedirectUri(): String = "dailysatori://oauth/x"

fun externalFavoritePrimaryActionLabel(health: ExternalSourceHealth): String = when (health) {
    ExternalSourceHealth.never_synced -> "同步收藏"
    ExternalSourceHealth.paused -> "启用同步"
    ExternalSourceHealth.needs_auth -> "重新连接"
    ExternalSourceHealth.limited -> "稍后自动恢复"
    ExternalSourceHealth.failing -> "重试同步"
    ExternalSourceHealth.healthy -> "同步收藏"
}

fun externalFavoriteSyncActionLabel(
    health: ExternalSourceHealth,
    work: ExternalFavoriteSyncWorkUi?,
): String = if (work?.active == true) "查看进度" else externalFavoritePrimaryActionLabel(health)

fun externalFavoriteSyncActionEnabled(
    health: ExternalSourceHealth,
    enabled: Boolean,
    work: ExternalFavoriteSyncWorkUi?,
): Boolean = if (work?.active == true) {
    true
} else {
    when (health) {
        ExternalSourceHealth.limited -> false
        ExternalSourceHealth.paused, ExternalSourceHealth.needs_auth -> true
        else -> externalFavoriteCanRunSyncAction(health, enabled)
    }
}

fun externalFavoriteEffectiveHealthLabel(
    health: ExternalSourceHealth,
    work: ExternalFavoriteSyncWorkUi?,
): String = if (work?.active == true) "同步中" else externalFavoriteHealthLabel(health)

fun externalFavoriteSyncProgressTitle(work: ExternalFavoriteSyncWorkUi): String = when {
    work.taskStatus == AsyncTaskStatus.retrying -> "等待重试"
    work.state == WorkInfo.State.ENQUEUED -> "等待同步"
    work.phase == "backfill" -> "正在补全较早收藏"
    work.phase == "import" -> "正在导入收藏文章"
    work.phase == "repair" -> "正在修复收藏文章"
    work.phase == "organize" -> "正在整理收藏内容"
    work.phase == "complete" -> "正在完成同步"
    else -> "正在同步最新收藏"
}

fun externalFavoriteSyncProgressPageText(work: ExternalFavoriteSyncWorkUi): String = when {
    work.state == WorkInfo.State.ENQUEUED -> "排队中，等待开始读取"
    work.phase == "import" || work.phase == "repair" || work.phase == "organize" ->
        "已读取 ${work.pagesSeen.coerceAtLeast(0)} 页 · ${work.itemsSeen.coerceAtLeast(0)} 条"
    work.phase == "complete" -> "读取完成"
    // A subscription that declares its own documents has no total to show; never invent one.
    work.pagesUnbounded -> "本次已读取 ${work.pagesSeen.coerceAtLeast(0)} 页 · 按订阅声明继续"
    else -> "本次已读取 ${work.pagesSeen.coerceAtLeast(0)} 页，上限 ${work.maxPages.coerceAtLeast(1)} 页"
}

fun externalFavoriteSyncProgressFraction(work: ExternalFavoriteSyncWorkUi): Float = when {
    work.phase == "import" -> 0.78f
    work.phase == "repair" -> 0.88f
    work.phase == "organize" -> 0.94f
    work.phase == "complete" -> 0.72f
    // Without a known total the bar stays mid-range instead of pretending a page count.
    work.pagesUnbounded -> 0.4f
    else -> (work.pagesSeen.toFloat() / work.maxPages.coerceAtLeast(1)).coerceIn(0.04f, 0.72f)
}

fun externalFavoriteProgressMetrics(
    work: ExternalFavoriteSyncWorkUi,
    historyComplete: Boolean,
): List<ExternalFavoriteProgressMetric> = listOf(
    ExternalFavoriteProgressMetric("${work.pagesSeen.coerceAtLeast(0)} 页", "本次已读取"),
    ExternalFavoriteProgressMetric("${work.itemsSeen.coerceAtLeast(0)} 条", "本次看到"),
    ExternalFavoriteProgressMetric("${work.addedItems} 条", "新增收藏"),
    ExternalFavoriteProgressMetric(if (historyComplete || work.historyComplete) "已完成" else "未完成", "历史补全"),
)

fun externalFavoriteRunningDetailLines(work: ExternalFavoriteSyncWorkUi): List<ExternalFavoriteDetailLine> = listOf(
    ExternalFavoriteDetailLine("当前阶段", externalFavoriteRunningPhaseLabel(work.phase)),
    ExternalFavoriteDetailLine(
        "同步策略",
        if (work.pagesUnbounded) "按订阅声明的分页继续 · 没有固定总页数"
        else "本批次上限 ${work.maxPages.coerceAtLeast(1)} 页 · 不是收藏总页数",
    ),
    ExternalFavoriteDetailLine("取消后", "保留已同步内容，下次继续"),
)

/** Only a placeholder total until the run reports its own derived budget; it is not a page limit. */
private const val PENDING_PAGES_PLACEHOLDER = 250

private fun externalFavoriteRunningPhaseLabel(phase: String): String = when (phase) {
    "backfill" -> "补全历史收藏"
    "import" -> "导入本地文章"
    "repair" -> "修复文章状态"
    "organize" -> "整理收藏内容"
    "complete" -> "收尾同步"
    else -> "读取外部收藏"
}

fun externalFavoriteIdleDetailLines(item: ExternalFavoriteSourceUi): List<ExternalFavoriteDetailLine> = when {
    item.source.usesXRssTransport() -> listOf(
        ExternalFavoriteDetailLine("同步方式", "私有 RSS"),
        ExternalFavoriteDetailLine("同步范围", "当前窗口 · 按订阅声明的分页继续"),
        ExternalFavoriteDetailLine("已保留", "${item.syncedItemCount.coerceAtLeast(0)} 条"),
    )
    item.source.provider == ExternalFavoriteProvider.X.id -> listOf(
        ExternalFavoriteDetailLine("同步方式", "待配置 RSS"),
        ExternalFavoriteDetailLine("上次结果", externalFavoriteSavedResult(item)),
        ExternalFavoriteDetailLine("已保留", "${item.syncedItemCount.coerceAtLeast(0)} 条"),
    )
    else -> listOf(
        ExternalFavoriteDetailLine("上次结果", externalFavoriteSavedResult(item)),
        ExternalFavoriteDetailLine("历史状态", externalFavoriteHistoryStatusText(item.source.config_json)),
        ExternalFavoriteDetailLine("一共同步", "${item.syncedItemCount.coerceAtLeast(0)} 条"),
    )
}

private fun externalFavoriteSavedResult(item: ExternalFavoriteSourceUi): String {
    val config = runCatching { Json.parseToJsonElement(item.source.config_json).jsonObject }.getOrNull()
    val added = config?.get("last_added_items")?.jsonPrimitive?.intOrNull
        ?: return externalFavoriteLastResultText(item.source.last_items_seen_count, item.source.last_pages_seen_count)
    val existing = config["last_existing_items"]?.jsonPrimitive?.intOrNull ?: 0
    return "新增 $added 条 · 已存在 $existing 条 · 读取 ${item.source.last_pages_seen_count} 页"
}

fun externalFavoriteSourceSubtitle(
    identity: String,
    lastSuccessAt: Long?,
    syncIntervalMinutes: Long,
    nowMillis: Long = kotlinx.datetime.Clock.System.now().toEpochMilliseconds(),
    provider: String = "",
): String {
    val effectiveInterval = if (provider == ExternalFavoriteProvider.X.id) {
        syncIntervalMinutes.coerceAtLeast(24L * 60L)
    } else {
        syncIntervalMinutes
    }
    val suffix = lastSuccessAt?.let { "上次成功：${externalFavoriteRelativeTimeText(it, nowMillis)}" }
        ?: "每 ${externalFavoriteReadableIntervalText(effectiveInterval)}自动同步"
    return listOf(identity, suffix)
        .filter { it.isNotBlank() }
        .joinToString(" · ")
}

fun externalFavoriteLastResultText(itemsSeen: Long, pagesSeen: Long): String =
    if (itemsSeen <= 0 && pagesSeen <= 0) {
        "尚未同步"
    } else {
        buildList {
            if (pagesSeen > 0) add("读取 ${pagesSeen} 页")
            if (itemsSeen > 0) add("看到 ${itemsSeen} 条")
        }.joinToString(" · ")
    }

fun externalFavoriteHistoryStatusText(configJson: String): String =
    if (configJson.contains(""""history_complete":true""")) "已完成" else "仍在逐步补全"

fun externalFavoriteSummaryMetrics(state: ExternalFavoritesSettingsState): List<ExternalFavoriteSummaryMetric> {
    if (state.sources.isEmpty()) {
        return listOf(
            ExternalFavoriteSummaryMetric("0", "已连接来源"),
            ExternalFavoriteSummaryMetric(state.syncedItemCount.coerceAtLeast(0).toString(), "外部同步总数"),
            ExternalFavoriteSummaryMetric("X / GH", "当前支持平台"),
        )
    }
    val syncIntervalMinutes = state.sources
        .map { item ->
            if (item.source.provider == ExternalFavoriteProvider.X.id) {
                item.source.sync_interval_minutes.coerceAtLeast(24L * 60L)
            } else {
                item.source.sync_interval_minutes
            }
        }
        .filter { it > 0L }
        .minOrNull() ?: 360L
    return listOf(
        ExternalFavoriteSummaryMetric(state.sources.size.toString(), "已连接来源"),
        ExternalFavoriteSummaryMetric(state.syncedItemCount.coerceAtLeast(0).toString(), "外部同步总数"),
        ExternalFavoriteSummaryMetric(externalFavoriteIntervalText(syncIntervalMinutes), "定期同步间隔"),
    )
}

fun externalFavoriteProviderBadge(provider: String): String = when (provider.lowercase()) {
    ExternalFavoriteProvider.X.id -> "X"
    ExternalFavoriteProvider.GITHUB.id -> "GH"
    else -> provider.take(1).uppercase().ifBlank { "?" }
}

fun externalFavoriteDeleteMenuLabel(): String = "删除"

fun externalFavoriteFullSyncMenuLabel(): String = "修复同步（重新扫描）"

fun externalFavoriteToggleSyncMenuLabel(enabled: Boolean): String =
    if (enabled) "停用同步" else "启用同步"

fun externalFavoriteSyncQueuedMessage(mode: FavoriteSyncMode): String? = when (mode) {
    FavoriteSyncMode.sync,
    FavoriteSyncMode.history,
    FavoriteSyncMode.full_rescan,
    FavoriteSyncMode.recent -> null
    FavoriteSyncMode.retry_failed -> "已开始重试失败项"
}

fun externalFavoriteReadOnlyStepLabel(): String = "只读"

fun externalFavoriteAccountIdentity(accountName: String, accountId: String): String =
    accountName.ifBlank { accountId }

fun externalFavoriteCanRunSyncAction(health: ExternalSourceHealth, enabled: Boolean): Boolean =
    enabled && health !in setOf(ExternalSourceHealth.paused, ExternalSourceHealth.needs_auth, ExternalSourceHealth.limited)

fun externalFavoritePendingDeleteSource(
    pendingDeleteSourceId: Long?,
    sources: List<ExternalFavoriteSourceUi>,
): ExternalFavoriteSourceUi? =
    pendingDeleteSourceId?.let { id -> sources.firstOrNull { it.id == id } }

fun externalFavoriteDeleteDialogTitle(): String = "删除外部收藏来源？"

fun externalFavoriteDeleteDialogText(): String =
    "这会删除该来源的授权信息和同步记录。已经导入的文章不会被删除。"

fun externalFavoriteDeleteConfirmLabel(): String = "删除来源"

fun externalFavoriteDeleteCancelLabel(): String = "取消"

fun externalFavoriteSyncAttemptText(
    lastAttemptAt: Long?,
    lastSuccessAt: Long?,
    nowMillis: Long = kotlinx.datetime.Clock.System.now().toEpochMilliseconds(),
): String = when {
    lastSuccessAt != null -> "上次成功：${externalFavoriteRelativeTimeText(lastSuccessAt, nowMillis)}"
    lastAttemptAt != null -> "上次尝试：${externalFavoriteRelativeTimeText(lastAttemptAt, nowMillis)}"
    else -> "尚未同步"
}

fun externalFavoriteSeenCountText(itemsSeen: Long, pagesSeen: Long): String? {
    val parts = buildList {
        if (itemsSeen > 0) add("上次看到 ${itemsSeen} 条收藏")
        if (pagesSeen > 1) add("读取 ${pagesSeen} 页")
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

fun externalFavoriteRateLimitText(
    resetAt: Long?,
    nowMillis: Long = kotlinx.datetime.Clock.System.now().toEpochMilliseconds(),
): String =
    resetAt?.takeIf { it > nowMillis }?.let {
        "平台限流中，预计 ${externalFavoriteFutureDurationText(it, nowMillis)}恢复"
    } ?: "平台限流中，稍后自动恢复"

fun externalFavoritePeriodicSyncSubtitle(health: ExternalSourceHealth): String = when (health) {
    ExternalSourceHealth.needs_auth -> "需要重新授权后才能定期同步"
    ExternalSourceHealth.limited -> "平台限流中，稍后自动恢复定期同步"
    ExternalSourceHealth.paused -> "已停用，不会定期同步"
    ExternalSourceHealth.failing -> "最近同步失败，可手动重试"
    ExternalSourceHealth.never_synced -> "尚未同步，启用后将定期导入"
    ExternalSourceHealth.healthy -> "已启用定期同步"
}

fun externalFavoriteHealthLabel(health: ExternalSourceHealth): String = when (health) {
    ExternalSourceHealth.needs_auth -> "需要授权"
    ExternalSourceHealth.limited -> "限流中"
    ExternalSourceHealth.paused -> "已暂停"
    ExternalSourceHealth.failing -> "异常"
    ExternalSourceHealth.never_synced -> "未同步"
    ExternalSourceHealth.healthy -> "正常"
}

fun externalFavoriteStatusAfterToggle(currentStatus: String, enabled: Boolean): String = when {
    !enabled -> ExternalSourceStatus.paused.name
    currentStatus == ExternalSourceStatus.paused.name -> ExternalSourceStatus.idle.name
    else -> currentStatus
}

private fun externalFavoriteRelativeTimeText(timestampMillis: Long, nowMillis: Long): String {
    val diffMinutes = ((nowMillis - timestampMillis).coerceAtLeast(0L) / 60_000L)
    if (diffMinutes < 1) return "刚刚"
    if (diffMinutes < 60) return "${diffMinutes} 分钟前"
    val instant = kotlinx.datetime.Instant.fromEpochMilliseconds(timestampMillis)
    val local = instant.toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
    return "${local.hour.toString().padStart(2, '0')}:${local.minute.toString().padStart(2, '0')}"
}

private fun externalFavoriteFutureDurationText(timestampMillis: Long, nowMillis: Long): String {
    val diffMinutes = ((timestampMillis - nowMillis).coerceAtLeast(0L) / 60_000L).coerceAtLeast(1L)
    if (diffMinutes <= 60) return "${diffMinutes} 分钟后"
    val hours = diffMinutes / 60L
    val minutes = diffMinutes % 60L
    return if (minutes == 0L) "${hours} 小时后" else "${hours} 小时 ${minutes} 分钟后"
}

private fun externalFavoriteIntervalText(minutes: Long): String {
    if (minutes < 60L) return "${minutes}m"
    val hours = minutes / 60L
    val restMinutes = minutes % 60L
    return if (restMinutes == 0L) "${hours}h" else "${hours}h ${restMinutes}m"
}

private fun externalFavoriteReadableIntervalText(minutes: Long): String {
    if (minutes < 60L) return "${minutes} 分钟"
    val hours = minutes / 60L
    val restMinutes = minutes % 60L
    return if (restMinutes == 0L) "${hours} 小时" else "${hours} 小时 ${restMinutes} 分钟"
}
