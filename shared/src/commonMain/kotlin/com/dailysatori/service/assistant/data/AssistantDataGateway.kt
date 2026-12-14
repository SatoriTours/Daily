package com.dailysatori.service.assistant.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.*
import kotlinx.serialization.json.*

internal const val READ_SIZE = 6000

/** The only model-facing database surface. SQL fragments below come exclusively from host-owned definitions. */
class AssistantDataGateway(private val driver: SqlDriver) {
    internal fun owns(index: AssistantLocalVectorIndex) = index.belongsTo(driver)

    internal data class ScalarRow(val id: String, val title: String, val text: String, val version: Long, val created: Long)

    /** Prove uniqueness independently of the ranked list. A second possible owner/field
     * is ambiguous even if a top-k candidate has better lexical or semantic scores. */
    internal fun uniqueRecord(name: String, ownerAnchor: String, fieldAnchor: String, dates: LongRange?,
        possible: (String) -> Boolean): ScalarRow? {
        if (ownerAnchor.isEmpty() && fieldAnchor.isEmpty()) return null
        val spec = source(name)
        val body = if (name == "article") articleEvidence.getValue("original") else spec.expression(spec.content ?: return null)
        val title = if ("title" in spec.fields) "r.title" else "NULL"
        val budget = 64
        val range = dates ?: Long.MIN_VALUE..Long.MAX_VALUE
        val sql = """SELECT CAST(r.id AS TEXT), substr($title,1,${READ_SIZE + 1}),
            CASE WHEN instr($body,char(0))=0 THEN substr($body,1,${READ_SIZE + 1}) END,
            coalesce(w.version,0), r.created_at
            FROM ${spec.table} r LEFT JOIN assistant_feature_work w ON w.source=? AND w.record_id=CAST(r.id AS TEXT)
            WHERE ${exclusions(spec)} AND r.created_at BETWEEN ? AND ? AND instr($body,?)>0
            AND instr($body,?)>0 LIMIT ${budget + 1}"""
        // This limit is a refusal boundary, never a sample used to infer uniqueness.
        var match: ScalarRow? = null
        var uncertain = false
        val scanned = rows(sql, listOf(TextArgument(name), NumberArgument(range.first), NumberArgument(range.last),
            TextArgument(ownerAnchor), TextArgument(fieldAnchor))) {
            val text = it.getString(2)
            if (text == null || text.length > READ_SIZE) uncertain = true
            else if (!uncertain && possible(text)) {
                val titleText = it.getString(1).orEmpty()
                if (match != null || titleText.length > READ_SIZE) uncertain = true
                else match = ScalarRow(it.getString(0)!!, titleText, text, it.getLong(3)!!, it.getLong(4)!!)
            }
        }
        if (uncertain || scanned.size > budget) return null
        val row = match ?: return null
        val scrub = redactor.snapshot()
        return row.takeIf { scrub(row.text) == row.text }?.copy(title = scrub(row.title))
    }
    private val redactor = AssistantCredentialRedactor(driver)
    private val semantic = AssistantSemanticIndex(driver)
    internal val semanticBuilds get() = semantic.builds

    fun redact(text: String): String = redactor.snapshot()(text)
    fun streamRedactor(): AssistantStreamRedactor = redactor.stream()

    fun catalog(): JsonObject = buildJsonObject {
        put("ok", true); put("read_only", true); put("max_limit", MAX_LIMIT); put("read_fragment_chars", READ_SIZE)
        put("sources", buildJsonArray { assistantSources.values.filterNot { it.cloudDenied }.forEach { source -> add(buildJsonObject {
            put("source", source.name)
            put("fields", buildJsonArray { source.fields.forEach { field -> add(buildJsonObject {
                put("name", field); put("type", if (field in source.numeric) "number" else "string")
                put("searchable", field in source.searchable)
            }) } })
        }) } })
    }

    suspend fun query(request: AssistantQuery): JsonObject = queryNow(request)

