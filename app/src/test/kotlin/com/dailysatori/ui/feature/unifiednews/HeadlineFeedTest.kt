package com.dailysatori.ui.feature.unifiednews

import app.cash.sqldelight.db.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

class HeadlineFeedTest {
    @Test fun blankedRefreshRetainsOnlyTheSamePreviouslySuccessfulRow(): Unit = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            raw.execute(null, "INSERT INTO unified_news_summary VALUES (1,'today','daily',0,1,'now','original','success',NULL,NULL,1,0,0)", 0)
            val state = MutableStateFlow(UnifiedNewsState())
            val repo = UnifiedNewsSummaryRepository(DailySatoriDatabase(raw))
            val job = launch(Dispatchers.IO) { observeHeadlineFeed(repo, flowOf(false), state) }
            try {
                withTimeout(3000) { state.first { it.summaries.singleOrNull()?.content == "original" } }
                raw.execute(null, "UPDATE unified_news_summary SET status='pending',content=''", 0)
                raw.notifyListeners("unified_news_summary")
                val pending = withTimeout(3000) { state.first { it.summaries.isEmpty() } }
                assertEquals("original", latestHeadlinesSummary(pending.summaries, pending.lastSuccessfulSummary)?.content)
                raw.execute(null, "DELETE FROM unified_news_summary", 0)
                raw.notifyListeners("unified_news_summary")
                withTimeout(3000) { state.first { it.initialSummariesLoaded && it.lastSuccessfulSummary == null } }
            } finally { job.cancelAndJoin() }
        }
    }

    @Test fun historyAndSearchKeepOlderBodiesAndObserveCitationEdits() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            raw.execute(null, "INSERT INTO unified_news_summary VALUES (1,'older','daily',0,1,'a','older','success',NULL,NULL,NULL,0,0)," +
                "(2,'newer','daily',0,2,'b','retained after failed refresh','failed',NULL,NULL,NULL,0,0)", 0)
            val state = MutableStateFlow(UnifiedNewsState(searchQuery = "needle"))
            val repo = UnifiedNewsSummaryRepository(DailySatoriDatabase(raw))
            assertEquals(listOf(2L), repo.observeHomeHeadline().first().map { it.id })
            val job = launch(Dispatchers.IO) { observeHeadlineFeed(repo, flowOf(true), state) }
            try {
                withTimeout(3000) { state.first { it.historyLoaded && it.historySourcesLoaded } }
                assertEquals(listOf(2L, 1L), state.value.summaries.map { it.id })
                raw.execute(null, "INSERT INTO unified_news_source VALUES (1,1,'R1','remote_article',1,NULL,NULL,'needle','body',0)", 0)
                raw.notifyListeners("unified_news_source")
                val result = withTimeout(3000) { state.first { it.sourcesBySummaryId[1L]?.size == 1 } }
                assertEquals(1L, filteredUnifiedNewsSummaries(result.summaries, result.sourcesBySummaryId, result.searchQuery).single().id)
                raw.execute(null, "DELETE FROM unified_news_summary", 0)
                raw.notifyListeners("unified_news_summary")
                val empty = withTimeout(3000) { state.first { it.summaries.isEmpty() } }
                assertNull(latestHeadlinesSummary(empty.summaries, empty.lastSuccessfulSummary))
            } finally { job.cancelAndJoin() }
        }
    }

    @Test fun blockedAndFailingCitationsDoNotHoldOrEraseVisibleBody() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            fun insert(i: Int, body: String, status: String) = raw.execute(null,
                "INSERT INTO unified_news_summary VALUES ($i,'day$i','daily',0,$i,'title','$body','$status',NULL,NULL,NULL,0,0)", 0)
            insert(1, "older", "success")
            insert(2, "expected headline", "success")
            insert(3, "　\t", "failed")
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val repo = UnifiedNewsSummaryRepository(DailySatoriDatabase(object : SqlDriver by raw {
                override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                    if ("FROM unified_news_source " in sql) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        error("injected citation read failure")
                    }
                    return raw.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }))
            val state = MutableStateFlow(UnifiedNewsState())
            val history = MutableStateFlow(false)
            val job = launch(Dispatchers.IO) { observeHeadlineFeed(repo, history, state) }
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                assertEquals("expected headline", state.value.summaries.firstOrNull()?.content)
                history.value = true
                withTimeout(3000) { state.first { it.historyLoaded && it.summaries.size == 2 } }
                history.value = false
                withTimeout(3000) { state.first { !it.historyLoaded && it.summaries.size == 1 } }
                state.update { it.copy(sourceSelection = UnifiedNewsSourceSelection.Favorites) }
                release.countDown()
                withTimeout(3000) { state.first { it.citationReadFailed } }
                insert(4, "new body", "success")
                raw.notifyListeners("unified_news_summary")
                withTimeout(3000) { state.first { it.summaries.singleOrNull()?.id == 4L } }
                assertEquals(UnifiedNewsSourceSelection.Favorites, state.value.sourceSelection)
            } finally { job.cancel(); release.countDown(); job.join() }
        }
    }
}
