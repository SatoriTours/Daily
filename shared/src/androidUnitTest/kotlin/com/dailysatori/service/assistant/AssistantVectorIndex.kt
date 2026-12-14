package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.*
import java.io.File
import java.security.MessageDigest
import java.util.function.Function
import kotlin.math.abs
import kotlin.math.sqrt

/** Single caller; the benchmark drives the idle timer, never a background service. */
internal class AssistantVectorIndex(driver: SqlDriver, private val dir: File, private val loader: ClassLoader) : AutoCloseable {
    private val db = AssistantStore(driver)
    private val data = AssistantDataGateway(driver)
    private val owner = Any()
    private val entries = linkedMapOf<String, List<Embedding>>()
    private var lastUse = 0L
    private var model: Model? = null
    var loads = 0
        private set
    var builds = 0
        private set
    val size get() = entries.size
    val count get() = entries.values.sumOf { it.size }

    data class Hit(val owner: Any, val key: String, val date: Long, val hash: String, val field: String,
        val start: Int, val end: Int, val score: Double? = null)
    private class Embedding(val hit: Hit, val values: FloatArray)
    private class Doc(val key: String, val date: Long, val fields: Map<String, String>) {
        val hash = MessageDigest.getInstance("SHA-256").digest(fields.map { (name, value) ->
            "$name:${value.length}:$value"
        }.joinToString().toByteArray()).decodeToStringHex()
        val title get() = fields["title"].orEmpty()
        val body get() = when (key.substringBefore('/')) {
            "article" -> "original"
            "book" -> "introduction"
            else -> "content"
        }
    }

    private class Model(dir: File, loader: ClassLoader) : AutoCloseable {
        private val android = System.getProperty("java.vm.name") == "Dalvik"
        private val java = if (android) null else AssistantVectorEncoder(dir, loader)
        private val native = if (!android) null else loader.loadClass("Owned").getConstructor(String::class.java)
            .newInstance(File(dir, "model_int8.onnx").path) as AutoCloseable
        val tokenizer = java?.tokenizer ?: AssistantVectorTokenizer(File(dir, "vocab.txt"))
        val vocab = File(dir, "vocab.txt").readLines()

        @Suppress("UNCHECKED_CAST")
        fun encode(tokens: List<Int>): FloatArray {
            java?.let { return it.encode(tokens) }
            val input = (listOf(101) + tokens + 102).map { it.toLong() }.toLongArray()
            val values = (native as Function<LongArray, FloatArray>).apply(input)
            val norm = sqrt(AssistantVectorEncoder.dot(values, values))
            for (i in values.indices) values[i] = (values[i] / norm).toFloat()
            check(values.size == 512 && abs(AssistantVectorEncoder.dot(values, values) - 1) < 0.00001)
            return values
        }

        override fun close() { java?.close(); native?.close() }
    }

    private fun model(): Model = model ?: Model(dir, loader).also { loads++; model = it }

    fun releaseIdle(): Boolean {
        if (model == null || System.nanoTime() - lastUse < 250_000_000) return false
        close()
        return true
    }

    override fun close() { model?.close(); model = null }

    private fun docs(source: String, key: String? = null, offset: Int = 0): List<Doc> {
        val spec = assistantSources.getValue(source)
        val fields = data.searchFields(spec)
        val scope = if (key == null) "" else " AND r.id=?"
        val args = if (key == null) emptyArray() else arrayOf(key.substringAfter('/'))
        val sql = "SELECT r.id,${spec.expression(spec.order)},${fields.values.joinToString()} FROM ${spec.table} r " +
            "WHERE ${data.exclusions(spec)}$scope ORDER BY r.id LIMIT 32 OFFSET $offset"
        return db.rows(sql, *args) { row ->
            Triple("$source/${row.getString(0)}", row.getLong(1)!!,
                fields.keys.mapIndexed { i, name -> name to row.getString(i + 2).orEmpty() }.toMap())
        }.map { (id, date, values) ->
            Doc(id, date, values.filterValues { it.isNotBlank() }.mapValues { data.redact(it.value) })
        }
    }

