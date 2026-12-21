package com.dailysatori.ui.feature.unifiednews

import app.cash.sqldelight.db.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.util.concurrent.atomic.AtomicBoolean

class HeadlineUpdateFeedTest {
    private suspend fun MutableStateFlow<UnifiedNewsState>.await(predicate: (UnifiedNewsState) -> Boolean) =
        withTimeout(3000) { first(predicate) }

    private fun seed(driver: JdbcSqliteDriver) {
        DailySatoriDatabase.Schema.create(driver)
        driver.execute(null, "INSERT INTO unified_news_summary VALUES (1,'2026-12-18','daily',0,9999,'标题','旧正文 [R1]','success',NULL,NULL,100,100,100)", 0)
        driver.execute(null, "INSERT INTO unified_news_source VALUES (1,1,'R1','remote_article',1,NULL,'https://old.example/r1','旧来源','旧摘要',NULL)", 0)
    }

    private suspend fun CoroutineScope.launchFeed(
        raw: JdbcSqliteDriver,
        state: MutableStateFlow<UnifiedNewsState>,
        block: suspend () -> Unit,
    ) {
        val job = launch(Dispatchers.IO) {
            observeHeadlineFeed(UnifiedNewsSummaryRepository(DailySatoriDatabase(raw)), flowOf(false), state)
        }
        try { block() } finally { job.cancelAndJoin() }
    }

