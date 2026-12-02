package com.dailysatori.data.repository

import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.*

internal const val DIARY_TIMELINE_PAGE_SIZE = 50

/** Keep previous page results when only the requested window grows. A SQL invalidation instead
 * rebuilds all requested pages in one read transaction, so edited/deleted roots can't leave holes. */
internal fun <K, V> DailySatoriDatabase.diaryPages(
    keys: Flow<List<K>>,
    invalidations: Flow<*>,
    read: (K) -> V,
): Flow<List<V>> = flow {
    var previousSignal: Any? = null
    var previous = emptyMap<K, V>()
    combine(keys, invalidations.map { Any() }) { pages, signal -> pages to signal }.collect { (pages, signal) ->
        val reusable = if (signal === previousSignal) previous else emptyMap()
        previous = transactionWithResult { pages.associateWith { reusable[it] ?: read(it) } }
        previousSignal = signal
        emit(pages.map(previous::getValue))
    }
}.flowOn(Dispatchers.IO)
