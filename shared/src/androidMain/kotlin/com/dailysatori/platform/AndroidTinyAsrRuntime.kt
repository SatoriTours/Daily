package com.dailysatori.platform

import android.content.Context
import io.ktor.client.statement.bodyAsChannel
import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TinyAsrCatalog
import com.dailysatori.service.diary.TinyAsrFile
import com.dailysatori.service.diary.TinyAsrModelInfo
import com.dailysatori.service.diary.TinyAsrModelState
import com.dailysatori.service.diary.TinyAsrRuntime
import com.dailysatori.service.diary.TranscriptionErrorCode
import com.dailysatori.service.diary.localNoSpeechFailure
import com.dailysatori.service.diary.speechFailure
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext

private object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_jni")
    }

    external fun nativeVersion(): Int
    external fun nativeLoad(asrPath: String, vadPath: String, paraPath: String): Long
    external fun nativeFree(handle: Long)

    external fun nativeFileNew(modelHandle: Long, language: String): Long
    external fun nativeFilePush(fileHandle: Long, samples: FloatArray, length: Int)
    external fun nativeFileFinish(fileHandle: Long)
    external fun nativeFileNext(fileHandle: Long): String?
    external fun nativeFileProgress(fileHandle: Long): Float
    external fun nativeFileFree(fileHandle: Long)
}

private class ModelLoadFailure(cause: Throwable? = null) : Exception("Local speech model could not be loaded", cause)

class AndroidTinyAsrRuntime(private val context: Context) : TinyAsrRuntime {
    private val modelDir = File(context.noBackupFilesDir, "tinyasr_models")
    private val modelMutex = Mutex()
    private val transcribeMutex = Mutex()
    private var loaded: LoadedModel? = null

    private val downloadClient by lazy {
        HttpClient(OkHttp) {
            followRedirects = true
            install(HttpTimeout) {
                requestTimeoutMillis = 15 * 60_000L
                connectTimeoutMillis = 20_000L
                socketTimeoutMillis = 60_000L
            }
        }
    }

    private val store = TinyAsrModelStore(modelDir) { spec, destination, onProgress ->
        downloadTo(spec, destination, onProgress)
    }

    override fun libraryVersion(): Int = runCatching { TinyAsrNative.nativeVersion() }.getOrDefault(0)

