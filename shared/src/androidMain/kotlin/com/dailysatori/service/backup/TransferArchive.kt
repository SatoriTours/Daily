package com.dailysatori.service.backup

import com.dailysatori.platform.FileManager
import com.dailysatori.service.security.DatabaseKey
import com.dailysatori.service.security.DatabaseKeyStore
import java.io.File
import kotlinx.serialization.json.Json

/** Transport and rollback use the authenticated streaming backup format, never legacy GCM. */
internal class TransferArchive(private val files: FileManager, private val keys: DatabaseKeyStore) {
    fun pack(content: File, output: File, key: String, progress: (Double) -> Unit) {
        val zip = File(output.parentFile, "payload.zip")
        try {
            transferStep(TransferExportStage.COMPRESSION) {
                val entries = files.listFilesRecursively(content.path)
                require(entries.size in 1..100_000 && entries.sumOf { File(it).length() } <= MAX_BYTES)
                files.createZip(content.path, zip.path, entries) { progress(it / 2) }
            }
            transferStep(TransferExportStage.ENCRYPTION) {
                files.encryptFile(zip.path, output.path, key) { progress(0.5 + it / 2) }
                require(output.length() in 73..MAX_BYTES)
            }
        } catch (failure: Throwable) {
            runCatching { zip.delete() }
            throw failure
        }
        check(zip.delete())
    }

    fun unpack(input: File, target: File, key: String, progress: (Double) -> Unit) {
        check(!target.exists() && target.mkdirs())
        val zip = File(target.parentFile, "unpack.zip")
        try {
            decrypt(input, zip, key) { progress(it / 2) }
            files.extractZip(zip.path, target.path) { progress(0.5 + it / 2) }
        } finally { zip.delete() }
    }

    private fun decrypt(input: File, zip: File, key: String, progress: (Double) -> Unit) {
        require(input.length() in 73..MAX_BYTES)
        input.inputStream().use { stream ->
            val magic = ByteArray(4)
            java.io.DataInputStream(stream).readFully(magic)
            require(magic.contentEquals("DSB3".toByteArray()))
        }
        files.decryptFile(input.path, zip.path, key, progress)
    }

    fun protect(content: File, safe: File) {
        check(safe.mkdirs())
        val secret = DatabaseKey.generate()
        val envelope = safe.resolve("key")
        envelope.writeBytes(keys.wrap(secret))
        val payload = safe.resolve("data")
        pack(content, payload, secret.portableJson()) {}
        // Read back from storage, including the Keystore envelope, before committing.
        val verified = File(safe.parentFile, "verify.zip")
        try { decrypt(payload, verified, readKey(safe)) {} } finally { verified.delete() }
    }

    fun open(safe: File, target: File, progress: (Double) -> Unit) =
        unpack(safe.resolve("data"), target, readKey(safe), progress)

    private fun readKey(safe: File): String {
        val file = safe.resolve("key")
        require(file.length() == 93L)
        return keys.unwrap(file.readBytes()).portableJson()
    }

    companion object { const val MAX_BYTES = 32L shl 30 }
}

/** Seal the prepared tree across the process boundary, before SQLite can change any page. */
internal fun transferHashes(files: FileManager, prepared: File): String {
    val hashes = files.listFilesRecursively(prepared.path).associate { path ->
        File(path).relativeTo(prepared).invariantSeparatorsPath to files.sha256(path)
    }
    return Json.encodeToString(hashes.toSortedMap().toMap())
}
