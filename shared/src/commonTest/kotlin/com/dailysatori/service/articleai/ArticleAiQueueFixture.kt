package com.dailysatori.service.articleai

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleAiRepository
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking

/** Production repositories over an in-memory SQLite fixture; shared by the queue regression and property tests. */
internal fun withArticleAiFixture(block: suspend ArticleAiQueueFixture.() -> Unit) = runBlocking {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
        DailySatoriDatabase.Schema.create(driver)
        ArticleAiQueueFixture(driver).block()
    }
}

internal class ArticleAiQueueFixture(val driver: JdbcSqliteDriver) {
    private val counted = CountingSqlDriver(driver)
    val db = DailySatoriDatabase(counted)
    val settings = SettingRepository(db)
    val articles = ArticleRepository(db)
    val repo = ArticleAiRepository(db, settings)
    val requests = mutableListOf<Pair<ArticleAiMode, ArticleAiInput>>()
    var beforeResponse: suspend () -> Unit = {}
    var translated = "中文翻译"
    var clock = 100L
    /** Null models a device without article AI credentials; the queue must keep the original text. */
    var remoteConfig: Ai_config? = Ai_config(1, "openai", "https://example.com", "fixture", "test", 1, 0, 0)

    private val remote = object : ArticleAiRemote {
        override fun config() = remoteConfig
        override suspend fun request(config: Ai_config, mode: ArticleAiMode, input: ArticleAiInput): ArticleAiOutput {
            requests += mode to input
            beforeResponse()
            return ArticleAiOutput("中文摘要".takeIf { mode.summary }, translated.takeIf { mode.translation },
                ArticleAiUsage(20, 10, null), input.title?.let { "中文标题：" + it.take(6) })
        }
    }
    val tasks = AsyncTaskRepository(db)
    val queue = ArticleAiQueue(repo, articles, tasks, remote, {}, { clock })

    fun save(
        key: String,
        body: String,
        summary: String? = null,
        bodyKind: ArticleBodyKind = ArticleBodyKind.BODY,
        title: String = "English article title for the fixture",
    ): Long {
        val remote = RemoteArticle(1, title, "https://example.com/$key", summary,
            content = body, bodyKind = bodyKind,
            summaryLanguage = if (summary != null) "zh-CN" else null)
        val id = articles.saveRemoteArticleForSync(remote)!!.article.id
        repo.record(articles.getById(id)!!, remote)
        return id
    }

    /** Executed reads of one article body; each input() call performs exactly one of them. */
    fun bodyReads(): Int = counted.sourceReads()

    fun resetCounters() = counted.reset()

    /** Distinct statements executed so far with their execution counts, for query-shape assertions. */
    fun executedSql(): Map<String, Int> = counted.statements()

}

internal fun ArticleAiQueueFixture.queuedJobCount(): Long =
    count("SELECT count(*) FROM article_ai_job WHERE state = 'queued'")

private fun ArticleAiQueueFixture.count(sql: String): Long =
    driver.executeQuery(null, sql, { cursor -> cursor.next(); QueryResult.Value(cursor.getLong(0) ?: 0L) }, 0).value


internal class CountingSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    private val counts = mutableMapOf<String, Int>()

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<Long> {
        record(sql)
        return delegate.execute(identifier, sql, parameters, binders)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        record(sql)
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    /** Reads of the stored body for one article: the observable side effect of one body analysis. */
    fun sourceReads(): Int = synchronized(counts) {
        counts.entries.sumOf { (sql, count) -> if (sql.contains("FROM article_ai_source WHERE article_id")) count else 0 }
    }

    fun reset() = synchronized(counts) { counts.clear() }

    fun statements(): Map<String, Int> = synchronized(counts) { counts.toMap() }

    private fun record(sql: String) = synchronized(counts) { counts[sql] = (counts[sql] ?: 0) + 1 }
}
