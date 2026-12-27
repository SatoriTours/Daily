package com.dailysatori.ui.feature.unifiednews

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.ObservationTrackingDriver
import com.dailysatori.data.repository.ArticleAiListPreview
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.RemoteNewsSourceRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.articleai.ArticleBodyKind
import com.dailysatori.service.articleai.articleTitleKey
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.service.remotenews.RemoteArticleSyncService
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Behaviour of the subscription list: it is a read-only view of stored rows. Nothing here can start a
 * download or write a row, which is what makes pull-to-refresh and list paging safe.
 */
class UnifiedNewsSourceArticleLoaderTest {
    @Test
    fun tabsPublishWithLocalPagesBeforeFirstVisitAndKeepThemAcrossRapidSwitches() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val driver = ReadTrackingDriver(raw)
            val db = DailySatoriDatabase(driver)
            val fixture = SourceFixture(db)
            val first = fixture.seed("first", 31)
            val second = fixture.seed("second", 1)
            val empty = fixture.seed("empty", 0)
            val state = MutableStateFlow(UnifiedNewsState())
            driver.reads.clear()
            val tabs = launch(Dispatchers.IO) {
                observeHeadlineTabs(RemoteNewsSourceRepository(db), ExternalFavoriteSourceRepository(db), state, fixture.loader)
            }
            try {
                val ready = state.await { it.remoteSources.size == 3 }
                assertEquals(30, ready.sourceArticlesBySourceId.getValue(first).size)
                assertEquals(setOf(first), ready.sourceArticlesHasMoreSourceIds)
                assertEquals(emptyList(), ready.sourceArticlesBySourceId.getValue(empty))
                assertEquals(3, driver.reads.count { "AS page" in it })
                assertFalse(driver.reads.any { "FROM article_ai_" in it })
                for ((id, name) in listOf(first to "first", second to "second", first to "first", second to "second")) {
                    state.selectSource(id)
                    val frame = state.value
                    assertEquals(id, frame.remoteSourceArticleRequest()?.sourceId)
                    assertEquals(null, frame.sourceArticlesLoadingSourceId)
                    assertTrue(frame.sourceArticlesBySourceId.getValue(id).all { name in it.title.orEmpty() })
                }
                assertEquals(3, driver.reads.count { "AS page" in it })
            } finally {
                tabs.cancelAndJoin()
            }
        }
    }

    @Test
    fun cachedPreviewTranslationWinsWithoutRemovingSearchableSourceText() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val ai = ArticleAiRepository(db, SettingRepository(db))
            val title = "Library Reopens Today"
            val preview = "Readers can visit on Friday."
            val remote = RemoteArticle(1, title, "https://feed.test/library", summary = preview, content = preview,
                bodyKind = ArticleBodyKind.PREVIEW)
            val row = articles.saveRemoteArticleForSync(remote)!!.article.id.let { articles.getById(it)!! }
            ai.record(row, remote)
            val hash = ai.input(row).hash
            db.articleAiQueries.putArticleAiResult(hash, "translation", 1, "zh-Hans", "读者周五可以到访。", 0)
            db.articleAiQueries.putArticleAiResult(hash, "title:" + articleTitleKey(title), 1, "zh-Hans", "图书馆重新开放", 0)

            val previewAi = ai.observeListPreviews(listOf(row)).first().getValue(row.id)
            val display = row.toRemoteArticleForDisplay(previewAi)
            assertEquals("图书馆重新开放", display.title)
            assertEquals("读者周五可以到访。", display.summary)
            assertEquals(preview, display.content)
            assertEquals(listOf(display), filteredUnifiedNewsRemoteArticles(listOf(display), "reopens"))
        }
    }

    @Test
    fun anEmptyLocalSourceReturnsTheEmptyPageAndWritesNothing() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "示例", "https://feed.test/feed", "", enabled = true)
            val sourceId = sources.getAll().single().id
            val syncRepo = RemoteArticleSyncRepository(db)
            val loader = UnifiedNewsSourceArticleLoader(sources, syncRepo)

            val page = loader.observe(sourceId, limit = 30).first()

            assertEquals(emptyList(), page.articles)
            assertFalse(page.hasMore)
            assertFalse(page.missingSource)
            assertEquals(0L, syncRepo.count())
            assertEquals(0L, ArticleRepository(db).count())
        }
    }

    @Test
    fun storedArticlesArePagedWithoutWritingAnything() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            sources.save(null, "示例", "https://feed.test/feed", "", enabled = true)
            val sourceId = sources.getAll().single().id
            val syncRepo = RemoteArticleSyncRepository(db)
            val articleRepo = ArticleRepository(db)
            RemoteArticleSyncService(articleRepo, syncRepo).syncSourceArticles(
                remoteSourceId = sourceId,
                sourceDate = "2026-11-15",
                articles = (1..3).map { id ->
                    RemoteArticle(id = id.toLong(), title = "文章" + id, url = "https://feed.test/" + id, content = "正文")
                },
                now = 1_000L,
                owner = sources.ownership().remote(sourceId)!!,
            )
            val articlesBefore = articleRepo.count()
            val loader = UnifiedNewsSourceArticleLoader(sources, syncRepo)

            val first = loader.observe(sourceId, limit = 2).first()
            val expanded = loader.observe(sourceId, limit = 3).first()

            assertEquals(2, first.articles.size)
            assertTrue(first.hasMore)
            assertEquals(3, expanded.articles.size)
            assertEquals(first.articles, expanded.articles.take(2))
            assertFalse(expanded.hasMore)
            assertEquals(articlesBefore, articleRepo.count(), "reading the list never stores an article")
        }
    }

    @Test
    fun aDeletedSourceIsReportedInsteadOfAnEmptyList() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val sources = RemoteNewsSourceRepository(db)
            val loader = UnifiedNewsSourceArticleLoader(sources, RemoteArticleSyncRepository(db))

            val page = loader.observe(sourceId = 99L, limit = 30).first()

            assertTrue(page.missingSource)
            assertEquals(emptyList(), page.articles)
        }
    }

    @Test
    fun firstThirtyUseOnePageReadAndTwoAiReadsWithDetailDisplayParity() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val driver = ReadTrackingDriver(raw)
            val fixture = SourceFixture(DailySatoriDatabase(driver))
            val source = fixture.seed("news", 31)
            val rows = fixture.sync.getArticlesBySource(source, 30, 0)
            fixture.result(fixture.ai.input(rows[0]).hash, "title:" + articleTitleKey(rows[0].title), "译文标题")
            fixture.result(fixture.ai.input(rows[0]).hash, "translation", "译文正文", partial = 1)
            fixture.result(fixture.ai.input(rows[1]).hash, "summary", "AI 摘要", partial = 1)
            driver.reads.clear()
            val expected = rows.map { row ->
                val ai = fixture.ai.view(row)
                row.toRemoteArticleForDisplay(ArticleAiListPreview(ai.translatedTitle, ai.summary, ai.translation, ai.excerptTranslation))
            }
            val detailReads = driver.reads.size
            driver.reads.clear()

            val state = MutableStateFlow(UnifiedNewsState()).apply { selectSource(source) }
            val observer = launch(Dispatchers.IO) { observeSelectedRemoteArticles(state, fixture.loader) }
            try {
                val loaded = state.await { it.sourceArticlesBySourceId[source] == expected }
                assertEquals(expected, loaded.sourceArticlesBySourceId[source])
                assertEquals("译文标题", expected.first().title)
                assertEquals(listOf(expected.first()), filteredUnifiedNewsRemoteArticles(expected, "body news-31"))
                assertTrue(source in loaded.sourceArticlesHasMoreSourceIds)
                assertEquals(1, driver.reads.count { "AS page" in it })
                assertEquals(2, driver.reads.count { "FROM article_ai_" in it })
                assertEquals(4, driver.reads.size)
                assertTrue(detailReads >= 30 * 7)
                println("30 rows: $detailReads detail SQL reads, ${driver.reads.size} list SQL reads (2 AI)")

                state.update { it.requestSourceArticles(source, append = true) }
                val expanded = state.await {
                    it.sourceArticlesBySourceId[source]?.take(30) == expected && it.sourceArticlesBySourceId[source]?.size == 31
                }
                assertEquals(expected, expanded.sourceArticlesBySourceId[source]?.take(30))
                assertFalse(source in expanded.sourceArticlesHasMoreSourceIds)
                state.update { it.requestSourceArticles(source) }
                val refreshed = state.await { it.sourceArticlesLoadingSourceId == null }
                assertEquals(expanded.sourceArticlesBySourceId[source], refreshed.sourceArticlesBySourceId[source])
            } finally {
                observer.cancelAndJoin()
            }
        }
    }

    @Test
    fun updatesJoinedAiResultsAndArticleRowsWhileKeepingCachedRowsOnReadFailure() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val failRead = AtomicBoolean()
            val driver = ReadTrackingDriver(raw) { sql ->
                if (failRead.get() && "AS page" in sql) error("injected local read failure")
            }
            val fixture = SourceFixture(DailySatoriDatabase(driver))
            val source = fixture.seed("news", 2)
            val rows = fixture.sync.getArticlesBySource(source, 30, 0)
            fixture.result(fixture.ai.input(rows.last()).hash, "title:" + articleTitleKey(rows.last().title), "已有译文")
            val state = MutableStateFlow(UnifiedNewsState()).apply { selectSource(source) }
            val observer = launch(Dispatchers.IO) { observeSelectedRemoteArticles(state, fixture.loader) }
            try {
                val first = state.await { it.sourceArticlesBySourceId[source]?.last()?.title == "已有译文" }
                    .sourceArticlesBySourceId.getValue(source)
                driver.reads.clear()
                fixture.result("unrelated-hash", "summary", "其他来源")
                fixture.result(fixture.ai.input(rows.first()).hash, "title:" + articleTitleKey(rows.first().title), "后到的译文")
                val updated = state.await { it.sourceArticlesBySourceId[source]?.first()?.title == "后到的译文" }
                    .sourceArticlesBySourceId.getValue(source)
                assertTrue(first.last() === updated.last())
                assertFalse(driver.reads.any { "AS page" in it || "FROM article_ai_job" in it })

                fixture.store(source, "news", 3..3)
                val synced = state.await { it.sourceArticlesBySourceId[source]?.size == 3 }
                    .sourceArticlesBySourceId.getValue(source)
                assertEquals("Title news-3", synced.first().title)
                assertEquals(updated, synced.drop(1))
                failRead.set(true)
                state.update { it.requestSourceArticles(source) }
                val failed = state.await { it.sourceArticlesError != null }
                assertEquals("来源文章加载失败，请稍后重试", failed.sourceArticlesError)
                assertEquals(synced, failed.sourceArticlesBySourceId[source])
                assertEquals(null, failed.sourceArticlesLoadingSourceId)
                failRead.set(false)
                state.update { it.requestSourceArticles(source) }
                assertEquals(synced, state.await {
                    it.sourceArticlesLoadingSourceId == null && it.sourceArticlesError == null
                }.sourceArticlesBySourceId[source])
            } finally {
                observer.cancelAndJoin()
            }
        }
    }

    @Test
    fun storedArticlesAndNewlySyncedRowsAppearWhilePreviewAndDownloadArePending() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val aiStarted = CompletableDeferred<Unit>()
            val allowPreview = CountDownLatch(1)
            val blockOnce = AtomicBoolean(true)
            val driver = ReadTrackingDriver(raw) { sql ->
                if ("FROM article_ai_result" in sql && "body_hash IN" in sql && blockOnce.compareAndSet(true, false)) {
                    aiStarted.complete(Unit)
                    check(allowPreview.await(5, TimeUnit.SECONDS))
                }
            }
            val fixture = SourceFixture(DailySatoriDatabase(driver))
            val source = fixture.seed("news", 1)
            driver.reads.clear()
            val allowDownload = CompletableDeferred<Unit>()
            val background = launch(Dispatchers.IO) {
                allowDownload.await()
                fixture.store(source, "news", 2..2)
                fixture.translateLatest(source, "后台结果")
            }
            val state = MutableStateFlow(UnifiedNewsState()).apply { selectSource(source) }
            val observer = launch(Dispatchers.IO) { observeSelectedRemoteArticles(state, fixture.loader) }
            try {
                withTimeout(5_000) { aiStarted.await() }
                val local = state.await { it.sourceArticlesBySourceId[source]?.size == 1 }
                assertEquals("Title news-1", local.sourceArticlesBySourceId[source]?.single()?.title)
                assertEquals(null, local.sourceArticlesLoadingSourceId)
                assertFalse(background.isCompleted)
                assertEquals(1, driver.reads.count { "AS page" in it })

                allowDownload.complete(Unit)
                val synced = state.await { it.sourceArticlesBySourceId[source]?.size == 2 }
                assertEquals("Title news-2", synced.sourceArticlesBySourceId[source]?.first()?.title)
                allowPreview.countDown()
                val enriched = state.await { it.sourceArticlesBySourceId[source]?.first()?.title == "后台结果" }
                assertEquals(2, enriched.sourceArticlesBySourceId[source]?.size)
            } finally {
                allowPreview.countDown()
                background.cancelAndJoin()
                observer.cancelAndJoin()
            }
        }
    }

    @Test
    fun returningToCachedSourceKeepsTranslationWhilePreviewReadFailsAndRetries() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val failRead = AtomicBoolean(false)
            val driver = ReadTrackingDriver(raw) { sql ->
                if ("FROM article_ai_result" in sql && "body_hash IN" in sql && failRead.get()) error("injected preview read failure")
            }
            val fixture = SourceFixture(DailySatoriDatabase(driver))
            val first = fixture.seed("first", 1)
            val second = fixture.seed("second", 0)
            fixture.translateLatest(first, "保留译文")
            val state = MutableStateFlow(UnifiedNewsState()).apply { selectSource(first) }
            val observer = launch(Dispatchers.IO) { observeSelectedRemoteArticles(state, fixture.loader) }
            try {
                val cached = state.await { it.sourceArticlesBySourceId[first]?.single()?.title == "保留译文" }
                    .sourceArticlesBySourceId.getValue(first).single()
                state.selectSource(second)
                val empty = state.await { it.sourceArticlesBySourceId[second]?.isEmpty() == true }
                assertEquals(null, empty.sourceArticlesLoadingSourceId)
                fixture.store(first, "first", 2..2)
                failRead.set(true)

                state.selectSource(first)
                assertEquals(null, state.value.sourceArticlesLoadingSourceId)
                assertEquals(listOf(cached), state.value.sourceArticlesBySourceId[first])
                val failed = state.await { it.sourceArticlesError != null }
                assertEquals("译文或摘要读取失败，请稍后重试", failed.sourceArticlesError)
                assertEquals(listOf("Title first-2", "保留译文"), failed.sourceArticlesBySourceId[first]?.map { it.title })
                failRead.set(false)
                fixture.translateLatest(first, "新增译文")
                state.update { it.requestSourceArticles(first) }
                val recovered = state.await { it.sourceArticlesBySourceId[first]?.first()?.title == "新增译文" }
                assertEquals(null, recovered.sourceArticlesError)
                assertEquals(cached, recovered.sourceArticlesBySourceId[first]?.last())
            } finally {
                observer.cancelAndJoin()
            }
        }
    }

    @Test
    fun switchingDuringBlockedPageCancelsObsoleteAiWorkAndNeverPublishesIt() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { raw ->
            DailySatoriDatabase.Schema.create(raw)
            val tracking = ObservationTrackingDriver(raw)
            val started = CompletableDeferred<Unit>()
            val oldUnsubscribed = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val blockOnce = AtomicBoolean(false)
            val subscriptions = object : SqlDriver by tracking {
                override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
                    tracking.removeListener(*queryKeys, listener = listener)
                    if ("article" in queryKeys) oldUnsubscribed.complete(Unit)
                }
            }
            val driver = ReadTrackingDriver(subscriptions) { sql ->
                if ("AS page" in sql && blockOnce.compareAndSet(true, false)) {
                    started.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            val fixture = SourceFixture(DailySatoriDatabase(driver))
            val first = fixture.seed("first", 2)
            val second = fixture.seed("second", 2)
            fixture.translateLatest(second, "second 译文")
            driver.reads.clear()
            blockOnce.set(true)
            val state = MutableStateFlow(UnifiedNewsState()).apply { selectSource(first) }
            val observer = launch(Dispatchers.Unconfined) { observeSelectedRemoteArticles(state, fixture.loader) }
            try {
                withTimeout(5_000) { started.await() }
                val pending = state.value.remoteSourceArticleRequest()
                state.selectSource(first)
                assertEquals(pending, state.value.remoteSourceArticleRequest())
                state.selectSource(second)
                val loaded = state.await { it.sourceArticlesBySourceId[second]?.first()?.title == "second 译文" }
                assertFalse(first in loaded.sourceArticlesBySourceId)
                assertTrue(loaded.sourceArticlesBySourceId.getValue(second).all { "second" in it.title.orEmpty() })
                release.countDown()
                withTimeout(5_000) { oldUnsubscribed.await() }
                assertEquals(1, tracking.activeSubscriptions("article"))
                assertEquals(2, driver.reads.count { "FROM article_ai_" in it })
            } finally {
                release.countDown()
                observer.cancelAndJoin()
            }
            assertEquals(0, tracking.activeSubscriptions("article"))
            assertEquals(0, tracking.activeSubscriptions("article_ai_result"))
        }
    }

    private suspend fun MutableStateFlow<UnifiedNewsState>.await(predicate: (UnifiedNewsState) -> Boolean): UnifiedNewsState =
        withTimeout(5_000) { first(predicate) }

    private fun MutableStateFlow<UnifiedNewsState>.selectSource(id: Long) {
        update { it.withRemoteSourceSelected(UnifiedNewsRemoteSourceOption(id, "来源 $id")) }
    }

    private class SourceFixture(private val db: DailySatoriDatabase) {
        private val sources = RemoteNewsSourceRepository(db)
        val sync = RemoteArticleSyncRepository(db)
        val ai = ArticleAiRepository(db, SettingRepository(db))
        private val service = RemoteArticleSyncService(ArticleRepository(db), sync, ai)
        val loader = UnifiedNewsSourceArticleLoader(sources, sync, ai)

        suspend fun seed(name: String, count: Int): Long {
            sources.save(null, name, "https://feed.test/$name", "", enabled = true)
            val id = sources.getAll().single { it.name == name }.id
            store(id, name, 1..count)
            return id
        }

        suspend fun store(id: Long, name: String, numbers: IntRange) {
            val result = service.syncSourceArticles(
                remoteSourceId = id, sourceDate = "2026-11-15", now = 1_000L,
                owner = sources.ownership().remote(id)!!,
                articles = numbers.map { number ->
                    val label = "$name-$number"
                    RemoteArticle(number.toLong(), "Title $label", "https://feed.test/$name/$number",
                        summary = "Source introduction $label", content = "Body $label discusses the current report in depth.")
                },
            )
            assertTrue(result.failures.isEmpty())
        }

        fun result(hash: String, kind: String, text: String, partial: Long = 0) =
            db.articleAiQueries.putArticleAiResult(hash, kind, 1, "zh-Hans", text, partial)

        fun translateLatest(source: Long, text: String) {
            val row = sync.getArticlesBySource(source, 1, 0).single()
            result(ai.input(row).hash, "title:" + articleTitleKey(row.title), text)
        }
    }

    private class ReadTrackingDriver(
        private val delegate: SqlDriver,
        private val onRead: (String) -> Unit = {},
    ) : SqlDriver by delegate {
        val reads = ConcurrentLinkedQueue<String>()

        override fun <R> executeQuery(
            identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            reads.add(sql)
            onRead(sql)
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }
    }
}
