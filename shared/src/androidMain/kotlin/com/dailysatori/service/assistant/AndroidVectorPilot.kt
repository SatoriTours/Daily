package com.dailysatori.service.assistant

import android.content.Context
import android.os.Build
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.AssistantLocalVectorIndex
import com.dailysatori.service.assistant.data.LocalVectorModel
import kotlinx.coroutines.*
import java.io.File
import java.security.MessageDigest
import java.nio.ByteBuffer

/** Opt-in only. No application initializer, downloader or public model path. Pass index to the
 * runtime for this driver only after explicit maintenance. The host owns and closes the pilot. */
class AndroidVectorPilot private constructor(val index: AssistantLocalVectorIndex, private val encoder: IdleBgeEncoder) {
    suspend fun maintain(limit: Int = 8): Int = withContext(Dispatchers.IO) { index.maintain(limit) }

    suspend fun close(clear: Boolean = false) = withContext(NonCancellable + Dispatchers.IO) {
        try {
            if (clear) index.clear() else index.releaseOwner()
        } finally { encoder.shutdown() }
    }

    companion object {
        suspend fun open(context: Context, driver: SqlDriver, enabled: Boolean = false): AndroidVectorPilot? {
            if (!enabled || Build.SUPPORTED_ABIS.firstOrNull() != "arm64-v8a") return null
            return withContext(Dispatchers.IO) {
                val root = context.noBackupFilesDir.canonicalFile
                val dir = File(root, "assistant-bge-v1")
                if (dir.canonicalFile != dir) null else verified(driver, dir)
            }
        }

        internal fun verified(driver: SqlDriver, dir: File, idleMs: Long = 30_000): AndroidVectorPilot? {
            return try {
                PinnedBge.checkAssets(dir)
                val encoder = IdleBgeEncoder(idleMs) { PinnedBge(dir) }
                AndroidVectorPilot(AssistantLocalVectorIndex.open(driver, PinnedBge.model, encoder), encoder)
            } catch (_: Exception) {
                null
            }
        }
    }
}

internal class PinnedBge(dir: File) : BgeSession {
    companion object {
        private const val WEIGHTS = "b9837c19ce154ff0726d398ee77abbc03a7faf0476c6f93016c84e531be7ebb5"
        private const val VOCAB = "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c"
        private const val TOKENIZER = "48cea5d44424912a6fd1ea647bf4fe50b55ab8b1e5879c3275f80e339e8fae26"
        val model = LocalVectorModel("$WEIGHTS:ort-1.22.0-int8-cls-cpu", "$VOCAB:$TOKENIZER:zh-wordpiece-v1", 512)

        private fun checked(dir: File, name: String, size: Int, hash: String): ByteArray {
            val file = File(dir, name)
            check(file.isFile && file.canonicalFile == file.absoluteFile && file.length() == size.toLong())
            val bytes = file.inputStream().use { stream ->
                val result = ByteArray(size)
                java.io.DataInputStream(stream).readFully(result)
                check(stream.read() == -1)
                result
            }
            check(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == hash)
            return bytes
        }

        // Large weights never require a whole Java array. A native session consumes the
        // same verified bytes, not a path that could change between verification and use.
        fun readWeights(dir: File, target: ByteBuffer?) {
            val file = File(dir, "model_int8.onnx")
            val size = 23903394
            check(file.isFile && file.canonicalFile == file.absoluteFile && file.length() == size.toLong())
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                if (target != null) {
                    check(target.isDirect && target.remaining() == size)
                    while (target.hasRemaining()) check(input.channel.read(target) > 0)
                    target.flip()
                    digest.update(target)
                } else {
                    val chunk = ByteArray(64 * 1024)
                    var remaining = size
                    while (remaining > 0) {
                        val count = input.read(chunk, 0, minOf(remaining, chunk.size))
                        check(count > 0)
                        digest.update(chunk, 0, count)
                        remaining -= count
                    }
                }
                check(input.read() == -1)
            }
            check(digest.digest().toHexString() == WEIGHTS)
        }

        fun checkAssets(dir: File) {
            checked(dir, "tokenizer.json", 439125, TOKENIZER)
            checked(dir, "vocab.txt", 109540, VOCAB)
            readWeights(dir, null)
        }
    }

    private val tokenizer = ChinesePieces(checked(dir, "vocab.txt", 109540, VOCAB))
    private var handle: Long
    init {
        checked(dir, "tokenizer.json", 439125, TOKENIZER)
        // Load only the fixed packaged JNI library; never a path from the model directory.
        handle = BgeNative.create(dir)
        check(handle != 0L)
    }

    override fun infer(text: String, query: Boolean) = runPieces(tokenizer.tokens(text, query))

    internal fun tokenize(text: String, query: Boolean) = tokenizer.tokens(text, query)

    internal fun runPieces(pieces: LongArray): FloatArray {
        check(handle != 0L)
        val vector = BgeNative.infer(handle, pieces)
        check(vector.size == 512)
        return vector
    }

    override fun close() {
        if (handle != 0L) BgeNative.release(handle)
        handle = 0L
    }
}

