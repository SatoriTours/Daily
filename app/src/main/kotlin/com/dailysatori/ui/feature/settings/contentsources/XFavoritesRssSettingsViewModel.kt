package com.dailysatori.ui.feature.settings.contentsources

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.core.worker.ExternalFavoriteManualSync
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.ExternalSourceStatus
import com.dailysatori.service.externalfavorites.XFavoritesRssCreateResult
import com.dailysatori.service.externalfavorites.XFavoritesRssErrorCode
import com.dailysatori.service.externalfavorites.XFavoritesRssPreviewNewResult
import com.dailysatori.service.externalfavorites.XFavoritesRssPreviewResult
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.XFavoritesRssSubscription
import com.dailysatori.service.externalfavorites.XFavoritesRssSwitchResult
import com.dailysatori.service.externalfavorites.effectiveFavoriteSyncStatus
import com.dailysatori.service.externalfavorites.usesXRssTransport
import com.dailysatori.service.externalfavorites.xFavoritesRssSubscription
import com.dailysatori.shared.db.External_favorite_source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock

data class XFavoritesRssPreviewSummary(
    val newItems: Int,
    val existingItems: Int,
    val feedEntries: Int,
    val scope: String,
    val expiresAt: Long,
    val existingSourceId: Long? = null,
)

data class XFavoritesRssCompletion(
    val sourceId: Long,
    val message: String,
    val eventId: Long,
)

data class XFavoritesRssSettingsState(
    val sourceId: Long? = null,
    val displayName: String = "X 收藏",
    val isAlreadyRss: Boolean = false,
    /** Whether a stored official X credential exists; without one the API mode needs authorization. */
    val hasApiCredential: Boolean = false,
    /** A local RSS placeholder can only be claimed after the user confirms it is the same account. */
    val isLocalRssAccount: Boolean = false,
    /** Request id of the authorization this page started, so only its own callback is acted on. */
    val pendingAuthRequestId: String? = null,
    val sourceMissing: Boolean = false,
    val urlInput: String = "",
    val isUrlDraft: Boolean = false,
    val isTesting: Boolean = false,
    val isSwitching: Boolean = false,
    val previewSummary: XFavoritesRssPreviewSummary? = null,
    val errorMessage: String? = null,
    val pendingCompletion: XFavoritesRssCompletion? = null,
    /** True once the stored source row has been read; until then nothing is claimed about it. */
    val isSourceLoaded: Boolean = false,
    /** The real manual-sync entry is only usable when the page was wired to the shared sync queue. */
    val syncSupported: Boolean = false,
    /** A disabled source is stopped at the button and again at the enqueue entry. */
    val isSourceEnabled: Boolean = true,
    val rssEntryNeedsCredentials: Boolean = false,
    /** The account's current queue state, read as one source-level snapshot. */
    val syncWork: XFavoritesSyncSnapshot? = null,
    val isSubmittingSync: Boolean = false,
    /** Task id the queue handed back for the tap in flight; unknown ids make cancelling a race. */
    val pendingSyncTaskId: Long? = null,
    /** A cancel was accepted, but the terminal state still comes from the queue row, never from this flag. */
    val cancelRequested: Boolean = false,
    /** A cancel request the queue rejected; it stays visible even while the run keeps going. */
    val cancelError: String? = null,
    val syncErrorMessage: String? = null,
    /** In-page note of the last save or switch, so a saved account stays here with its sync entry. */
    val statusMessage: String? = null,
) {
    val isCreateMode: Boolean
        get() = sourceId == null

    val isBackBlocked: Boolean
        get() = isSwitching || pendingCompletion != null

    val canConfirmSwitch: Boolean
        get() = previewSummary != null && !isTesting && !isSwitching && !sourceMissing && pendingCompletion == null

    val primaryActionEnabled: Boolean
        get() = !sourceMissing && !isTesting && !isSwitching && pendingCompletion == null &&
            (canConfirmSwitch || urlInput.trim().isNotEmpty())

    val isSyncActive: Boolean
        get() = isSubmittingSync || pendingSyncTaskId != null || syncWork?.status?.isActive == true

    /** Only a run the queue already reports as active can be cancelled; a submission cannot. */
    val canCancelSync: Boolean
        get() = syncWork?.status?.isActive == true && !cancelRequested && !isSubmittingSync

    /** A confirmed run of the shared sync queue; the draft address is never part of it. */
    val canSync: Boolean
        get() = sourceId != null && isSourceLoaded && syncSupported && isSourceEnabled && !sourceMissing &&
            !isSyncActive && !isTesting && !isSwitching && (isAlreadyRss || hasApiCredential)

    /** Why the saved source cannot sync right now; null when it can, or when there is nothing to say. */
    val syncBlockedReason: String?
        get() = when {
            sourceId == null || !isSourceLoaded || sourceMissing || isSyncActive -> null
            !isSourceEnabled -> X_SOURCE_DISABLED_SYNC_REASON
            isTesting || isSwitching -> "正在处理当前配置，完成后可同步"
            !syncSupported -> "当前环境无法启动同步"
            !isAlreadyRss && !hasApiCredential -> "需要先完成 X 授权才能同步"
            else -> null
        }

    override fun toString(): String =
        "XFavoritesRssSettingsState(sourceId=$sourceId, isCreateMode=$isCreateMode, displayName=$displayName, " +
            "isAlreadyRss=$isAlreadyRss, sourceMissing=$sourceMissing, urlInput=<redacted>, isTesting=$isTesting, " +
            "isSwitching=$isSwitching, previewSummary=$previewSummary, errorMessage=$errorMessage, " +
            "pendingCompletion=$pendingCompletion, isSourceLoaded=$isSourceLoaded, " +
            "syncSupported=$syncSupported, isSyncActive=$isSyncActive)"
}

