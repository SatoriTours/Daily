package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantHoldoutCorpus as Corpus
import com.dailysatori.service.assistant.data.*
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.io.File

/** Isolated benchmark only. IDs and expected facts are used for auditing after ranking, never for retrieval. */
internal object AssistantVectorComparison {
    private val sources = Corpus.allSources.split(" ")
    private val leadingYear = Regex("""^\s*((?:19|20)\d{2})年(?:的)?""")
    private data class Request(val text: String, val scope: List<String>, val time: LongRange?)
    private data class Hit(val id: String, val field: String, val offset: Int, val score: Double, val text: String)
    private data class Segment(val hit: Hit, val date: Long, val vector: FloatArray)
    private data class Document(val id: String, val date: Long, val fields: Map<String, String>)

    private fun request(q: Corpus.Case, cue: Boolean): Request {
        val year = if (cue) q.year else leadingYear.find(q.question)?.groupValues?.get(1)?.toInt()
        val range = year?.let {
            fun start(y: Int) = Instant.parse("$y-01-01T00:00:00Z").toEpochMilliseconds()
            start(it) until start(it + 1)
        }
        return if (cue) Request(q.cue, q.sources.split(" "), range) else Request(q.question, sources, range)
    }

    private suspend fun baseline(gateway: AssistantDataGateway, input: Request, cue: Boolean): List<Hit> {
        val result = gateway.search(input.text, input.scope, 5, range = input.time.takeIf { cue })
        check(Corpus.canaries.none { it in result.toString() })
        return result.getValue("rows").jsonArray.map {
            val row = it.jsonObject
            fun get(name: String) = row.getValue(name).jsonPrimitive.content
            Hit(get("reference"), get("evidence"), get("offset").toInt(),
                if ("match" in row) 0.0 else 1.0, get("snippet"))
        }
    }

    private fun select(db: AssistantStore, data: AssistantDataGateway, source: String, id: Long? = null): List<Document> {
        val spec = assistantSources.getValue(source)
        val fields = data.searchFields(spec)
        val sql = "SELECT r.id,${spec.expression(spec.order)},${fields.values.joinToString()} FROM ${spec.table} r " +
            "WHERE ${data.exclusions(spec)}" + (id?.let { " AND r.id=$it" } ?: "") + " ORDER BY r.id"
        return db.rows(sql) { row ->
            val values = fields.keys.mapIndexed { i, name -> name to row.getString(i + 2).orEmpty() }.toMap()
            Document("$source/${row.getString(0)}", row.getLong(1)!!, values)
        }
    }

    private fun segments(doc: Document, data: AssistantDataGateway, model: AssistantVectorEncoder): List<Segment> {
        check(doc.id !in Corpus.restricted && Corpus.canaries.none { it in doc.fields.toString() })
        val values = doc.fields.filterValues { it.isNotBlank() }.mapValues { data.redact(it.value) }
        val title = values["title"].orEmpty()
        val prefix = model.tokenizer.tokens(title).take(24)
        val body = values.entries.distinctBy { it.value }.filter { it.key != "title" }.ifEmpty { values.entries.toList() }
        return buildList {
            for ((field, text) in body) {
                val tokens = model.tokenizer.tokens(text)
                check(100 !in tokens && 100 !in prefix)
                var start = 0
                while (start < tokens.size) {
                    val end = minOf(tokens.size, start + 128)
                    val chunk = tokens.subList(start, end)
                    val input = if (field == "title") chunk else prefix + chunk
                    val hit = Hit(doc.id, field, start, 0.0, input.joinToString(","))
                    add(Segment(hit, doc.date, model.encode(input)))
                    if (end == tokens.size) break
                    start += 96
                }
            }
        }
    }

    private fun rank(input: Request, model: AssistantVectorEncoder, entries: List<Segment>): List<Hit> {
        val query = model.query(input.text)
        return entries.asSequence().filter {
            it.hit.id.substringBefore("/") in input.scope && (input.time == null || it.date in input.time)
        }.map { it.hit.copy(score = AssistantVectorEncoder.dot(query, it.vector)) }
            .sortedWith(compareByDescending<Hit> { it.score }.thenBy { it.id }).distinctBy { it.id }.take(5).toList()
    }

    private fun fuse(base: List<Hit>, vector: List<Hit>): List<Hit> {
        fun points(list: List<Hit>, item: Hit): Double {
            val rank = list.indexOfFirst { it.id == item.id } + 1
            return if (rank == 0) 0.0 else 1.0 / (60 + rank)
        }
        val pinned = base.filter { it.score == 1.0 }
        val rest = (base + vector).distinctBy { it.id }.filterNot { it in pinned }
            .sortedByDescending { points(base, it) + points(vector, it) }
        return (pinned + rest).take(5)
    }

    private fun emit(mode: String, q: Corpus.Case, groups: Map<String, List<Hit>>) {
        for ((group, hits) in groups) {
            check(hits.none { it.id in Corpus.restricted || Corpus.canaries.any { key -> key in it.text } })
            val ids = hits.map { it.id }
            println("RESULT " + buildJsonObject {
                put("mode", mode); put("code", q.code); put("group", group)
                put("gold", JsonArray(q.expected.map(::JsonPrimitive)))
                put("hits", JsonArray(ids.map(::JsonPrimitive)))
                put("segments", JsonArray(hits.map {
                    JsonPrimitive("${it.field}:${it.offset}:${it.score}")
                }))
                put("first", ids.firstOrNull() in q.expected)
                put("matched", q.expected.count { it in ids })
                put("all", q.expected.isNotEmpty() && ids.containsAll(q.expected))
            })
        }
    }

