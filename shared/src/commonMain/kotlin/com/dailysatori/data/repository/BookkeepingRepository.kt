package com.dailysatori.data.repository

import com.dailysatori.bookkeeping.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.datetime.Clock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class BookkeepingRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries
    private val engine = LedgerEngine()
    private val json = Json { encodeDefaults = true }
    private val publishLock = Any()
    private val sequenceLock = Any()
    private var nextWriteSequence = 0L
    private class Published(val state: LedgerState?, val version: Long)
    private val published = MutableStateFlow(Published(state = null, version = 0))
    private var categoriesBackfillChecked = false

    fun snapshot(): LedgerState = rowsToState(q.selectBookkeepingEntries().executeAsList())

    /** Last committed ledger for immediate re-entry; only commit publishers write it. */
    fun cachedSnapshot(): LedgerState? = published.value.state

    fun observe(): Flow<LedgerState> = flow {
        var last: LedgerState? = null
        published.collect { change ->
            val next = change.state ?: loadInitialState(change.version) ?: return@collect
            if (next === last) return@collect
            last = next
            emit(next)
        }
    }.flowOn(Dispatchers.IO)

    private fun loadInitialState(expectedVersion: Long): LedgerState? {
        published.value.state?.let { return it }
        val loaded = snapshot()
        synchronized(publishLock) {
            val current = published.value
            if (current.state != null) return current.state
            if (current.version != expectedVersion) return null
            published.value = Published(state = loaded, version = current.version)
            return loaded
        }
    }

    private fun nextSequence(): Long = synchronized(sequenceLock) { ++nextWriteSequence }

    private fun publishFull(sequence: Long, state: LedgerState) {
        synchronized(publishLock) {
            val current = published.value
            if (sequence <= current.version) return
            published.value = Published(state = state, version = sequence)
        }
    }

    private fun publishEntry(sequence: Long, id: String, entry: LedgerEntry) {
        var needsReload = false
        synchronized(publishLock) {
            val current = published.value
            if (sequence <= current.version) return
            val base = current.state
            if (base != null && sequence == current.version + 1 && base.entries.any { it.id == id }) {
                published.value = Published(
                    state = base.copy(entries = base.entries.map { if (it.id == id) entry else it }),
                    version = sequence,
                )
                return
            }
            needsReload = true
        }
        if (needsReload) reloadAfterGap(sequence)
    }

    /** A skipped or delayed sequence cannot patch safely; publish a committed DB snapshot with a version guard. */
    private fun reloadAfterGap(sequence: Long) {
        val loaded = snapshot()
        synchronized(publishLock) {
            val current = published.value
            if (sequence <= current.version) return
            published.value = Published(state = loaded, version = sequence)
        }
    }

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
        val after = transform(before)
        if (after == before) return@transactionWithResult after
        q.upsertBookkeepingEntry(id, json.encodeToString(after), row.created_at, Clock.System.now().toEpochMilliseconds())
        val sequence = nextSequence()
        afterCommit { publishEntry(sequence, id, after) }
        after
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

    /** Legacy categories need one background pass per repository instance, never one per screen entry. */
    @Synchronized
    fun backfillCategoriesOnce(): Boolean {
        if (categoriesBackfillChecked) return false
        val changed = backfillCategories()
        categoriesBackfillChecked = true
        return changed
    }

    private fun rowsToState(rows: List<com.dailysatori.shared.db.Bookkeeping_entry>): LedgerState =
        LedgerState(entries = rows.map(::decode))

    private fun decode(row: com.dailysatori.shared.db.Bookkeeping_entry): LedgerEntry =
        json.decodeFromString<LedgerEntry>(row.encrypted_payload).also { require(it.id == row.id) }

    private data class Update(val state: LedgerState, val changed: Boolean)

    private fun update(transform: (LedgerState) -> LedgerState): Update = q.transactionWithResult {
        val before = snapshot()
        val after = transform(before)
        if (after == before) return@transactionWithResult Update(after, false)
        val old = before.entries.associateBy { it.id }
        val retained = after.entries.map { it.id }.toSet()
        before.entries.filterNot { it.id in retained }.forEach { q.deleteBookkeepingEntry(it.id) }
        val now = Clock.System.now().toEpochMilliseconds()
        after.entries.filter { it != old[it.id] }.forEach {
            q.upsertBookkeepingEntry(it.id, json.encodeToString(it), now, now)
        }
        val sequence = nextSequence()
        afterCommit { publishFull(sequence, after) }
        Update(after, true)
    }
}
