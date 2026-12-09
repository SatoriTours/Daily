package com.dailysatori.service.remotenews

import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.XTimelineCredentialRepository
import com.dailysatori.service.contentsource.REMOTE_SOURCE_PURPOSE_X_TIMELINE
import com.dailysatori.shared.db.DailySatoriDatabase

sealed interface XTimelineAuthOutcome {
    /** The verified account is bound to this timeline source; the credential and the API transport are stored. */
    data class Applied(val sourceId: Long) : XTimelineAuthOutcome
    /** The row changed since the authorization started; nothing is written. */
    data object Stale : XTimelineAuthOutcome
    /** The row is gone or is not a timeline: no orphan source is created. */
    data object Unavailable : XTimelineAuthOutcome
    /** Another X account is already bound to this timeline source; the caller offers a separate source. */
    data object AccountMismatch : XTimelineAuthOutcome
}

/**
 * Writes one verified X timeline authorization. Only the subscription row that started the flow receives
 * the credential: the account is already verified against /users/me by the caller, the generation must
 * still match, and the previously saved RSS address is kept. No bookmark row or scheduler entry is
 * touched here.
 */
class XTimelineAuthorizationService(
    private val sources: RemoteNewsSourceRepository,
    private val credentials: XTimelineCredentialRepository,
    private val db: DailySatoriDatabase,
) {
    /**
     * Creates a brand-new timeline row from a verified authorization: no feed address is required, and the
     * row exists only after the account was verified. Nothing else is written when this fails.
     */
    fun create(
        name: String,
        accountId: String,
        accountName: String,
        authJson: String,
    ): XTimelineAuthOutcome = db.dailySatoriQueries.transactionWithResult {
        val sourceId = when (val created = sources.saveModeChecked(
            id = null,
            name = name.trim().ifBlank { "X 时间轴" },
            mode = com.dailysatori.service.contentsource.ContentTransportMode.API,
            address = "https://api.x.com/2/users/" + accountId + "/timelines/reverse_chronological",
            token = "",
            enabled = true,
            capability = null,
            purpose = REMOTE_SOURCE_PURPOSE_X_TIMELINE,
        )) {
            is com.dailysatori.data.repository.RemoteNewsSaveResult.Created -> created.id
            // A conflicting identity is not "the same source": nothing is created and no credential is
            // written; the caller offers the existing row instead.
            else -> throw XTimelineAuthOutcomeCollision()
        }
        credentials.save(sourceId, accountId, accountName, authJson, cursor = "")
        XTimelineAuthOutcome.Applied(sourceId)
    }

    /** Rolls the transaction back: a colliding identity must not leave a half-written credential. */
    private class XTimelineAuthOutcomeCollision : IllegalStateException("timeline identity collision")

    fun apply(
        sourceId: Long,
        expectedGeneration: Long,
        accountId: String,
        accountName: String,
        authJson: String,
    ): XTimelineAuthOutcome = db.dailySatoriQueries.transactionWithResult {
        val source = sources.getById(sourceId)
            ?.takeIf { it.removed_at == 0L && it.purpose == REMOTE_SOURCE_PURPOSE_X_TIMELINE }
            ?: return@transactionWithResult XTimelineAuthOutcome.Unavailable
        if (source.config_generation != expectedGeneration) {
            return@transactionWithResult XTimelineAuthOutcome.Stale
        }
        val existing = credentials.get(sourceId)
        // An existing timeline is one account's feed: another account must become its own source instead
        // of silently replacing this one, and nothing is written when that happens.
        if (existing != null && existing.account_id.isNotBlank() && existing.account_id != accountId) {
            return@transactionWithResult XTimelineAuthOutcome.AccountMismatch
        }
        // The transport switch is written first: a conflicting identity is reported before any credential
        // is touched, so a collision leaves the stored row, cursor and generation exactly as they were.
        val switched = sources.saveModeChecked(
            id = sourceId,
            name = source.name,
            mode = com.dailysatori.service.contentsource.ContentTransportMode.API,
            address = "https://api.x.com/2/users/" + accountId + "/timelines/reverse_chronological",
            token = "",
            enabled = source.enabled == 1L,
            capability = null,
            purpose = null,
        )
        if (switched is com.dailysatori.data.repository.RemoteNewsSaveResult.Duplicate) {
            throw XTimelineAuthOutcomeCollision()
        }
        // The credential belongs to this row only; an existing cursor survives a re-authorization.
        credentials.save(
            remoteSourceId = sourceId,
            accountId = accountId,
            accountName = accountName,
            authJson = authJson,
            cursor = existing?.cursor.orEmpty(),
        )
        // A re-authorization invalidates any run that started with the previous credential.
        sources.bumpGeneration(sourceId)
        XTimelineAuthOutcome.Applied(sourceId)
    }
}
