package com.dailysatori.ui.feature.ledger

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dailysatori.bookkeeping.*
import com.dailysatori.data.repository.BookkeepingRepository
import com.dailysatori.service.bookkeeping.BookkeepingService
import com.dailysatori.service.phone.PhoneAssistantService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.datetime.*

enum class LedgerTab { DETAIL, ANALYSIS }

/** Detail uses day/week/month buckets; analysis compares month, quarter and year. */
val DETAIL_PERIODS = listOf(LedgerPeriod.DAY, LedgerPeriod.WEEK, LedgerPeriod.MONTH)
val ANALYSIS_PERIODS = listOf(LedgerPeriod.MONTH, LedgerPeriod.QUARTER, LedgerPeriod.YEAR)

data class LedgerUiState(
    val tab: LedgerTab = LedgerTab.DETAIL,
    val detail: LedgerPeriod = LedgerPeriod.DAY,
    val analysis: LedgerPeriod = LedgerPeriod.MONTH,
    val anchor: LocalDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date,
    val ledger: LedgerState = LedgerState(),
    val buckets: List<LedgerBucket> = emptyList(),
    val totals: List<LedgerTotal> = emptyList(),
    val previousExpense: Long = 0L,
    val trend: List<LedgerBucket> = emptyList(),
    val categories: List<LedgerCategoryTotal> = emptyList(),
    val merchants: List<LedgerMerchantTotal> = emptyList(),
    val pending: List<LedgerEntry> = emptyList(),
    val primaryCurrency: String = "CNY",
    val entry: LedgerEntry? = null,
    val busy: Boolean = false,
    val failed: Boolean = false,
    val loaded: Boolean = false,
) {
    val period: LedgerPeriod get() = if (tab == LedgerTab.DETAIL) detail else analysis

    fun expense(currency: String = "CNY"): Long = totals.firstOrNull { it.currency == currency }?.expense ?: 0L
    fun bucketExpense(bucket: LedgerBucket, currency: String = "CNY"): Long =
        bucket.totals.firstOrNull { it.currency == currency }?.expense ?: 0L
}

internal data class LedgerSelection(
    val tab: LedgerTab = LedgerTab.DETAIL,
    val detail: LedgerPeriod = LedgerPeriod.DAY,
    val analysis: LedgerPeriod = LedgerPeriod.MONTH,
    val anchor: LocalDate = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date,
)

internal data class LedgerProjection(
    val ledger: LedgerState,
    val primaryCurrency: String,
    val buckets: List<LedgerBucket>,
    val totals: List<LedgerTotal>,
    val previousExpense: Long,
    val trend: List<LedgerBucket>,
    val categories: List<LedgerCategoryTotal>,
    val merchants: List<LedgerMerchantTotal>,
    val pending: List<LedgerEntry>,
)

internal fun projectLedger(
    selection: LedgerSelection,
    ledger: LedgerState,
    zone: TimeZone = TimeZone.currentSystemDefault(),
    engine: LedgerEngine = LedgerEngine(),
): LedgerProjection {
    val scope = if (selection.tab == LedgerTab.DETAIL) selection.detail else selection.analysis
    val (from, to) = engine.range(scope, selection.anchor, zone)
    val totals = engine.totals(ledger, from, to)
    val currency = totals.maxByOrNull { it.expense }?.takeIf { it.expense > 0L }?.currency
        ?: totals.firstOrNull()?.currency ?: "CNY"
    val buckets = if (selection.tab == LedgerTab.DETAIL) {
        engine.buckets(ledger, selection.detail, selection.anchor, zone).filter { it.entries.isNotEmpty() }
    } else {
        emptyList()
    }
    val trend = if (selection.tab == LedgerTab.ANALYSIS) {
        when (selection.analysis) {
            LedgerPeriod.QUARTER -> engine.buckets(ledger, LedgerPeriod.WEEK, selection.anchor, zone, count = 13)
            LedgerPeriod.YEAR -> engine.buckets(ledger, LedgerPeriod.MONTH, selection.anchor, zone, count = 12)
            else -> engine.buckets(ledger, LedgerPeriod.DAY, selection.anchor, zone, count = selection.anchor.dayOfMonth)
        }.reversed()
    } else {
        emptyList()
    }
    return LedgerProjection(
        ledger = ledger,
        primaryCurrency = currency,
        buckets = buckets,
        totals = totals,
        previousExpense = engine.previousExpense(ledger, scope, selection.anchor, zone, currency),
        trend = trend,
        categories = if (selection.tab == LedgerTab.ANALYSIS) {
            engine.categoryTotals(ledger, selection.analysis, selection.anchor, zone, currency)
        } else {
            emptyList()
        },
        merchants = if (selection.tab == LedgerTab.ANALYSIS) {
            engine.merchantTotals(ledger, selection.analysis, selection.anchor, zone, limit = 5, currency = currency)
        } else {
            emptyList()
        },
        pending = ledger.entries.filter { it.status == LedgerStatus.PENDING }.sortedByDescending { it.receivedAt },
    )
}

private data class CachedProjection(val ledger: LedgerState, val projection: LedgerProjection)

private object LedgerProjectionCache {
    private val entries = mutableMapOf<LedgerSelection, CachedProjection>()

    fun get(selection: LedgerSelection, ledger: LedgerState): LedgerProjection? = synchronized(entries) {
        entries[selection]?.takeIf { it.ledger === ledger }?.projection
    }

    fun put(selection: LedgerSelection, ledger: LedgerState, projection: LedgerProjection) = synchronized(entries) {
        if (entries.size > 16) entries.clear()
        entries[selection] = CachedProjection(ledger, projection)
    }
}