    private fun samples(tag: String, us: List<Long>) {
        val sorted = us.sorted()
        fun percentile(p: Int) = sorted[(p * us.size + 99) / 100 - 1]
        println("TIMES $tag n=${us.size} p50=${percentile(50)} p95=${percentile(95)} us=$us")
    }

    private inline fun <T> timed(tag: String, operation: () -> T): T {
        val start = System.nanoTime()
        val result = operation()
        println("TIME $tag us=${(System.nanoTime() - start) / 1000}")
        return result
    }

    private suspend fun series(tag: String, action: suspend (Request) -> List<Hit>) {
        val queries = Corpus.questions.filter { it.follows == null }.map { request(it, false) }
        timed("$tag-first") { action(queries.first()) }
        repeat(3) { action(queries[it]) }
        samples(tag, queries.map {
            val start = System.nanoTime()
            action(it)
            (System.nanoTime() - start) / 1000
        })
    }

    private fun observe(stage: String) {
        val memory = File("/proc/self/status").useLines { lines ->
            lines.filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }.joinToString(" ") { it.replace(Regex("\\s+"), "") }
        }
        val android = System.getProperty("java.vm.name") == "Dalvik"
        val pss = if (android) Class.forName("android.os.Debug").getMethod("getPss").invoke(null) else "NA"
        val cpu = if (android) Class.forName("android.os.Process").getMethod("getElapsedCpuTime").invoke(null) else "NA"
        println("MEM $stage $memory pssKB=$pss cpuMs=$cpu")
    }

    private suspend fun evaluate(data: AssistantDataGateway, encoder: AssistantVectorEncoder, vectors: List<Segment>) {
        val anchors = mutableMapOf<String, String?>()
        val extra = listOf("西码头吊桥是31吨吗", "隔壁砖厂有没有烧到1268摄氏度", "玫瑰保鲜是否必须加盐")
            .mapIndexed { i, text -> Corpus.Case("X$i", text, "", "", "", "") }
        for (q in Corpus.questions + extra) {
            if (q.follows != null) {
                for ((group, id) in anchors) println("FOLLOW ${q.code} $group anchor=$id correct=${id in q.expected}")
                continue
            }
            for (cue in listOf(false, true)) {
                if (cue && q.cue.isEmpty()) continue
                val input = request(q, cue)
                val base = baseline(data, input, cue)
                val vector = rank(input, encoder, vectors)
                val gated = vector.filter { it.score >= 0.65 }
                val groups = mapOf("B" to base, "V" to vector, "H" to fuse(base, vector),
                    "VT" to gated, "HT" to fuse(base, gated))
                if (Corpus.questions.any { it.follows == q.code } && !cue)
                    groups.forEach { (key, hits) -> anchors[key] = hits.firstOrNull()?.id }
                emit(if (cue) "CUE" else "RAW", q, groups)
            }
        }
    }

    private suspend fun incremental(db: AssistantStore, data: AssistantDataGateway, index: AssistantFeatureIndex,
        encoder: AssistantVectorEncoder, segments: MutableList<Segment>) {
        db.exec("UPDATE diary SET content='临时合成样本：明天清早给盆栽浇水。', updated_at=updated_at+1 WHERE id=6")
        timed("B-update") { check(index.processBatch() > 0) }
        timed("V-update") {
            val doc = select(db, data, "diary", 6).single()
            segments.removeAll { it.hit.id == doc.id }
            segments.addAll(segments(doc, data, encoder))
        }
    }

    @JvmStatic fun measure(driver: SqlDriver, dir: File, loader: ClassLoader) = runBlocking<Unit> {
        Corpus.populate(driver)
        val db = AssistantStore(driver)
        val index = AssistantFeatureIndex(driver)
        val data = AssistantDataGateway(driver)
        val pages = db.text("PRAGMA page_count")!!.toLong()
        observe("initial")
        timed("B-build") {
            var batches = 0
            while (index.processBatch() > 0) check(++batches < 100)
            println("V67 batches=$batches postings=${db.text("SELECT count(*) FROM assistant_feature_posting")}")
        }
        println("V67 bytes=${(db.text("PRAGMA page_count")!!.toLong() - pages) * db.text("PRAGMA page_size")!!.toLong()}")
        series("B") { baseline(data, it, false) }
        check(data.semanticBuilds == 0L)
        observe("baseline")
        timed("load") { AssistantVectorEncoder(dir, loader) }.use { encoder ->
            observe("loaded")
            val first = timed("first-inference") { encoder.query(Corpus.questions.first().question) }
            check(first.contentEquals(encoder.query(Corpus.questions.first().question)))
            println("PROBE d=${first.size} prefix=${first.take(5)} self=${AssistantVectorEncoder.dot(first, first)}")
            val entries = timed("V-build") {
                sources.flatMap { select(db, data, it) }.flatMapTo(mutableListOf()) { segments(it, data, encoder) }
            }
            println("INDEX docs=${entries.map { it.hit.id }.distinct().size} n=${entries.size} float32Bytes=${entries.size * 512 * 4}")
            observe("built")
            series("V") { rank(it, encoder, entries) }
            observe("vector")
            series("H") { fuse(baseline(data, it, false), rank(it, encoder, entries)) }
            observe("hybrid")
            entries.forEach { (hit, _, _) -> println("SEG ${hit.id} ${hit.field} ${hit.offset} ${hit.text}") }
            evaluate(data, encoder, entries)
            incremental(db, data, index, encoder, entries)
            observe("end")
        }
        println("VECTOR_DONE")
    }
}
