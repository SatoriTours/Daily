package com.dailysatori.service.unifiednews

import kotlinx.datetime.TimeZone

enum class UnifiedNewsTickDecision { GENERATE, SKIP_STALE, SKIP_GENERATED }

/**
 * One tick identity travels from scheduling into the queue payload and is re-evaluated at
 * execution time. Only the newest due tick may generate, a tick that already produced a summary is
 * skipped, and an explicit manual refresh is never blocked by automatic de-duplication.
 */
fun unifiedNewsTickDecision(
    tickDueAtMs: Long?,
    latestDueAtMs: Long,
    latestSuccessfulAtMs: Long?,
    manual: Boolean = false,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): UnifiedNewsTickDecision {
    if (manual) return UnifiedNewsTickDecision.GENERATE
    if (tickDueAtMs == null) return UnifiedNewsTickDecision.GENERATE
    val due = unifiedNewsTickIdentity(tickDueAtMs, timeZone).dueAtMs
    if (due < unifiedNewsTickIdentity(latestDueAtMs, timeZone).dueAtMs) return UnifiedNewsTickDecision.SKIP_STALE
    if (latestSuccessfulAtMs != null && latestSuccessfulAtMs >= due) {
        return UnifiedNewsTickDecision.SKIP_GENERATED
    }
    return UnifiedNewsTickDecision.GENERATE
}