private fun LedgerUiState.applyProjection(selection: LedgerSelection, projection: LedgerProjection): LedgerUiState = copy(
    tab = selection.tab,
    detail = selection.detail,
    analysis = selection.analysis,
    anchor = selection.anchor,
    ledger = projection.ledger,
    primaryCurrency = projection.primaryCurrency,
    buckets = projection.buckets,
    totals = projection.totals,
    previousExpense = projection.previousExpense,
    trend = projection.trend,
    categories = projection.categories,
    merchants = projection.merchants,
    pending = projection.pending,
    entry = entry?.let { open -> projection.ledger.entries.firstOrNull { it.id == open.id } },
    failed = false,
    loaded = true,
)

class LedgerViewModel internal constructor(
    private val repository: BookkeepingRepository,
    private val service: BookkeepingService,
    private val phone: PhoneAssistantService,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val projector: suspend (LedgerSelection, LedgerState) -> LedgerProjection = { selection, ledger ->
        projectLedger(selection, ledger)
    },
) : ViewModel() {
    private val engine = LedgerEngine()
    private val initialSelection = LedgerSelection()
    private val initialLedger = repository.cachedSnapshot()
    private val initialProjection = initialLedger?.let { LedgerProjectionCache.get(initialSelection, it) }
    private val mutableState = MutableStateFlow(
        if (initialProjection != null) {
            LedgerUiState(
                tab = initialSelection.tab,
                detail = initialSelection.detail,
                analysis = initialSelection.analysis,
                anchor = initialSelection.anchor,
            ).applyProjection(initialSelection, initialProjection)
        } else {
            LedgerUiState(
                tab = initialSelection.tab,
                detail = initialSelection.detail,
                analysis = initialSelection.analysis,
                anchor = initialSelection.anchor,
            )
        },
    )
    val state = mutableState.asStateFlow()

    private class RecomputeRequest(
        val selection: LedgerSelection,
        val ledger: LedgerState?,
        val loaded: Boolean,
    )

    private val requests = MutableStateFlow(
        RecomputeRequest(initialSelection, initialLedger, initialLedger != null),
    )

    init {
        viewModelScope.launch(computeDispatcher) {
            requests.collectLatest { request ->
                val ledger = request.ledger ?: return@collectLatest
                val selection = request.selection
                val projection = projector(selection, ledger)
                currentCoroutineContext().ensureActive()
                if (repository.cachedSnapshot() === ledger) {
                    LedgerProjectionCache.put(selection, ledger, projection)
                }
                mutableState.update { current -> current.applyProjection(selection, projection) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            var backfillStarted = false
            repository.observe()
                .catch { mutableState.update { it.copy(failed = true) } }
                .collect { ledger ->
                    requests.update { current ->
                        if (current.ledger === ledger && current.loaded) current
                        else RecomputeRequest(current.selection, ledger, loaded = true)
                    }
                    if (!backfillStarted) {
                        backfillStarted = true
                        viewModelScope.launch(Dispatchers.IO) { repository.backfillCategoriesOnce() }
                    }
                }
        }
    }

    private fun updateSelection(transform: (LedgerSelection) -> LedgerSelection) {
        requests.update { current ->
            val next = transform(current.selection)
            if (next == current.selection) current else RecomputeRequest(next, current.ledger, current.loaded)
        }
    }

    fun selectTab(tab: LedgerTab) = updateSelection { it.copy(tab = tab) }

    fun selectPeriod(sourceTab: LedgerTab, period: LedgerPeriod) {
        val allowed = if (sourceTab == LedgerTab.DETAIL) DETAIL_PERIODS else ANALYSIS_PERIODS
        if (period !in allowed) return
        updateSelection { selection ->
            if (selection.tab != sourceTab) selection
            else if (sourceTab == LedgerTab.DETAIL) selection.copy(detail = period)
            else selection.copy(analysis = period)
        }
    }

    fun shift(sourceTab: LedgerTab, delta: Int) {
        updateSelection { selection ->
            if (selection.tab != sourceTab) selection
            else {
                val scope = if (sourceTab == LedgerTab.DETAIL) selection.detail else selection.analysis
                selection.copy(anchor = engine.shift(selection.anchor, scope, delta))
            }
        }
    }

    fun openEntry(id: String) = mutableState.update { it.copy(entry = it.ledger.entries.firstOrNull { entry -> entry.id == id }) }

    fun closeEntry() = mutableState.update { it.copy(entry = null) }

    fun setCategory(id: String, category: LedgerCategory, remember: Boolean) = action { service.setCategory(id, category, remember) }

    fun setNote(id: String, text: String) = action { service.setNote(id, text) }

    fun setExcluded(id: String, excluded: Boolean) = action { service.setExcluded(id, excluded) }

    /** Moving a wrong entry into the reminder list; the ledger entry is dropped afterwards. */
    fun moveToTodo(entry: LedgerEntry) {
        action {
            phone.moveLedgerToTodo(entry.id)
            mutableState.update { it.copy(entry = null) }
        }
    }

    fun edit(id: String, amount: String, currency: String, kind: LedgerKind, merchant: String, onSaved: () -> Unit) = action {
        service.edit(id, amount, currency, kind, merchant)
        withContext(Dispatchers.Main) { onSaved() }
    }

    fun dismiss(id: String, status: LedgerStatus) = action {
        service.dismiss(id, status)
        mutableState.update { it.copy(entry = null) }
    }

    fun refresh() = action {
        val ledger = repository.snapshot()
        requests.update { current -> RecomputeRequest(current.selection, ledger, loaded = true) }
    }

    private fun action(block: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.update { it.copy(busy = true, failed = false) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.update { it.copy(failed = true) }
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }
}
