package com.dailysatori.ui.feature.settings.contentsources

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.XFavoritesRssCreateResult
import com.dailysatori.service.externalfavorites.XFavoritesRssErrorCode
import com.dailysatori.service.externalfavorites.XFavoritesRssPreviewNewResult
import com.dailysatori.service.externalfavorites.XFavoritesRssPreviewResult
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.externalfavorites.XFavoritesRssSwitchResult
import com.dailysatori.service.externalfavorites.usesXRssTransport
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
    val isTesting: Boolean = false,
    val isSwitching: Boolean = false,
    val previewSummary: XFavoritesRssPreviewSummary? = null,
    val errorMessage: String? = null,
    val pendingCompletion: XFavoritesRssCompletion? = null,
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

    override fun toString(): String =
        "XFavoritesRssSettingsState(sourceId=$sourceId, isCreateMode=$isCreateMode, displayName=$displayName, " +
            "isAlreadyRss=$isAlreadyRss, sourceMissing=$sourceMissing, urlInput=<redacted>, isTesting=$isTesting, " +
            "isSwitching=$isSwitching, previewSummary=$previewSummary, errorMessage=$errorMessage, " +
            "pendingCompletion=$pendingCompletion)"
}

class XFavoritesRssSettingsViewModel(
    private val sourceId: Long? = null,
    private val sourceRepo: ExternalFavoriteSourceRepository,
    private val rssService: XFavoritesRssSourceService,
    private val onSchedulePeriodicSync: (External_favorite_source) -> Unit = {},
    /** Real OAuth entry so an RSS-only source can authorize the official API instead of dead-ending. */
    private val xOAuthCoordinator: com.dailysatori.service.externalfavorites.XOAuthCoordinator? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : ViewModel() {
    private val _state = MutableStateFlow(XFavoritesRssSettingsState(sourceId = sourceId))
    val state: StateFlow<XFavoritesRssSettingsState> = _state.asStateFlow()

    /** One-time confirmation token stays strictly in memory; never persisted or logged. */
    private var activePreview: ActivePreview? = null
    /** Guards uncommitted read-only previews only; decoupled from confirmed single-flight commit. */
    private var previewEpoch: Long = 0L
    private var completionCounter: Long = 0L
    private var previewJob: Job? = null
    private var switchJob: Job? = null

    init {
        if (sourceId != null) {
            loadSource(sourceId)
        }
    }

    fun loadSource() {
        sourceId?.let(::loadSource)
    }

    private fun loadSource(targetId: Long) {
        viewModelScope.launch {
            val source = withContext(ioDispatcher) { sourceRepo.getById(targetId) }
            if (source == null) {
                invalidatePreviewLocked(cancelInFlight = true)
                _state.update {
                    it.copy(
                        sourceMissing = true,
                        errorMessage = "收藏来源不存在，请返回重试",
                        previewSummary = null,
                        isTesting = false,
                        isSwitching = false,
                    )
                }
                return@launch
            }
            _state.update {
                it.copy(
                    displayName = source.display_name.ifBlank { "X 收藏" },
                    isAlreadyRss = source.usesXRssTransport(),
                    hasApiCredential = com.dailysatori.service.externalfavorites.hasXOAuthAccessToken(source.auth_json),
                    isLocalRssAccount = source.account_id.startsWith("x-rss-local-"),
                    sourceMissing = false,
                )
            }
        }
    }

    fun updateUrl(value: String) {
        if (_state.value.isSwitching) return
        if (value == _state.value.urlInput) return
        invalidatePreviewLocked(cancelInFlight = true)
        _state.update {
            it.copy(
                urlInput = value,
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
        _state.update {
            it.copy(
                isTesting = true,
                previewSummary = null,
                errorMessage = null,
            )
        }
        previewJob = viewModelScope.launch {
            val targetId = sourceId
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
                            token = "",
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
        val expectedMode = if (sourceId == null) PreviewMode.CREATE else PreviewMode.SWITCH
        val preview = activePreview
        val normalizedUrl = current.urlInput.trim()
        if (preview == null || preview.mode != expectedMode ||
            preview.sourceId != sourceId || preview.normalizedUrl != normalizedUrl
        ) {
            invalidatePreviewLocked(cancelInFlight = false)
            _state.update {
                it.copy(
                    previewSummary = null,
                    errorMessage = if (sourceId == null) {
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
        val targetId = sourceId
        invalidatePreviewLocked(cancelInFlight = true)
        _state.update { it.copy(isSwitching = true, errorMessage = null) }

        switchJob = viewModelScope.launch {
            if (targetId == null) {
                executeCreate(normalizedUrl, tokenToUse)
            } else {
                executeSwitch(targetId, normalizedUrl, tokenToUse, wasAlreadyRss)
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
            is XFavoritesRssCreateResult.Created -> {
                val event = XFavoritesRssCompletion(
                    sourceId = result.sourceId,
                    message = "已保存 X 收藏私有 RSS",
                    eventId = ++completionCounter,
                )
                _state.update {
                    it.copy(
                        urlInput = "",
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = null,
                        pendingCompletion = event,
                    )
                }
            }
            is XFavoritesRssCreateResult.Existing -> {
                val event = XFavoritesRssCompletion(
                    sourceId = result.sourceId,
                    message = "该 X 收藏订阅已存在，未修改原来源",
                    eventId = ++completionCounter,
                )
                _state.update {
                    it.copy(
                        urlInput = "",
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = null,
                        pendingCompletion = event,
                    )
                }
            }
            is XFavoritesRssCreateResult.Failure -> {
                _state.update {
                    it.copy(
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = actionableErrorMessage(result.code, result.message),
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
        val target = sourceId ?: run {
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
        val targetId = sourceId ?: run {
            _state.update {
                it.copy(errorMessage = "这是新建订阅：创建后再从来源详情切换到 X 官方 API")
            }
            return
        }
        if (!current.isAlreadyRss || current.isSwitching || current.isTesting || current.pendingCompletion != null) return
        _state.update { it.copy(isSwitching = true, errorMessage = null) }
        viewModelScope.launch {
            val (result, refreshed) = try {
                withContext(ioDispatcher) {
                    val switchResult = rssService.switchToApi(targetId, confirmed = true)
                    val updated = if (switchResult is XFavoritesRssSwitchResult.Success) {
                        registerPeriodicSyncAfterSave(targetId)
                    } else {
                        null
                    }
                    switchResult to updated
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                XFavoritesRssSwitchResult.Failure(
                    XFavoritesRssErrorCode.network,
                    "切换失败，未改变当前接入",
                ) to null
            }
            when (result) {
                is XFavoritesRssSwitchResult.Success -> {
                    val event = XFavoritesRssCompletion(
                        sourceId = targetId,
                        message = "已切换为 X 官方 API",
                        eventId = ++completionCounter,
                    )
                    _state.update {
                        it.copy(
                            displayName = refreshed?.display_name?.ifBlank { it.displayName } ?: it.displayName,
                            isAlreadyRss = refreshed?.usesXRssTransport() ?: false,
                            isSwitching = false,
                            previewSummary = null,
                            errorMessage = null,
                            pendingCompletion = event,
                        )
                    }
                }
                is XFavoritesRssSwitchResult.Failure -> _state.update {
                    it.copy(
                        isSwitching = false,
                        errorMessage = actionableErrorMessage(result.code, result.message),
                    )
                }
            }
        }
    }

    private suspend fun executeSwitch(
        targetId: Long,
        normalizedUrl: String,
        tokenToUse: String,
        wasAlreadyRss: Boolean,
    ) {
        val (result, refreshed) = try {
            withContext(ioDispatcher) {
                val switchResult = rssService.switchToRss(
                    sourceId = targetId,
                    url = normalizedUrl,
                    token = "",
                    confirmed = true,
                    previewToken = tokenToUse,
                    limit = X_RSS_PREVIEW_LIMIT,
                )
                val updated = if (switchResult is XFavoritesRssSwitchResult.Success) {
                    registerPeriodicSyncAfterSave(targetId)
                } else {
                    null
                }
                switchResult to updated
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            XFavoritesRssSwitchResult.Failure(
                XFavoritesRssErrorCode.network,
                "切换失败，请重新测试后重试",
            ) to null
        }
        when (result) {
            is XFavoritesRssSwitchResult.Success -> {
                val event = XFavoritesRssCompletion(
                    sourceId = targetId,
                    message = if (wasAlreadyRss) "已更新 X 收藏私有 RSS" else "已切换为私有 RSS",
                    eventId = ++completionCounter,
                )
                _state.update {
                    it.copy(
                        displayName = refreshed?.display_name?.ifBlank { it.displayName } ?: it.displayName,
                        isAlreadyRss = refreshed?.usesXRssTransport() ?: true,
                        urlInput = "",
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = null,
                        pendingCompletion = event,
                    )
                }
            }
            is XFavoritesRssSwitchResult.Failure -> {
                _state.update {
                    it.copy(
                        isSwitching = false,
                        previewSummary = null,
                        errorMessage = actionableErrorMessage(result.code, result.message),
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
        _state.update {
            it.copy(
                urlInput = "",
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
                        errorMessage = actionableErrorMessage(result.code, result.message),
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
                        errorMessage = actionableErrorMessage(result.code, result.message),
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

internal fun actionableErrorMessage(code: XFavoritesRssErrorCode, fallback: String): String = when (code) {
    XFavoritesRssErrorCode.preview_expired -> "预览已过期，请重新测试订阅"
    XFavoritesRssErrorCode.stale_preview -> "来源设置已变化，请重新测试订阅"
    XFavoritesRssErrorCode.feed_changed -> "订阅内容已变化，请重新测试订阅"
    XFavoritesRssErrorCode.subscription_changed -> "订阅地址已变化，请重新测试订阅"
    XFavoritesRssErrorCode.unverified_entries -> "订阅包含无法确认身份的条目，请确认仅含 X 帖子后重测"
    XFavoritesRssErrorCode.duplicate_source -> "该 RSS 订阅已用于另一个 X 收藏来源"
    XFavoritesRssErrorCode.invalid_limit,
    XFavoritesRssErrorCode.sample_limit_changed,
    -> "预览样本窗口变化，请重新测试订阅"
    XFavoritesRssErrorCode.preview_required,
    XFavoritesRssErrorCode.preview_mismatch,
    XFavoritesRssErrorCode.confirmation_required,
    -> "请重新测试订阅后再确认"
    else -> fallback.ifBlank { "无法读取收藏订阅，请检查地址或权限后重试" }
}

private const val X_RSS_PREVIEW_LIMIT = 200