    internal fun queryNow(request: AssistantQuery): JsonObject = safeRead {
        val source = source(request.source)
        val fields = request.fields.ifEmpty { source.fields.toList() }.distinct()
        require(fields.isNotEmpty() && fields.all { it in source.fields })
        val order = request.orderBy ?: source.order
        require(order in source.fields)
        val limit = request.limit.coerceIn(1, MAX_LIMIT)
        require(request.offset in 0..MAX_OFFSET)
        val args = mutableListOf<Argument>()
        val condition = conditions(source, request.filters, args)
        val sql = "SELECT ${fields.joinToString(",") { selectField(source, it) }} FROM ${source.table} r " +
            "WHERE $condition ORDER BY ${source.expression(order)} ${if (request.descending) "DESC" else "ASC"}, ${source.expression(source.id)} ASC LIMIT ? OFFSET ?"
        args += NumberArgument((limit + 1).toLong()); args += NumberArgument(request.offset)
        val scrub = redactor.snapshot()
        val candidates = rows(sql, args) { cursor -> buildJsonObject {
            fields.forEachIndexed { i, field -> put(field, value(cursor, i, field in source.numeric, scrub)) }
        } }
        val selected = boundedRows(candidates.take(limit))
        page(selected, request.offset, candidates.size > selected.size, truncated = selected.any { row ->
            row.values.any { it is JsonPrimitive && it.isString && it.content.length >= PREVIEW_SIZE }
        })
    }

    suspend fun aggregate(request: AssistantAggregate): JsonObject = safeRead {
        val source = source(request.source)
        require(request.groupBy.size <= 4 && request.groupBy.all { it in source.fields && it != source.content })
        require(request.measures.isNotEmpty() && request.measures.size <= 6)
        val groups = request.groupBy.distinct()
        val measures = request.measures.distinct().map { measure ->
            if (measure == "count") "COUNT(*)" else {
                val parts = measure.split(':')
                require(parts.size == 2 && parts[0] in setOf("sum", "avg", "min", "max") && parts[1] in source.numeric)
                "${parts[0].uppercase()}(${source.expression(parts[1])})"
            }
        }
        val args = mutableListOf<Argument>()
        val condition = conditions(source, request.filters, args)
        val selections = groups.map { selectField(source, it) } + measures
        val groupSql = if (groups.isEmpty()) "" else " GROUP BY ${groups.joinToString(",") { source.expression(it) }}"
        val sql = "SELECT ${selections.joinToString(",")} FROM ${source.table} r WHERE $condition$groupSql LIMIT ${MAX_LIMIT + 1}"
        val scrub = redactor.snapshot()
        val candidates = rows(sql, args) { cursor -> buildJsonObject {
            groups.forEachIndexed { i, field -> put(field, value(cursor, i, field in source.numeric, scrub)) }
            request.measures.distinct().forEachIndexed { i, measure ->
                put(measure, if (measure == "count") cursor.getLong(groups.size + i)?.let(::JsonPrimitive) ?: JsonNull
                    else cursor.getDouble(groups.size + i)?.let(::JsonPrimitive) ?: JsonNull)
            }
        } }
        page(boundedRows(candidates.take(MAX_LIMIT)), 0, candidates.size > MAX_LIMIT)
    }

    suspend fun search(query: String, sources: List<String> = emptyList(), limit: Int = 20, offset: Long = 0,
        range: LongRange? = null): JsonObject = safeRead {
        require(query.isNotBlank() && query.length <= 200 && offset in 0..1000)
        val selected = if (sources.isEmpty()) assistantSources.values.filter { !it.cloudDenied && it.searchable.isNotEmpty() }
            else sources.distinct().map(::source).filter { !it.cloudDenied && it.searchable.isNotEmpty() }
        val scrub = redactor.snapshot()
        // Avoid returning record-existence evidence when probing configured secrets or sensitive URL material.
        if (scrub(query) != query) return@safeRead page(emptyList(), offset, false)
        val date = if (range == null) YEAR.find(query) else null
        val window = range ?: date?.let {
            val year = it.groupValues[1].toInt()
            fun start(y: Int) = LocalDate(y, 1, 1).atStartOfDayIn(TimeZone.UTC).toEpochMilliseconds()
            start(year) until start(year + 1)
        }
        val terms = searchTerms(if (date != null) query.removeRange(date.range) else query)
        if (terms.isEmpty()) return@safeRead page(emptyList(), offset, false)
        val size = limit.coerceIn(1, MAX_SEARCH)
        val concepts = AssistantSemanticIndex.weights(terms.joinToString(" "))
        val merged = selected.flatMap { source ->
            val lexical = searchSource(source, terms, offset + size + 1, scrub, window)
            val ranked = semantic.rank(source, concepts, exclusions(source), searchFields(source).values, window, scrub)
            val extra = ranked - lexical.map { it.id }.toSet()
            if (extra.isEmpty()) lexical else lexical + searchSource(source, terms, 8, scrub, window, extra, concepts)
        }
            .sortedWith(compareByDescending<SearchRow> { it.score }.thenByDescending { it.time }
                .thenBy { it.source }.thenBy { it.id })
        val candidates = merged.drop(offset.toInt()).take(size + 1)
        val result = boundedRows(candidates.take(size).map { row -> buildJsonObject {
            put("source", row.source); put("id", row.id); put("snippet", row.text); put("offset", row.offset)
            put("reference", row.source + "/" + row.id)
            put("evidence", row.evidence)
            if (row.semantic) put("match", "concept")
            if (row.title.isNotBlank()) put("title", row.title)
        } })
        page(result, offset, candidates.size > result.size, true)
    }

