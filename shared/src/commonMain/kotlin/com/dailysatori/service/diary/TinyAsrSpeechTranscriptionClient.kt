package com.dailysatori.service.diary

import com.dailysatori.platform.FileManager
import kotlinx.coroutines.CancellationException

/** Routes to exactly one provider: a local failure never falls back to a cloud upload. */
class ConfiguredSpeechTranscriptionClient(
    private val settings: SpeechSettingsService,
    private val remote: SpeechTranscriptionClient,
    private val local: SpeechTranscriptionClient,
) : SpeechTranscriptionClient {
    private fun selected(): SpeechTranscriptionClient =
        if (settings.load()?.provider == TinyAsrCatalog.PROVIDER_ID) local else remote

    override fun availability(): SpeechTranscriptionAvailability = selected().availability()

    override suspend fun transcribe(localPath: String): String = selected().transcribe(localPath)

    override fun bindingForNewTask(): SpeechTaskBinding? {
        val config = settings.load() ?: return null
        return if (config.provider == TinyAsrCatalog.PROVIDER_ID) {
            SpeechTaskBinding(TinyAsrCatalog.PROVIDER_ID, config.model)
        } else null
    }

    override suspend fun transcribeWithPolicy(localPath: String): SpeechTranscriptionOutcome {
        // Capture the provider and consent before inference; a mid-run settings switch must not change them.
        val isLocal = settings.load()?.provider == TinyAsrCatalog.PROVIDER_ID
        val allowed = if (isLocal) settings.isLocalAiSharingEnabled() else true
        val text = if (isLocal) local.transcribe(localPath) else remote.transcribe(localPath)
        return SpeechTranscriptionOutcome(
            text = text,
            origin = if (isLocal) SpeechTranscriptOrigin.LOCAL else SpeechTranscriptOrigin.CLOUD,
            allowsAutomaticAiEnrichment = allowed,
        )
    }

    override suspend fun transcribeWithBinding(
        localPath: String,
        binding: SpeechTaskBinding,
    ): SpeechTranscriptionOutcome {
        return when (binding.provider) {
            SpeechTaskRoute.LOCAL -> local.transcribeWithBinding(localPath, binding)
            SpeechTaskRoute.CLOUD -> {
                val config = settings.load()
                if (config == null || config.provider == TinyAsrCatalog.PROVIDER_ID ||
                    config.validationError() != null) {
                    throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, "Cloud speech transcription is not configured")
                }
                SpeechTranscriptionOutcome(remote.transcribe(localPath), SpeechTranscriptOrigin.CLOUD, true)
            }
            else -> throw speechFailure(TranscriptionErrorCode.LOCAL_ROUTE_UNAVAILABLE, "Unsupported speech task route")
        }
    }

    override fun allowsAutomaticAiEnrichment(origin: String): Boolean =
        if (origin == SpeechTranscriptOrigin.LOCAL) settings.isLocalAiSharingEnabled() else true
}

class TinyAsrSpeechTranscriptionClient(
    private val settings: SpeechSettingsService,
    private val runtime: TinyAsrRuntime,
    private val fileManager: FileManager,
) : SpeechTranscriptionClient {
    override fun availability(): SpeechTranscriptionAvailability {
        val config = settings.load() ?: return SpeechTranscriptionAvailability.Unavailable(
            if (settings.hasSavedConfig()) TranscriptionErrorCode.CONFIG_INVALID else TranscriptionErrorCode.NO_SUPPORTED_CONFIG,
        )
        if (config.provider != TinyAsrCatalog.PROVIDER_ID) {
            return SpeechTranscriptionAvailability.Unavailable(TranscriptionErrorCode.CONFIG_INVALID)
        }
        config.validationError()?.let {
            return SpeechTranscriptionAvailability.Unavailable(TranscriptionErrorCode.CONFIG_INVALID)
        }
        if (!TinyAsrCatalog.isModelId(config.model)) {
            return SpeechTranscriptionAvailability.Unavailable(TranscriptionErrorCode.MODEL_UNSUPPORTED)
        }
        if (!runtime.isSupported()) {
            return SpeechTranscriptionAvailability.Unavailable(TranscriptionErrorCode.LOCAL_ENGINE_FAILED)
        }
        return SpeechTranscriptionAvailability.Available
    }

    override suspend fun transcribeWithPolicy(localPath: String): SpeechTranscriptionOutcome {
        val allowed = settings.isLocalAiSharingEnabled()
        val text = transcribe(localPath)
        return SpeechTranscriptionOutcome(text, SpeechTranscriptOrigin.LOCAL, allowed)
    }

    override fun bindingForNewTask(): SpeechTaskBinding? {
        val config = settings.load() ?: return null
        return if (config.provider == TinyAsrCatalog.PROVIDER_ID) {
            SpeechTaskBinding(SpeechTaskRoute.LOCAL, config.model)
        } else null
    }

    override suspend fun transcribeWithBinding(
        localPath: String,
        binding: SpeechTaskBinding,
    ): SpeechTranscriptionOutcome {
        if (binding.provider != SpeechTaskRoute.LOCAL) {
            throw speechFailure(TranscriptionErrorCode.LOCAL_ROUTE_UNAVAILABLE, "Unsupported local speech route")
        }
        val model = TinyAsrCatalog.model(binding.model)
            ?: throw speechFailure(TranscriptionErrorCode.MODEL_UNSUPPORTED, "Unsupported local speech model")
        val allowed = settings.isLocalAiSharingEnabled()
        val text = transcribeLocal(localPath, model.languageCode)
        return SpeechTranscriptionOutcome(text, SpeechTranscriptOrigin.LOCAL, allowed)
    }

    override fun allowsAutomaticAiEnrichment(origin: String): Boolean =
        if (origin == SpeechTranscriptOrigin.LOCAL) settings.isLocalAiSharingEnabled() else true

    override suspend fun transcribe(localPath: String): String {
        val config = settings.load() ?: throw speechFailure(
            if (settings.hasSavedConfig()) TranscriptionErrorCode.CONFIG_INVALID else TranscriptionErrorCode.NO_SUPPORTED_CONFIG,
            "Speech transcription is not configured",
        )
        if (config.provider != TinyAsrCatalog.PROVIDER_ID) {
            throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, "Local transcription is not selected")
        }
        config.validationError()?.let { throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, it) }
        val model = TinyAsrCatalog.model(config.model)
            ?: throw speechFailure(TranscriptionErrorCode.MODEL_UNSUPPORTED, "Unsupported local speech model")
        return transcribeLocal(localPath, model.languageCode)
    }

    private suspend fun transcribeLocal(localPath: String, language: String): String {
        if (!runtime.isSupported()) {
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = false,
                message = "Local speech engine is not supported on this device",
            )
        }
        val size = runCatching { fileManager.fileSize(localPath) }.getOrElse { error ->
            if (error is CancellationException) throw error
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.AUDIO_DECODE_FAILED, retryable = false,
                message = "Audio file is unavailable", cause = error,
            )
        }
        if (size <= 0L) throw speechFailure(TranscriptionErrorCode.AUDIO_EMPTY, "Audio file is empty")
        return try {
            runtime.transcribeFile(localPath, language)
        } catch (error: CancellationException) {
            throw error
        } catch (error: SpeechTranscriptionException) {
            throw error
        } catch (error: Exception) {
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = true,
                message = "Local transcription failed", cause = error,
            )
        }
    }
}
