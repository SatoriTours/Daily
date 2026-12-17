package com.dailysatori.service.contentsource

import com.dailysatori.service.asynctask.AsyncTaskCancelledException
import com.dailysatori.service.asynctask.AsyncTaskExecutionLease
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.External_favorite_source
import com.dailysatori.shared.db.Remote_news_source

enum class SourceOwnershipKind { EXTERNAL, REMOTE }

/** The one configuration a sync run may write. Issued from the stored row before the first request. */
data class SyncOwnership(
    val kind: SourceOwnershipKind,
    val sourceId: Long,
    val signature: String,
    val executionLease: AsyncTaskExecutionLease? = null,
) {
    class Lost(path: String) : IllegalStateException("来源已变更，放弃旧结果：$path")
}

/**
 * Shared read/write boundary for pull-owned writes. Every write group runs in one database transaction
 * that first re-reads the owner row, so the validity check is serialized with a removal or switch.
 * User-initiated writes take no owner: they are the ones that change the configuration.
 */
class ContentSourceOwnershipGate(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries

    fun external(sourceId: Long): SyncOwnership? = q.selectExternalFavoriteSourceById(sourceId)
        .executeAsOneOrNull()
        ?.takeIf { it.removed_at == 0L && it.enabled == 1L }
        ?.let { SyncOwnership(SourceOwnershipKind.EXTERNAL, sourceId, it.pullSignature()) }

    fun remote(sourceId: Long): SyncOwnership? = q.selectRemoteNewsSourceById(sourceId)
        .executeAsOneOrNull()
        ?.takeIf { it.removed_at == 0L && it.enabled == 1L }
        ?.let { SyncOwnership(SourceOwnershipKind.REMOTE, sourceId, it.pullSignature()) }

    /** The stored row itself; callers that must use it for URL/credential take the owner from it. */
    fun remoteSource(id: Long): Remote_news_source? = q.selectRemoteNewsSourceById(id).executeAsOneOrNull()

    fun externalSource(id: Long): External_favorite_source? =
        q.selectExternalFavoriteSourceById(id).executeAsOneOrNull()

    /**
     * Owner taken from the exact row a run read: address, credential and owner then belong to one
     * snapshot. This never re-reads the row.
     */
    fun remoteOwnerOf(source: Remote_news_source): SyncOwnership? =
        source.takeIf { it.removed_at == 0L && it.enabled == 1L }
            ?.let { SyncOwnership(SourceOwnershipKind.REMOTE, it.id, it.pullSignature()) }

    fun externalOwnerOf(source: External_favorite_source): SyncOwnership? =
        source.takeIf { it.removed_at == 0L && it.enabled == 1L }
            ?.let { SyncOwnership(SourceOwnershipKind.EXTERNAL, it.id, it.pullSignature()) }

    fun isCurrent(owner: SyncOwnership): Boolean = currentSignature(owner) == owner.signature

    fun <T> write(owner: SyncOwnership, path: String, block: () -> T): T =
        q.transactionWithResult {
            owner.executionLease?.let { lease ->
                val run = q.selectAsyncTaskById(lease.taskId).executeAsOneOrNull()
                if (run?.status != "running" || run.lease_owner != lease.owner) throw AsyncTaskCancelledException()
            }
            if (!isCurrent(owner)) throw SyncOwnership.Lost(path)
            block()
        }

    private fun currentSignature(owner: SyncOwnership): String? = when (owner.kind) {
        SourceOwnershipKind.EXTERNAL -> q.selectExternalFavoriteSourceById(owner.sourceId)
            .executeAsOneOrNull()?.takeIf { it.removed_at == 0L && it.enabled == 1L }?.pullSignature()
        SourceOwnershipKind.REMOTE -> q.selectRemoteNewsSourceById(owner.sourceId)
            .executeAsOneOrNull()?.takeIf { it.removed_at == 0L && it.enabled == 1L }?.pullSignature()
    }
}
