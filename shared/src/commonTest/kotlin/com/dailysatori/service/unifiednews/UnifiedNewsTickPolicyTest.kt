package com.dailysatori.service.unifiednews

import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

class UnifiedNewsTickPolicyTest {
    private val tick = 1_000_000L

    @Test
    fun onlyTheRealFinalContentEndIsAnAliasNotAnyAdjacentMillisecond() {
        val zone = TimeZone.of("Asia/Shanghai")
        val midnight = 1797436800000L
        val legacyEnd = 1797436799999L
        val morning = midnight + 8 * 60 * 60_000L
        assertEquals(UnifiedNewsTickDecision.GENERATE, unifiedNewsTickDecision(legacyEnd, midnight, null, timeZone = zone))
        assertEquals(UnifiedNewsTickDecision.SKIP_STALE, unifiedNewsTickDecision(legacyEnd - 1, midnight, null, timeZone = zone))
        assertEquals(UnifiedNewsTickDecision.SKIP_STALE, unifiedNewsTickDecision(morning - 1, morning, null, timeZone = zone))
        assertEquals(UnifiedNewsTickDecision.SKIP_STALE, unifiedNewsTickDecision(legacyEnd, morning, null, timeZone = zone))
    }

    @Test
    fun currentTickWithoutSummaryGenerates() {
        assertEquals(
            UnifiedNewsTickDecision.GENERATE,
            unifiedNewsTickDecision(tickDueAtMs = tick, latestDueAtMs = tick, latestSuccessfulAtMs = null),
        )
        assertEquals(
            UnifiedNewsTickDecision.GENERATE,
            unifiedNewsTickDecision(tickDueAtMs = tick, latestDueAtMs = tick, latestSuccessfulAtMs = tick - 1),
        )
    }

    @Test
    fun lateWorkForAnOlderTickIsStale() {
        assertEquals(
            UnifiedNewsTickDecision.SKIP_STALE,
            unifiedNewsTickDecision(tickDueAtMs = tick - 60_000, latestDueAtMs = tick, latestSuccessfulAtMs = null),
        )
    }

    @Test
    fun aTickThatAlreadyProducedASummaryIsNotRegenerated() {
        assertEquals(
            UnifiedNewsTickDecision.SKIP_GENERATED,
            unifiedNewsTickDecision(tickDueAtMs = tick, latestDueAtMs = tick, latestSuccessfulAtMs = tick),
        )
        assertEquals(
            UnifiedNewsTickDecision.SKIP_GENERATED,
            unifiedNewsTickDecision(tickDueAtMs = tick, latestDueAtMs = tick, latestSuccessfulAtMs = tick + 1),
        )
    }

    @Test
    fun manualRefreshIsNeverBlockedByAutomaticDeduplication() {
        assertEquals(
            UnifiedNewsTickDecision.GENERATE,
            unifiedNewsTickDecision(tickDueAtMs = tick, latestDueAtMs = tick, latestSuccessfulAtMs = tick, manual = true),
        )
        assertEquals(
            UnifiedNewsTickDecision.GENERATE,
            unifiedNewsTickDecision(tickDueAtMs = tick - 60_000, latestDueAtMs = tick, latestSuccessfulAtMs = tick, manual = true),
        )
        assertEquals(
            UnifiedNewsTickDecision.GENERATE,
            unifiedNewsTickDecision(tickDueAtMs = null, latestDueAtMs = tick, latestSuccessfulAtMs = tick, manual = true),
        )
    }

    @Test
    fun legacyWorkWithoutTickIdentityKeepsPreviousBehaviour() {
        assertEquals(
            UnifiedNewsTickDecision.GENERATE,
            unifiedNewsTickDecision(tickDueAtMs = null, latestDueAtMs = tick, latestSuccessfulAtMs = tick),
        )
    }
}