    override suspend fun modelState(language: String): TinyAsrModelState {
        val model = TinyAsrCatalog.model(language)
            ?: return TinyAsrModelState.Failed(TranscriptionErrorCode.MODEL_UNSUPPORTED)
        return try {
            withContext(Dispatchers.IO) {
                val specs = TinyAsrCatalog.filesFor(model.id)
                val existing = specs.filter { store.exists(it) }
                if (existing.isEmpty()) return@withContext TinyAsrModelState.NotDownloaded
                if (existing.any { !store.verify(it) }) {
                    return@withContext TinyAsrModelState.Failed(TranscriptionErrorCode.LOCAL_MODEL_CORRUPT)
                }
                if (specs.all { store.exists(it) }) TinyAsrModelState.Ready else TinyAsrModelState.NotDownloaded
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TinyAsrModelState.Failed(TranscriptionErrorCode.LOCAL_MODEL_CORRUPT)
        }
    }

    override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) {
        val model = TinyAsrCatalog.model(language)
            ?: throw speechFailure(TranscriptionErrorCode.MODEL_UNSUPPORTED, "Unsupported local speech model")
        modelMutex.withLock {
            val specs = TinyAsrCatalog.filesFor(model.id)
            val total = specs.sumOf { it.compressedSize }.coerceAtLeast(1L)
            var completed = 0L
            for (spec in specs) {
                if (!store.verify(spec)) {
                    store.ensure(spec) { fraction ->
                        val done = completed + (spec.compressedSize * fraction.coerceIn(0f, 1f)).toLong()
                        onProgress?.invoke((done.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
                completed += spec.compressedSize
                onProgress?.invoke((completed.toFloat() / total).coerceIn(0f, 1f))
            }
            onProgress?.invoke(1f)
        }
    }

    override suspend fun deleteModel(language: String) {
        val model = TinyAsrCatalog.model(language) ?: return
        transcribeMutex.withLock {
            modelMutex.withLock {
                if (loaded?.language == language) freeLoaded()
                store.delete(model.file)
            }
        }
    }

    override suspend fun transcribeFile(
        localPath: String,
        language: String,
        onProgress: ((Float) -> Unit)?,
    ): String {
        val model = TinyAsrCatalog.model(language)
            ?: throw speechFailure(TranscriptionErrorCode.MODEL_UNSUPPORTED, "Unsupported local speech model")
        ensureModel(model.id)
        return transcribeMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    transcribeOnce(localPath, model, onProgress)
                } catch (failure: ModelLoadFailure) {
                    // Corrupted files are deleted and fetched again once before surfacing a retryable error.
                    modelMutex.withLock {
                        if (loaded?.language == model.languageCode) freeLoaded()
                        TinyAsrCatalog.filesFor(model.id).forEach { store.delete(it) }
                    }
                    ensureModel(model.id)
                    try {
                        transcribeOnce(localPath, model, onProgress)
                    } catch (second: ModelLoadFailure) {
                        freeLoaded()
                        throw SpeechTranscriptionException(
                            TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true,
                            message = "Local speech model could not be loaded", cause = second,
                        )
                    }
                }
            }
        }
    }

    override suspend fun transcribeBytes(
        bytes: ByteArray,
        fileName: String,
        language: String,
        onProgress: ((Float) -> Unit)?,
    ): String {
        val extension = fileName.substringAfterLast('.', "wav").lowercase()
            .takeIf { it in setOf("wav", "mp3", "m4a", "mp4", "aac", "ogg", "flac", "webm") } ?: "wav"
        val temp = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "tinyasr_test").apply { mkdirs() }
            File.createTempFile("audio_", ".$extension", dir).also { it.writeBytes(bytes) }
        }
        try {
            return transcribeFile(temp.absolutePath, language, onProgress)
        } finally {
            withContext(Dispatchers.IO) { temp.delete() }
        }
    }

    private suspend fun transcribeOnce(
        localPath: String,
        model: TinyAsrModelInfo,
        onProgress: ((Float) -> Unit)?,
    ): String {
        val modelHandle = ensureLoaded(model)
        val fileHandle = try {
            TinyAsrNative.nativeFileNew(modelHandle, model.languageCode)
        } catch (error: UnsatisfiedLinkError) {
            throw localEngineFailure(error)
        } catch (error: Exception) {
            throw ModelLoadFailure(error)
        }
        if (fileHandle == 0L) throw ModelLoadFailure()
        val words = StringBuilder()
        fun appendPiece(json: String) {
            val array = runCatching { Json.parseToJsonElement(json) as? JsonArray }.getOrNull() ?: return
            for (element in array) {
                val word = element as? JsonObject ?: continue
                val text = (word["text"] as? JsonPrimitive)?.contentOrNull ?: continue
                val join = (word["join"] as? JsonPrimitive)?.booleanOrNull == true
                if (!join && words.isNotEmpty() && !words.last().isWhitespace() && text.firstOrNull()?.isWhitespace() != true) {
                    words.append(' ')
                }
                words.append(text)
            }
        }
        fun drain() {
            while (true) {
                val piece = try {
                    TinyAsrNative.nativeFileNext(fileHandle)
                } catch (error: UnsatisfiedLinkError) {
                    throw localEngineFailure(error)
                } catch (error: Exception) {
                    throw SpeechTranscriptionException(
                        TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = true,
                        message = "Local transcription failed", cause = error,
                    )
                } ?: break
                appendPiece(piece)
                val progress = runCatching { TinyAsrNative.nativeFileProgress(fileHandle) }.getOrDefault(-1f)
                if (progress >= 0f) onProgress?.invoke(progress.coerceIn(0f, 1f))
            }
        }
        try {
            val runningJob = coroutineContext[Job]
            AndroidAudioDecoder.decode(localPath, { runningJob?.isActive == true }) { samples, count ->
                try {
                    TinyAsrNative.nativeFilePush(fileHandle, samples, count)
                } catch (error: UnsatisfiedLinkError) {
                    throw localEngineFailure(error)
                } catch (error: Exception) {
                    throw SpeechTranscriptionException(
                        TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = true,
                        message = "Local transcription failed", cause = error,
                    )
                }
                drain()
            }
            try {
                TinyAsrNative.nativeFileFinish(fileHandle)
            } catch (error: UnsatisfiedLinkError) {
                throw localEngineFailure(error)
            }
            drain()
        } finally {
            runCatching { TinyAsrNative.nativeFileFree(fileHandle) }
        }
        val text = words.toString().trim()
        if (text.isBlank()) throw localNoSpeechFailure()
        onProgress?.invoke(1f)
        return text
    }

    private fun ensureLoaded(model: TinyAsrModelInfo): Long {
        loaded?.let { if (it.language == model.languageCode) return it.handle }
        freeLoaded()
        val specs = TinyAsrCatalog.filesFor(model.id)
        val asr = specs.firstOrNull { it.key.startsWith("asr_") } ?: throw ModelLoadFailure()
        val vad = specs.firstOrNull { it.key == TinyAsrCatalog.vadFile.key } ?: throw ModelLoadFailure()
        val para = specs.firstOrNull { it.key == TinyAsrCatalog.paraFile.key } ?: throw ModelLoadFailure()
        val handle = try {
            TinyAsrNative.nativeLoad(
                store.fileFor(asr).absolutePath,
                store.fileFor(vad).absolutePath,
                store.fileFor(para).absolutePath,
            )
        } catch (error: UnsatisfiedLinkError) {
            throw localEngineFailure(error)
        } catch (error: Exception) {
            throw ModelLoadFailure(error)
        }
        if (handle == 0L) throw ModelLoadFailure()
        loaded = LoadedModel(model.languageCode, handle)
        return handle
    }

    private fun freeLoaded() {
        val current = loaded ?: return
        loaded = null
        runCatching { TinyAsrNative.nativeFree(current.handle) }
    }

    private fun localEngineFailure(cause: Throwable) = SpeechTranscriptionException(
        TranscriptionErrorCode.LOCAL_ENGINE_FAILED, retryable = false,
        message = "Local speech engine is unavailable", cause = cause,
    )

    private suspend fun downloadTo(spec: TinyAsrFile, destination: File, onProgress: (Float) -> Unit) {
        val client = downloadClient
        destination.parentFile?.mkdirs()
        client.prepareGet(spec.url).execute { response ->
            if (!response.status.isSuccess()) throw IOException("Model download failed")
            val total = response.contentLength()?.takeIf { it > 0 } ?: spec.compressedSize
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var downloaded = 0L
            destination.outputStream().buffered().use { output ->
                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
                    if (downloaded > spec.compressedSize) throw IOException("Model download is larger than expected")
                    onProgress(if (total > 0) downloaded.toFloat() / total else 0f)
                }
            }
            if (downloaded != spec.compressedSize) throw IOException("Model download size mismatch")
        }
    }

    private data class LoadedModel(val language: String, val handle: Long)
}
