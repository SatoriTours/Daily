package com.dailysatori.platform

import com.dailysatori.service.diary.SpeechTranscriptionException
import com.dailysatori.service.diary.TinyAsrFile
import com.dailysatori.service.diary.TranscriptionErrorCode
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TinyAsrModelStoreTest {
    private val payload = "synthetic tinyasr model bytes ".repeat(128).toByteArray()
    private val gzip = gzip(payload)

    private fun spec(
        compressed: ByteArray = gzip,
        unpacked: ByteArray = payload,
        compressedSha: String = sha256(compressed),
        unpackedSha: String = sha256(unpacked),
    ) = TinyAsrFile(
        key = "test", compressedName = "model.bin.gz", unpackedName = "model.bin",
        url = "https://example.invalid/model.bin.gz",
        compressedSize = compressed.size.toLong(), compressedSha256 = compressedSha,
        unpackedSize = unpacked.size.toLong(), unpackedSha256 = unpackedSha, version = 10,
    )

    @Test fun verifiedDownloadUnpacksAtomicallyAndLeavesNoTemporaryFiles() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            val progress = mutableListOf<Float>()
            val store = TinyAsrModelStore(root) { _, destination, onProgress ->
                destination.writeBytes(gzip)
                onProgress(1f)
            }
            val model = spec()
            store.ensure(model) { progress += it }
            val target = store.fileFor(model)
            assertTrue(target.isFile)
            assertTrue(target.readBytes().contentEquals(payload))
            assertTrue(store.verify(model))
            assertTrue(progress.isNotEmpty() && progress.last() == 1f)
            assertEquals(setOf("model.bin"), root.list()!!.toSet())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun corruptDownloadFailsSafelyAndCanRetry() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            var calls = 0
            val store = TinyAsrModelStore(root) { _, destination, _ ->
                calls++
                if (calls == 1) destination.writeBytes(gzip.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() })
                else destination.writeBytes(gzip)
            }
            val model = spec()
            val failure = assertFailsWith<SpeechTranscriptionException> { store.ensure(model) }
            assertEquals(TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, failure.code)
            assertTrue(failure.retryable)
            assertFalse(store.fileFor(model).exists())
            assertTrue(root.list()!!.none { it.endsWith(".download") || it.endsWith(".part") })
            assertFalse(store.verify(model))

            store.ensure(model)
            assertEquals(2, calls)
            assertTrue(store.verify(model))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun corruptUnpackedPayloadIsRejectedEvenWhenCompressedHashMatches() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            val wrongPayload = "other payload".toByteArray()
            val store = TinyAsrModelStore(root) { _, destination, _ ->
                destination.writeBytes(gzip(wrongPayload))
            }
            val model = spec(unpackedSha = sha256(payload))
            val failure = assertFailsWith<SpeechTranscriptionException> { store.ensure(model) }
            assertEquals(TranscriptionErrorCode.LOCAL_MODEL_CORRUPT, failure.code)
            assertTrue(failure.retryable)
            assertFalse(store.fileFor(model).exists())
            assertTrue(root.list()!!.none { it.endsWith(".download") || it.endsWith(".part") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun networkFailureIsRetryableAndExistingCorruptionIsReplaced() = runBlocking {
        val root = createTempDirectory().toFile()
        try {
            val model = spec()
            var fail = true
            val store = TinyAsrModelStore(root) { _, destination, onProgress ->
                if (fail) throw IOException("offline")
                destination.writeBytes(gzip)
                onProgress(1f)
            }
            val failure = assertFailsWith<SpeechTranscriptionException> { store.ensure(model) }
            assertEquals(TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, failure.code)
            assertTrue(failure.retryable)
            assertFalse(store.fileFor(model).exists())

            store.fileFor(model).writeBytes("corrupted local file".toByteArray())
            assertFalse(store.verify(model))
            fail = false
            store.ensure(model)
            assertTrue(store.verify(model))
            assertTrue(store.fileFor(model).readBytes().contentEquals(payload))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