class XFavoritesRssSettingsViewModel(
    sourceId: Long? = null,
    private val sourceRepo: ExternalFavoriteSourceRepository,
    private val rssService: XFavoritesRssSourceService,
    private val onSchedulePeriodicSync: (External_favorite_source) -> Unit = {},
    /** Real OAuth entry so an RSS-only source can authorize the official API instead of dead-ending. */
    private val xOAuthCoordinator: com.dailysatori.service.externalfavorites.XOAuthCoordinator? = null,
    /** Same manual-sync entry the external favorites manager uses; one queue, one task row. */
    private val manualSync: ExternalFavoriteManualSync? = null,
    /** Single, replaceable view of this account's queue rows; the page never observes tasks twice. */
    private val syncStatuses: XFavoritesSyncStatuses? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : ViewModel() {
    private val _state = MutableStateFlow(
        XFavoritesRssSettingsState(sourceId = sourceId, syncSupported = manualSync != null),
    )
    /** The saved account this page shows; moves from null to the created id once a new source is saved. */
    private var activeSourceId: Long? = sourceId
    val state: StateFlow<XFavoritesRssSettingsState> = _state.asStateFlow()
    private var sourceLoadEpoch = 0L
    private var savedSubscription: XFavoritesRssSubscription? = null
    private var urlEdited = false

    /** One-time confirmation token stays strictly in memory; never persisted or logged. */
    private var activePreview: ActivePreview? = null
    /** Guards uncommitted read-only previews only; decoupled from confirmed single-flight commit. */
    private var previewEpoch: Long = 0L
    private var previewJob: Job? = null
    private var switchJob: Job? = null
    private var syncJob: Job? = null
    private var cancelJob: Job? = null
    /** One observation per shown account, replaced only when the page starts showing another one. */
    private var syncObservation: Pair<Long, Job>? = null

    init {
        activeSourceId?.let { id ->
            loadSource(id)
            observeSyncWork(id)
        }
    }

    fun loadSource() {
        activeSourceId?.let(::loadSource)
    }

    private fun loadSource(targetId: Long) {
        viewModelScope.launch { loadSourceInfo(targetId) }
    }

    private suspend fun loadSourceInfo(targetId: Long) {
        val epoch = ++sourceLoadEpoch
        val source = withContext(ioDispatcher) { sourceRepo.getById(targetId) }
            ?.takeIf { it.provider == ExternalFavoriteProvider.X.id }
        if (targetId != activeSourceId || epoch != sourceLoadEpoch) return
        if (source == null) {
            savedSubscription = null
            invalidatePreviewLocked(cancelInFlight = true)
            _state.update {
                it.copy(
                    sourceMissing = true,
                    isSourceLoaded = false,
                    rssEntryNeedsCredentials = false,
                    urlInput = "",
                    isUrlDraft = false,
                    errorMessage = "收藏来源不存在，请返回重试",
                    previewSummary = null,
                    isTesting = false,
                    isSwitching = false,
                )
            }
            return
        }
        savedSubscription = xFavoritesRssSubscription(source.auth_json)
        val isRss = source.usesXRssTransport()
        val syncStatus = source.effectiveFavoriteSyncStatus()
        val enabled = source.enabled == 1L && syncStatus != ExternalSourceStatus.paused.name
        _state.update {
            it.copy(
                sourceId = source.id,
                displayName = source.display_name.ifBlank { "X 收藏" },
                isAlreadyRss = isRss,
                hasApiCredential = com.dailysatori.service.externalfavorites.hasXOAuthAccessToken(source.auth_json),
                isLocalRssAccount = source.account_id.startsWith("x-rss-local-"),
                isSourceEnabled = enabled,
                rssEntryNeedsCredentials = isRss && enabled && syncStatus == ExternalSourceStatus.auth_required.name,
                urlInput = if (urlEdited) it.urlInput else savedSubscription?.url.orEmpty(),
                isUrlDraft = urlEdited && isDraftUrl(it.urlInput),
                sourceMissing = false,
                isSourceLoaded = true,
            )
        }
    }

    fun updateUrl(value: String) {
        if (_state.value.isSwitching) return
        if (value == _state.value.urlInput) return
        urlEdited = true
        invalidatePreviewLocked(cancelInFlight = true)
        _state.update {
            it.copy(
                urlInput = value,
                isUrlDraft = isDraftUrl(value),
                isTesting = false,
                previewSummary = null,
                errorMessage = null,
            )
        }
    }

    fun runPrimaryAction() {
        val current = _state.value
        if (current.isTesting || current.isSwitching || current.sourceMissing || current.pendingCompletion != null) return
        if (current.canConfirmSwitch) {
            confirmSwitch()
        } else {
            testPreview()
        }
    }

    fun testPreview() {
        val current = _state.value
        if (current.isTesting || current.isSwitching || current.sourceMissing || current.pendingCompletion != null) return
        val normalizedUrl = current.urlInput.trim()
        if (normalizedUrl.isBlank()) {
            _state.update { it.copy(errorMessage = "请填写有效的 X 收藏 RSS 地址", previewSummary = null) }
            return
        }
        invalidatePreviewLocked(cancelInFlight = true)
        val epoch = previewEpoch
        val subscriptionToken = savedTokenFor(normalizedUrl)
        _state.update {
            it.copy(
                isTesting = true,
                previewSummary = null,
                errorMessage = null,
            )
        }
        previewJob = viewModelScope.launch {
            val targetId = activeSourceId
            if (targetId == null) {
                val result = try {
                    withContext(ioDispatcher) {
                        rssService.previewNew(
                            url = normalizedUrl,
                            token = "",
                            limit = X_RSS_PREVIEW_LIMIT,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    XFavoritesRssPreviewNewResult.Failure(
                        XFavoritesRssErrorCode.network,
                        "无法读取订阅，请检查地址与网络后重试",
                    )
                }
                if (epoch != previewEpoch || _state.value.urlInput.trim() != normalizedUrl) {
                    return@launch
                }
                handlePreviewNewResult(normalizedUrl, result)
            } else {
                val result = try {
                    withContext(ioDispatcher) {
                        rssService.preview(
                            sourceId = targetId,
                            url = normalizedUrl,
                            token = subscriptionToken,
                            limit = X_RSS_PREVIEW_LIMIT,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    XFavoritesRssPreviewResult.Failure(
                        XFavoritesRssErrorCode.network,
                        "无法读取订阅，请检查地址与网络后重试",
                    )
                }
                if (epoch != previewEpoch || _state.value.urlInput.trim() != normalizedUrl) {
                    return@launch
                }
                handlePreviewSwitchResult(targetId, normalizedUrl, result)
            }
        }
    }

    fun confirmSwitch() {
        val current = _state.value
        if (current.isTesting || current.isSwitching || switchJob?.isActive == true ||
            current.sourceMissing || current.pendingCompletion != null
        ) {
            return
        }
        val expectedMode = if (activeSourceId == null) PreviewMode.CREATE else PreviewMode.SWITCH
        val preview = activePreview
        val normalizedUrl = current.urlInput.trim()
        if (preview == null || preview.mode != expectedMode ||
            preview.sourceId != activeSourceId || preview.normalizedUrl != normalizedUrl
        ) {
            invalidatePreviewLocked(cancelInFlight = false)
            _state.update {
                it.copy(
                    previewSummary = null,
                    errorMessage = if (activeSourceId == null) {
                        "请先测试当前订阅地址，再确认保存"
                    } else {
                        "请先测试当前订阅地址，再确认切换"
                    },
                )
            }
            return
        }
        if (nowMs() >= preview.expiresAt) {
            invalidatePreviewLocked(cancelInFlight = false)
            _state.update {
                it.copy(
                    previewSummary = null,
                    errorMessage = "预览已过期，请重新测试订阅",
                )
            }
            return
        }
        // Consume one-time in-memory token before dispatching so duplicate taps cannot resubmit.
        val tokenToUse = preview.confirmationToken
        val wasAlreadyRss = current.isAlreadyRss
        val targetId = activeSourceId
        val subscriptionToken = savedTokenFor(normalizedUrl)
        invalidatePreviewLocked(cancelInFlight = true)
        _state.update { it.copy(isSwitching = true, errorMessage = null) }

        switchJob = viewModelScope.launch {
            if (targetId == null) {
                executeCreate(normalizedUrl, tokenToUse)
            } else {
                executeSwitch(targetId, normalizedUrl, subscriptionToken, tokenToUse, wasAlreadyRss)
            }
        }
    }

    private suspend fun executeCreate(normalizedUrl: String, tokenToUse: String) {
        val result = try {
            withContext(ioDispatcher) {
                val createdResult = rssService.createFromPreview(
                    previewToken = tokenToUse,
                    url = normalizedUrl,
                    token = "",
                    confirmed = true,
                    displayName = "X 收藏",
                    limit = X_RSS_PREVIEW_LIMIT,
                )
                if (createdResult is XFavoritesRssCreateResult.Created) {
                    registerPeriodicSyncAfterSave(createdResult.sourceId)
                }
                createdResult
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            XFavoritesRssCreateResult.Failure(
                XFavoritesRssErrorCode.network,
                "保存失败，请重新测试后重试",
            )
        }
        when (result) {
            // Saving is the start of using this account, not the end of the page: stay on the saved
            // source so its sync entry is right here instead of hiding behind another menu.
            is XFavoritesRssCreateResult.Created -> adoptSavedSource(
                targetId = result.sourceId,
                message = "已保存 X 收藏私有 RSS，可直接同步收藏",
            )
            is XFavoritesRssCreateResult.Existing -> adoptSavedSource(
                targetId = result.sourceId,
                message = "该 X 收藏订阅已存在，未修改原来源，可直接同步收藏",
            )
            is XFavoritesRssCreateResult.Failure -> {
                _state.update {
                    it.copy(
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = actionableErrorMessage(result.code),
                    )
                }
            }
        }
    }

    /**
     * Switches an RSS-backed X source back to the official Bookmarks API. The stored OAuth credential is
     * required; a failure keeps the RSS transport and reports the reason without changing anything.
     */
    /**
     * Starts the authorization this page actually needs. A bound account only re-authorizes (its RSS
     * transport stays); a local RSS placeholder is claimed and switched only when the user confirmed
     * that it is the same favorites account.
     */
    fun startApiAuthorization(claimLocalAccount: Boolean = false): com.dailysatori.service.externalfavorites.XOAuthStart? {
        val coordinator = xOAuthCoordinator ?: run {
            _state.update { it.copy(errorMessage = "当前环境无法发起 X 授权") }
            return null
        }
        val current = _state.value
        val target = activeSourceId ?: run {
            _state.update { it.copy(errorMessage = "来源不存在") }
            return null
        }
        val intent = if (current.hasApiCredential) {
            com.dailysatori.service.externalfavorites.ExternalAuthIntent.reauthorize
        } else {
            com.dailysatori.service.externalfavorites.ExternalAuthIntent.switchTransport
        }
        return runCatching {
            coordinator.startAuthorization(
                sourceId = target,
                intent = intent,
                transport = com.dailysatori.service.contentsource.ContentTransportMode.API,
                claimLocalAccount = claimLocalAccount,
            )
        }.onSuccess { start ->
            _state.update { it.copy(pendingAuthRequestId = start.requestId, errorMessage = null) }
        }.onFailure {
            _state.update { state -> state.copy(errorMessage = "请先配置 X OAuth Client ID") }
        }.getOrNull()
    }

    /** Applies the completion of the authorization this page started; anything else is ignored. */
    fun onAuthCompleted(requestId: String): Boolean {
        if (_state.value.pendingAuthRequestId != requestId) return false
        _state.update { it.copy(pendingAuthRequestId = null) }
        loadSource()
        return true
    }

    fun switchToApi() {
        val current = _state.value
        // Creating an RSS account has no source to switch; say so instead of an ID-less edit attempt.
        val targetId = activeSourceId ?: run {
            _state.update {
                it.copy(errorMessage = "这是新建订阅：创建后再从来源详情切换到 X 官方 API")
            }
            return
        }
        if (!current.isAlreadyRss || current.isSwitching || current.isTesting || current.pendingCompletion != null) return
        _state.update { it.copy(isSwitching = true, errorMessage = null) }
        viewModelScope.launch {
            val result = try {
                withContext(ioDispatcher) {
                    val switchResult = rssService.switchToApi(targetId, confirmed = true)
                    if (switchResult is XFavoritesRssSwitchResult.Success) {
                        registerPeriodicSyncAfterSave(targetId)
                    }
                    switchResult
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.network,
                    "切换失败，未改变当前接入",
                )
            }
            when (result) {
                // Switching transport is a configuration change of this account, so it refreshes here.
                is XFavoritesRssSwitchResult.Success -> adoptSavedSource(
                    targetId = targetId,
                    message = "已切换为 X 官方 API，可直接同步收藏",
                )
                is XFavoritesRssSwitchResult.Failure -> _state.update {
                    it.copy(
                        isSwitching = false,
                        errorMessage = actionableErrorMessage(result.code),
                    )
                }
            }
        }
    }

    private suspend fun executeSwitch(
        targetId: Long,
        normalizedUrl: String,
        subscriptionToken: String,
        tokenToUse: String,
        wasAlreadyRss: Boolean,
    ) {
        val result = try {
            withContext(ioDispatcher) {
                val switchResult = rssService.switchToRss(
                    sourceId = targetId,
                    url = normalizedUrl,
                    token = subscriptionToken,
                    confirmed = true,
                    previewToken = tokenToUse,
                    limit = X_RSS_PREVIEW_LIMIT,
                )
                if (switchResult is XFavoritesRssSwitchResult.Success) {
                    registerPeriodicSyncAfterSave(targetId)
                }
                switchResult
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            XFavoritesRssSwitchResult.Failure(
                XFavoritesRssErrorCode.network,
                "切换失败，请重新测试后重试",
            )
        }
        when (result) {
            // Replacing the address keeps the user on the account page: the new address is live there,
            // and its sync entry is one tap away instead of behind another screen.
            is XFavoritesRssSwitchResult.Success -> adoptSavedSource(
                targetId = targetId,
                message = if (wasAlreadyRss) {
                    "已更新 X 收藏私有 RSS，可直接同步收藏"
                } else {
                    "已切换为私有 RSS，可直接同步收藏"
                },
            )
            is XFavoritesRssSwitchResult.Failure -> {
                _state.update {
                    it.copy(
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = actionableErrorMessage(result.code),
                    )
                }
            }
        }
    }

    // Once the source is saved, finish the short local registration even if the page is disposed.
    // Startup reconciles enabled sources if WorkManager registration fails.
    private suspend fun registerPeriodicSyncAfterSave(sourceId: Long): External_favorite_source? =
        withContext(NonCancellable) {
            val source = runCatching { sourceRepo.getById(sourceId) }.getOrNull()
            source?.let { runCatching { onSchedulePeriodicSync(it) } }
            source
        }

    /**
     * Turns a just-saved row into the account this page shows. Saving is the start of using the account:
     * the stored transport, the sync entry and the form all describe the saved row afterwards, and no
     * completion event is emitted, so the page no longer leaves before the user can sync.
     */
    private suspend fun adoptSavedSource(targetId: Long, message: String) {
        activeSourceId = targetId
        urlEdited = false
        loadSourceInfo(targetId)
        _state.update {
            it.copy(
                sourceId = targetId,
                isSwitching = false,
                previewSummary = null,
                errorMessage = null,
                pendingCompletion = null,
                statusMessage = message,
            )
        }
        observeSyncWork(targetId)
    }

    private fun savedTokenFor(url: String): String =
        savedSubscription?.takeIf { it.url == url }?.token.orEmpty()

    private fun isDraftUrl(url: String): Boolean =
        url.isNotBlank() && url.trim() != savedSubscription?.url

    /**
     * Runs the real manual sync of the saved source through the shared queue. The address typed in the
     * form is never part of it, so an unconfirmed draft cannot be synced; repeated taps reuse the single
     * in-flight run instead of stacking another one.
     */
    fun syncNow() {
        val current = _state.value
        val targetId = current.sourceId ?: return
        val sync = manualSync ?: return
        // A run of this account is already in flight; the button and the queue both refuse a second one,
        // so there is nothing to report here and no note left behind to hide the running state.
        if (current.isSyncActive) return
        // A disabled source is stopped here as well as at the button, so no path can enqueue it.
        if (!current.isSourceEnabled) {
            _state.update { it.copy(syncErrorMessage = X_SOURCE_DISABLED_SYNC_REASON) }
            return
        }
        if (!current.canSync) {
            current.syncBlockedReason?.let { reason -> _state.update { it.copy(syncErrorMessage = reason) } }
            return
        }
        if (syncJob?.isActive == true) return
        _state.update {
            it.copy(
                isSubmittingSync = true,
                pendingSyncTaskId = null,
                cancelRequested = false,
                cancelError = null,
                syncErrorMessage = null,
                statusMessage = null,
                // The previous result says nothing about the run being started now.
                syncWork = it.syncWork?.takeIf { work -> work.status.isActive },
            )
        }
        syncJob = viewModelScope.launch {
            val taskId = try {
                withContext(ioDispatcher) { sync.enqueue(targetId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (taskId == null) {
                _state.update {
                    it.copy(isSubmittingSync = false, syncErrorMessage = "同步任务创建失败，请稍后重试")
                }
                return@launch
            }
            _state.update { state ->
                if (state.sourceId != targetId) {
                    state
                } else {
                    val seen = state.syncWork
                    state.copy(
                        isSubmittingSync = false,
                        // A queued row that already exists for this id is tracked; nothing else is pending.
                        pendingSyncTaskId = taskId.takeUnless {
                            seen?.taskId == taskId || seen?.status?.isActive == true
                        },
                    )
                }
            }
        }
    }

    /**
     * Asks the queue to cancel the account's run. The queue row stays the only source of truth: a throwing
     * or ineffective cancel is reported as such and never shown as a successful cancellation.
     */
    fun cancelSync() {
        val current = _state.value
        val targetId = current.sourceId ?: return
        val sync = manualSync ?: return
        if (!current.canCancelSync) {
            when {
                // Cancelling now would race a submission that has no stable task id yet.
                current.isSubmittingSync -> _state.update {
                    it.copy(syncErrorMessage = "同步任务正在提交，请稍后再取消")
                }
                current.syncWork?.status?.isActive == true -> _state.update {
                    it.copy(syncErrorMessage = "正在取消，请等待当前同步结束")
                }
            }
            return
        }
        if (cancelJob?.isActive == true) return
        _state.update {
            it.copy(cancelRequested = true, cancelError = null, statusMessage = null)
        }
        cancelJob = viewModelScope.launch {
            val failure = try {
                withContext(ioDispatcher) { sync.cancel(targetId) }
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                "取消请求失败，同步可能仍在继续"
            }
            _state.update { state ->
                when {
                    state.sourceId != targetId -> state
                    failure != null -> state.copy(cancelRequested = false, cancelError = failure)
                    else -> state
                }
            }
        }
    }

    /**
     * One observation per shown account. The queue read already covers the account's whole key set, so the
     * page consumes whatever the present snapshot is instead of merging separately observed history.
     */
    private fun observeSyncWork(sourceId: Long) {
        val statuses = syncStatuses ?: return
        if (syncObservation?.first == sourceId) return
        syncObservation?.second?.cancel()
        val job = viewModelScope.launch {
            statuses.observe(sourceId).collect(::applySyncSnapshot)
        }
        syncObservation = sourceId to job
    }

    private fun applySyncSnapshot(incoming: XFavoritesSyncSnapshot?) {
        if (incoming == null) return
        _state.update { state ->
            state.copy(
                syncWork = incoming,
                // The queue now reports the run, so earlier page-level refusals are outdated.
                syncErrorMessage = null,
                isSubmittingSync = false,
                pendingSyncTaskId = when {
                    state.pendingSyncTaskId == null -> null
                    state.pendingSyncTaskId == incoming.taskId || incoming.status.isActive -> null
                    else -> state.pendingSyncTaskId
                },
                // Only the queue's own state ends a cancel request, and a cancelled/finished run clears
                // whatever the previous run left behind.
                cancelRequested = state.cancelRequested && incoming.status.isActive,
                cancelError = state.cancelError.takeIf { incoming.status.isActive },
            )
        }
    }

    fun refreshExpiration() {
        val preview = activePreview ?: return
        if (nowMs() >= preview.expiresAt) {
            invalidatePreviewLocked(cancelInFlight = false)
            _state.update {
                it.copy(
                    previewSummary = null,
                    errorMessage = "预览已过期，请重新测试订阅",
                )
            }
        }
    }

    /** Clears uncommitted draft URL and in-memory preview without disturbing an in-flight confirmed commit. */
    fun clearSession() {
        invalidatePreviewLocked(cancelInFlight = true)
        urlEdited = false
        _state.update {
            it.copy(
                urlInput = savedSubscription?.url.orEmpty(),
                isUrlDraft = false,
                isTesting = false,
                previewSummary = null,
                errorMessage = null,
            )
        }
    }

    fun consumeCompletion(completion: XFavoritesRssCompletion) {
        _state.update { current ->
            if (current.pendingCompletion == completion) current.copy(pendingCompletion = null) else current
        }
    }

    override fun onCleared() {
        invalidatePreviewLocked(cancelInFlight = true)
        super.onCleared()
    }

    private fun handlePreviewNewResult(
        normalizedUrl: String,
        result: XFavoritesRssPreviewNewResult,
    ) {
        when (result) {
            is XFavoritesRssPreviewNewResult.Failure -> {
                _state.update {
                    it.copy(
                        isTesting = false,
                        previewSummary = null,
                        errorMessage = actionableErrorMessage(result.code),
                    )
                }
            }
            is XFavoritesRssPreviewNewResult.Success -> {
                if (result.unverifiedEntries > 0) {
                    _state.update {
                        it.copy(
                            isTesting = false,
                            previewSummary = null,
                            errorMessage = "订阅包含 ${result.unverifiedEntries} 条无法确认身份的条目，请更换为仅含 X 帖子的收藏订阅后重测",
                        )
                    }
                    return
                }
                if (nowMs() >= result.confirmationExpiresAt) {
                    _state.update {
                        it.copy(
                            isTesting = false,
                            previewSummary = null,
                            errorMessage = "预览已过期，请重新测试订阅",
                        )
                    }
                    return
                }
                activePreview = ActivePreview(
                    mode = PreviewMode.CREATE,
                    sourceId = null,
                    normalizedUrl = normalizedUrl,
                    confirmationToken = result.confirmationToken,
                    expiresAt = result.confirmationExpiresAt,
                )
                _state.update {
                    it.copy(
                        isTesting = false,
                        previewSummary = XFavoritesRssPreviewSummary(
                            newItems = result.newItems,
                            existingItems = result.existingItems,
                            feedEntries = result.feedEntries,
                            scope = result.scope,
                            expiresAt = result.confirmationExpiresAt,
                            existingSourceId = result.existingSourceId,
                        ),
                        errorMessage = null,
                    )
                }
            }
        }
    }

    private fun handlePreviewSwitchResult(
        targetId: Long,
        normalizedUrl: String,
        result: XFavoritesRssPreviewResult,
    ) {
        when (result) {
            is XFavoritesRssPreviewResult.Failure -> {
                _state.update {
                    it.copy(
                        isTesting = false,
                        previewSummary = null,
                        errorMessage = actionableErrorMessage(result.code),
                    )
                }
            }
            is XFavoritesRssPreviewResult.Success -> {
                if (result.unverifiedEntries > 0) {
                    _state.update {
                        it.copy(
                            isTesting = false,
                            previewSummary = null,
                            errorMessage = "订阅包含 ${result.unverifiedEntries} 条无法确认身份的条目，请更换为仅含 X 帖子的收藏订阅后重测",
                        )
                    }
                    return
                }
                if (nowMs() >= result.confirmationExpiresAt) {
                    _state.update {
                        it.copy(
                            isTesting = false,
                            previewSummary = null,
                            errorMessage = "预览已过期，请重新测试订阅",
                        )
                    }
                    return
                }
                activePreview = ActivePreview(
                    mode = PreviewMode.SWITCH,
                    sourceId = targetId,
                    normalizedUrl = normalizedUrl,
                    confirmationToken = result.confirmationToken,
                    expiresAt = result.confirmationExpiresAt,
                )
                _state.update {
                    it.copy(
                        isTesting = false,
                        previewSummary = XFavoritesRssPreviewSummary(
                            newItems = result.newItems,
                            existingItems = result.existingItems,
                            feedEntries = result.feedEntries,
                            scope = result.scope,
                            expiresAt = result.confirmationExpiresAt,
                        ),
                        errorMessage = null,
                    )
                }
            }
        }
    }

    private fun invalidatePreviewLocked(cancelInFlight: Boolean) {
        previewEpoch += 1
        activePreview = null
        if (cancelInFlight) {
            previewJob?.cancel()
            previewJob = null
        }
    }

    private enum class PreviewMode { CREATE, SWITCH }

    private data class ActivePreview(
        val mode: PreviewMode,
        val sourceId: Long?,
        val normalizedUrl: String,
        val confirmationToken: String,
        val expiresAt: Long,
    )
}

/**
 * One honest line about where the saved source's sync stands. It reports the real task row, so progress,
 * the last result and a failure are all visible on this page and never repeat the subscription address.
 */
internal fun xFavoritesSyncStatusText(
    state: XFavoritesRssSettingsState,
    translate: ((String) -> String)? = null,
): String {
    val work = state.syncWork
    val running = work?.status?.isActive == true
    return when {
        state.isSubmittingSync -> "正在提交同步任务…"
        state.cancelRequested && running -> "正在取消… · ${xFavoritesSyncProgressTitle(work!!)}"
        state.cancelError != null && running -> "${state.cancelError} · ${xFavoritesSyncProgressTitle(work!!)}"
        running -> listOfNotNull(
            xFavoritesSyncProgressTitle(work!!),
            xFavoritesSyncPageText(work),
        ).joinToString(" · ")
        // The queue answered with a task id, but its row has not reached the page yet.
        state.pendingSyncTaskId != null -> "正在读取同步任务…"
        state.cancelError != null -> state.cancelError
        state.syncErrorMessage != null -> state.syncErrorMessage
        // A fresh save or switch note is what the user just caused; a standing blocker comes after it.
        state.statusMessage != null -> state.statusMessage!!
        state.isSourceLoaded && !state.isSourceEnabled -> X_SOURCE_DISABLED_SYNC_REASON
        work != null -> xFavoritesSyncResultText(work, state, translate)
            ?: state.syncBlockedReason
            ?: "同步会读取已保存的收藏来源，更新的收藏进入本地文章库"
        state.rssEntryNeedsCredentials -> xFavoritesSyncFailureText("rss_auth_failed", isRss = true, translate = translate)
        state.syncBlockedReason != null -> state.syncBlockedReason!!
        else -> "同步会读取已保存的收藏来源，更新的收藏进入本地文章库"
    }
}

/**
 * Every failure the service can report becomes an actionable Chinese sentence. The service message is
 * deliberately not used: it may quote the subscription address or server text, which must not reach the UI.
 */
internal fun actionableErrorMessage(code: XFavoritesRssErrorCode): String = when (code) {
    XFavoritesRssErrorCode.source_not_found -> "收藏来源不存在，请返回重新进入"
    XFavoritesRssErrorCode.source_not_x -> "该来源不是 X 收藏来源，无法配置订阅地址"
    XFavoritesRssErrorCode.invalid_url -> "请填写有效的 HTTPS 订阅地址"
    XFavoritesRssErrorCode.insecure_url -> "订阅地址必须使用 HTTPS"
    XFavoritesRssErrorCode.auth_failed -> "订阅需要有效凭据，请检查地址或访问令牌后重试"
    XFavoritesRssErrorCode.credential_missing -> "缺少订阅凭据，请重新填写地址或令牌"
    XFavoritesRssErrorCode.rate_limited -> "请求过于频繁，请稍后重试"
    XFavoritesRssErrorCode.not_found -> "订阅地址不存在，请检查地址后重试"
    XFavoritesRssErrorCode.not_feed,
    XFavoritesRssErrorCode.not_rss,
    -> "该地址不是可读取的订阅，请确认是 X 收藏的 RSS"
    XFavoritesRssErrorCode.no_x_posts -> "订阅里没有可识别的 X 帖子，请确认地址"
    XFavoritesRssErrorCode.too_large -> "订阅内容过大，请换用较小的收藏订阅"
    XFavoritesRssErrorCode.timeout -> "读取订阅超时，请稍后重试"
    XFavoritesRssErrorCode.server_error -> "订阅服务暂时不可用，请稍后重试"
    XFavoritesRssErrorCode.network -> "网络不可用，请检查网络后重试"
    XFavoritesRssErrorCode.redirect_refused -> "订阅地址发生了跳转，请直接填写最终地址"
    XFavoritesRssErrorCode.unverified_entries -> "订阅包含无法确认身份的条目，请确认仅含 X 帖子后重测"
    XFavoritesRssErrorCode.feed_changed -> "订阅内容已变化，请重新测试订阅"
    XFavoritesRssErrorCode.subscription_changed -> "订阅地址已变化，请重新测试订阅"
    XFavoritesRssErrorCode.duplicate_source -> "该 RSS 订阅已用于另一个 X 收藏来源"
    XFavoritesRssErrorCode.account_mismatch -> "该账号与当前来源不一致，未做任何修改"
    XFavoritesRssErrorCode.invalid_limit,
    XFavoritesRssErrorCode.sample_limit_changed,
    -> "预览样本窗口变化，请重新测试订阅"
    XFavoritesRssErrorCode.preview_required,
    XFavoritesRssErrorCode.preview_mismatch,
    XFavoritesRssErrorCode.confirmation_required,
    -> "请重新测试订阅后再确认"
    XFavoritesRssErrorCode.preview_expired,
    XFavoritesRssErrorCode.stale_preview,
    -> "预览已过期，请重新测试订阅"
}

internal const val X_SOURCE_DISABLED_SYNC_REASON = "该来源已停用，先在来源管理中启用再同步"

private const val X_RSS_PREVIEW_LIMIT = 200