    /** Verify only the displayed windows, not a fresh ranking or an unrestricted source scan. */
    internal fun matchesSearchHits(hits: Collection<JsonObject>, project: (String, String) -> String = { _, part -> part }): Boolean {
        if (hits.isEmpty()) return true
        val scrub = redactor.snapshot()
        return hits.groupBy { it.getValue("source").jsonPrimitive.content }.all { (source, records) ->
            val spec = source(source)
            val fields = searchFields(spec)
            val requested = records.map { it.getValue("evidence").jsonPrimitive.content }.distinct()
            val projection = requested.joinToString { fields.getValue(it) }
            val byId = records.groupBy { it.getValue("id").jsonPrimitive.content }
            val title = fields["title"] ?: "NULL"
            byId.keys.chunked(MAX_SEARCH).all { ids ->
                val sql = "SELECT r.id,$title,$projection FROM ${spec.table} r " +
                    "WHERE r.id IN (${ids.joinToString { "?" }}) AND ${exclusions(spec)}"
                val verified = rows(sql, ids.map(::TextArgument)) { cursor ->
                    val currentTitle = scrub(cursor.getString(1).orEmpty()).take(120)
                    byId.getValue(cursor.getString(0)!!).all { row ->
                        val field = row.getValue("evidence").jsonPrimitive.content
                        val text = scrub(cursor.getString(2 + requested.indexOf(field)).orEmpty())
                        val offset = row.getValue("offset").jsonPrimitive.int
                        currentTitle == row["title"]?.jsonPrimitive?.content.orEmpty() &&
                            project(text, text.drop(offset).take(PREVIEW_SIZE)) == row.getValue("snippet").jsonPrimitive.content
                    }
                }
                verified.size == ids.size && verified.all { it }
            }
        }
    }

    suspend fun read(source: String, id: String, offset: Int = 0, evidence: String = "", query: String = ""): JsonObject =
        readNow(source, id, offset, evidence, query)

    internal fun readNow(source: String, id: String, offset: Int, evidence: String, query: String): JsonObject = safeRead {
        val spec = source(source)
        require(id.isNotBlank() && id.length <= 128 && offset in 0..MAX_OFFSET && query.length <= 200)
        if (spec.name == "article") return@safeRead readArticleBody(spec, id, offset, evidence, query)
        val field = spec.content ?: spec.fields.firstOrNull { it !in spec.numeric } ?: spec.id
        val expression = spec.expression(field)
        val date = if ("created_at" in spec.fields) "r.created_at" else "NULL"
        val sql = "SELECT CAST($expression AS TEXT), $date FROM ${spec.table} r " +
            "WHERE CAST(${spec.expression(spec.id)} AS TEXT) = ? AND ${exclusions(spec)} LIMIT 1"
        val (found, createdAt) = rows(sql, listOf(TextArgument(id))) { it.getString(0).orEmpty() to it.getLong(1) }
            .singleOrNull() ?: return@safeRead failure("not_found")
        // Sanitize before cropping: credentials/URLs can cross arbitrary preview or page boundaries.
        // Only one local record is materialized; the model still receives at most READ_SIZE characters.
        val safe = redactor.snapshot()(found)
        val hasMore = offset.toLong() + READ_SIZE < safe.length
        buildJsonObject {
            put("ok", true); put("source", source); put("id", id); put("field", field)
            createdAt?.let { put("created_at", it) }
            put("content", safe.drop(offset).take(READ_SIZE)); put("offset", offset)
            put("has_more", hasMore); put("truncated", hasMore)
            put("next_offset", if (hasMore) JsonPrimitive(offset + READ_SIZE) else JsonNull)
        }
    }

