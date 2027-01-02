package com.dailysatori.platform

import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TinyAsrFile
import com.dailysatori.service.diary.TranscriptionErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Downloads, verifies and atomically unpacks one pinned TinyASR file. */
internal class TinyAsrModelStore(
    private val rootDir: File,
    private val fetch: suspend (TinyAsrFile, File, (Float) -> Unit) -> Unit,
) {
    init {
        check(rootDir.isDirectory || rootDir.mkdirs()) { "Cannot create model directory" }
    }

    fun fileFor(spec: TinyAsrFile): File {
        val root = rootDir.canonicalFile
        val target = File(root, spec.unpackedName).canonicalFile
        require(target.parentFile == root) { "Invalid model path" }
        return target
    }

    fun exists(spec: TinyAsrFile): Boolean = fileFor(spec).isFile

    suspend fun verify(spec: TinyAsrFile): Boolean = withContext(Dispatchers.IO) {
        val file = fileFor(spec)
        file.isFile && file.length() == spec.unpackedSize && sha256(file) == spec.unpackedSha256
    }

    /** Returns true when all files exist and verify; otherwise false without deleting anything. */
    suspend fun allValid(specs: List<TinyAsrFile>): Boolean = specs.all { verify(it) }

    suspend fun ensure(spec: TinyAsrFile, onProgress: (Float) -> Unit = {}) {
        withContext(Dispatchers.IO) {
            val target = fileFor(spec)
            if (verify(spec)) {
                onProgress(1f)
                return@withContext
            }
            target.delete()
            val compressed = File(rootDir, spec.unpackedName + ".download")
            val part = File(rootDir, spec.unpackedName + ".part")
            compressed.delete()
            part.delete()
            var delivered = false
            try {
                onProgress(0f)
                try {
                    fetch(spec, compressed) { progress ->
                        onProgress(progress.coerceIn(0f, 1f) * 0.85f)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: SpeechTranscriptionException) {
                    throw error
                } catch (error: IOException) {
                    throw SpeechTranscriptionException(
                        TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, retryable = true,
                        message = "Model download failed", cause = error,
                    )
                } catch (error: Exception) {
                    throw SpeechTranscriptionException(
                        TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, retryable = true,
                        message = "Model download failed", cause = error,
                    )
                }
                verifyCompressed(spec, compressed)
                onProgress(0.9f)
                unpack(spec, compressed, part)
                onProgress(0.99f)
                if (!part.renameTo(target)) {
                    throw SpeechTranscriptionException(
                        TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true,
                        message = "Model could not be stored",
                    )
                }
                delivered = true
                onProgress(1f)
            } finally {
                compressed.delete()
                part.delete()
                if (!delivered) target.delete()
            }
        }
    }

    suspend fun delete(spec: TinyAsrFile) = withContext(Dispatchers.IO) {
        val target = fileFor(spec)
        target.delete()
        File(rootDir, spec.unpackedName + ".download").delete()
        File(rootDir, spec.unpackedName + ".part").delete()
    }

    private fun verifyCompressed(spec: TinyAsrFile, file: File) {
        if (!file.isFile || file.length() != spec.compressedSize || sha256(file) != spec.compressedSha256) {
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true,
                message = "Downloaded model failed integrity check",
            )
        }
    }

    private fun unpack(spec: TinyAsrFile, compressed: File, part: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            GZIPInputStream(compressed.inputStream().buffered()).use { input ->
                part.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > spec.unpackedSize) {
                            throw SpeechTranscriptionException(
                                TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true,
                                message = "Model is larger than expected",
                            )
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: SpeechTranscriptionException) {
            throw error
        } catch (error: Exception) {
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true,
                message = "Model could not be unpacked", cause = error,
            )
        }
        val actual = digest.digest().toHex()
        if (total != spec.unpackedSize || actual != spec.unpackedSha256 || !part.isFile) {
            throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, retryable = true,
                message = "Unpacked model failed integrity check",
            )
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
