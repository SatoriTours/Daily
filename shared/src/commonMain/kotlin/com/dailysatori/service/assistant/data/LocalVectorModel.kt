package com.dailysatori.service.assistant.data

import com.dailysatori.service.externalfavorites.sha256Hex
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.sqrt

/** The caller owns this offline-only encoder. Distinguish query and document prefixes. */
fun interface OfflineVectorEncoder {
    suspend fun encode(text: String, query: Boolean): FloatArray
}

/** A live check, not a decision made at enqueue time. Inherited through suspending SAM
 * decorators; an encoder with its own worker must capture it before leaving the caller. */
internal class VectorInferencePermit(private val current: () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<VectorInferencePermit>
    class Revoked : Exception()

    fun verify() {
        if (!current()) throw Revoked()
    }
}

/** Use immutable content revisions, including preprocessing and pooling in the weights revision. */
data class LocalVectorModel(
    val weights: String,
    val tokenizer: String,
    val dimension: Int,
    val window: Int = 128,
    val overlap: Int = 32,
) {
    init {
        require(weights.isNotBlank() && tokenizer.isNotBlank() && weights.length <= 256 && tokenizer.length <= 256)
        require(dimension in 1..2048 && window in 16..1024 && overlap in 0..window / 2)
    }

    internal val fingerprint = sha256Hex("utf16-v1:${weights.length}:$weights:${tokenizer.length}:$tokenizer:$dimension:$window:$overlap")

    internal fun normalize(vector: FloatArray): FloatArray {
        require(vector.size == dimension)
        val length = sqrt(vector.sumOf { it.toDouble() * it })
        require(length.isFinite() && length > 0)
        return FloatArray(dimension) { (vector[it] / length).toFloat() }
    }

    // Little-endian IEEE-754 float32. Bind each payload to the exact slot, not just its length.
    internal fun pack(vector: FloatArray): ByteArray {
        val bytes = ByteArray(dimension * 4)
        var p = 0
        for (value in vector) {
            val bits = value.toBits()
            bytes[p++] = bits.toByte()
            bytes[p++] = (bits ushr 8).toByte()
            bytes[p++] = (bits ushr 16).toByte()
            bytes[p++] = (bits ushr 24).toByte()
        }
        return bytes
    }

    internal fun similarity(query: FloatArray, blob: ByteArray): Double? {
        if (blob.size != dimension * 4 || query.size != dimension) return null
        var dot = 0.0
        var norm = 0.0
        var p = 0
        for (i in query.indices) {
            val bits = (blob[p++].toInt() and 255) or ((blob[p++].toInt() and 255) shl 8) or
                ((blob[p++].toInt() and 255) shl 16) or (blob[p++].toInt() shl 24)
            val value = Float.fromBits(bits).toDouble()
            dot += query[i] * value
            norm += value * value
        }
        return dot.coerceIn(-1.0, 1.0).takeIf { norm in 0.9999..1.0001 && dot.isFinite() }
    }

    internal fun end(text: String, start: Int): Int {
        val limit = minOf(start + window, text.length)
        return if (limit < text.length && text[limit].isLowSurrogate()) limit - 1 else limit
    }
}
