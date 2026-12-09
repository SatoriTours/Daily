package com.dailysatori.core.auth

import com.dailysatori.service.externalfavorites.ExternalAuthIntent
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * One authorization completion, published by the OAuth callback with the request id it started from.
 * A page reacts to its own event instead of observing row counts, so a same-account re-authorization
 * (which inserts no row) and a cancelled or failed authorization cannot close the wrong page.
 */
data class ExternalAuthCompleted(
    val requestId: String,
    val sourceId: Long,
    val intent: ExternalAuthIntent,
    val transportChanged: Boolean,
    val created: Boolean,
    /** "favorites" or "timeline"; a page reacts only to its own purpose and request id. */
    val purpose: String = "favorites",
    /** Timeline only: false when the verified result was not stored (stale/removed row). */
    val applied: Boolean = true,
)

object ExternalAuthEvents {
    val completions = MutableSharedFlow<ExternalAuthCompleted>(extraBufferCapacity = 8)

    fun publish(event: ExternalAuthCompleted) {
        completions.tryEmit(event)
    }
}