    @Test fun sameIdRewriteWithMatchingSourcesSwitchesBodyAndCitationTogether() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            launchFeed(raw, state) {
                state.await { it.displayedHeadline?.content == "旧正文 [R1]" && it.displayedHeadlineSources.singleOrNull()?.source_url == "https://old.example/r1" }
                raw.execute(null, "UPDATE unified_news_summary SET content='新正文 [R1]',generated_at=200,updated_at=200 WHERE id=1", 0)
                raw.execute(null, "UPDATE unified_news_source SET source_url='https://new.example/r1',title='新来源' WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                raw.notifyListeners("unified_news_source")
                val pending = state.await { it.pendingHeadline?.content == "新正文 [R1]" }
                assertEquals("旧正文 [R1]", pending.displayedHeadline?.content)
                assertEquals("https://old.example/r1", pending.displayedHeadlineSources.single().source_url)
                assertEquals("https://new.example/r1", pending.pendingHeadlineSources.single().source_url)

                raw.notifyListeners("unified_news_source")
                delay(100)
                assertEquals("https://new.example/r1", state.value.pendingHeadlineSources.single().source_url)
                assertEquals("https://old.example/r1", state.value.displayedHeadlineSources.single().source_url)

                state.update { it.withHeadlineReadingAwayFromTop(false) }
                val adopted = state.value
                assertEquals("新正文 [R1]", adopted.displayedHeadline?.content)
                assertEquals("https://new.example/r1", adopted.displayedHeadlineSources.single().source_url)
                assertEquals("新来源", adopted.displayedHeadlineSources.single().title)
                assertEquals("https://new.example/r1", headlineCitationSource(adopted.displayedHeadlineSources, "R1")?.source_url)
                assertNull(adopted.pendingHeadline)
            }
        }
    }

    @Test fun bodyArrivingBeforeMatchingSourcesIsNotPublishedOrClickable() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            launchFeed(raw, state) {
                state.await { it.displayedHeadline?.content == "旧正文 [R1]" && it.displayedHeadlineSources.size == 1 }
                raw.execute(null, "UPDATE unified_news_summary SET content='新正文 [R1]',generated_at=200,updated_at=200 WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                delay(250)
                assertEquals("旧正文 [R1]", state.value.displayedHeadline?.content)
                assertEquals("https://old.example/r1", state.value.displayedHeadlineSources.single().source_url)
                assertNull(state.value.pendingHeadline)

                raw.execute(null, "UPDATE unified_news_source SET source_url='https://new.example/r1',title='新来源' WHERE id=1", 0)
                raw.notifyListeners("unified_news_source")
                val pending = state.await { it.pendingHeadline?.content == "新正文 [R1]" }
                assertEquals("https://new.example/r1", pending.pendingHeadlineSources.single().source_url)
            }
        }
    }

    @Test fun sourcesArrivingBeforeBodyDoNotPairWithOldReadingBody() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            launchFeed(raw, state) {
                state.await { it.displayedHeadline?.content == "旧正文 [R1]" && it.displayedHeadlineSources.size == 1 }
                raw.execute(null, "UPDATE unified_news_source SET source_url='https://new.example/r1',title='新来源' WHERE id=1", 0)
                raw.notifyListeners("unified_news_source")
                delay(250)
                assertEquals("旧正文 [R1]", state.value.displayedHeadline?.content)
                assertEquals("https://old.example/r1", state.value.displayedHeadlineSources.single().source_url)
                assertNull(state.value.pendingHeadline)

                raw.execute(null, "UPDATE unified_news_summary SET content='新正文 [R1]',generated_at=200,updated_at=200 WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                val pending = state.await { it.pendingHeadline?.content == "新正文 [R1]" }
                assertEquals("https://old.example/r1", pending.displayedHeadlineSources.single().source_url)
                assertEquals("https://new.example/r1", pending.pendingHeadlineSources.single().source_url)
            }
        }
    }

    @Test fun sameTextRegenerationUpdatesTimeBodyAndCitationAsOneGroup() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            launchFeed(raw, state) {
                state.await { it.displayedHeadline?.generated_at == 100L && it.displayedHeadlineSources.singleOrNull()?.source_url == "https://old.example/r1" }
                raw.execute(null, "UPDATE unified_news_summary SET generated_at=200,updated_at=200 WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                delay(200)
                assertEquals(100L, state.value.displayedHeadline?.generated_at)
                assertEquals("https://old.example/r1", state.value.displayedHeadlineSources.single().source_url)
                assertNull(state.value.pendingHeadline)

                raw.execute(null, "UPDATE unified_news_source SET source_url='https://new.example/r1',title='新来源' WHERE id=1", 0)
                raw.notifyListeners("unified_news_source")
                val updated = state.await {
                    it.displayedHeadline?.generated_at == 200L &&
                        it.displayedHeadlineSources.singleOrNull()?.source_url == "https://new.example/r1"
                }
                assertNull(updated.pendingHeadline)
                assertEquals("旧正文 [R1]", updated.displayedHeadline?.content)
                assertEquals("https://new.example/r1", headlineCitationSource(updated.displayedHeadlineSources, "R1")?.source_url)
                assertTrue(updated.headlineReadingAwayFromTop)

                raw.execute(null, "UPDATE unified_news_source SET source_url='https://stale.example/r1' WHERE id=1", 0)
                raw.notifyListeners("unified_news_source")
                delay(200)
                assertEquals(200L, state.value.displayedHeadline?.generated_at)
                assertEquals("https://new.example/r1", state.value.displayedHeadlineSources.single().source_url)
                assertNull(state.value.pendingHeadline)
            }
        }
    }

    @Test fun pendingSameTextRegenerationSelectsLatestCompleteVersion() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            launchFeed(raw, state) {
                state.await { it.displayedHeadline?.content == "旧正文 [R1]" && it.displayedHeadlineSources.size == 1 }
                raw.execute(null, "UPDATE unified_news_summary SET content='新正文 [R1]',generated_at=200,updated_at=200 WHERE id=1", 0)
                raw.execute(null, "UPDATE unified_news_source SET source_url='https://v2.example/r1' WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                raw.notifyListeners("unified_news_source")
                val v2 = state.await { it.pendingHeadline?.generated_at == 200L }
                assertEquals("https://v2.example/r1", v2.pendingHeadlineSources.single().source_url)
                assertEquals(100L, v2.displayedHeadline?.generated_at)

                raw.execute(null, "UPDATE unified_news_summary SET generated_at=300,updated_at=300 WHERE id=1", 0)
                raw.execute(null, "UPDATE unified_news_source SET source_url='https://v3.example/r3' WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                raw.notifyListeners("unified_news_source")
                val v3 = state.await { it.pendingHeadline?.generated_at == 300L && it.pendingHeadlineSources.singleOrNull()?.source_url == "https://v3.example/r3" }
                assertEquals("旧正文 [R1]", v3.displayedHeadline?.content)
                assertEquals("https://old.example/r1", v3.displayedHeadlineSources.single().source_url)

                state.update { it.applyPendingHeadline() }
                assertEquals(300L, state.value.displayedHeadline?.generated_at)
                assertEquals("新正文 [R1]", state.value.displayedHeadline?.content)
                assertEquals("https://v3.example/r3", headlineCitationSource(state.value.displayedHeadlineSources, "R1")?.source_url)
            }
        }
    }

    @Test fun sourceReadFailureHoldsNewCitationBodyUntilSnapshotRecovers() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val fail = AtomicBoolean(false)
            val db = DailySatoriDatabase(object : SqlDriver by raw {
                override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                    if ("FROM unified_news_source " in sql && fail.get()) error("injected source read failure")
                    return raw.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            })
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            val job = launch(Dispatchers.IO) { observeHeadlineFeed(UnifiedNewsSummaryRepository(db), flowOf(false), state) }
            try {
                state.await { it.displayedHeadline?.content == "旧正文 [R1]" && it.displayedHeadlineSources.size == 1 }
                // Both notifications belong to the same outage, even if read separately.
                fail.set(true)
                raw.execute(null, "UPDATE unified_news_summary SET content='新正文 [R1]',generated_at=200,updated_at=200 WHERE id=1", 0)
                raw.execute(null, "UPDATE unified_news_source SET source_url='https://new.example/r1' WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                raw.notifyListeners("unified_news_source")
                val failed = state.await { it.citationReadFailed }
                assertEquals("旧正文 [R1]", failed.displayedHeadline?.content)
                assertEquals("https://old.example/r1", failed.displayedHeadlineSources.single().source_url)
                assertNull(failed.pendingHeadline)

                raw.execute(null, "UPDATE unified_news_source SET title='恢复来源' WHERE id=1", 0)
                fail.set(false)
                raw.notifyListeners("unified_news_source")
                val ready = state.await { !it.citationReadFailed && it.pendingHeadline?.content == "新正文 [R1]" }
                assertEquals("恢复来源", ready.pendingHeadlineSources.single().title)
                assertEquals("https://new.example/r1", ready.pendingHeadlineSources.single().source_url)
                assertTrue(ready.displayedHeadlineSources.single().source_url == "https://old.example/r1")
            } finally { job.cancelAndJoin() }
        }
    }

    @Test fun realDeletionClearsDisplayedOldDraft() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            seed(raw)
            val state = MutableStateFlow(UnifiedNewsState(headlineReadingAwayFromTop = true))
            launchFeed(raw, state) {
                state.await { it.displayedHeadline?.content == "旧正文 [R1]" && it.sourcesBySummaryId[1]?.size == 1 }
                raw.execute(null, "DELETE FROM unified_news_source WHERE summary_id=1", 0)
                raw.execute(null, "DELETE FROM unified_news_summary WHERE id=1", 0)
                raw.notifyListeners("unified_news_summary")
                raw.notifyListeners("unified_news_source")
                val cleared = state.await { it.displayedHeadline == null && it.summaries.isEmpty() }
                assertNull(cleared.pendingHeadline)
                assertEquals(emptyList(), cleared.displayedHeadlineSources)
            }
        }
    }
}
