package com.dailysatori.service.diary

sealed interface TinyAsrModelState {
    data object NotDownloaded : TinyAsrModelState
    data class Downloading(val progress: Float?) : TinyAsrModelState
    data object Ready : TinyAsrModelState
    data class Failed(val errorCode: String) : TinyAsrModelState
}

/**
 * Platform runtime for on-device TinyASR. Implementations must keep audio and transcripts local;
 * network access is limited to downloading the pinned model files listed in [TinyAsrCatalog].
 */
interface TinyAsrRuntime {
    fun libraryVersion(): Int

    fun isSupported(): Boolean = libraryVersion() >= TinyAsrCatalog.LIBRARY_VERSION

    suspend fun modelState(language: String): TinyAsrModelState

    suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)? = null)

    suspend fun deleteModel(language: String)

    suspend fun transcribeFile(
        localPath: String,
        language: String,
        onProgress: ((Float) -> Unit)? = null,
    ): String

    suspend fun transcribeBytes(
        bytes: ByteArray,
        fileName: String,
        language: String,
        onProgress: ((Float) -> Unit)? = null,
    ): String
}
