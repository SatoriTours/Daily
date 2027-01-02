package com.dailysatori.ui.feature.settings.speech

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.service.diary.SpeechConfig
import com.dailysatori.service.diary.SpeechSettingsService
import com.dailysatori.service.diary.SpeechTranscriptionApi
import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TinyAsrCatalog
import com.dailysatori.service.diary.TinyAsrModelState
import com.dailysatori.service.diary.TinyAsrRuntime
import com.dailysatori.service.diary.TranscriptionErrorCode
import com.dailysatori.service.diary.speechModelOptions
import com.dailysatori.service.diary.speechSettingsProviders
import com.dailysatori.service.i18n.I18nService
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException

data class SpeechSettingsState(
    val config: SpeechConfig = speechSettingsProviders.first().newConfig(),
    val loaded: Boolean = false,
    val saving: Boolean = false,
    val testing: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
    val savedConfig: SpeechConfig? = null,
    val localModelState: TinyAsrModelState = TinyAsrModelState.NotDownloaded,
    val localModelChecking: Boolean = false,
    val localDownloading: Boolean = false,
    val localDownloadProgress: Float? = null,
    val localAiSharing: Boolean = false,
    val localAiSharingBusy: Boolean = false,
    val localSupported: Boolean = true,
    val refreshedModels: List<String> = emptyList(),
    val refreshingModels: Boolean = false,
    val refreshMessage: String? = null,
    val refreshError: Boolean = false,
) {
    val editable: Boolean get() = loaded && !saving && !testing && !localDownloading && !localAiSharingBusy
    val hasChanges: Boolean get() = loaded && config != (savedConfig ?: speechSettingsProviders.first().newConfig())
    val canSave: Boolean get() = editable && hasChanges && config.validationError() == null &&
        (!localSelected || localSupported)
    val canTest: Boolean get() = editable && config.validationError() == null &&
        (!localSelected || localSupported)
    val localSelected: Boolean get() = config.provider == TinyAsrCatalog.PROVIDER_ID
    val modelOptions: List<String>
        get() = speechSettingsProviders.firstOrNull { it.id == config.provider }
            ?.let { provider -> speechModelOptions(provider, refreshedModels, listOfNotNull(config.model, savedConfig?.model)) }
            ?: emptyList()
}

private data class SpeechInitialState(
    val config: SpeechConfig?,
    val hadSetting: Boolean,
    val sharing: Boolean,
    val cloudConfig: SpeechConfig?,
    val supported: Boolean,
)

