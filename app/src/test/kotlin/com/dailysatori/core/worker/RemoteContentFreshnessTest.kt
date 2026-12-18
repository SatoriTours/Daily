package com.dailysatori.core.worker

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteContentFreshnessTest {
    @Test fun failingFirstEightSourcesCannotStarveTheNinth() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repository = RemoteNewsSourceRepository(db)
            repeat(10) { repository.save(null, "$it", "https://source$it.example/rss", "", true) }
            val sources = repository.getEnabled().sortedBy { it.id }
            val freshness = RemoteContentFreshness(SettingRepository(db))
            val start = 100_000_000L
            sources.take(8).forEach { freshness.attempted(it, start) }
            val due = freshness.oldestFirst(sources).filter { freshness.eligible(it, start + 3_600_000L, 3_600_000L) }.take(8)
            assertTrue(due.first().id == sources[8].id)
            assertTrue(due.any { it.id == sources[9].id })
            freshness.attempted(sources.first(), start + 3_600_000L)
            assertFalse(freshness.eligible(sources.first(), start + 3_600_000L + 16 * 60_000L, 3_600_000L))
        }
    }

    @Test fun oneSourceSuccessNeverMasksAnotherSourceFailureOrChangedConfiguration() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "A", "https://a.example/rss", "", true)
            sources.save(null, "B", "https://b.example/rss", "", true)
            val (a, b) = sources.getEnabled()
            val freshness = RemoteContentFreshness(SettingRepository(db))
            val at = 100_000_000L
            val minute = 60_000L
            freshness.succeeded(a, at)
            freshness.attempted(b, at)
            assertFalse(freshness.eligible(a, at + 20 * minute, 30 * minute))
            assertFalse(freshness.eligible(b, at + 10 * minute, 30 * minute))
            assertTrue(freshness.eligible(b, at + 20 * minute, 30 * minute), "an attempt is only a cooldown")
            assertTrue(freshness.eligible(a, at + 30 * minute, 30 * minute))
            assertFalse(freshness.eligible(a, at + 30 * minute, 60 * minute))
            assertTrue(freshness.eligible(a.copy(updated_at = a.updated_at + 1), at, 60 * minute))
        }
    }
}
