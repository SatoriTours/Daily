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
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.remotenews.RemoteArticle
import com.dailysatori.shared.db.Ai_config
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking

internal fun chineseTitleFor(title: String) = "中文标题：" + title.take(6)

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
            return ArticleAiOutput("中文摘要".takeIf { mode.summary }, translated.takeIf { mode.translation && input.body.isNotBlank() },
                ArticleAiUsage(20, 10, null), input.title?.let(::chineseTitleFor))
        }
    }
    val tasks = AsyncTaskRepository(db)
    var historyEnvironment = true
    val queue = ArticleAiQueue(repo, articles, tasks, remote, {}, { clock }, { historyEnvironment })

    fun save(
        key: String,
        body: String,
        summary: String? = null,
        bodyKind: ArticleBodyKind = ArticleBodyKind.BODY,
        title: String = "English article title for the fixture",
        summaryLanguage: String? = if (summary != null) "zh-CN" else null,
        summarySource: String? = "atom_summary",
    ): Long {
        val remote = RemoteArticle(1, title, "https://example.com/$key", summary,
            content = body, bodyKind = bodyKind,
            summaryLanguage = summaryLanguage, summarySource = summarySource)
        val id = articles.saveRemoteArticleForSync(remote)!!.article.id
        repo.record(articles.getById(id)!!, remote)
        return id
    }

    /** Executed reads of one article body; each input() call performs exactly one of them. */
    fun bodyReads(): Int = counted.sourceReads()

    /** Threads that executed one article body read; proves the read stayed off the caller thread. */
    fun bodyReadThreads(): List<String> = counted.sourceReadThreads()

    fun resetCounters() = counted.reset()

    /** Distinct statements executed so far with their execution counts, for query-shape assertions. */
    fun executedSql(): Map<String, Int> = counted.statements()

    fun view(id: Long) = repo.view(articles.getById(id)!!)
    fun hash(id: Long) = repo.input(articles.getById(id)!!).hash
    fun retitle(id: Long, title: String) {
        val current = articles.getById(id)!!
        articles.update(id, title, current.ai_title, current.ai_content, current.ai_markdown_content, current.url,
            current.is_favorite ?: 0L, current.comment, current.status.orEmpty(), current.cover_image,
            current.cover_image_url, current.pub_date)
    }
    suspend fun tick(beforeClaim: () -> Unit = {}) = queue.execute(1, "{}", "{}", object : AsyncTaskProgressReporter {
        override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
            if (current == 0L) beforeClaim()
        }
    })
}

/** The shared wake rows only; payload-carrying article_ai tasks belong to other callers. */
internal fun ArticleAiQueueFixture.sharedWakes(): List<Pair<Long, String>> = driver.executeQuery(
    null,
    """SELECT id, status FROM async_task
       WHERE type = 'article_ai' AND payload_json = '{}' AND unique_key IS NULL AND batch_id IS NULL
       ORDER BY id""",
    { cursor ->
        val rows = mutableListOf<Pair<Long, String>>()
        while (cursor.next().value) rows += requireNotNull(cursor.getLong(0)) to requireNotNull(cursor.getString(1))
        QueryResult.Value(rows)
    },
    0,
).value

internal fun ArticleAiQueueFixture.pendingWakeIds(): List<Long> =
    sharedWakes().filter { it.second == "queued" || it.second == "retrying" }.map { it.first }

internal fun ArticleAiQueueFixture.usableWakeCount(): Long = count(
    """SELECT count(*) FROM async_task WHERE type = 'article_ai'
       AND status IN ('queued', 'running', 'retrying') AND attempt_count < max_attempts""",
)

internal fun ArticleAiQueueFixture.queuedJobCount(): Long =
    count("SELECT count(*) FROM article_ai_job WHERE state = 'queued'")

internal fun ArticleAiQueueFixture.queuedJobStates(): List<String> = driver.executeQuery(
    null,
    "SELECT state FROM article_ai_job ORDER BY id",
    { cursor ->
        val states = mutableListOf<String>()
        while (cursor.next().value) states += requireNotNull(cursor.getString(0))
        QueryResult.Value(states)
    },
    0,
).value

internal fun ArticleAiQueueFixture.resetQueueTables() {
    listOf("async_task", "article_ai_attempt", "article_ai_job", "article_ai_result", "article_ai_source", "setting")
        .forEach { driver.execute(null, "DELETE FROM $it", 0) }
}

