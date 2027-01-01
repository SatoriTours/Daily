package com.dailysatori.ui.feature.article

import android.content.ContextWrapper
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.core.task.ArticlePostProcessingScheduler
import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.data.ObservationTrackingDriver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ArticlesViewModelFailureTest {
    @Test fun rapidQueriesShareOneScopeAndCancelledHitsCannotReturnAfterClear() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = ObservationTrackingDriver(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cardReads = AtomicInteger()
        val hitReads = AtomicInteger()
        val observed = object : SqlDriver by driver {
            override fun <R> executeQuery(identifier: Int?, sql: String, mapper: (SqlCursor) -> QueryResult<R>,
                parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<R> {
                val result = driver.executeQuery(identifier, sql, mapper, parameters, binders)
                if ("article_fts MATCH" in sql) {
                    if ("AS in_my_articles" !in sql) cardReads.incrementAndGet()
                    else if (hitReads.incrementAndGet() == 1) {
                        started.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
                return result
            }
        }
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(observed)
        val articles = ArticleRepository(db)
        val saved = articles.insert(title = "关键字 收藏", url = "https://example.com/saved", isFavorite = 1)
        val local = articles.insert(title = "关键字 本地", url = "https://example.com/local")
        val vm = ArticlesViewModel(articles, {}, ArticlePostProcessingScheduler(unusedContext(), AsyncTaskRepository(db)))
        try {
            vm.setScope("关", favoritesOnly = true)
            vm.search("关键")
            vm.search("关键字")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(1, cardReads.get())
            assertEquals(1, hitReads.get())
            val old = vm.viewModelScope.coroutineContext[Job]!!.children.toList()
            vm.search("")
            val cleared = withTimeout(3_000) { vm.state.first { it.dataTrace != null } }
            release.countDown()
            withTimeout(3_000) { old.forEach { it.join() } }
            assertEquals(cleared, vm.state.value)
            assertEquals(listOf(saved), cleared.articles.map { it.id })
            assertTrue(cleared.otherSourceHits.isEmpty())
            vm.search("关键字")
            val searched = withTimeout(3_000) { vm.state.first { it.otherSourceHits.isNotEmpty() } }
            assertEquals(listOf(local), searched.otherSourceHits.map { it.id })
            vm.setScope("关键字", favoritesOnly = false, sourceId = 99)
            val switched = withTimeout(3_000) { vm.state.first { it.dataTrace != searched.dataTrace } }
            assertTrue(switched.articles.isEmpty())
            assertEquals(setOf(local, saved), switched.otherSourceHits.map { it.id }.toSet())
            assertEquals(0, driver.totalSubscriptions("tag"))
            vm.stopObserving()
            withTimeout(3_000) { vm.viewModelScope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }
            assertEquals(0, driver.activeSubscriptions("article"))
        } finally {
            release.countDown()
            vm.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()
            driver.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun failedEnqueueKeepsOriginalUrlUntilRetrySucceeds() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var model: ArticlesViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val attempts = mutableListOf<String>()
            val vm = ArticlesViewModel(ArticleRepository(db), { url ->
                attempts.add(url)
                if (attempts.size == 1) error("queue unavailable")
            }, ArticlePostProcessingScheduler(unusedContext(), AsyncTaskRepository(db)))
            model = vm
            val original = "https://example.com/retry"
            vm.editAddUrl(original)
            vm.addArticle(original)
            val failed = withTimeout(5_000) { vm.state.first { it.addError != null } }
            assertEquals(original, failed.addUrl)
            assertNull(failed.loadError)
            vm.addArticle(requireNotNull(failed.addUrl))
            withTimeout(5_000) { vm.state.first { it.addUrl == null && !it.isAddingArticle } }
            assertEquals(listOf(original, original), attempts)
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            driver.close()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun nullArticleRowDoesNotEscapeBackgroundLoadAndRetryRecovers() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var viewModel: ArticlesViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val id = articles.insert(title = "保留文章", url = "https://example.com/article")
            val context = unusedContext()
            val model = ArticlesViewModel(articles, ArticleProcessingScheduler(context)::enqueueConfirmed,
                ArticlePostProcessingScheduler(context, AsyncTaskRepository(db)))
            viewModel = model
            model.loadArticles()
            withTimeout(3_000) { model.state.first { it.articles.isNotEmpty() } }
            // 真实执行生成的 SQL mapper，复现崩溃堆栈中的非空列读取异常。
            driver.execute(null, "ALTER TABLE article RENAME TO stored_article", 0)
            driver.execute(null, "CREATE VIEW article AS SELECT NULL AS id, stored_article.* FROM stored_article", 0)
            assertFailsWith<NullPointerException> { articles.getLocalSync() }
            model.loadArticles()
            withTimeout(3_000) { model.state.first { it.loadError != null } }
            assertFalse(model.state.value.isLoading, "查询失败必须结束加载，而不是让后台异常退出进程")
            assertNotNull(model.state.value.loadError)
            assertEquals(id, model.state.value.articles.single().id, "读取失败不能清空已经显示的数据")

            driver.execute(null, "DROP VIEW article", 0)
            driver.execute(null, "ALTER TABLE stored_article RENAME TO article", 0)
            model.refreshArticles()
            val secondId = articles.insert(title = "新文章", url = "https://example.com/new")
            val recovered = withTimeout(3_000) { model.state.first { it.articles.size == 2 } }
            assertEquals(setOf(id, secondId), recovered.articles.map { it.id }.toSet())
            assertNull(recovered.loadError)
            val thirdId = articles.insert(title = "订阅恢复后的文章", url = "https://example.com/third")
            val updated = withTimeout(3_000) { model.state.first { it.articles.size == 3 } }
            assertEquals(setOf(id, secondId, thirdId), updated.articles.map { it.id }.toSet())
        } finally {
            viewModel?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            driver.close()
            Dispatchers.resetMain()
        }
    }

    @Test fun favoriteSearchNeverIncludesUnfavoritedArticlesAndFirstLoadIsBounded() = runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        var model: ArticlesViewModel? = null
        try {
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            repeat(75) { articles.insert(title = "共同关键词 $it", url = "https://example.com/$it") }
            val favorite = articles.insert(title = "共同关键词 收藏", url = "https://example.com/favorite", isFavorite = 1)
            val context = unusedContext()
            val vm = ArticlesViewModel(articles, ArticleProcessingScheduler(context)::enqueueConfirmed,
                ArticlePostProcessingScheduler(context, AsyncTaskRepository(db)))
            model = vm
            vm.loadArticles()
            // 初始 idle 先于异步查询；dataTrace 只在结果真正交付时更新。
            val initial = withTimeout(3_000) { vm.state.first { it.dataTrace != null } }
            kotlin.test.assertTrue(initial.articles.size <= 50, "首屏不能加载全部文章")
            kotlin.test.assertTrue(initial.hasMore)
            vm.loadMoreArticles()
            val all = withTimeout(3_000) { vm.state.first { it.articles.size == 76 } }
            assertFalse(all.hasMore)
            vm.setFavoritesOnly(true)
            val favorites = withTimeout(3_000) { vm.state.first { !it.isLoading && it.articles.size == 1 } }
            vm.search("共同关键词")
            val searched = withTimeout(3_000) {
                vm.state.first { it.dataTrace != favorites.dataTrace && it.searchQuery == "共同关键词" }
            }
            assertEquals(listOf(favorite), searched.articles.map { it.id })
        } finally {
            model?.viewModelScope?.coroutineContext?.get(Job)?.cancelAndJoin()
            driver.close()
            Dispatchers.resetMain()
        }
    }

    // 调度器在本测试中不执行；绕开 android.jar 的 Context 构造桩。
    private fun unusedContext(): ContextWrapper {
        val field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, ContextWrapper::class.java) as ContextWrapper
    }
}