    private fun readArticleBody(spec: AssistantSource, id: String, offset: Int, evidence: String, query: String): JsonObject {
        val columns = articleEvidence.filterKeys { evidence.isEmpty() || it == evidence }
        require(columns.isNotEmpty())
        val sql = "SELECT ${columns.values.joinToString()},r.created_at FROM article r WHERE CAST(r.id AS TEXT) = ? AND ${exclusions(spec)} LIMIT 1"
        val (bodies, createdAt) = rows(sql, listOf(TextArgument(id))) { cursor ->
            columns.keys.mapIndexedNotNull { i, kind ->
                cursor.getString(i)?.takeIf { com.dailysatori.data.repository.ArticleBodyText.isReadableBody(it) }
                    ?.let { kind to it }
            } to cursor.getLong(columns.size)
        }.singleOrNull() ?: return failure("not_found")
        val scrub = redactor.snapshot()
        val terms = if (query.isBlank()) emptyList() else searchTerms(scrub(query))
        // Preserve translation-first compatibility for unqualified reads. Prefer primary evidence for details.
        val selected = if (terms.isEmpty()) bodies.firstOrNull() else bodies.maxByOrNull { (kind, text) ->
            terms.count { text.contains(it, true) } * 10 + if (kind == "original") 1 else 0
        }
        val safe = selected?.second?.let(scrub)
        val start = if (offset != 0 || safe == null) offset else matchOffset(safe, terms)
        val hasMore = safe != null && start.toLong() + READ_SIZE < safe.length
        return buildJsonObject {
            put("ok", true); put("source", spec.name); put("id", id); put("field", "content")
            put("evidence", selected?.first ?: "none")
            createdAt?.let { put("created_at", it) }
            put("content", safe?.drop(start)?.take(READ_SIZE) ?: ""); put("offset", start)
            put("has_more", hasMore); put("truncated", hasMore || start > 0)
            if (safe == null) put("metadata_only", true)
            put("next_offset", if (hasMore) JsonPrimitive(start + READ_SIZE) else JsonNull)
        }
    }

    private fun matchOffset(text: String, terms: List<String>): Int {
        val match = terms.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
        return (match - 200).coerceAtLeast(0)
    }

    private fun searchTerms(query: String): List<String> {
        val clean = query.trim().replace(REQUEST, "").replace(SUFFIX, "").trim()
        return clean.ifBlank { query.trim() }.split(Regex("[\\s，、]+")).filter(String::isNotBlank).distinct().take(6)
    }

    internal fun searchFields(spec: AssistantSource): Map<String, String> {
        val fields = spec.searchable.associateWith(spec::expression).toMutableMap()
        if (spec.name == "article") {
            fields.remove("content")
            fields.putAll(articleEvidence)
        }
        return fields
    }

