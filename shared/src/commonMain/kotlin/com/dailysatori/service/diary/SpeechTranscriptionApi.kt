package com.dailysatori.service.diary

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.http.*
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class SpeechTranscriptionApi(private val httpClient: HttpClient) {
    suspend fun transcribe(config: SpeechConfig, bytes: ByteArray, fileName: String): String {
        config.validationError()?.let { throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, it) }
        if (config.provider == TinyAsrCatalog.PROVIDER_ID) {
            throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, "Local transcription is not sent to cloud")
        }
        if (bytes.isEmpty()) throw speechFailure(TranscriptionErrorCode.AUDIO_EMPTY, "Audio file is empty")
        if (bytes.size > speechAudioLimit(config)) throw speechFailure(TranscriptionErrorCode.AUDIO_TOO_LARGE, "Audio exceeds upload limit")
        val format = fileName.substringAfterLast('.', "m4a").lowercase()
        val response = when (config.provider) {
            "dashscope" -> postJson(qwenEndpoint(config), config, qwenRequest(config, bytes, format))
            "gemini" -> httpClient.post(geminiGenerateContentEndpoint(config.apiAddress, config.model)) {
                timeout { requestTimeoutMillis = TRANSCRIPTION_TIMEOUT_MS; socketTimeoutMillis = TRANSCRIPTION_TIMEOUT_MS }
                contentType(ContentType.Application.Json)
                headers.append("x-goog-api-key", config.apiKey.trim())
                setBody(geminiRequest(bytes, format).toString())
            }
            else -> postAudio(config, bytes, format)
        }
        val body = response.body<String>()
        if (!response.status.isSuccess()) throw transcriptionFailureForHttpStatus(response.status.value, body)
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Invalid transcription response")
        val businessError = ((root["base_resp"] as? JsonObject)?.get("status_code") as? JsonPrimitive)?.intOrNull
        if (businessError != null && businessError != 0) throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Transcription rejected")
        return runCatching { transcriptionText(config, root) }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }
            ?: throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Transcription response is missing text")
    }

    suspend fun fetchBailianModels(apiAddress: String, apiKey: String): List<String> {
        val address = apiAddress.trim()
        val key = apiKey.trim()
        if (!isSpeechEndpoint(address)) throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, "Invalid speech endpoint")
        if (key.isEmpty() || key.any { it.isWhitespace() }) {
            throw speechFailure(TranscriptionErrorCode.CONFIG_INVALID, "Invalid speech key")
        }
        return withTimeout(BAILIAN_REFRESH_TIMEOUT_MS) {
            val names = mutableListOf<String>()
            val seenPages = mutableSetOf<Set<String>>()
            var expectedTotal: Int? = null
            for (page in 1..BAILIAN_MODELS_MAX_PAGES) {
                val response = httpClient.get(bailianModelsEndpoint(address)) {
                    timeout { requestTimeoutMillis = BAILIAN_REFRESH_TIMEOUT_MS; socketTimeoutMillis = BAILIAN_REFRESH_TIMEOUT_MS }
                    bearerAuth(key)
                    parameter("capabilities", "ASR")
                    parameter("page_no", page)
                    parameter("page_size", BAILIAN_MODELS_PAGE_SIZE)
                }
                val body = response.body<String>()
                if (!response.status.isSuccess()) throw transcriptionFailureForHttpStatus(response.status.value, body)
                val parsed = parseBailianModelsPage(body)
                    ?: throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Invalid model list response")
                if (parsed.pageNo != null && parsed.pageNo != page) {
                    throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Model list page mismatch")
                }
                val total = parsed.total
                if (total != null) {
                    val known = expectedTotal
                    if (known != null && known != total) {
                        throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Model list total changed")
                    }
                    expectedTotal = total
                }
                if (parsed.models.isNotEmpty() && !seenPages.add(parsed.models.toSet())) {
                    throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Repeated model list page")
                }
                names += parsed.models
                val target = expectedTotal
                val complete = if (target != null) names.size >= target else parsed.models.size < BAILIAN_MODELS_PAGE_SIZE
                if (complete) return@withTimeout filterBailianAsrModels(names)
                if (parsed.models.isEmpty() || target != null && parsed.models.size < BAILIAN_MODELS_PAGE_SIZE) {
                    throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Incomplete model list response")
                }
            }
            throw speechFailure(TranscriptionErrorCode.REQUEST_REJECTED, "Incomplete model list response")
        }
    }

    private suspend fun postJson(endpoint: String, config: SpeechConfig, request: JsonObject) = httpClient.post(endpoint) {
        timeout { requestTimeoutMillis = TRANSCRIPTION_TIMEOUT_MS; socketTimeoutMillis = TRANSCRIPTION_TIMEOUT_MS }
        bearerAuth(config.apiKey.trim())
        contentType(ContentType.Application.Json)
        setBody(request.toString())
    }

    private suspend fun postAudio(config: SpeechConfig, bytes: ByteArray, format: String) = httpClient.post(
        if (config.provider == "minimax") config.apiAddress.trimEnd('/').removeSuffix("/speech_to_text") + "/speech_to_text"
        else speechTranscriptionEndpoint(config.apiAddress),
    ) {
        timeout { requestTimeoutMillis = TRANSCRIPTION_TIMEOUT_MS; socketTimeoutMillis = TRANSCRIPTION_TIMEOUT_MS }
        bearerAuth(config.apiKey.trim())
        setBody(MultiPartFormDataContent(formData {
            append("model", config.model)
            if (config.provider == "minimax") append("response_format", "json")
            append("file", bytes, Headers.build {
                append(HttpHeaders.ContentType, speechMimeType(format))
                append(HttpHeaders.ContentDisposition, "filename=\"diary.$format\"")
            })
        }))
    }
}

