package com.dailysatori.data.repository

import com.dailysatori.config.SettingKeys
import com.dailysatori.shared.db.DailySatoriDatabase

/**
 * Single source of truth for automatic AI permission on diary threads.
 * Local transcript protection lives on the diary root row and survives attachment deletion.
 */
internal class DiaryTranscriptPrivacy(private val db: DailySatoriDatabase) {
    private val queries get() = db.dailySatoriQueries

    fun canRunAutomaticAi(recordId: Long): Boolean {
        if (SettingRepository(db).get(SettingKeys.speechLocalAiSharing) == "true") return true
        return !hasProtectedLocalTranscript(recordId)
    }

    fun hasProtectedLocalTranscript(recordId: Long): Boolean {
        val rootId = rootIdOf(recordId) ?: recordId
        return queries.selectDiaryLocalTranscriptMarker(rootId).executeAsOne() > 0L
    }

    private fun rootIdOf(recordId: Long): Long? =
        queries.selectDiaryById(recordId).executeAsOneOrNull()?.let { it.parent_diary_id ?: it.id }
}