class SpeechSettingsViewModel(
    private val service: SpeechSettingsService,
    private val api: SpeechTranscriptionApi,
    private val i18n: I18nService,
    private val tinyAsr: TinyAsrRuntime,
) : ViewModel() {
    private val _state = MutableStateFlow(SpeechSettingsState())
    val state = _state.asStateFlow()
    private val drafts = mutableMapOf<String, SpeechConfig>()
    private val presets = mutableMapOf<String, String>()
    private var modelStatusJob: Job? = null
    private var savedCloudConfig: SpeechConfig? = null
    private var refreshJob: Job? = null
    private var refreshGeneration = 0L

    init {
        viewModelScope.launch {
            try {
                val initial = withContext(Dispatchers.IO) {
                    SpeechInitialState(
                        config = service.load(),
                        hadSetting = service.hasSavedConfig(),
                        sharing = service.isLocalAiSharingEnabled(),
                        cloudConfig = service.loadCloudConfig(),
                        supported = tinyAsr.isSupported(),
                    )
                }
                savedCloudConfig = initial.cloudConfig
                val loaded = initial.config?.takeIf { saved ->
                    speechSettingsProviders.any { it.id == saved.provider } && saved.validationError() == null
                }
                _state.update {
                    it.copy(config = loaded ?: it.config, savedConfig = loaded, loaded = true,
                        localAiSharing = initial.sharing, localSupported = initial.supported,
                        message = if (initial.hadSetting && loaded == null) i18n.t("models.confirm_speech") else null,
                        isError = initial.hadSetting && loaded == null)
                }
                if (loaded?.provider == TinyAsrCatalog.PROVIDER_ID) refreshLocalModelState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(loaded = true, message = i18n.t("models.load_error"), isError = true) }
            }
        }
    }

    fun selectProvider(id: String) {
        if (!_state.value.editable) return
        val provider = speechSettingsProviders.firstOrNull { it.id == id } ?: return
        val current = _state.value.config
        if (current.provider == id) return
        cancelModelRefresh(clearModels = true)
        drafts[current.provider] = current.copy(apiKey = "")
        val next = drafts[id] ?: if (provider.local) {
            provider.newConfig()
        } else {
            savedCloudConfig?.takeIf { it.provider == id && it.validationError() == null } ?: provider.newConfig()
        }
        updateConfig(if (provider.local) next.copy(apiAddress = "", apiKey = "") else next)
        if (provider.local) refreshLocalModelState() else clearLocalStatus()
    }

    fun setModel(value: String) {
        val provider = speechSettingsProviders.firstOrNull { it.id == _state.value.config.provider } ?: return
        if (_state.value.editable && value in _state.value.modelOptions) {
            if (_state.value.config.model == value) return
            presets[provider.id] = value
            updateConfig(_state.value.config.copy(model = value))
            if (provider.local) refreshLocalModelState()
        }
    }

    fun setAddress(value: String) {
        val current = _state.value.config
        if (speechSettingsProviders.firstOrNull { it.id == current.provider }?.local == true) return
        if (value != current.apiAddress) {
            cancelModelRefresh(clearModels = true)
            updateConfig(current.copy(apiAddress = value, apiKey = ""))
        }
    }

    fun setCustomModel(value: String) {
        val current = _state.value.config
        val provider = speechSettingsProviders.first { it.id == current.provider }
        if (provider.local) return
        if (current.model in provider.models) presets[provider.id] = current.model
        updateConfig(current.copy(model = value.ifBlank { presets[provider.id] ?: provider.models.first() }))
    }

    fun setApiKey(value: String) {
        val current = _state.value.config
        if (speechSettingsProviders.firstOrNull { it.id == current.provider }?.local == true) return
        if (!_state.value.editable || value == current.apiKey) return
        cancelModelRefresh(clearModels = true)
        updateConfig(current.copy(apiKey = value))
    }

    fun setLocalAiSharing(enabled: Boolean) {
        val snapshot = _state.value
        if (!snapshot.loaded || snapshot.saving || snapshot.localAiSharingBusy) return
        if (snapshot.localAiSharing == enabled) return
        _state.update { it.copy(localAiSharingBusy = true) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { service.setLocalAiSharingEnabled(enabled) }
                _state.update { it.copy(localAiSharing = enabled, localAiSharingBusy = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(localAiSharingBusy = false, message = i18n.t("models.save_error"), isError = true) }
            }
        }
    }

    fun downloadLocalModel() {
        val snapshot = _state.value
        if (!snapshot.editable || snapshot.localDownloading || !snapshot.localSelected || !snapshot.localSupported) return
        val language = snapshot.config.model
        if (!TinyAsrCatalog.isModelId(language)) return
        _state.update {
            it.copy(localDownloading = true, localModelChecking = false, localDownloadProgress = 0f,
                localModelState = TinyAsrModelState.Downloading(0f), message = null, isError = false)
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    tinyAsr.ensureModel(language) { progress ->
                        if (_state.value.localSelected && _state.value.config.model == language) {
                            _state.update {
                                it.copy(localDownloadProgress = progress,
                                    localModelState = if (progress >= 1f) TinyAsrModelState.Ready else TinyAsrModelState.Downloading(progress))
                            }
                        }
                    }
                }
                _state.update {
                    if (it.localSelected && it.config.model == language) {
                        it.copy(localDownloading = false, localDownloadProgress = null, localModelState = TinyAsrModelState.Ready)
                    } else it.copy(localDownloading = false, localDownloadProgress = null)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SpeechTranscriptionException) {
                _state.update {
                    if (it.localSelected && it.config.model == language) {
                        it.copy(localDownloading = false, localDownloadProgress = null,
                            localModelState = TinyAsrModelState.Failed(error.code))
                    } else it.copy(localDownloading = false, localDownloadProgress = null)
                }
            } catch (_: Exception) {
                _state.update {
                    if (it.localSelected && it.config.model == language) {
                        it.copy(localDownloading = false, localDownloadProgress = null,
                            localModelState = TinyAsrModelState.Failed(TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED))
                    } else it.copy(localDownloading = false, localDownloadProgress = null)
                }
            }
        }
    }

    private fun refreshLocalModelState() {
        val snapshot = _state.value
        val language = snapshot.config.model
        modelStatusJob?.cancel()
        if (!snapshot.localSupported) {
            _state.update { it.copy(localModelState = TinyAsrModelState.NotDownloaded, localModelChecking = false,
                localDownloadProgress = null) }
            return
        }
        if (!TinyAsrCatalog.isModelId(language)) {
            _state.update { it.copy(localModelState = TinyAsrModelState.Failed(TranscriptionErrorCode.MODEL_UNSUPPORTED), localModelChecking = false) }
            return
        }
        _state.update { it.copy(localModelState = TinyAsrModelState.NotDownloaded, localModelChecking = true, localDownloadProgress = null) }
        modelStatusJob = viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { tinyAsr.modelState(language) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                TinyAsrModelState.Failed(TranscriptionErrorCode.LOCAL_MODEL_CORRUPT)
            }
            _state.update {
                if (it.localSelected && it.config.model == language) {
                    it.copy(localModelState = result, localModelChecking = false)
                } else it
            }
        }
    }

    private fun clearLocalStatus() {
        modelStatusJob?.cancel()
        _state.update {
            it.copy(localModelState = TinyAsrModelState.NotDownloaded, localModelChecking = false,
                localDownloading = false, localDownloadProgress = null)
        }
    }

    private fun updateConfig(config: SpeechConfig) {
        if (_state.value.editable) _state.update { it.copy(config = config, message = null, isError = false) }
    }

    fun discardChanges() {
        if (!_state.value.editable) return
        cancelModelRefresh(clearModels = true)
        drafts.clear()
        presets.clear()
        _state.update { it.copy(config = it.savedConfig ?: speechSettingsProviders.first().newConfig(), message = null, isError = false) }
        if (_state.value.config.provider == TinyAsrCatalog.PROVIDER_ID) refreshLocalModelState() else clearLocalStatus()
    }

    private fun cancelModelRefresh(clearModels: Boolean) {
        refreshGeneration++
        refreshJob?.cancel()
        refreshJob = null
        _state.update {
            it.copy(
                refreshingModels = false,
                refreshMessage = null,
                refreshError = false,
                refreshedModels = if (clearModels) emptyList() else it.refreshedModels,
            )
        }
    }

    fun refreshModels() {
        val snapshot = _state.value
        if (!snapshot.editable || snapshot.refreshingModels) return
        if (snapshot.config.provider != "dashscope") return
        val provider = speechSettingsProviders.firstOrNull { it.id == "dashscope" } ?: return
        val validation = snapshot.config.copy(model = provider.models.first()).validationError()
        if (validation != null) {
            _state.update { it.copy(refreshMessage = validation, refreshError = true) }
            return
        }
        val generation = ++refreshGeneration
        val address = snapshot.config.apiAddress
        val key = snapshot.config.apiKey
        _state.update { it.copy(refreshingModels = true, refreshMessage = null, refreshError = false) }
        refreshJob = viewModelScope.launch {
            try {
                val models = withTimeout(30_000) {
                    withContext(Dispatchers.IO) { api.fetchBailianModels(address, key) }
                }
                if (generation != refreshGeneration) return@launch
                if (models.isEmpty()) {
                    refreshFailed(generation, "speech_refresh.empty")
                } else {
                    _state.update {
                        it.copy(refreshedModels = models, refreshMessage = i18n.t("speech_refresh.success"), refreshError = false)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                refreshFailed(generation, "speech_refresh.failed")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SpeechTranscriptionException) {
                val messageKey = when (error.code) {
                    TranscriptionErrorCode.AUTH_FAILED -> "speech_refresh.auth"
                    TranscriptionErrorCode.SERVICE_UNAVAILABLE -> "speech_refresh.unavailable"
                    else -> "speech_refresh.failed"
                }
                refreshFailed(generation, messageKey)
            } catch (_: HttpRequestTimeoutException) {
                refreshFailed(generation, "speech_refresh.failed")
            } catch (_: IOException) {
                refreshFailed(generation, "speech_refresh.failed")
            } catch (_: Exception) {
                refreshFailed(generation, "speech_refresh.failed")
            } finally {
                if (generation == refreshGeneration) {
                    refreshJob = null
                    _state.update { it.copy(refreshingModels = false) }
                }
            }
        }
    }

    private fun refreshFailed(generation: Long, messageKey: String) {
        if (generation != refreshGeneration) return
        _state.update { it.copy(refreshMessage = i18n.t(messageKey), refreshError = true) }
    }

    fun testConfiguration(loadAudio: () -> Pair<ByteArray, String>) {
        val snapshot = _state.value
        if (snapshot.localSelected && !snapshot.localSupported) {
            _state.update { it.copy(message = i18n.t("models.speech_local.unsupported"), isError = true) }
            return
        }
        if (!snapshot.canTest) return
        _state.update { it.copy(testing = true, message = null, isError = false) }
        viewModelScope.launch {
            try {
                if (snapshot.config.provider == TinyAsrCatalog.PROVIDER_ID) {
                    runLocalTest(snapshot.config, loadAudio)
                } else {
                    val text = withTimeout(30_000) {
                        withContext(Dispatchers.IO) {
                            val (bytes, name) = loadAudio()
                            require(bytes.isNotEmpty() && bytes.size <= SPEECH_TEST_MAX_BYTES)
                            api.transcribe(snapshot.config, bytes, name)
                        }
                    }
                    _state.update { it.copy(message = i18n.t("speech_test.success") + "\n" + text.take(300), isError = false) }
                }
            } catch (_: TimeoutCancellationException) {
                testFailed(if (snapshot.config.provider == TinyAsrCatalog.PROVIDER_ID) "local_timeout" else "timeout")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SpeechTranscriptionException) {
                if (snapshot.config.provider == TinyAsrCatalog.PROVIDER_ID) localTestFailed(error)
                else {
                    val category = when (error.code) {
                        TranscriptionErrorCode.AUTH_FAILED -> "auth"
                        TranscriptionErrorCode.MODEL_UNSUPPORTED -> "model"
                        TranscriptionErrorCode.SERVICE_UNAVAILABLE -> "unavailable"
                        TranscriptionErrorCode.AUDIO_EMPTY, TranscriptionErrorCode.AUDIO_TOO_LARGE -> "audio"
                        else -> "rejected"
                    }
                    testFailed(category)
                }
            } catch (_: HttpRequestTimeoutException) {
                testFailed("timeout")
            } catch (_: IOException) {
                testFailed(if (snapshot.config.provider == TinyAsrCatalog.PROVIDER_ID) "audio" else "network")
            } catch (_: IllegalArgumentException) {
                testFailed("audio")
            } catch (_: Exception) {
                testFailed(if (snapshot.config.provider == TinyAsrCatalog.PROVIDER_ID) "local_engine" else "rejected")
            } finally {
                _state.update { it.copy(testing = false, localDownloading = false, localDownloadProgress = null) }
            }
        }
    }

    private suspend fun runLocalTest(config: SpeechConfig, loadAudio: () -> Pair<ByteArray, String>) {
        val language = config.model
        if (!TinyAsrCatalog.isModelId(language)) {
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.MODEL_UNSUPPORTED, retryable = false, message = "Unsupported local speech model",
            )
        }
        val text = withTimeout(LOCAL_TEST_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                val (bytes, name) = loadAudio()
                require(bytes.isNotEmpty() && bytes.size <= SPEECH_TEST_MAX_BYTES)
                tinyAsr.ensureModel(language) { progress ->
                    if (_state.value.localSelected && _state.value.config.model == language) {
                        _state.update {
                            it.copy(localDownloadProgress = progress.takeIf { value -> value < 1f },
                                localModelState = if (progress >= 1f) TinyAsrModelState.Ready else TinyAsrModelState.Downloading(progress))
                        }
                    }
                }
                if (_state.value.localSelected && _state.value.config.model == language) {
                    _state.update { it.copy(localDownloadProgress = null, localModelState = TinyAsrModelState.Ready) }
                }
                tinyAsr.transcribeBytes(bytes, name, language)
            }
        }
        val modelState = withContext(Dispatchers.IO) {
            runCatching { tinyAsr.modelState(language) }.getOrElse { TinyAsrModelState.Ready }
        }
        _state.update {
            it.copy(message = i18n.t("speech_test.local_success") + "\n" + text.take(300),
                isError = false, localModelState = modelState, localDownloadProgress = null)
        }
    }

    private fun localTestFailed(error: SpeechTranscriptionException) {
        val key = when (error.code) {
            TranscriptionErrorCode.AUDIO_EMPTY, TranscriptionErrorCode.AUDIO_TOO_LARGE,
            TranscriptionErrorCode.AUDIO_DECODE_FAILED -> "speech_test.audio"
            TranscriptionErrorCode.MODEL_UNSUPPORTED, TranscriptionErrorCode.CONFIG_INVALID -> "speech_test.local_model"
            TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED -> "speech_test.local_download"
            TranscriptionErrorCode.LOCAL_MODEL_CORRUPT -> "speech_test.local_corrupt"
            TranscriptionErrorCode.LOCAL_ENGINE_FAILED -> "speech_test.local_engine"
            TranscriptionErrorCode.LOCAL_NO_SPEECH -> "speech_test.local_no_speech"
            else -> "speech_test.rejected"
        }
        _state.update {
            val modelFailure = error.code in setOf(
                TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED,
                TranscriptionErrorCode.LOCAL_MODEL_CORRUPT,
            )
            it.copy(message = i18n.t(key), isError = true,
                localModelState = if (modelFailure) TinyAsrModelState.Failed(error.code) else it.localModelState,
                localDownloadProgress = null)
        }
    }

    private fun testFailed(category: String) {
        // Never display or log exception messages: providers can echo the submitted Key.
        _state.update { it.copy(message = i18n.t("speech_test.$category"), isError = true) }
    }

    fun save(onSaved: () -> Unit = {}) {
        val snapshot = _state.value
        if (!snapshot.editable) return
        if (snapshot.localSelected && !snapshot.localSupported) {
            _state.update { it.copy(message = i18n.t("models.speech_local.unsupported"), isError = true) }
            return
        }
        snapshot.config.validationError()?.let { error ->
            _state.update { it.copy(message = error, isError = true) }
            return
        }
        _state.update { it.copy(saving = true, message = null, isError = false) }
        viewModelScope.launch {
            try {
                val cloud = withContext(Dispatchers.IO) {
                    service.save(snapshot.config)
                    service.loadCloudConfig()
                }
                savedCloudConfig = cloud
                drafts.clear()
                presets.clear()
                _state.update { it.copy(saving = false, savedConfig = snapshot.config, message = i18n.t("models.speech_saved")) }
                onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(saving = false, message = i18n.t("models.save_error"), isError = true) }
            }
        }
    }
}

internal const val SPEECH_TEST_MAX_BYTES = 1024 * 1024
private const val LOCAL_TEST_TIMEOUT_MS = 10 * 60_000L
