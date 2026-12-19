package com.dailysatori.ui.feature.aiconfig

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.config.AiModel
import com.dailysatori.config.AiProvider
import com.dailysatori.config.aiProviders
import com.dailysatori.config.findProvider
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.service.ai.AiModelAvailability
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.ai.aiModelAvailability
import com.dailysatori.service.ai.supportsDeepSeekSearch
import com.dailysatori.service.articleai.ArticleAiQueue
import com.dailysatori.service.i18n.I18nService
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val textProviders = aiProviders + AiProvider("compatible", "OpenAI 兼容服务", "", emptyList())

data class AiConfigDraft(val providerId: String?, val modelId: String, val apiToken: String, val address: String) {
    override fun toString() = "AiConfigDraft(provider=$providerId)"
}

data class AiConfigEditState(
    val selectedProvider: AiProvider? = null,
    val selectedModel: AiModel? = null,
    val apiToken: String = "",
    val apiAddress: String = "",
    val customModelName: String = "",
    val isSaving: Boolean = false,
    val isTesting: Boolean = false,
    val message: String? = null,
    val isError: Boolean = false,
    val savedDraft: AiConfigDraft? = null,
    val isLoading: Boolean = false,
) {
    val modelId get() = customModelName.trim().ifBlank { selectedModel?.id.orEmpty() }
    val draft get() = AiConfigDraft(selectedProvider?.id, modelId, apiToken.trim(), apiAddress.trim().trimEnd('/'))
    val hasChanges get() = savedDraft != null && draft != savedDraft
    val editable get() = savedDraft != null && !isLoading && !isSaving && !isTesting
    val modelAvailability get() = aiModelAvailability(selectedProvider?.id.orEmpty(), modelId)
    val canUseModel get() = selectedProvider != null && modelId.isNotBlank() && modelAvailability == AiModelAvailability.Supported
    val online get() = supportsDeepSeekSearch(selectedProvider?.id.orEmpty(), apiAddress, modelId)
    val problem get() = when {
        !validAddress(apiAddress) -> "address_error"
        !canUseModel -> "model_error"
        apiToken.isBlank() || apiToken.trim().any(Char::isWhitespace) -> "key_error"
        else -> null
    }
    val canTest get() = editable && problem == null
    val canSave get() = canTest && hasChanges
    override fun toString() = "AiConfigEditState(provider=${selectedProvider?.id})"
}

internal fun validAddress(value: String) = runCatching {
    val uri = URI(value.trim())
    val local = uri.host in setOf("localhost", "127.0.0.1", "[::1]")
    (uri.scheme == "https" || local && uri.scheme == "http") && !uri.host.isNullOrBlank() &&
        uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        (uri.port == -1 || uri.port in 1..65535)
}.getOrDefault(false)

class AiConfigEditViewModel(
    private val repo: AIConfigRepository,
    private val aiService: AiService,
    private val i18n: I18nService,
    private val articleAi: ArticleAiQueue? = null,
) : ViewModel() {
    private val current = MutableStateFlow(AiConfigEditState(isLoading = true))
    val state = current.asStateFlow()
    private var original = AiConfigEditState()

    init {
        viewModelScope.launch {
            try {
                val row = withContext(Dispatchers.IO) { repo.getDefault() }
                val provider = if (row == null) requireNotNull(findProvider("deepseek"))
                    else textProviders.find { it.id == row.provider }
                        ?: AiProvider(row.provider, row.provider, "", emptyList())
                val model = if (row == null) "deepseek-flash" else row.model_name
                val preset = provider.models.find { it.id == model }
                val safe = row == null || validAddress(row.api_address)
                val loaded = AiConfigEditState(
                    selectedProvider = provider, selectedModel = preset ?: provider.models.firstOrNull()?.takeIf { model.isNotBlank() },
                    customModelName = if (preset == null) model else "",
                    apiAddress = if (safe) row?.api_address ?: "https://api.deepseek.com/v1" else "",
                    apiToken = if (safe) row?.api_token.orEmpty() else "",
                    message = if (safe) null else i18n.t("models.address_error"), isError = !safe,
                )
                original = loaded.copy(savedDraft = loaded.draft)
                current.value = original
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                current.value = AiConfigEditState(message = i18n.t("models.load_error"), isError = true)
            }
        }
    }

    private fun edit(change: AiConfigEditState.() -> AiConfigEditState) {
        val old = current.value
        if (old.editable) current.value = old.change().copy(message = null, isError = false)
    }

    fun discardChanges() { if (current.value.editable) current.value = original }

    fun selectProvider(provider: AiProvider) = edit {
        if (provider.id == selectedProvider?.id) this
        else copy(selectedProvider = provider, selectedModel = provider.models.firstOrNull(),
            customModelName = "", apiAddress = provider.apiHost, apiToken = "")
    }

    fun selectModel(model: AiModel) = edit { copy(selectedModel = model, customModelName = "") }
    fun updateApiToken(value: String) = edit { copy(apiToken = value) }
    fun updateCustomModelName(value: String) = edit { copy(customModelName = value) }
    fun updateAddress(value: String) = edit {
        if (value == apiAddress) this else copy(apiAddress = value, apiToken = "")
    }

    fun testConnection() = submit(save = false)
    fun save() = submit(save = true)

    private fun submit(save: Boolean) {
        val before = current.value
        if (!before.canTest || (save && !before.hasChanges)) return
        val draft = before.draft
        val provider = requireNotNull(draft.providerId)
        current.value = before.copy(isTesting = !save, isSaving = save, message = null)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (save) repo.saveText(provider, draft.address, draft.apiToken, draft.modelId)
                    else {
                        val tested = repo.getDefault()?.takeIf {
                            draft == AiConfigDraft(it.provider, it.model_name, it.api_token, it.api_address.trimEnd('/'))
                        }
                        aiService.testConnection(draft.address, draft.apiToken, draft.modelId, provider).getOrThrow()
                        if (tested != null) articleAi?.configurationVerified(tested)
                    }
                }
                if (save) original = before.copy(savedDraft = draft, message = null, isError = false)
                current.value = (if (save) original else before).copy(
                    message = i18n.t(if (save) "models.saved" else "models.success"), isError = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                current.value = before.copy(isError = true,
                    message = i18n.t(if (save) "models.save_error" else "models.failed"))
            }
        }
    }
}

internal fun customHost(address: String, official: String): String {
    val host = formatApiHost(address)
    return if (host == formatApiHost(official)) "" else host
}

internal fun formatApiHost(address: String): String {
    val clean = address.trim()
    if (clean.isBlank()) return ""
    return try {
        val normalized = if (clean.contains("://")) clean else "https://$clean"
        val uri = java.net.URI(normalized)
        val host = uri.host ?: return ""
        if (uri.port != -1 && uri.port != 80 && uri.port != 443) "$host:${uri.port}" else host
    } catch (_: Exception) {
        ""
    }
}
