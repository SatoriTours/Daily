package com.dailysatori.ui.feature.unifiednews

import app.cash.sqldelight.db.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class HeadlineReadRecoveryTest {
    @Test fun sameSummaryRecoversCitationsOnTheNextDatabaseWrite() = runBlocking {
        for (history in listOf(false, true)) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val fail = AtomicBoolean()
            val db = withReadHook(raw) { if ("FROM unified_news_source " in it && fail.getAndSet(false)) error("one bad read") }
            raw.execute(null, "INSERT INTO unified_news_summary VALUES(1,'today','daily',0,1,'title','visible','success',NULL,NULL,1,0,0)", 0)
            fun insert(ref: String) = db.dailySatoriQueries.insertUnifiedNewsSource(1, ref, "remote_article", 1, null, null, ref, "body", 1)
            insert("R1")
            val state = MutableStateFlow(UnifiedNewsState())
            val job = launch(Dispatchers.IO) { observeHeadlineFeed(UnifiedNewsSummaryRepository(db), flowOf(history), state) }
            try {
                state.await { it.historyLoaded == history && it.sourcesBySummaryId[1]?.size == 1 }
                fail.set(true)
                insert("R2")
                val previous = state.await { it.hasReadIssue() }
                assertFalse(fail.get(), "The failed citation read must consume the injected failure")
                assertEquals(listOf("R1"), previous.sourcesBySummaryId[1]?.map { it.ref_key })
                assertEquals("visible", previous.summaries.single().content)
                assertNull(previous.error, "An auxiliary failure must not open a business detail error surface")
                insert("R3")
                val fixed = state.await { it.sourcesBySummaryId[1]?.size == 3 }
                assertFalse(fixed.hasReadIssue())
            } finally { job.cancelAndJoin() }
        }
    }

    @Test fun blockedRemoteDoesNotHoldExternalTabs() = tabRecovery(true)
    @Test fun blockedExternalDoesNotHoldRemoteTabs() = tabRecovery(false)

    private fun tabRecovery(blockRemote: Boolean) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val fail = AtomicBoolean()
            val db = withReadHook(raw) { sql ->
                val remote = "SELECT id, name FROM remote_news_source" in sql
                val external = "SELECT id, display_name FROM external_favorite_source" in sql
                if ((remote || external) && remote == blockRemote) {
                    entered.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                    if (fail.getAndSet(false)) error("one bad tab read")
                }
            }
            val remotes = RemoteNewsSourceRepository(db)
            val externals = ExternalFavoriteSourceRepository(db)
            fun remote(name: String, id: Long? = 1) = remotes.save(id, name, "local", "", true)
            fun external(name: String) = externals.save(provider = "fixture", displayName = name, accountId = "1", accountName = "a", authJson = "{}")
            remote("old remote", null)
            external("old external")
            val selected = if (blockRemote) UnifiedNewsSourceSelection.RemoteSource(1,"old remote")
                else UnifiedNewsSourceSelection.ExternalFavoriteSource(1,"old external")
            val state = MutableStateFlow(UnifiedNewsState(sourceSelection = selected))
            val loader = UnifiedNewsSourceArticleLoader(remotes, RemoteArticleSyncRepository(db))
            val job = launch(Dispatchers.IO) { observeHeadlineTabs(remotes, externals, state, loader) }
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                val first = state.await { if (blockRemote) it.externalFavoriteSources.isNotEmpty() else it.remoteSources.isNotEmpty() }
                assertEquals(selected, first.sourceSelection)
                state.update { it.copy(sourceSelection = UnifiedNewsSourceSelection.LocalArticles) }
                release.countDown()
                val both = state.await { it.externalFavoriteSources.isNotEmpty() && it.remoteSources.isNotEmpty() }
                assertEquals(UnifiedNewsSourceSelection.LocalArticles, both.sourceSelection)
                state.update { it.copy(sourceSelection = selected) }
                fail.set(true)
                if (blockRemote) remote("transient") else external("transient")
                val failed = state.await { it.hasReadIssue() }
                assertEquals("old remote", failed.remoteSources.single().name)
                assertEquals("old external", failed.externalFavoriteSources.single().name)
                if (blockRemote) external("other updated") else remote("other updated")
                val independent = state.await { if (blockRemote) it.externalFavoriteSources.single().name == "other updated"
                    else it.remoteSources.single().name == "other updated" }
                assertTrue(independent.hasReadIssue())
                if (blockRemote) remote("recovered") else external("recovered")
                val recovered = state.await { if (blockRemote) it.remoteSources.single().name == "recovered"
                    else it.externalFavoriteSources.single().name == "recovered" }
                assertFalse(recovered.hasReadIssue())
                assertEquals(if (blockRemote) UnifiedNewsSourceSelection.RemoteSource(1,"recovered")
                    else UnifiedNewsSourceSelection.ExternalFavoriteSource(1,"recovered"), recovered.sourceSelection)
                // Only the list that owns the selection may reset it after confirmed removal.
                if (blockRemote) externals.delete(1) else remotes.delete(1)
                val otherDeleted = state.await { if (blockRemote) it.externalFavoriteSources.isEmpty() else it.remoteSources.isEmpty() }
                assertEquals(recovered.sourceSelection, otherDeleted.sourceSelection)
                if (blockRemote) remotes.delete(1) else externals.delete(1)
                val removed = state.await { if (blockRemote) it.remoteSources.isEmpty() else it.externalFavoriteSources.isEmpty() }
                assertEquals(UnifiedNewsSourceSelection.Summary, removed.sourceSelection)
            } finally { release.countDown(); job.cancelAndJoin() }
        }
    }

    private fun UnifiedNewsState.hasReadIssue() = auxiliaryReadError != null
    private suspend fun StateFlow<UnifiedNewsState>.await(predicate: (UnifiedNewsState) -> Boolean) =
        withTimeout(3000) { first(predicate) }

    private fun withReadHook(raw: SqlDriver, hook: (String) -> Unit) = DailySatoriDatabase(object : SqlDriver by raw {
        override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>, parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
            hook(sql)
            return raw.executeQuery(identifier, sql, mapper, parameters, binders)
        }
    })
}