private const val TRANSCRIPTION_TIMEOUT_MS = 180_000L
private const val BAILIAN_REFRESH_TIMEOUT_MS = 30_000L
private const val BAILIAN_MODELS_PAGE_SIZE = 20
internal const val BAILIAN_MODELS_MAX_PAGES = 20
internal const val BAILIAN_BASE64_REQUEST_LIMIT_BYTES = 10 * 1024 * 1024
private const val BAILIAN_JSON_ENVELOPE_RESERVE_BYTES = 2048

@OptIn(ExperimentalEncodingApi::class)
private fun qwenRequest(config: SpeechConfig, bytes: ByteArray, format: String): JsonObject = buildJsonObject {
    put("model", config.model)
    val messages = buildJsonArray {
        add(buildJsonObject {
            put("role", "user")
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "input_audio")
                    putJsonObject("input_audio") { put("data", "data:${speechMimeType(format)};base64,${Base64.encode(bytes)}") }
                })
            }
        })
    }
    if (config.model == "qwen3-asr-flash") {
        put("messages", messages)
        put("stream", false)
    } else {
        putJsonObject("input") { put("messages", messages) }
        putJsonObject("parameters") { put("format", format) }
    }
}

private fun qwenEndpoint(config: SpeechConfig): String {
    val base = dashscopeApiBase(config.apiAddress)
    return if (config.model == "qwen3-asr-flash") "$base/compatible-mode/v1/chat/completions"
    else "$base/api/v1/services/aigc/multimodal-generation/generation"
}

internal fun dashscopeApiBase(apiAddress: String): String {
    var base = apiAddress.trim().trimEnd('/')
    for (suffix in listOf("/api/v1", "/compatible-mode/v1")) {
        if (base.endsWith(suffix, ignoreCase = true)) {
            base = base.dropLast(suffix.length).trimEnd('/')
            break
        }
    }
    return base
}

internal fun bailianModelsEndpoint(apiAddress: String): String = "${dashscopeApiBase(apiAddress)}/api/v1/models"

internal data class BailianModelsPage(val models: List<String>, val total: Int?, val pageNo: Int? = null)