private object BgeNative {
    init { System.loadLibrary("daily_bge") }
    @Suppress("unused") // Called synchronously from daily_bge.cpp.
    private fun fillWeights(dir: File, buffer: ByteBuffer) = PinnedBge.readWeights(dir, buffer)
    external fun create(dir: File): Long
    external fun infer(handle: Long, pieces: LongArray): FloatArray
    external fun release(handle: Long)
}

/** Pinned Chinese/ASCII WordPiece subset, not the full tokenizer.json normalizer. Unknown
 * code points map to UNK; never split a supplementary code point into surrogate tokens. */
internal class ChinesePieces(vocab: ByteArray) {
    // Keep original line numbers. Most lines are single characters; only ASCII
    // alphanumerics and their ## continuations participate in greedy splitting.
    private val pages = arrayOfNulls<ShortArray>(256)
    private val supplementary = mutableMapOf<String, Long>()
    private val words = vocab.decodeToString()
    private val offsets = IntArray(8192)
    private val ids = ShortArray(offsets.size)
    private var longest = 0
    private val prefix: LongArray

    init {
        var from = 0
        var id = 0
        var used = 0
        while (from < words.length) {
            val end = words.indexOf('\n', from).let { if (it < 0) words.length else it }
            val ch = words[from]
            if (id in 100..102) check(words.substring(from, end) == when (id) {
                100 -> "[UNK]"
                101 -> "[CLS]"
                else -> "[SEP]"
            })
            if (end == from + 1) {
                val page = ch.code ushr 8
                val block = pages[page] ?: ShortArray(256) { 100 }.also { pages[page] = it }
                block[ch.code and 255] = id.toShort()
            }
            if (end == from + 2 && ch.isHighSurrogate()) supplementary[words.substring(from, end)] = id.toLong()
            val start = if (words.startsWith("##", from)) from + 2 else from
            var last = start
            while (last < end && ascii(words[last])) last++
            if (start < end && last == end) {
                check(++used < offsets.size)
                var pos = bucket(words, start, end, start != from)
                while (offsets[pos] != 0) pos = (pos + 1) and offsets.lastIndex
                offsets[pos] = from + 1
                ids[pos] = id.toShort()
                longest = maxOf(longest, end - start)
            }
            from = end + 1
            id++
        }
        check(id == 21128)
        prefix = tokens("为这个句子生成表示以用于检索相关文章：").let { it.copyOf(it.size - 1) }
    }

    private fun ascii(c: Char) = c.code < 128 && c.isLetterOrDigit()

    private fun bucket(text: String, start: Int, end: Int, continuation: Boolean): Int {
        var hash = if (continuation) 1 else 0
        for (i in start until end) hash = hash * 31 + text[i].code
        return (hash xor (hash ushr 16)) and offsets.lastIndex
    }

    private fun find(text: String, start: Int, end: Int, continuation: Boolean): Int {
        var pos = bucket(text, start, end, continuation)
        while (offsets[pos] != 0) {
            val line = offsets[pos] - 1
            val from = if (continuation) line + 2 else line
            val next = from + end - start
            if (words.startsWith("##", line) == continuation &&
                (next == words.length || words.getOrNull(next) == '\n') &&
                words.regionMatches(from, text, start, end - start)) return ids[pos].toInt()
            pos = (pos + 1) and offsets.lastIndex
        }
        return -1
    }

    fun tokens(text: String, query: Boolean = false): LongArray {
        val lead = if (query) prefix else CLS
        val out = lead.copyOf(minOf(512, lead.size + text.length + 1))
        var count = lead.size
        var i = 0
        while (i < text.length) {
            val ch = text[i++]
            if (ch == ' ' || ch in '\t'..'\r') continue
            require(count < 511)
            if (ascii(ch)) {
                val start = i - 1
                while (i < text.length && ascii(text[i])) i++
                count = split(text, start, i, out, count)
            } else if (ch.isHighSurrogate() && i < text.length && text[i].isLowSurrogate()) {
                out[count++] = supplementary[text.substring(i - 1, i + 1)] ?: 100L
                i++
            } else out[count++] = pages[ch.code ushr 8]?.get(ch.code and 255)?.toLong() ?: 100L
        }
        out[count] = 102L
        return if (count + 1 == out.size) out else out.copyOf(count + 1)
    }

    // If a suffix is unknown the *whole* word is one UNK, even near the limit.
    private fun split(text: String, from: Int, end: Int, out: LongArray, initial: Int): Int {
        var count = initial
        var start = from
        while (start < end && end - from <= 100) {
            var match = -1
            var until = minOf(end, start + longest)
            while (until > start) {
                match = find(text, start, until, start != from)
                if (match >= 0) break
                until--
            }
            if (match < 0) break
            if (count < 511) out[count] = match.toLong()
            count++
            start = until
        }
        if (start != end) {
            out[initial] = 100L
            return initial + 1
        }
        require(count <= 511)
        return count
    }

    private companion object { val CLS = longArrayOf(101) }
}
