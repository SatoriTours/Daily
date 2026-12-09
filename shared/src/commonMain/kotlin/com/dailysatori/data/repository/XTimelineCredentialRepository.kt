package com.dailysatori.data.repository

import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.X_timeline_credential
import kotlinx.datetime.Clock

/** The personal X timeline's own user authorization; never the bookmark account's credential. */
class XTimelineCredentialRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries

    fun get(remoteSourceId: Long): X_timeline_credential? =
        q.selectXTimelineCredential(remoteSourceId).executeAsOneOrNull()

    fun save(remoteSourceId: Long, accountId: String, accountName: String, authJson: String, cursor: String) {
        val now = Clock.System.now().toEpochMilliseconds()
        q.upsertXTimelineCredential(remoteSourceId, accountId.trim(), accountName.trim(), authJson, cursor, now, now)
    }

    fun updateCursor(remoteSourceId: Long, cursor: String) {
        q.updateXTimelineCursor(cursor, Clock.System.now().toEpochMilliseconds(), remoteSourceId)
    }

    fun delete(remoteSourceId: Long) = q.deleteXTimelineCredential(remoteSourceId)
}