internal fun parseBailianModelsPage(body: String): BailianModelsPage? {
    val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
    val output = root["output"] as? JsonObject ?: return null
    val array = output["models"] as? JsonArray ?: return null
    val models = array.mapNotNull { item ->
        val model = (item as? JsonObject)?.get("model") as? JsonPrimitive
        model?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
    }
    val total = (output["total"] as? JsonPrimitive)?.intOrNull
    if (total != null && total < 0) return null
    val pageNo = output["page_no"]?.let { element ->
        (element as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return null
    }
    return BailianModelsPage(models, total, pageNo)
}

@OptIn(ExperimentalEncodingApi::class)
private fun geminiRequest(bytes: ByteArray, format: String): JsonObject = buildJsonObject {
    putJsonArray("contents") {
        add(buildJsonObject {
            putJsonArray("parts") {
                add(buildJsonObject { put("text", "请准确转写这段音频，只返回转写文字，不要添加说明。") })
                add(buildJsonObject {
                    putJsonObject("inline_data") {
                        put("mime_type", speechMimeType(format))
                        put("data", Base64.encode(bytes))
                    }
                })
            }
        })
    }
}

private fun transcriptionText(config: SpeechConfig, root: JsonObject): String? = when (config.provider) {
    "dashscope" -> when {
        config.model == "qwen3-asr-flash" -> root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
        bailianUsesBase64BodyLimit(config.model) -> (root["text"] as? JsonPrimitive)?.contentOrNull
        else -> (root["output"] as? JsonObject)?.get("text")?.let { (it as? JsonPrimitive)?.contentOrNull }
    }
    "gemini" -> root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject?.get("content")?.jsonObject
        ?.get("parts")?.jsonArray?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }?.joinToString("")
    else -> (root["text"] as? JsonPrimitive)?.contentOrNull
}

internal fun speechAudioLimit(config: SpeechConfig): Int = when (config.provider) {
    "minimax", "siliconflow" -> 50 * 1024 * 1024
    "dashscope" -> when {
        config.model == "qwen-audio-3.0-asr-flash" -> 10 * 1024 * 1024
        bailianUsesBase64BodyLimit(config.model) -> bailianBase64AudioLimit()
        else -> 20 * 1024 * 1024
    }
    "gemini" -> 20 * 1024 * 1024 // Bound inline Base64 memory on mobile.
    else -> 25 * 1024 * 1024
}

internal fun bailianBase64AudioLimit(): Int {
    val encodedBudget = BAILIAN_BASE64_REQUEST_LIMIT_BYTES - BAILIAN_JSON_ENVELOPE_RESERVE_BYTES
    return (encodedBudget / 4) * 3
}

private fun speechMimeType(format: String): String = when (format) {
    "m4a", "mp4" -> "audio/mp4"
    "mp3" -> "audio/mpeg"
    else -> "audio/$format"
}

internal fun speechFailure(code: String, message: String): SpeechTranscriptionException =
    SpeechTranscriptionException(
        code,
        retryable = code == TranscriptionErrorCode.SERVICE_UNAVAILABLE ||
            code == TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED ||
            code == TranscriptionErrorCode.LOCAL_MODEL_CORRUPT,
        message = message,
    )

internal fun transcriptionFailureForHttpStatus(statusCode: Int, responseBody: String): SpeechTranscriptionException {
    val body = responseBody.lowercase()
    val code = when {
        statusCode == 401 || statusCode == 403 -> TranscriptionErrorCode.AUTH_FAILED
        statusCode == 413 || listOf("too large", "size limit", "maximum file").any(body::contains) -> TranscriptionErrorCode.AUDIO_TOO_LARGE
        statusCode == 404 -> TranscriptionErrorCode.MODEL_UNSUPPORTED
        statusCode == 429 || statusCode >= 500 -> TranscriptionErrorCode.SERVICE_UNAVAILABLE
        statusCode in setOf(400, 415, 422) && listOf("model", "unsupported", "modality").any(body::contains) -> TranscriptionErrorCode.MODEL_UNSUPPORTED
        else -> TranscriptionErrorCode.REQUEST_REJECTED
    }
    // Error bodies can contain echoed credentials or user audio/text. Never persist them.
    return speechFailure(code, "Transcription failed (HTTP $statusCode)")
}

internal fun geminiGenerateContentEndpoint(apiAddress: String, model: String): String {
    val base = apiAddress.trim().trimEnd('/').removeSuffix("/v1beta")
    return "$base/v1beta/models/${model.trim()}:generateContent"
}

internal fun speechTranscriptionEndpoint(apiAddress: String): String {
    val base = apiAddress.trim().trimEnd('/').removeSuffix("/chat/completions")
    return if (base.endsWith("/audio/transcriptions")) base else "$base/audio/transcriptions"
}
