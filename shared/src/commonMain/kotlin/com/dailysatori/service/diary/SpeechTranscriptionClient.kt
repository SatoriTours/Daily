package com.dailysatori.service.diary

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

object SpeechTaskRoute {
    const val LOCAL = TinyAsrCatalog.PROVIDER_ID
    const val CLOUD = "cloud"
}

@Serializable
data class SpeechTaskBinding(val provider: String, val model: String)

object SpeechTranscriptOrigin {
    const val LOCAL = "local"
    const val CLOUD = "cloud"
    const val UNKNOWN = ""
}

data class SpeechTranscriptionOutcome(
    val text: String,
    val origin: String,
    val allowsAutomaticAiEnrichment: Boolean,
)

fun interface SpeechTranscriptionClient {
    suspend fun transcribe(localPath: String): String

    fun availability(): SpeechTranscriptionAvailability = SpeechTranscriptionAvailability.Available

    /** Policy for a transcript produced by this transcription, not re-resolved by a later provider switch. */
    suspend fun transcribeWithPolicy(localPath: String): SpeechTranscriptionOutcome {
        val text = transcribe(localPath)
        return SpeechTranscriptionOutcome(
            text = text,
            origin = SpeechTranscriptOrigin.UNKNOWN,
            allowsAutomaticAiEnrichment = allowsAutomaticAiEnrichment(SpeechTranscriptOrigin.UNKNOWN),
        )
    }

    /** Route captured at enqueue time; local tasks must never turn into cloud uploads on retry. */
    fun bindingForNewTask(): SpeechTaskBinding? = null

    /** Executes an immutable task route. Unknown/local bindings need a real client override. */
    suspend fun transcribeWithBinding(localPath: String, binding: SpeechTaskBinding): SpeechTranscriptionOutcome {
        if (binding.provider == SpeechTaskRoute.CLOUD) return transcribeWithPolicy(localPath)
        throw SpeechTranscriptionException(
            TranscriptionErrorCode.LOCAL_ROUTE_UNAVAILABLE, retryable = false,
            message = "Speech task route is unavailable",
        )
    }

    /** False when automatic AI title/knowledge extraction must not send this transcript externally. */
    fun allowsAutomaticAiEnrichment(origin: String): Boolean = true
}

private fun speechTaskRoute(payloadJson: String?): String? {
    if (payloadJson.isNullOrBlank()) return null
    return runCatching {
        (Json.parseToJsonElement(payloadJson).jsonObject["route"] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()
}

fun isLocalSpeechTaskPayload(payloadJson: String?): Boolean =
    speechTaskRoute(payloadJson) == SpeechTaskRoute.LOCAL

fun isCloudSpeechTaskPayload(payloadJson: String?): Boolean =
    speechTaskRoute(payloadJson) == SpeechTaskRoute.CLOUD

sealed interface SpeechTranscriptionAvailability {
    data object Available : SpeechTranscriptionAvailability
    data class Unavailable(val errorCode: String) : SpeechTranscriptionAvailability
}

object TranscriptionErrorCode {
    const val NO_SUPPORTED_CONFIG = "transcription_no_supported_config"
    const val CONFIG_INVALID = "transcription_config_invalid"
    const val AUTH_FAILED = "transcription_auth_failed"
    const val MODEL_UNSUPPORTED = "transcription_model_unsupported"
    const val AUDIO_EMPTY = "transcription_audio_empty"
    const val AUDIO_TOO_LARGE = "transcription_audio_too_large"
    const val REQUEST_REJECTED = "transcription_request_rejected"
    const val SERVICE_UNAVAILABLE = "transcription_service_unavailable"
    const val AUDIO_DECODE_FAILED = "transcription_audio_decode_failed"
    const val LOCAL_MODEL_DOWNLOAD_FAILED = "transcription_local_model_download_failed"
    const val LOCAL_MODEL_CORRUPT = "transcription_local_model_corrupt"
    const val LOCAL_ENGINE_FAILED = "transcription_local_engine_failed"
    const val LOCAL_ROUTE_UNAVAILABLE = "transcription_local_route_unavailable"
    const val MANUAL_RETRY_REQUIRED = "transcription_manual_retry_required"
    const val LOCAL_NO_SPEECH = "transcription_local_no_speech"
}

class SpeechTranscriptionException(
    val code: String,
    val retryable: Boolean,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun localNoSpeechFailure(): SpeechTranscriptionException =
    SpeechTranscriptionException(TranscriptionErrorCode.LOCAL_NO_SPEECH, retryable = false, message = "No speech recognized")
