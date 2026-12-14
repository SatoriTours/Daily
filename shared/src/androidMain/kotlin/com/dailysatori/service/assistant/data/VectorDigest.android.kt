package com.dailysatori.service.assistant.data

import java.security.MessageDigest

// V68 hashes UTF-8, including lowercase hex for the blob. Preserve that exact byte stream.
internal actual fun vectorSha256(input: String): String =
    MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray()).toHexString()

// One scratch buffer per scan page; no binary payload -> UTF16 hex -> UTF8 copies.
internal actual class PayloadDigest actual constructor(bytes: Int) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val hex = ByteArray(bytes * 2)

    actual fun checksum(prefix: String, blob: ByteArray): String {
        require(hex.size == blob.size * 2)
        var p = 0
        for (b in blob) {
            val value = b.toInt() and 255
            hex[p++] = digits[value ushr 4]
            hex[p++] = digits[value and 15]
        }
        digest.update(prefix.encodeToByteArray())
        return digest.digest(hex).toHexString()
    }

    private companion object {
        val digits = "0123456789abcdef".encodeToByteArray()
    }
}