    private fun searchSource(spec: AssistantSource, terms: List<String>, fetch: Long, scrub: (String) -> String,
        range: LongRange?, ranks: Map<String, AssistantSemanticIndex.Hit> = emptyMap(), concepts: Map<Int, Double> = emptyMap()): List<SearchRow> {
        val fields = searchFields(spec)
        val args = mutableListOf<Argument>()
        val titleFields = fields.filterKeys { it in setOf("title", "ai_title", "name") }.values
        val title = titleFields.firstOrNull()
        val score = buildList {
            if (ranks.isEmpty()) add("100")
            if (title != null && ranks.isEmpty()) {
                args += TextArgument(terms.joinToString(" "))
                add("CASE WHEN $title = ? COLLATE NOCASE THEN 40 ELSE 0 END")
                terms.forEach { term -> add("CASE WHEN ${matches(titleFields, term, args)} THEN 10 ELSE 0 END") }
            }
            if (spec.name == "article") add("CASE WHEN r.is_favorite=1 THEN 3 ELSE 0 END")
            add(if (spec.name in setOf("chat", "memory_entry", "weekly_summary", "diary_month_summary")) "0" else "1")
        }.joinToString(" + ")
        val id = spec.expression(spec.id)
        val time = spec.expression(spec.order)
        val filters = if (ranks.isEmpty()) terms.joinToString(" AND ") { matches(fields.values, it, args) }
            else "$id IN (" + ranks.keys.joinToString { args += TextArgument(it); "?" } + ")"
        val dates = if (range == null) "" else {
            args += NumberArgument(range.first); args += NumberArgument(range.last)
            " AND $time BETWEEN ? AND ?"
        }
        val sql = "SELECT CAST($id AS TEXT), $time, $score AS relevance, ${fields.values.joinToString()} " +
            "FROM ${spec.table} r WHERE ${exclusions(spec)} AND $filters$dates ORDER BY relevance DESC, $time DESC, $id ASC LIMIT ?"
        args += NumberArgument(fetch)
        return rows(sql, args) { cursor ->
            val cells = fields.keys.mapIndexed { index, key -> key to cursor.getString(index + 3).orEmpty() }
            val key = requireNotNull(cursor.getString(0))
            val hit = ranks[key]
            val (kind, value) = if (hit == null) cells.maxBy { (_, text) -> terms.count { text.contains(it, true) } }
                else if (hit.field >= 0) cells.getOrNull(hit.field) ?: return@rows null
                else cells.map { cell ->
                    val weights = AssistantSemanticIndex.weights(scrub(cell.second.take(AssistantSemanticIndex.FIELD_LIMIT)))
                    cell to weights.entries.sumOf { (dim, weight) -> weight * (concepts[dim] ?: 0.0) }
                }.maxBy { it.second }.takeIf { it.second > 0 }?.first ?: return@rows null
            val text = scrub(value)
            val start = if (hit == null) matchOffset(text, terms) else {
                val match = AssistantSemanticIndex.locate(text, hit, concepts) ?: return@rows null
                (match - 200).coerceAtLeast(0)
            }
            val name = cells.firstOrNull { it.first == "title" }?.second.orEmpty()
            SearchRow(spec.name, key, text.drop(start).take(PREVIEW_SIZE),
                cursor.getLong(1) ?: 0, start, kind, scrub(name).take(120), (cursor.getLong(2) ?: 0) + (hit?.score ?: 0), hit != null)
        }.filterNotNull()
    }

    private fun matches(fields: Collection<String>, term: String, args: MutableList<Argument>): String =
        fields.joinToString(" OR ", "(", ")") { expression ->
            args += TextArgument(like(term))
            "$expression LIKE ? ESCAPE '\\'"
        }

    private fun conditions(spec: AssistantSource, filters: List<AssistantFilter>, args: MutableList<Argument>): String {
        require(filters.size <= 16)
        val constraints = filters.map { filter ->
            val expression = spec.expression(filter.field)
            val operator = when (filter.operator) { "eq" -> "="; "contains" -> "LIKE"; "gte" -> ">="; "lte" -> "<="; else -> error("Invalid operator") }
            require(filter.value !is JsonNull && filter.value.content.length <= 6000)
            if (filter.operator == "contains") {
                require(filter.field !in spec.numeric)
                args += TextArgument(like(filter.value.content))
                "$expression LIKE ? ESCAPE '\\'"
            } else {
                args += if (filter.field in spec.numeric) {
                    val number = requireNotNull(filter.value.content.toDoubleOrNull())
                    require(number.isFinite())
                    DecimalArgument(number)
                } else TextArgument(filter.value.content)
                "$expression $operator ?"
            }
        }
        return (listOf(exclusions(spec)) + constraints).joinToString(" AND ") { "($it)" }
    }

