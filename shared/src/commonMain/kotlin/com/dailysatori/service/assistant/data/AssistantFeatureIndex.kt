package com.dailysatori.service.assistant.data

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Process-owned maintenance. Each committed slice is its own restart point. No network or chat index. */
class AssistantFeatureIndex(driver: SqlDriver) {
    private val store = AssistantStore(driver)
    private val gateway = AssistantDataGateway(driver)
    private val redactor = AssistantCredentialRedactor(driver)
    private data class Work(val version: Long, val source: String, val key: String, val start: Long)

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.Default.limitedParallelism(1)) {
        store.observe("article", "diary", "book", "book_viewpoint", "idea_topic", "article_ai_source",
            "article_ai_result", "assistant_feature_work") { Unit }.collect {
            delay(250)
            try {
                while (processBatch() > 0) delay(80)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A later write or process start resumes the last committed cursor.
                co.touchlab.kermit.Logger.w("Assistant feature maintenance deferred")
            }
        }
    }

    /** One page of existing row IDs, no text. New writes already have a work item via triggers. */
    private fun backfill(): Boolean = store.transactionWithResult {
        val marks = store.rows("SELECT source,last_key FROM assistant_feature_cursor") {
            it.getString(0)!! to it.getLong(1)!!
        }.toMap()
        val source = sources.firstOrNull { marks[it] != Long.MAX_VALUE } ?: return@transactionWithResult false
        val ids = store.rows("SELECT rowid,id FROM $source WHERE rowid>? ORDER BY rowid LIMIT 64",
            marks[source] ?: Long.MIN_VALUE) { it.getLong(0)!! to it.getString(1)!! }
        ids.forEach { (_, id) ->
            store.exec("INSERT OR IGNORE INTO assistant_feature_work(source,record_id) VALUES(?,?)", source, id)
        }
        store.exec("INSERT OR REPLACE INTO assistant_feature_cursor(source,last_key) VALUES(?,?)",
            source, if (ids.size == 64) ids.last().first else Long.MAX_VALUE)
        true
    }

    internal suspend fun processBatch(limit: Int = 12): Int {
        require(limit in 1..32)
        val seeded = backfill()
        val jobs = store.rows("""SELECT version,source,record_id,position FROM assistant_feature_work
            WHERE ready=0 ORDER BY version LIMIT ?""", limit) {
            Work(it.getLong(0)!!, it.getString(1)!!, it.getString(2)!!, it.getLong(3)!!)
        }
        if (jobs.isEmpty()) return if (seeded) 1 else 0
        val scrub = redactor.snapshot()
        for (job in jobs) {
            currentCoroutineContext().ensureActive()
            index(job, scrub)
        }
        return jobs.size
    }

    private fun index(job: Work, scrub: (String) -> String) {
        val spec = assistantSources.getValue(job.source)
        require(spec.name in sources)
        val fields = gateway.searchFields(spec).values
        val projection = fields.joinToString { "substr($it, ${job.start + 1}, ${STEP + OVERLAP})" }
        val row = store.rows("SELECT $projection FROM ${spec.table} r WHERE r.id=? AND ${gateway.exclusions(spec)}",
            job.key) { cursor -> fields.indices.map { cursor.getString(it).orEmpty() } }.singleOrNull().orEmpty()
        val features = row.map { AssistantSemanticIndex.weights(scrub(it)) }
        val more = row.any { it.length > STEP }
        store.transaction {
            // A concurrent edit replaces the identity. Never publish features read before that change.
            if (store.connection.execute(null,
                    "UPDATE assistant_feature_work SET position=?,ready=? WHERE version=? AND position=? AND ready=0", 4) {
                    bindLong(0, job.start + STEP); bindLong(1, if (more) 0L else 1L)
                    bindLong(2, job.version); bindLong(3, job.start)
                }.value != 1L) return@transaction
            features.forEachIndexed { field, weights -> weights.forEach { (dimension, weight) ->
                store.exec("INSERT INTO assistant_feature_posting(version,field_no,position,dimension,weight) VALUES(?,?,?,?,?)",
                    job.version, field, job.start, dimension, (weight * 1000).toLong())
            } }
        }
    }

    internal companion object {
        val sources = listOf("article", "diary", "book", "book_viewpoint", "idea_topic")
        const val STEP = 1024
        const val OVERLAP = 32
    }
}
