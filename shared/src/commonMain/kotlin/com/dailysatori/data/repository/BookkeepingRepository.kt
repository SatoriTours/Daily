package com.dailysatori.data.repository

import com.dailysatori.bookkeeping.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class BookkeepingRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries
    private val engine = LedgerEngine()
    private val json = Json { encodeDefaults = true }

    fun snapshot(): LedgerState = rowsToState(q.selectBookkeepingEntries().executeAsList())

    // All application ledger writes pass through this singleton. Notify only after the
    // enclosing transaction commits (phone intake can wrap our transaction in its own).
    private data class Changes(
        val version: Long = 0,
        val fullRefresh: Long = 0,
        val lastEditById: Map<String, Long> = emptyMap(),
    )
    private val changes = MutableStateFlow(Changes())

    private fun invalidate(id: String?) = changes.update {
        val version = it.version + 1
        if (id == null) Changes(version, fullRefresh = version)
        else it.copy(version = version, lastEditById = it.lastEditById + (id to version))
    }

    fun observe(): Flow<LedgerState> = flow {
        var seen = -1L
        var state = LedgerState()
        changes.collect { change ->
            state = if (seen < change.fullRefresh) snapshot() else {
                val refreshed = change.lastEditById.filterValues { it > seen }.keys
                    .mapNotNull(::getEntry).associateBy { it.id }
                state.copy(entries = state.entries.map { refreshed[it.id] ?: it })
            }
            seen = change.version
            emit(state)
        }
    }.flowOn(Dispatchers.IO)

    fun ingest(source: String, eventKey: String, text: String, receivedAt: Long,
        rules: CategoryRules = CategoryRules()): LedgerState =
        update { engine.ingest(it, source, eventKey, text, receivedAt, rules) }.state

    fun ingestChanged(source: String, eventKey: String, text: String, receivedAt: Long,
        rules: CategoryRules = CategoryRules()): Boolean =
        update { engine.ingest(it, source, eventKey, text, receivedAt, rules) }.changed

    fun edit(id: String, amount: String, currency: String, kind: LedgerKind, merchant: String) =
        updateEntry(id) { engine.edit(it, amount, currency, kind, merchant) }

    fun dismiss(id: String, status: LedgerStatus) = updateEntry(id) { engine.dismiss(it, status) }

    fun setCategory(id: String, category: LedgerCategory)= updateEntry(id) { it.copy(category = category) }

    fun setNote(id: String, text: String)= updateEntry(id) {
        require(text.length <= 200)
        it.copy(note = text.trim())
    }

    fun setExcluded(id: String, excluded: Boolean)= updateEntry(id) { it.copy(excluded = excluded) }

    fun getEntry(id: String): LedgerEntry? = q.selectBookkeepingEntry(id).executeAsOneOrNull()?.let(::decode)

    private fun updateEntry(id: String, transform: (LedgerEntry) -> LedgerEntry): LedgerEntry =
        requireNotNull(updateIfPresent(id, transform)) { "unknown_entry" }

    private fun updateIfPresent(id: String, transform: (LedgerEntry) -> LedgerEntry): LedgerEntry? = q.transactionWithResult {
        val row = q.selectBookkeepingEntry(id).executeAsOneOrNull() ?: return@transactionWithResult null
        val before = decode(row)
        transform(before).also {
            if (it != before) {
                q.upsertBookkeepingEntry(id, json.encodeToString(it), row.created_at, Clock.System.now().toEpochMilliseconds())
                afterCommit { invalidate(id) }
            }
        }
    }

    fun clearText(id: String) = updateIfPresent(id) { it.copy(text = "") }

    fun addManual(source: String, eventKey: String, text: String, receivedAt: Long,
        amount: String, currency: String, kind: LedgerKind, merchant: String,
        rules: CategoryRules = CategoryRules()): LedgerEntry {
        val minor = requireNotNull(LedgerMoney.parse(amount, currency))
        require(kind != LedgerKind.UNKNOWN)
        val entry = LedgerEntry("$source:$eventKey", listOf(eventKey), source, text, receivedAt,
            minor, currency, kind, merchant.trim(), category = engine.category(merchant, rules),
            status = LedgerStatus.POSTED, reason = "", userConfirmed = true)
        update { state -> state.copy(entries = state.entries.filterNot { it.id == entry.id } + entry) }
        return entry
    }

    /** Re-applies the built-in classifier to entries stored before categories existed. */
    fun backfillCategories(): Boolean = update { state ->
        state.copy(entries = state.entries.map {
            if (it.category == LedgerCategory.OTHER && it.merchant.isNotBlank()) it.copy(category = engine.category(it.merchant)) else it
        })
    }.changed

    private fun rowsToState(rows: List<com.dailysatori.shared.db.Bookkeeping_entry>): LedgerState =
        LedgerState(entries = rows.map(::decode))

    private fun decode(row: com.dailysatori.shared.db.Bookkeeping_entry): LedgerEntry =
        json.decodeFromString<LedgerEntry>(row.encrypted_payload).also { require(it.id == row.id) }

    private data class Update(val state: LedgerState, val changed: Boolean)

    private fun update(transform: (LedgerState) -> LedgerState): Update = q.transactionWithResult {
        val before = snapshot()
        val after = transform(before)
        val old = before.entries.associateBy { it.id }
        val retained = after.entries.map { it.id }.toSet()
        before.entries.filterNot { it.id in retained }.forEach { q.deleteBookkeepingEntry(it.id) }
        val now = Clock.System.now().toEpochMilliseconds()
        after.entries.filter { it != old[it.id] }.forEach {
            q.upsertBookkeepingEntry(it.id, json.encodeToString(it), now, now)
        }
        if (after != before) afterCommit { invalidate(null) }
        Update(after, after != before)
    }
}
