package com.dailysatori.data.repository

import app.cash.sqldelight.Query
import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import com.dailysatori.service.unifiednews.UnifiedNewsSourceItem
import com.dailysatori.service.unifiednews.UnifiedNewsWindow
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Unified_news_source
import com.dailysatori.shared.db.Unified_news_summary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Keep the invalidation listener after a failed read. Retry only when the database notifies again. */
internal fun <T : Any> Query<T>.observeNewsRows(): Flow<Result<List<T>>> = asFlow().map { query ->
    try {
        Result.success(query.executeAsList())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}.flowOn(Dispatchers.IO)

data class HomeHeadlineSnapshot(
    val readable: Unified_news_summary?,
    val visible: Unified_news_summary?,
    val sources: List<Unified_news_source>,
    val sourceUnavailable: Boolean = false,
)

class UnifiedNewsSummaryRepository(private val db: DailySatoriDatabase) {
    private val q get() = db.dailySatoriQueries

    fun getAll(): Flow<List<Unified_news_summary>> =
        q.selectUnifiedNewsSummaries().asFlow().mapToList(Dispatchers.IO)

    // Kotlin isBlank includes Unicode spaces. Bind once rather than materializing blank bodies in Kotlin.
    private val whitespace = "\u0009\u000a\u000b\u000c\u000d\u001c\u001d\u001e\u001f \u00a0\u1680" +
        "\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000"

    fun observeHomeHeadline(): Flow<List<Unified_news_summary>> =
        q.selectHomeHeadline(whitespace).asFlow().mapToList(Dispatchers.IO)

    /** The subquery watches summaries too. Only the snapshot transaction reads the rows. */
    fun observeHomeHeadlineSignals(): Flow<Unit> =
        q.selectHomeHeadlineSources(whitespace).asFlow().map {}

    suspend fun readHomeHeadlineSnapshot(retained: Unified_news_summary?): Result<HomeHeadlineSnapshot?> =
        withContext(Dispatchers.IO) {
            try {
                Result.success(db.transactionWithResult {
                    val readable = q.selectHomeHeadline(whitespace).executeAsOneOrNull()
                    val visible = readable ?: retained?.takeIf { previous ->
                        q.selectUnifiedNewsSummaryByWindow(previous.summary_date, previous.window_key)
                            .executeAsOneOrNull()?.id == previous.id
                    } ?: return@transactionWithResult null
                    val sources = try {
                        Result.success(q.selectUnifiedNewsSources(visible.id).executeAsList())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    HomeHeadlineSnapshot(
                        readable = readable,
                        visible = visible,
                        sources = sources.getOrElse { emptyList() },
                        sourceUnavailable = sources.isFailure,
                    )
                })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }

    fun observeSources(id: Long) = q.selectUnifiedNewsSources(id).observeNewsRows()

    fun observeAllSources() = q.selectAllUnifiedNewsSources().observeNewsRows()

    fun getLatestSuccessful(): Unified_news_summary? =
        q.selectLatestSuccessfulUnifiedNewsSummary().executeAsOneOrNull()

    /**
     * Newest generated briefings that actually carry text, newest first. The SQL side already ignores
     * space/tab/CR/LF-only bodies so a "success" row without content cannot hide an older readable one;
     * the caller still guards each row with a blank check for exotic whitespace.
     */
    fun getReadableSummaries(limit: Long = 8): List<Unified_news_summary> =
        q.selectReadableUnifiedNewsSummaries(limit).executeAsList()

    fun getByWindow(summaryDate: String, windowKey: String): Unified_news_summary? =
        q.selectUnifiedNewsSummaryByWindow(summaryDate, windowKey).executeAsOneOrNull()

    fun getByDate(summaryDate: String): Unified_news_summary? =
        q.selectUnifiedNewsSummaryByDate(summaryDate).executeAsOneOrNull()

    /** Every window of one day, newest first; the daily row alone would hide a fresher briefing. */
    fun getByDateAllWindows(summaryDate: String): List<Unified_news_summary> =
        q.selectUnifiedNewsSummariesByDate(summaryDate).executeAsList()

    fun getByDateFlow(summaryDate: String): Flow<Unified_news_summary?> =
        q.selectUnifiedNewsSummaryByDate(summaryDate).asFlow().mapToOneOrNull(Dispatchers.IO)

    fun getSources(summaryId: Long): List<Unified_news_source> =
        q.selectUnifiedNewsSources(summaryId).executeAsList()

    fun getSourcesBySummary(): Map<Long, List<Unified_news_source>> =
        q.selectAllUnifiedNewsSources().executeAsList().groupBy { it.summary_id }

    /**
     * [leaseGuard] runs inside the write transaction, so a run that lost its lease cannot interleave
     * between the check and the write. Returns null when the write was refused.
     */
    fun preserveExistingContent(
        window: UnifiedNewsWindow,
        title: String,
        status: String,
        message: String,
        sourceWarnings: String?,
        leaseGuard: (() -> Boolean)? = null,
        keepSuccessful: Boolean = false,
    ): Boolean? = q.transactionWithResult {
        if (leaseGuard?.invoke() == false) return@transactionWithResult null
        val existing = getByWindow(window.summaryDate, window.key.value)
        if (existing == null || existing.content.isBlank()) return@transactionWithResult false
        if (keepSuccessful && existing.status == "success") return@transactionWithResult true
        upsertSummary(
            window = window,
            title = title,
            content = existing.content,
            status = status,
            errorMessage = message,
            sourceWarnings = sourceWarnings,
            generatedAt = existing.generated_at ?: existing.updated_at,
        )
        true
    }

    fun upsertSummary(
        window: UnifiedNewsWindow,
        title: String,
        content: String,
        status: String,
        errorMessage: String?,
        sourceWarnings: String?,
        generatedAt: Long?,
        leaseGuard: (() -> Boolean)? = null,
    ): Unified_news_summary? = q.transactionWithResult {
        if (leaseGuard?.invoke() == false) return@transactionWithResult null
        val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
        insertOrUpdateSummary(window, title, content, status, errorMessage, sourceWarnings, generatedAt, now)
        getByWindow(window.summaryDate, window.key.value)
    }

    fun saveSummaryWithSources(
        window: UnifiedNewsWindow,
        title: String,
        content: String,
        status: String,
        errorMessage: String?,
        sourceWarnings: String?,
        generatedAt: Long?,
        sources: List<UnifiedNewsSourceItem>,
        leaseGuard: (() -> Boolean)? = null,
        generationTaskId: Long? = null,
    ): Unified_news_summary? {
        var saved: Unified_news_summary? = null
        var refused = false
        q.transaction {
            if (leaseGuard?.invoke() == false) {
                refused = true
                return@transaction
            }
            val now = kotlinx.datetime.Clock.System.now().toEpochMilliseconds()
            insertOrUpdateSummary(window, title, content, status, errorMessage, sourceWarnings, generatedAt, now)
            val summary = requireNotNull(q.selectUnifiedNewsSummaryByWindow(window.summaryDate, window.key.value).executeAsOneOrNull())
            q.deleteUnifiedNewsSources(summary.id)
            insertSources(summary.id, sources)
            // A day's summary row can be overwritten while the reader still has its previous version.
            if (generationTaskId != null && generatedAt != null) {
                q.upsertSetting("headline_task:$generationTaskId", "${summary.id}:$generatedAt", now, now)
            }
            saved = summary
        }
        return if (refused) null else requireNotNull(saved)
    }

    private fun insertOrUpdateSummary(
        window: UnifiedNewsWindow,
        title: String,
        content: String,
        status: String,
        errorMessage: String?,
        sourceWarnings: String?,
        generatedAt: Long?,
        now: Long,
    ) {
        val existing = q.selectUnifiedNewsSummaryByWindow(window.summaryDate, window.key.value).executeAsOneOrNull()
        if (existing == null) {
            q.insertUnifiedNewsSummary(
                window.summaryDate,
                window.key.value,
                window.startMs,
                window.endMs,
                title,
                content,
                status,
                errorMessage,
                sourceWarnings,
                generatedAt,
                now,
                now,
            )
            return
        }
        q.updateUnifiedNewsSummary(
            window.startMs,
            window.endMs,
            title,
            content,
            status,
            errorMessage,
            sourceWarnings,
            generatedAt,
            now,
            window.summaryDate,
            window.key.value,
        )
    }

    private fun insertSources(summaryId: Long, sources: List<UnifiedNewsSourceItem>) {
        sources.forEach { source ->
            q.insertUnifiedNewsSource(
                summaryId,
                source.refKey,
                source.sourceType.dbValue,
                source.sourceId,
                source.sourceFilename,
                source.sourceUrl,
                source.title,
                source.summary,
                source.sourceTime,
            )
        }
    }
}
