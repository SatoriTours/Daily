package com.dailysatori.service.contentsource

import com.dailysatori.data.repository.ContentSourceLinkRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.shared.db.DailySatoriDatabase

/**
 * Removal of one logical source: the association (if any) and both persisted sides change in one
 * transaction, so a half-finished delete can never leave a link that suppresses the surviving side's
 * sync. Nothing here deletes articles, favorites, cursors or credentials.
 */
class ContentSourceRemovalService(
    private val db: DailySatoriDatabase,
    private val favoriteSources: ExternalFavoriteSourceRepository,
    private val remoteSources: RemoteNewsSourceRepository,
    private val links: ContentSourceLinkRepository,
) {

    fun remove(externalSourceId: Long?, remoteSourceId: Long?) {
        if (externalSourceId == null && remoteSourceId == null) return
        db.dailySatoriQueries.transaction {
            externalSourceId?.let { id -> links.byExternal(id)?.let { link -> links.unlink(link.id) } }
            remoteSourceId?.let { id -> links.byRemote(id)?.let { link -> links.unlink(link.id) } }
            externalSourceId?.let(favoriteSources::remove)
            remoteSourceId?.let(remoteSources::remove)
        }
    }
}