    private fun current(key: String) = docs(key.substringBefore('/'), key).singleOrNull()

    fun build(afterBatch: (Int) -> Unit = {}) {
        check(builds == 0)
        for (source in AssistantFeatureIndex.sources) {
            var offset = 0
            do {
                val batch = docs(source, offset = offset)
                batch.forEach { entries[it.key] = encode(it) }
                offset += batch.size
                if (batch.isNotEmpty()) afterBatch(size)
            } while (batch.size == 32)
        }
        builds++
        lastUse = System.nanoTime()
    }

    fun refresh(key: String) {
        val doc = current(key)
        if (doc == null) entries.remove(key) else entries[key] = encode(doc)
        lastUse = System.nanoTime()
    }

    private fun encode(doc: Doc): List<Embedding> = buildList {
        val runtime = model()
        val title = runtime.tokenizer.tokens(doc.title).take(24)
        val fields = doc.fields.entries.distinctBy { it.value }.filter { it.key != "title" }.ifEmpty { doc.fields.entries.toList() }
        for ((name, text) in fields) {
            val tokens = runtime.tokenizer.tokens(text)
            val offsets = IntArray(tokens.size + 1)
            var pos = 0
            for ((i, token) in tokens.withIndex()) {
                val piece = runtime.vocab[token].removePrefix("##")
                while (text.getOrNull(pos)?.isWhitespace() == true) pos++
                check(token != 100 && text.startsWith(piece, pos))
                offsets[i] = pos
                pos += piece.length
            }
            offsets[tokens.size] = text.length
            var start = 0
            while (start < tokens.size) {
                val end = minOf(tokens.size, start + 128)
                val input = (if (name == "title") emptyList() else title) + tokens.subList(start, end)
                val hit = Hit(owner, doc.key, doc.date, doc.hash, name, offsets[start], offsets[end])
                add(Embedding(hit, runtime.encode(input)))
                if (end == tokens.size) break
                start += 96
            }
        }
    }

    fun reference(key: String, offset: Int = 0): Hit? {
        val doc = current(key) ?: return null
        val text = doc.fields[doc.body] ?: return null
        if (offset !in text.indices) return null
        return Hit(owner, key, doc.date, doc.hash, doc.body, offset, minOf(text.length, offset + 1200))
    }

    fun read(hit: Hit): String? {
        if (hit.owner !== owner) return null
        val doc = current(hit.key) ?: return null
        if (hit.date != doc.date || hit.hash != doc.hash) return null
        val text = doc.fields[hit.field]?.substring(hit.start, hit.end) ?: return null
        return if (doc.title.isEmpty()) text else "《${doc.title}》$text"
    }

    fun packet(hits: List<Hit>): String? = db.transactionWithResult {
        if (hits.isEmpty()) return@transactionWithResult null
        hits.map { hit ->
            val current = read(hit) ?: return@transactionWithResult null
            "${hit.key}:${hit.field}@${hit.start} $current"
        }.joinToString("\n")
    }

    fun search(question: String, allowed: (String, Long) -> Boolean = { _, _ -> true }): List<Hit> {
        if (builds == 0) build()
        val runtime = model()
        val query = runtime.encode(runtime.tokenizer.tokens("为这个句子生成表示以用于检索相关文章：" + question))
        val hits = entries.values.asSequence().mapNotNull { segments ->
            val first = segments.firstOrNull()?.hit ?: return@mapNotNull null
            if (!allowed(first.key, first.date)) return@mapNotNull null
            segments.map { it.hit.copy(score = AssistantVectorEncoder.dot(query, it.values)) }.maxByOrNull { it.score!! }
        }.sortedWith(compareByDescending<Hit> { it.score }.thenBy { it.key })
            .take(20).filter { read(it) != null }.take(5).toList()
        lastUse = System.nanoTime()
        return hits
    }
}

private fun ByteArray.decodeToStringHex(): String = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
