package com.dailysatori.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WeeklySummaryRepositoryTest {
    @Test fun scheduledClaimDoesNotRegenerateSuccessfulOrPossiblyAlreadySentWeeks() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val repo = WeeklySummaryRepository(DailySatoriDatabase(driver))
            val row = repo.getOrCreate(100, 200)
            assertTrue(repo.claimGeneration(row.id, pendingOnly = true))
            assertFalse(repo.claimGeneration(row.id, staleAfterMs = 0, pendingOnly = true))
            repo.update(row.id, "已完成周总结", 1, 0, 0, null, null, null, null, "completed")
            assertFalse(repo.claimGeneration(row.id, pendingOnly = true))
            assertEquals("已完成周总结", repo.getByWeekRange(100, 200)?.content)
            assertTrue(repo.claimGeneration(row.id), "explicit manual regeneration stays supported")
        }
    }

    @Test
    fun weekRangeIsIdempotentAndGenerationHasSingleOwner() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val repository = WeeklySummaryRepository(db)

        val first = repository.getOrCreate(100, 200)
        val second = repository.getOrCreate(100, 200)

        assertEquals(first.id, second.id)
        assertEquals(1, db.dailySatoriQueries.selectWeeklySummaries().executeAsList().size)
        assertTrue(repository.claimGeneration(first.id))
        assertFalse(repository.claimGeneration(first.id))
        driver.close()
    }
}
