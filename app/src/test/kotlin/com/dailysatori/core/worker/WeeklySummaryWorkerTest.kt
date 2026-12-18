package com.dailysatori.core.worker

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone

class WeeklySummaryWorkerTest {
    private val hongKong = TimeZone.of("Asia/Hong_Kong")

    @Test
    fun nextRunIsMondayAtThree() {
        val sundayNoon = Instant.parse("2026-07-26T04:00:00Z")
        val mondayAfterDue = Instant.parse("2026-07-27T00:00:00Z")

        assertEquals(15 * 60 * 60 * 1000L, nextWeeklySummaryDelayMs(sundayNoon, hongKong))
        assertEquals(6 * 24 * 60 * 60 * 1000L + 19 * 60 * 60 * 1000L, nextWeeklySummaryDelayMs(mondayAfterDue, hongKong))
    }

    @Test
    fun beforeMondayThreeThePreviousNewlyCompletedWeekIsNotYetDue() {
        val before = Instant.parse("2026-07-26T18:59:59Z")
        val at = Instant.parse("2026-07-26T19:00:00Z")
        val previous = com.dailysatori.service.weekly.latestDueWeeklySummaryRange(before, hongKong)
        val next = com.dailysatori.service.weekly.latestDueWeeklySummaryRange(at, hongKong)
        assertEquals(Instant.parse("2026-07-12T16:00:00Z").toEpochMilliseconds(), previous.first)
        assertEquals(Instant.parse("2026-07-19T16:00:00Z").toEpochMilliseconds(), next.first)
        assertEquals(Instant.parse("2026-07-26T15:59:59.999Z").toEpochMilliseconds(), next.second)
    }

    @Test
    fun applicationEnsuresWeeklySummarySchedule() {
        val application = File("src/main/kotlin/com/dailysatori/DailySatoriApplication.kt").readText()
        val worker = File("src/main/kotlin/com/dailysatori/core/worker/WeeklySummaryWorker.kt").readText()

        assertTrue(application.contains("WeeklySummaryScheduler(this).ensureScheduled()"))
        assertTrue(worker.contains("PeriodicWorkRequestBuilder<WeeklySummaryWorker>(7, TimeUnit.DAYS)"))
        assertTrue(worker.contains("NetworkType.CONNECTED"))
    }
}
