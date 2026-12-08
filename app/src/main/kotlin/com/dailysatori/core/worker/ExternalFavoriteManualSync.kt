package com.dailysatori.core.worker

import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.FavoriteSyncMode

/**
 * Manual sync of one saved favorites source. It goes through the very same queue, single-flight rules and
 * task rows as the external favorites manager, so the X favorites page reports the real run instead of a
 * private copy of it.
 */
interface ExternalFavoriteManualSync {
    /** Queues one sync run and returns its task id, or null when legacy WorkManager plumbing took over. */
    suspend fun enqueue(sourceId: Long): Long?

    /** Cancels the runs of this source and keeps everything already synced. */
    suspend fun cancel(sourceId: Long)
}

class SchedulerExternalFavoriteManualSync(
    private val scheduler: ExternalFavoriteSyncScheduler,
    private val sourceRepo: ExternalFavoriteSourceRepository,
) : ExternalFavoriteManualSync {
    override suspend fun enqueue(sourceId: Long): Long? =
        scheduler.enqueue(sourceId, FavoriteSyncMode.sync.name)

    override suspend fun cancel(sourceId: Long) {
        sourceRepo.getById(sourceId)?.let { scheduler.cancelSync(it) }
    }
}
