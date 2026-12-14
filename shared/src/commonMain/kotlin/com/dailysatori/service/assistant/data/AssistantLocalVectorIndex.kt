package com.dailysatori.service.assistant.data

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Local candidates only. Off the UI thread, explicitly open one owner per database.
 * Reopening fences previous handles; callers still own the lifetime of the encoder.
 * This is not a model tool, an authorization grant or a source of answer evidence. */
class AssistantLocalVectorIndex private constructor(
    private val db: AssistantStore,
    private val model: LocalVectorModel,
    private val encoder: OfflineVectorEncoder,
    private val generation: String,
) {
    private val gateway = AssistantDataGateway(db.connection)
    private val redactor = AssistantCredentialRedactor(db.connection)
    private val gate = Mutex()
    private val identity = Any()

    internal fun belongsTo(driver: SqlDriver) = db.connection === driver
    internal fun liveGeneration(): String? = generation.takeIf { cursor() != null }
    internal fun stamp(hit: Hit) = "$generation:${hit.record}"
    internal fun releaseOwner() {
        db.exec("UPDATE $OWNER SET generation='' WHERE generation=?", generation)
    }

    class Hit internal constructor(
        val source: String, val id: String, val field: String,
        /** UTF-16 offset in the redacted field, not a byte or token offset. */
        val offset: Int, val score: Double,
        internal val owner: Any, internal val record: Long, internal val dates: LongRange,
    )

    private data class Key(val source: String, val id: String)
    private data class Part(val field: String, val offset: Int, val text: String)
    private data class Document(val version: Long, val created: Long, val fields: Map<String, String>) {
        val signature by lazy { vectorSha256(fields.entries.joinToString("") { (name, text) -> "$name:${text.length}:$text" }) }
    }
    private data class Record(val number: Long, val version: Long, val signature: String, val position: Int, val ready: Boolean) {
        fun matches(doc: Document) = version == doc.version && signature == doc.signature
    }
    private data class Cursor(val source: Int, val after: Long)
    private data class Job(val key: Key, val cursor: Cursor)

    companion object {
        private val sources = AssistantFeatureIndex.sources
        private const val MAX_BYTES = 524288
        private const val PAGE = 32
        private const val OWNER = "assistant_vector_owner"
        private const val RECORD = "assistant_vector_record"
        private const val SEGMENT = "assistant_vector_segment"

        /** Explicit acquisition, never from app startup. One active generation, even across driver instances. */
        fun open(driver: SqlDriver, model: LocalVectorModel, encoder: OfflineVectorEncoder): AssistantLocalVectorIndex {
            val db = AssistantStore(driver)
            val generation = db.transactionWithResult {
                if (db.text("SELECT model_hash FROM $OWNER WHERE id=1") != model.fingerprint) {
                    db.exec("DELETE FROM $SEGMENT")
                    db.exec("DELETE FROM $RECORD")
                    db.exec("DELETE FROM $OWNER")
                }
                db.exec("INSERT OR IGNORE INTO $OWNER VALUES(1,'',?,0,?)", model.fingerprint, Long.MIN_VALUE)
                db.exec("UPDATE $OWNER SET generation=lower(hex(randomblob(16))) WHERE id=1")
                checkNotNull(db.text("SELECT generation FROM $OWNER WHERE id=1"))
            }
            return AssistantLocalVectorIndex(db, model, encoder, generation)
        }
    }

    private fun cursor() = db.rows("SELECT source_no,last_row FROM $OWNER WHERE id=1 AND generation=? AND model_hash=?",
        generation, model.fingerprint) { Cursor(it.getLong(0)!!.toInt(), it.getLong(1)!!) }.singleOrNull()

    /** Clear also disables this generation. A stale owner must never clear its successor. */
    fun clear() = db.transaction {
        if (cursor() != null) {
            db.exec("DELETE FROM $SEGMENT")
            db.exec("DELETE FROM $RECORD")
            db.exec("DELETE FROM $OWNER")
        }
    }

    /** Invalidate exactly this indexed revision; a later sweep rebuilds it if still visible. */
    fun invalidate(hit: Hit) {
        if (hit.owner !== identity) return
        db.exec("""DELETE FROM $RECORD WHERE id=? AND source=? AND record_id=?
            AND EXISTS (SELECT 1 FROM $OWNER WHERE generation=?)""", hit.record, hit.source, hit.id, generation)
    }

    // A pre-backfill row can disappear without a V67 work deletion. Such records are already
    // unreachable through the source join. Physically reclaim at most one page per call.
    private fun finishPass(): Int = db.transactionWithResult {
        if (cursor() == null) return@transactionWithResult 0
        for (source in sources) {
            val removed = db.connection.execute(null, """DELETE FROM $RECORD WHERE id IN (
                SELECT v.id FROM $RECORD v WHERE v.source=? AND NOT EXISTS (
                    SELECT 1 FROM $source r WHERE r.id=v.record_id) LIMIT $PAGE)""", 1) {
                bindString(0, source)
            }.value
            if (removed > 0) return@transactionWithResult 1
        }
        db.exec("UPDATE $OWNER SET source_no=0,last_row=? WHERE generation=?", Long.MIN_VALUE, generation)
        0
    }

    private fun record(key: Key) = db.rows(
        "SELECT id,version,signature,position,ready FROM $RECORD WHERE source=? AND record_id=?", key.source, key.id
    ) { Record(it.getLong(0)!!, it.getLong(1)!!, it.getString(2)!!, it.getLong(3)!!.toInt(), it.getLong(4)!! == 1L) }
        .singleOrNull()

    // Never slice before redaction: a token or URL may straddle a boundary. Oversized records
    // are skipped rather than indexing an unsafe prefix. Work identity 0 covers pre-backfill V67 rows.
    private inner class Projection(spec: AssistantSource) {
        private val fields = gateway.searchFields(spec)
        private val size = fields.values.joinToString("+") { "coalesce(length(CAST($it AS BLOB)),0)" }
        private val select = "SELECT coalesce(w.version,0),r.created_at,${fields.values.joinToString()}"
        private val from = """FROM ${spec.table} r LEFT JOIN assistant_feature_work w
            ON w.source=? AND w.record_id=CAST(r.id AS TEXT)"""
        private val visible = "${gateway.exclusions(spec)} AND ($size) <= $MAX_BYTES"
        private val where = "WHERE r.id=? AND $visible"
        val document = "$select $from $where"
        val maintenance = """$select,v.id,v.version,v.signature,v.position,v.ready $from
            JOIN $OWNER o ON o.id=1 AND o.generation=? AND o.model_hash=? AND o.source_no=? AND o.last_row=?
            LEFT JOIN $RECORD v ON v.source=? AND v.record_id=CAST(r.id AS TEXT)
            $where"""
        val validated = """$select,v.signature,s.checksum,s.embedding $from
            JOIN $RECORD v ON v.id=? AND v.source=? AND v.record_id=CAST(r.id AS TEXT)
            JOIN $SEGMENT s ON s.record=v.id AND s.field=? AND s.offset_utf16=?
            $where AND v.ready=1
            AND v.version=coalesce(w.version,0) AND typeof(s.embedding)='blob' AND length(s.embedding)=?"""
        val signatureColumn = fields.size + 2
        fun contenders(count: Int) = """$select,v.signature,v.id,v.record_id $from
            JOIN $RECORD v ON v.source=? AND v.record_id=CAST(r.id AS TEXT)
            WHERE r.id IN (${List(count) { "?" }.joinToString()}) AND $visible
            AND v.ready=1 AND v.version=coalesce(w.version,0)"""

        fun read(row: app.cash.sqldelight.db.SqlCursor, scrub: (String) -> String): Document {
            var column = 2
            val values = fields.keys.associateWith { scrub(row.getString(column++).orEmpty()) }
            return Document(row.getLong(0)!!, row.getLong(1) ?: 0L, values)
        }
    }

    // Only SQL and column names survive a call. Never share a visibility result or body.
    private val projections = sources.associateWith { lazy { Projection(assistantSources.getValue(it)) } }

    private fun document(key: Key, scrub: (String) -> String): Document? {
        val view = projections.getValue(key.source).value
        return db.rows(view.document, key.source, key.id) { view.read(it, scrub) }.singleOrNull()
    }

    private fun stillCurrent(key: Key, from: Cursor, prior: Record?, doc: Document?): Boolean {
        // Deleted and excluded rows are expected during reconciliation. Absence alone
        // cannot prove the cursor/owner or the previous record still matches.
        if (doc == null) return cursor() == from && record(key) == prior && document(key, redactor.snapshot()) == null
        val view = projections.getValue(key.source).value
        val scrub = redactor.snapshot()
        return db.rows(view.maintenance, key.source, generation, model.fingerprint, from.source, from.after,
            key.source, key.id) { row ->
            val c = view.signatureColumn
            val state = row.getLong(c)?.let { id ->
                Record(id, row.getLong(c + 1)!!, row.getString(c + 2)!!, row.getLong(c + 3)!!.toInt(),
                    row.getLong(c + 4)!! == 1L)
            }
            prior == state && view.read(row, scrub) == doc
        }.singleOrNull() == true
    }

    private fun parts(doc: Document) = sequence {
        for ((field, text) in doc.fields) {
            var offset = 0
            while (offset < text.length) {
                val end = model.end(text, offset)
                val body = text.substring(offset, end)
                if (body.isNotBlank()) yield(Part(field, offset, body))
                if (end == text.length) break
                offset = end - model.overlap
                if (text[offset].isLowSurrogate()) offset--
            }
        }
    }

    // Keyset sweep also reconciles indirect changes (tags, redaction settings and upstream
    // permissions) that do not necessarily replace a V67 work row. Never advance V67's cursor.
    private fun next(from: Cursor): Job? {
        for (i in from.source until sources.size) {
            val source = sources[i]
            val mark = if (i == from.source) from.after else Long.MIN_VALUE
            val sql = "SELECT rowid,id FROM $source WHERE rowid>? ORDER BY rowid LIMIT 1"
            val job = db.rows(sql, mark) { Job(Key(source, it.getString(1)!!), Cursor(i, it.getLong(0)!!)) }
            if (job.isNotEmpty()) return job.first()
        }
        return null
    }

    private suspend fun encodeCurrent(text: String, query: Boolean, current: () -> Boolean): FloatArray? {
        val permit = VectorInferencePermit { db.transactionWithResult { current() } }
        return try {
            withContext(permit) {
                permit.verify()
                currentCoroutineContext().ensureActive()
                encoder.encode(text, query)
            }
        } catch (_: VectorInferencePermit.Revoked) {
            null
        }
    }

    /** The lifetime is one supplement, not one plan, owner, session or hit. Reuse only
     * the normalized query, never the caller's authority or a document snapshot. */
    internal inner class Lookup internal constructor(val input: String, val permitted: () -> Boolean) {
        private var embedding: FloatArray? = null
        private var ended = false

        suspend fun vector(): FloatArray? {
            fun current() = !ended && cursor() != null && permitted() && gateway.redact(input) == input
            embedding?.let { return if (db.transactionWithResult { current() }) it else null }
            if (ended) return null
            return model.normalize(encodeCurrent(input, true, ::current) ?: return null).also { embedding = it }
        }

        fun finish() {
            ended = true
            embedding?.fill(0f)
            embedding = null
        }

        suspend fun search(source: String, dates: LongRange) = scan(this, setOf(source), dates, 5)
        suspend fun confirms(hit: Hit, body: String, parts: Pair<String, String>) =
            confirmsParts(this, hit, body, parts)
    }

    internal suspend fun <T> lookup(input: String, permitted: () -> Boolean, block: suspend (Lookup) -> T): T {
        val lookup = Lookup(input, permitted)
        return try { block(lookup) } finally { lookup.finish() }
    }

    /** A unique lexical witness is not a vector hit. Veto it unless object and
     * operation independently prefer their own slots over the crossed assignment. */
    internal suspend fun confirmsInstance(question: String, category: String, noun: String, action: String,
        steps: String, current: () -> Boolean, title: String = noun + action, goal: String = action,
        lookup: Lookup? = null): Boolean = gate.withLock {
        check(db.connection.currentTransaction() == null)
        fun valid() = cursor() != null && current() && gateway.redact(question) == question
        suspend fun part(text: String, query: Boolean = false): FloatArray? =
            encodeCurrent(text, query) { valid() && gateway.redact(text) == text }?.let(model::normalize)
        fun score(a: FloatArray, b: FloatArray) = a.indices.sumOf { a[it].toDouble() * b[it] }
        if (!valid() || lookup != null && lookup.input != question) return@withLock false
        val subject = part(category, true) ?: return@withLock false
        val member = part(noun) ?: return@withLock false
        val operation = part(action) ?: return@withLock false
        val affinity = score(subject, member)
        if (affinity < 0.50 || affinity - score(subject, operation) < 0.04) return@withLock false
        val verb = part(goal, true) ?: return@withLock false
        val direct = score(verb, operation)
        if (direct < 0.50 || direct - score(verb, member) < 0.04) return@withLock false
        val input = (if (lookup == null) part(question, true) else lookup.vector()) ?: return@withLock false
        val heading = part(title) ?: return@withLock false
        val instructions = part(steps) ?: return@withLock false
        score(input, heading) >= 0.40 && score(input, instructions) >= 0.32 && db.transactionWithResult { valid() }
    }

    private suspend fun confirmsParts(lookup: Lookup, hit: Hit, body: String, parts: Pair<String, String>): Boolean = gate.withLock {
        fun current(): Boolean {
            if (hit.owner !== identity || cursor() == null || !lookup.permitted()) return false
            val scrub = redactor.snapshot()
            return scrub(lookup.input) == lookup.input && readCurrent(hit, scrub) == body
        }
        val query = lookup.vector() ?: return@withLock false
        suspend fun matches(part: String, minimum: Double): Boolean {
            val vector = model.normalize(encodeCurrent(part, false, ::current) ?: return false)
            return query.indices.sumOf { query[it].toDouble() * vector[it] } >= minimum
        }
        matches(parts.first, 0.40) && matches(parts.second, 0.32) && db.transactionWithResult { current() }
    }

    /** One bounded slice. Drain until zero to finish a pass; call again after mutations.
     * An interrupted slice resumes at the last atomically committed window. Changes behind
     * the cursor (including restored permissions) are reconciled by the next full pass;
     * search and read always check visibility independently of maintenance. */
    suspend fun maintain(limit: Int = 8): Int = gate.withLock {
        require(limit in 1..32)
        check(db.connection.currentTransaction() == null)
        val context = currentCoroutineContext()
        context.ensureActive()
        val from = cursor() ?: return@withLock 0
        val job = next(from) ?: return@withLock finishPass()
        val doc = document(job.key, redactor.snapshot())
        val prior = record(job.key)
        // Equality covers the version and all freshly redacted fields, hence also the exact
        // window and its UTF-16 boundaries. A previous encoder suspension grants no next call.
        fun current() = stillCurrent(job.key, from, prior, doc)

        val priorMatch = prior?.takeIf { doc != null && it.matches(doc) }
        val start = priorMatch?.position ?: 0
        val slice = if (doc == null || priorMatch?.ready == true) emptyList()
            else parts(doc).drop(start).take(limit + 1).toList()
        val encoded = slice.take(limit).map { part ->
            val vector = encodeCurrent(part.text, false, ::current) ?: return@withLock 1
            part to model.pack(model.normalize(vector))
        }
        context.ensureActive()
        db.transaction {
            if (!current()) return@transaction
            context.ensureActive()
            if (prior != priorMatch) db.exec("DELETE FROM $RECORD WHERE id=?", prior!!.number)
            val complete = slice.size <= limit
            if (doc != null && priorMatch?.ready != true) publish(job.key, doc, start, encoded, complete)
            if (complete) db.exec("UPDATE $OWNER SET source_no=?,last_row=? WHERE generation=?",
                job.cursor.source, job.cursor.after, generation)
            context.ensureActive()
        }
        maxOf(1, encoded.size)
    }

    private fun checksum(number: Long, field: String, offset: Int, blob: ByteArray) =
        PayloadDigest(blob.size).checksum("$number:$field:$offset:", blob)

    private fun publish(key: Key, doc: Document, start: Int, batch: List<Pair<Part, ByteArray>>, ready: Boolean) {
        if (start == 0) db.exec("""INSERT INTO $RECORD(source,record_id,version,signature,position,ready)
            VALUES(?,?,?,?,0,0)""", key.source, key.id, doc.version, doc.signature)
        val number = checkNotNull(record(key)).number
        for ((part, blob) in batch) {
            db.connection.execute(null, "INSERT INTO $SEGMENT VALUES(?,?,?,?,?)", 5) {
                bindLong(0, number)
                bindString(1, part.field)
                bindLong(2, part.offset.toLong())
                bindString(3, checksum(number, part.field, part.offset, blob))
                bindBytes(4, blob)
            }
        }
        db.exec("UPDATE $RECORD SET position=?,ready=? WHERE id=?", start + batch.size, ready, number)
    }

    private data class Candidate(val id: String, val number: Long, val count: Long)
    private data class Score(val field: String, val offset: Int, val value: Double)

    private val order = compareByDescending<Hit> { it.score }.thenBy { it.source }.thenBy { it.id }

    // Metadata only. Reject unavailable sources and retired versions before scanning their vectors.
    private fun page(source: String, after: Long, until: Long, dates: LongRange): List<Candidate> {
        val spec = assistantSources.getValue(source)
        return db.rows("""SELECT v.record_id,v.id,v.position FROM $RECORD v
            JOIN ${spec.table} r ON r.id=v.record_id
            LEFT JOIN assistant_feature_work w ON w.source=v.source AND w.record_id=v.record_id
            WHERE v.source=? AND v.ready=1 AND v.id>? AND v.id<=? AND v.version=coalesce(w.version,0)
            AND r.created_at BETWEEN ? AND ? AND ${gateway.exclusions(spec)}
            ORDER BY v.id LIMIT $PAGE""", source, after, until, dates.first, dates.last) {
            Candidate(it.getString(0)!!, it.getLong(1)!!, it.getLong(2)!!)
        }
    }

    private fun scores(page: List<Candidate>, query: FloatArray, checkActive: () -> Unit): Map<Long, Score> {
        val best = mutableMapOf<Long, Score>()
        val counts = mutableMapOf<Long, Long>()
        val digest = PayloadDigest(model.dimension * 4)
        val slots = page.joinToString { "?" }
        db.connection.executeQuery(null, """SELECT record,field,offset_utf16,checksum,
            CASE WHEN typeof(embedding)='blob' AND length(embedding)=? THEN embedding END
            FROM $SEGMENT WHERE record IN ($slots) ORDER BY record,field,offset_utf16""", { rows ->
            while (rows.next().value) {
                checkActive()
                val number = rows.getLong(0) ?: continue
                val field = rows.getString(1) ?: continue
                val offset = rows.getLong(2)?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: continue
                val blob = rows.getBytes(4) ?: continue
                if (rows.getString(3) != digest.checksum("$number:$field:$offset:", blob)) continue
                val value = model.similarity(query, blob) ?: continue
                if (value > (best[number]?.value ?: Double.NEGATIVE_INFINITY)) best[number] = Score(field, offset, value)
                counts[number] = (counts[number] ?: 0L) + 1
            }
            app.cash.sqldelight.db.QueryResult.Value(Unit)
        }, page.size + 1) {
            bindLong(0, model.dimension * 4L)
            page.forEachIndexed { index, item -> bindLong(index + 1, item.number) }
        }
        page.forEach { if (counts[it.number] != it.count) best.remove(it.number) }
        return best
    }

    /** One best segment per visible record. An exact scan; no score is an answer threshold.
     * Query inference failures produce no candidates. Maintenance failures propagate for retry. */
    suspend fun search(
        query: String,
        sources: Set<String> = Companion.sources.toSet(),
        dates: LongRange = Long.MIN_VALUE..Long.MAX_VALUE,
        topK: Int = 5,
        permitted: () -> Boolean = { true },
    ): List<Hit> = lookup(query, permitted) { scan(it, sources, dates, topK) }

    private suspend fun scan(lookup: Lookup, sources: Set<String>, dates: LongRange, topK: Int): List<Hit> = gate.withLock {
        val query = lookup.input
        val permitted = lookup.permitted
        require(topK in 1..32 && sources.isNotEmpty() && Companion.sources.containsAll(sources))
        require(query.length <= 1024)
        check(db.connection.currentTransaction() == null)
        val context = currentCoroutineContext()
        context.ensureActive()
        if (query.isBlank() || dates.isEmpty()) return@withLock emptyList()
        val end = db.text("SELECT max(id) FROM $RECORD WHERE ready=1")?.toLong() ?: return@withLock emptyList()
        val vector = try {
            lookup.vector() ?: return@withLock emptyList()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            context.ensureActive()
            return@withLock emptyList()
        }
        val winners = mutableListOf<Hit>()
        for (source in sources.sorted()) {
            var after = 0L
            while (after < end) {
                context.ensureActive()
                if (cursor() == null) return@withLock emptyList()
                val page = page(source, after, end, dates)
                if (page.isEmpty()) break
                fun hits(): List<Hit> {
                    val scores = scores(page, vector) { context.ensureActive() }
                    return page.mapNotNull { item -> scores[item.number]?.let {
                        Hit(source, item.id, it.field, it.offset, it.value, identity, item.number, dates)
                    } }
                }
                if (sources.size == 1 && after == 0L && page.last().number == end &&
                    page.all { it.count in 1..PAGE.toLong() } && page.sumOf { it.count } <= PAGE) {
                    return@withLock db.transactionWithResult {
                        if (cursor() == null || !permitted()) return@transactionWithResult emptyList()
                        val scrub = redactor.snapshot()
                        if (scrub(query) != query) return@transactionWithResult emptyList()
                        verifiedPage(hits().sortedWith(order), topK, scrub) { context.ensureActive() }
                    }
                }
                winners += hits()
                if (winners.size > PAGE) {
                    val best = eligible(winners, topK, query, permitted) { context.ensureActive() }
                    winners.clear()
                    winners += best
                }
                after = page.last().number
            }
        }
        context.ensureActive()
        eligible(winners, topK, query, permitted) { context.ensureActive() }
    }

    // Only called in the scoring transaction, with no intervening suspend or callback
    // into application code. scores() already checked every segment payload. Fetch
    // the visible documents in small groups, never carry this proof into read(hit).
    private fun verifiedPage(ranked: List<Hit>, limit: Int, scrub: (String) -> String,
        checkActive: () -> Unit): List<Hit> {
        if (ranked.isEmpty()) return emptyList()
        val source = ranked.first().source
        val view = projections.getValue(source).value
        val column = view.signatureColumn
        val result = mutableListOf<Hit>()
        var start = 0
        while (result.size < limit && start < ranked.size) {
            val batch = ranked.subList(start, minOf(start + minOf(5, limit - result.size), ranked.size))
            val accepted = db.rows(view.contenders(batch.size), source, source, *batch.map { it.id }.toTypedArray()) { row ->
                checkActive()
                val hit = batch.firstOrNull { it.record == row.getLong(column + 1) && it.id == row.getString(column + 2) }
                    ?: return@rows null
                val doc = view.read(row, scrub)
                val text = doc.fields[hit.field] ?: return@rows null
                hit.takeIf { doc.created in it.dates && doc.signature == row.getString(column) &&
                    it.offset in text.indices && !text[it.offset].isLowSurrogate() }
            }
            result += batch.filter { it in accepted }
            start += batch.size
        }
        return result
    }

    // Bound pending metadata to two pages. Validate the contenders together against one
    // transaction snapshot; a stale winner cannot crowd out a valid runner-up.
    private fun eligible(hits: List<Hit>, limit: Int, query: String, permitted: () -> Boolean,
        checkActive: () -> Unit): List<Hit> {
        if (hits.isEmpty()) return emptyList()
        val ranked = hits.sortedWith(order)
        return db.transactionWithResult {
            if (cursor() == null || !permitted()) return@transactionWithResult emptyList()
            val scrub = redactor.snapshot()
            if (scrub(query) != query) return@transactionWithResult emptyList()
            ranked.asSequence().filter {
                checkActive()
                readCurrent(it, scrub) != null
            }.take(limit).toList()
        }
    }

    /** A hit is never an authorization grant. Each later read takes a fresh snapshot. */
    fun read(hit: Hit): String? {
        if (hit.owner !== identity) return null
        return db.transactionWithResult {
            if (cursor() == null) null else readCurrent(hit, redactor.snapshot())
        }
    }

    private fun readCurrent(hit: Hit, scrub: (String) -> String): String? {
        val view = projections[hit.source]?.value ?: return null
        val doc = db.rows(view.validated, hit.source, hit.record, hit.source, hit.field, hit.offset,
            hit.id, model.dimension * 4) { row ->
            val column = view.signatureColumn
            val current = view.read(row, scrub)
            current.takeIf { it.created in hit.dates && row.getString(column) == it.signature &&
                row.getString(column + 1) == checksum(hit.record, hit.field, hit.offset, row.getBytes(column + 2)!!) }
        }.singleOrNull() ?: return null
        val text = doc.fields[hit.field] ?: return null
        if (hit.offset !in text.indices || text[hit.offset].isLowSurrogate()) return null
        return text.substring(hit.offset, model.end(text, hit.offset))
    }
}

internal expect fun vectorSha256(input: String): String

internal expect class PayloadDigest(bytes: Int) {
    fun checksum(prefix: String, blob: ByteArray): String
}