private fun ArticleAiQueueFixture.count(sql: String): Long =
    driver.executeQuery(null, sql, { cursor -> cursor.next(); QueryResult.Value(cursor.getLong(0) ?: 0L) }, 0).value


/** Latest job of one article plus its attempt count; assertions only, never used to drive behavior. */
internal data class ArticleAiJobSnapshot(
    val articleId: Long,
    val state: String,
    val code: String,
    val requests: Long,
    val attempts: Long,
)

internal fun ArticleAiQueueFixture.jobSnapshot(articleId: Long): ArticleAiJobSnapshot? = driver.executeQuery(
    null,
    """SELECT j.article_id, j.state, j.code, j.requests,
              (SELECT count(*) FROM article_ai_attempt a WHERE a.job_id = j.id)
       FROM article_ai_job j WHERE j.article_id = ? ORDER BY j.id DESC LIMIT 1""",
    { cursor ->
        QueryResult.Value(
            if (!cursor.next().value) null else ArticleAiJobSnapshot(
                articleId = requireNotNull(cursor.getLong(0)),
                state = requireNotNull(cursor.getString(1)),
                code = requireNotNull(cursor.getString(2)),
                requests = requireNotNull(cursor.getLong(3)),
                attempts = requireNotNull(cursor.getLong(4)),
            ),
        )
    },
    1,
) { bindLong(0, articleId) }.value

/** Shared-wake revision bumped whenever a new request adopts an already pending wake. */
internal fun ArticleAiQueueFixture.wakeRevision(): Long =
    settings.get("article_ai_wake_revision")?.toLongOrNull() ?: 0L

internal fun ArticleAiQueueFixture.runningWakeIds(): List<Long> =
    sharedWakes().filter { it.second == "running" }.map { it.first }

internal fun ArticleAiQueueFixture.completedJobCount(): Long =
    count("SELECT count(*) FROM article_ai_job WHERE state = 'succeeded'")

internal fun ArticleAiQueueFixture.articleCount(): Long = count("SELECT count(*) FROM article")


/** Shared-wake row with the fields the compaction contract talks about; assertions only. */
internal data class ArticleAiWakeRow(
    val id: Long,
    val status: String,
    val code: String,
    val payload: String,
    val uniqueKey: String?,
)

internal fun ArticleAiQueueFixture.sharedWakeRows(): List<ArticleAiWakeRow> = driver.executeQuery(
    null,
    """SELECT id, status, last_error_code, payload_json, unique_key FROM async_task
       WHERE type = 'article_ai' AND payload_json = '{}' AND unique_key IS NULL AND batch_id IS NULL
       ORDER BY id""",
    { cursor ->
        val rows = mutableListOf<ArticleAiWakeRow>()
        while (cursor.next().value) rows += ArticleAiWakeRow(
            id = requireNotNull(cursor.getLong(0)),
            status = requireNotNull(cursor.getString(1)),
            code = requireNotNull(cursor.getString(2)),
            payload = requireNotNull(cursor.getString(3)),
            uniqueKey = cursor.getString(4),
        )
        QueryResult.Value(rows)
    },
    0,
).value


/**
 * Counts executed statements by SQL shape so a benchmark can report how often a body snapshot is
 * re-read and re-analysed. It only observes the driver; it never changes query behavior.
 */
internal class CountingSqlDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    private val counts = mutableMapOf<String, Int>()
    private val sourceReadThreads = mutableListOf<String>()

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
        record(sql, if (sql.contains("FROM article_ai_source WHERE article_id")) Thread.currentThread().name else null)
        return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    /** Reads of the stored body for one article: the observable side effect of one body analysis. */
    fun sourceReads(): Int = synchronized(counts) {
        counts.entries.sumOf { (sql, count) -> if (sql.contains("FROM article_ai_source WHERE article_id")) count else 0 }
    }

    fun reset() = synchronized(counts) {
        counts.clear()
        sourceReadThreads.clear()
    }

    fun statements(): Map<String, Int> = synchronized(counts) { counts.toMap() }

    fun sourceReadThreads(): List<String> = synchronized(counts) { sourceReadThreads.toList() }

    private fun record(sql: String, sourceThread: String? = null) = synchronized(counts) {
        counts[sql] = (counts[sql] ?: 0) + 1
        sourceThread?.let { sourceReadThreads += it }
    }
}
