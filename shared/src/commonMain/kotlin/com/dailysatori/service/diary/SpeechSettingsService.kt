package com.dailysatori.service.diary

import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.shared.db.Ai_config
import io.ktor.http.Url
import io.ktor.http.URLProtocol
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SpeechConfig(val provider: String, val model: String, val apiAddress: String, val apiKey: String) {
    fun validationError(): String? {
        val service = speechProviders.firstOrNull { it.id == provider } ?: return "请选择支持语音转写的提供商"
        if (service.local) {
            if (model.trim() !in service.models) return "请选择可用的本地转写模型"
            if (apiAddress.isNotBlank() || apiKey.isNotBlank()) return "本地转写不使用服务地址或 API Key"
            return null
        }
        if (!isSpeechEndpoint(apiAddress)) return "请填写有效的 HTTPS 服务地址"
        if (model.isBlank()) return "请选择语音转写模型"
        if (provider == "gemini" && model.trim().any { it in "/?#\\" || it.isWhitespace() }) return "请填写有效的转写模型 ID"
        if (!service.customModels && !service.acceptsModel(model)) return "请选择列表中的语音转写模型"
        if (apiKey.isBlank()) return "请填写 API Key"
        if (apiKey.trim().any { it.isWhitespace() }) return "API Key 不能包含空白字符"
        return null
    }

    override fun toString(): String = "SpeechConfig(provider=$provider, model=$model, apiKey=***)"
}

// Ktor also accepts relative URLs. A credential-bearing audio upload needs an explicit origin.
internal fun isSpeechEndpoint(value: String): Boolean {
    val address = value.trim()
    if (!address.startsWith("https://", ignoreCase = true) ||
        address.any { it.isWhitespace() || it in "?#\\" }) return false
    val authority = address.substringAfter("://").substringBefore('/')
    if (authority.isBlank() || authority.startsWith(':')) return false
    // Ktor treats :0 as an unspecified port. Never replace an explicit port with 443.
    val port = authority.substringAfterLast(']').substringAfter(':', missingDelimiterValue = "")
    if (authority.endsWith(':') || port.isNotEmpty() && port.toIntOrNull() !in 1..65535) return false
    val url = runCatching { Url(address) }.getOrNull() ?: return false
    return url.protocol == URLProtocol.HTTPS && url.host.isNotBlank() && !url.host.contains("..") &&
        url.user == null && url.password == null
}

class SpeechSettingsService(
    private val settings: SettingRepository,
    private val aiConfigs: AiConfigService,
) {
    fun load(): SpeechConfig? = settings.transaction {
        val localSelection = settings.get(SettingKeys.speechLocalSelection)?.trim().orEmpty()
        if (localSelection.isNotEmpty()) {
            return@transaction SpeechConfig(TinyAsrCatalog.PROVIDER_ID, localSelection, "", "")
        }
        val stored = settings.get(SettingKeys.speechConfig)
        if (stored == null) aiConfigs.getSpeechConfig()
        else runCatching { Json.decodeFromString<SpeechConfig>(stored) }.getOrNull()
    }

    /** Existing cloud configuration (including recognized legacy config) is preserved while local is active. */
    fun loadCloudConfig(): SpeechConfig? = settings.transaction {
        val stored = settings.get(SettingKeys.speechConfig)?.let {
            runCatching { Json.decodeFromString<SpeechConfig>(it) }.getOrNull()
        }
        if (stored != null && stored.provider != TinyAsrCatalog.PROVIDER_ID) {
            return@transaction stored
        }
        aiConfigs.getSpeechConfig()
    }

    fun hasSavedConfig(): Boolean = !settings.get(SettingKeys.speechLocalSelection).isNullOrBlank() ||
        settings.get(SettingKeys.speechConfig) != null ||
        !settings.get(SettingKeys.speechModel).isNullOrBlank()

    fun save(config: SpeechConfig) {
        val service = speechProviders.firstOrNull { it.id == config.provider }
        val normalized = if (service?.local == true) {
            config.copy(model = config.model.trim(), apiAddress = "", apiKey = "")
        } else {
            config.copy(
                model = config.model.trim(), apiAddress = config.apiAddress.trim().trimEnd('/'), apiKey = config.apiKey.trim(),
            )
        }
        require(normalized.validationError() == null) { normalized.validationError().orEmpty() }
        if (service?.local == true) {
            settings.transaction {
                val storedCloud = settings.get(SettingKeys.speechConfig)?.let {
                    runCatching { Json.decodeFromString<SpeechConfig>(it) }.getOrNull()
                }
                // Legacy builds stored local selection in the cloud slot; move it to the marker.
                if (storedCloud?.provider == TinyAsrCatalog.PROVIDER_ID) {
                    settings.delete(SettingKeys.speechConfig)
                }
                settings.upsert(SettingKeys.speechLocalSelection, normalized.model)
            }
        } else {
            settings.transaction {
                // One encrypted JSON value keeps the independent provider and credentials atomic.
                settings.upsert(SettingKeys.speechConfig, Json.encodeToString(normalized))
                settings.delete(SettingKeys.speechLocalSelection)
            }
        }
    }

    fun isLocalAiSharingEnabled(): Boolean = settings.get(SettingKeys.speechLocalAiSharing) == "true"

    fun setLocalAiSharingEnabled(enabled: Boolean) {
        settings.upsert(SettingKeys.speechLocalAiSharing, if (enabled) "true" else "false")
    }
}

// A text provider alone is not consent to use its credentials for audio.
internal fun legacySpeechConfig(settings: SettingRepository, rows: List<Ai_config>): SpeechConfig? {
    val model = settings.get(SettingKeys.speechModel)?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (settings.get(SettingKeys.speechLegacyUnresolved) != null) return null
    val old = rows.singleOrNull { it.provider.lowercase() in setOf("openai", "gemini", "google", "google-gemini") }
        ?: return null
    if (!old.provider.equals("openai", true) || old.api_address.trim().trimEnd('/') != "https://api.openai.com/v1") return null
    val provider = if (model in speechProviders.first { it.id == "openai" }.models) "openai" else "compatible"
    return SpeechConfig(provider, model, old.api_address, old.api_token).takeIf { it.validationError() == null }
}
