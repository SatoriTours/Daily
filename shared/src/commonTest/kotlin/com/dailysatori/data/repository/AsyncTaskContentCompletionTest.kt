package com.dailysatori.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class AsyncTaskContentCompletionTest {
    private suspend fun withRepo(block: suspend (JdbcSqliteDriver, AsyncTaskRepository) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            block(driver, AsyncTaskRepository(DailySatoriDatabase(driver)))
        }
    }

    private fun JdbcSqliteDriver.insert(
        type: String,
        status: String = "succeeded",
        finishedAt: Long,
        resultJson: String = "",
        checkpointJson: String = "",
        progressCurrent: Int = 0,
        progressTotal: Int = 0,
        message: String = "",
    ) {
        execute(null, "INSERT INTO async_task(type,status,payload_json,checkpoint_json,result_json,progress_current,progress_total,progress_message,created_at,updated_at,finished_at) " +
            "VALUES('$type','$status','{}','$checkpointJson','$resultJson',$progressCurrent,$progressTotal,'$message',1,1,$finishedAt)", 0)
    }

    private suspend fun AsyncTaskRepository.latest() = observeLatestCompletedContentTask().first()

    @Test fun contentCompletionUsesRealStructuredReceiptsAndValidControls() = runBlocking {
        withRepo { driver, repo ->
            driver.insert("remote_article_sync", finishedAt = 100,
                resultJson = "{\"inserted\":2,\"updated\":0,\"skipped\":0,\"failureCount\":0,\"sourceIds\":[7]}")
            assertEquals(100L, repo.latest())

            driver.insert("remote_article_sync", finishedAt = 200, resultJson = "{\"sourceIds\":[]}")
            driver.insert("remote_article_sync", finishedAt = 210)
            driver.insert("remote_news_fetch", finishedAt = 220, checkpointJson = "{\"stage\":\"skipped\",\"tickDecision\":\"SKIP_STALE\"}")
            driver.insert("remote_news_fetch", finishedAt = 230, checkpointJson = "{\"stage\":\"completed\"}", resultJson = "{\"outcome\":\"empty\"}")
            driver.insert("external_favorite_sync", finishedAt = 240, checkpointJson = "{\"phase\":\"queued\"}")
            driver.insert("external_favorite_sync", finishedAt = 250, checkpointJson = "{\"phase\":\"latest\"}")
            driver.insert("external_favorite_sync", finishedAt = 255,
                checkpointJson = "{\"phase\":\"complete\"}", resultJson = "{\"outcome\":\"skipped\"}")
            driver.insert("news_opportunity_analysis", finishedAt = 260, checkpointJson = "{\"completed\":0,\"total\":0}")
            driver.insert("news_opportunity_analysis", finishedAt = 270, progressCurrent = 0, progressTotal = 0)
            assertEquals(100L, repo.latest())

            driver.insert("remote_news_fetch", finishedAt = 300, checkpointJson = "{\"stage\":\"completed\"}")
            assertEquals(300L, repo.latest())

            driver.insert("external_favorite_sync", finishedAt = 400,
                checkpointJson = "{\"phase\":\"complete\",\"pagesSeen\":1,\"itemsSeen\":4}")
            assertEquals(400L, repo.latest())

            driver.insert("news_opportunity_analysis", finishedAt = 500, progressCurrent = 2, progressTotal = 2,
                checkpointJson = "{\"completed\":2,\"total\":2}")
            assertEquals(500L, repo.latest())

            driver.insert("remote_article_sync", status = "failed", finishedAt = 600,
                resultJson = "{\"sourceIds\":[7]}")
            driver.insert("remote_article_sync", status = "cancelled", finishedAt = 700,
                resultJson = "{\"sourceIds\":[7]}")
            assertEquals(500L, repo.latest())
        }
    }

    @Test fun legacyUnbackedSuccessAndZeroProgressNeverOverrideActualCompletion() = runBlocking {
        withRepo { driver, repo ->
            driver.insert("remote_article_sync", finishedAt = 1000,
                resultJson = "{\"inserted\":1,\"sourceIds\":[1]}")
            driver.insert("remote_article_sync", finishedAt = 1100)
            driver.insert("remote_news_fetch", finishedAt = 1200)
            driver.insert("remote_news_fetch", finishedAt = 1300, checkpointJson = "{\"stage\":\"completed\"}", resultJson = "{\"outcome\":\"empty\"}")
            driver.insert("external_favorite_sync", finishedAt = 1400)
            driver.insert("news_opportunity_analysis", finishedAt = 1500)
            assertEquals(1000L, repo.latest())
        }
    }
}