    internal fun exclusions(spec: AssistantSource): String {
        if (spec.cloudDenied) return "0 = 1"
        if (spec.name == "idea_topic") return AssistantModelVisibility.ideaTopicShareable("r")
        val checks = mutableListOf("NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = '${spec.name}' AND x.source_id = CAST(${spec.expression(spec.id)} AS TEXT))")
        if (spec.name == "article") checks += AssistantModelVisibility.articleShareable("r")
        if (spec.name == "chat") checks += AssistantModelVisibility.chatShareable("r")
        spec.parent?.let { (type, key) -> checks += "NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = '$type' AND x.source_id = CAST(r.$key AS TEXT))" }
        if (spec.name == "memory_entry") {
            checks += "r.assistant_state = 'active'"
            checks += "NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion x WHERE x.source_type = r.source_type AND x.source_id = CAST(r.source_id AS TEXT))"
            // Legacy deletion paths may not have created a tombstone; orphaned derived memory is not evidence.
            listOf("chat" to "chat_conversation", "article" to "article", "diary" to "diary", "book" to "book").forEach { (type, table) ->
                checks += "(COALESCE(r.source_type,'') != '$type' OR EXISTS (SELECT 1 FROM $table origin WHERE origin.id = r.source_id))"
            }
        }
        if (spec.name in setOf("weekly_summary", "diary_month_summary")) {
            // These legacy summaries have no per-sentence provenance; conservative invalidation.
            checks += "NOT EXISTS (SELECT 1 FROM assistant_memory_exclusion WHERE source_type IN ('chat','diary','article','book','book_viewpoint'))"
        }
        if (spec.name == "async_task") checks += "r.type NOT IN ('sms_reminder_parse','phone_assistant','phone_message_parse')"
        return checks.joinToString(" AND ")
    }

    private fun selectField(spec: AssistantSource, field: String): String = spec.expression(field)

    private fun value(cursor: SqlCursor, index: Int, numeric: Boolean, scrub: (String) -> String): JsonElement =
        if (numeric) cursor.getLong(index)?.let(::JsonPrimitive) ?: JsonNull
        else cursor.getString(index)?.let { JsonPrimitive(scrub(it).take(PREVIEW_SIZE)) } ?: JsonNull

    private fun boundedRows(rows: List<JsonObject>): List<JsonObject> {
        var budget = 60_000
        return rows.takeWhile { row -> (row.toString().length <= budget).also { if (it) budget -= row.toString().length } }
    }

    private fun page(rows: List<JsonObject>, offset: Long, more: Boolean, truncated: Boolean = false): JsonObject = buildJsonObject {
        put("ok", true); put("rows", JsonArray(rows)); put("has_more", more); put("truncated", truncated)
        put("next_offset", if (more) JsonPrimitive(offset + rows.size) else JsonNull)
    }

    private fun source(name: String): AssistantSource = requireNotNull(assistantSources[name])
    private fun like(text: String): String = "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    private fun failure(code: String): JsonObject = buildJsonObject { put("ok", false); put("error", code) }
    private inline fun safeRead(block: () -> JsonObject): JsonObject = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure("invalid_or_unavailable_read") }

    private fun <T> rows(sql: String, args: List<Argument>, map: (SqlCursor) -> T): List<T> = driver.executeQuery(null, sql, { cursor ->
        val result = mutableListOf<T>()
        while (cursor.next().value) result += map(cursor)
        QueryResult.Value(result)
    }, args.size) { args.forEachIndexed { index, arg -> arg.bind(this, index) } }.value

    private sealed interface Argument { fun bind(statement: SqlPreparedStatement, index: Int) }
    private data class TextArgument(val value: String) : Argument { override fun bind(statement: SqlPreparedStatement, index: Int) = statement.bindString(index, value) }
    private data class NumberArgument(val value: Long) : Argument { override fun bind(statement: SqlPreparedStatement, index: Int) = statement.bindLong(index, value) }
    private data class DecimalArgument(val value: Double) : Argument { override fun bind(statement: SqlPreparedStatement, index: Int) = statement.bindDouble(index, value) }
    private data class SearchRow(val source: String, val id: String, val text: String, val time: Long,
        val offset: Int, val evidence: String, val title: String, val score: Long, val semantic: Boolean)

    private companion object {
        const val MAX_LIMIT = 100
        const val MAX_SEARCH = 30
        const val MAX_OFFSET = 1_000_000L
        const val PREVIEW_SIZE = 1000
        val YEAR = Regex("^\\s*((?:19|20)\\d{2})年(?:的)?")
        val REQUEST = Regex("^(?:请|帮我|帮忙|麻烦|查找|找找|查一下|找一下|搜索|搜一下|我的|关于|有关|这篇文章|这篇|文中|提到的|\\s)+")
        val SUFFIX = Regex("(?:的文章|的日记|的记录|是多少|有多少|是什么|[？?。\\s])+$")
    }
}
