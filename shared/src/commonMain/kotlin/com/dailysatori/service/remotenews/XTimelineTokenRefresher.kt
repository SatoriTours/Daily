package com.dailysatori.service.remotenews

data class XTimelineTokens(val accessToken: String, val refreshToken: String)

/** The outcome of one token refresh: a grant that is gone is not a temporary network problem. */
sealed interface XTimelineRefreshResult {
    data class Success(val tokens: XTimelineTokens) : XTimelineRefreshResult

    /** The authorization was revoked or invalid (invalid_grant): the user must authorize again. */
    data object Revoked : XTimelineRefreshResult

    /** I/O, rate limit or a server error: the credential and the progress stay and the run retries. */
    data object Transient : XTimelineRefreshResult
    /** The OAuth client is missing or wrong (invalid_client): a configuration problem, not a revocation. */
    data object ConfigurationError : XTimelineRefreshResult
}

/**
 * Refreshes one timeline's own user token with the client id stored on that same row. Implementations must
 * map "invalid grant" to [XTimelineRefreshResult.Revoked] and every temporary condition to
 * [XTimelineRefreshResult.Transient]; cancellation always propagates.
 */
fun interface XTimelineTokenRefresher {
    suspend fun refresh(refreshToken: String, clientId: String): XTimelineRefreshResult
}
