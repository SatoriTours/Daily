package com.dailysatori.service.remotenews

import com.dailysatori.data.repository.REMOTE_NEWS_TRANSPORT_API
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Outcome of one bounded API-transport run for a single remote news source. */
data class RemoteNewsApiSyncResult(
    val inserted: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    val failures: List<String> = emptyList(),
    /** True only for failures that can heal by waiting (5xx, timeout, rate limit). */
    val transient: Boolean = false,
    /** The first page answered, so the subscription itself is reachable. */
    val entryRead: Boolean = false,
    val message: String? = null,
)

/**
 * Reads a remote news source through the documented JSON API instead of its RSS document. The API is
 * the second genuinely supported transport of a news source; it stores into the same article and
 * mapping tables, so switching transports never migrates or drops existing history.
 */
class RemoteNewsApiSyncService(
    private val articleSync: RemoteArticleSyncService,
    private val remoteNews: RemoteNewsService,
    private val fetchPage: (suspend (RemoteNewsConfigValues, Int, Int) -> RemoteNewsResult<RemoteArticlesResponse>)? = null,
) {
    suspend fun sync(
        sourceId: Long,
        baseUrl: String,
        apiToken: String,
        sourceDate: String,
        now: Long,
        maxPages: Int = DEFAULT_MAX_PAGES,
        perPage: Int = DEFAULT_PER_PAGE,
        onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)? = null,
        /** Required: the configuration this run writes, taken once at the task root. */
        owner: com.dailysatori.service.contentsource.SyncOwnership,
    ): RemoteNewsApiSyncResult {
        val runOwner = owner
        val config = when (val resolved = remoteNews.configOrFailure(baseUrl, apiToken)) {
            is RemoteNewsResult.Success -> resolved.value
            is RemoteNewsResult.Failure -> return RemoteNewsApiSyncResult(
                failures = listOf(resolved.message),
                transient = resolved.transient,
                message = resolved.message,
            )
        }
        var inserted = 0
        var updated = 0
        var skipped = 0
        var lastPageFull = false
        val failures = mutableListOf<String>()
        val boundedPages = maxPages.coerceAtLeast(1)
        for (page in 1..boundedPages) {
            currentCoroutineContext().ensureActive()
            val result = (fetchPage ?: remoteNews::fetchArticles)(config, page, perPage)
            when (result) {
                is RemoteNewsResult.Failure -> {
                    DiagnosticLog.diagnostics.emit(
                        DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
                        fields = mapOf("syncStage" to "api_page_failed", "apiPage" to page.toString()),
                    )
                    if (page == 1) {
                        return RemoteNewsApiSyncResult(
                            failures = failures + result.message,
                            transient = result.transient,
                            message = result.message,
                        )
                    }
                    return RemoteNewsApiSyncResult(
                        inserted = inserted,
                        updated = updated,
                        skipped = skipped,
                        failures = failures + result.message,
                        transient = result.transient,
                        entryRead = true,
                        message = result.message,
                    )
                }
                is RemoteNewsResult.Success -> {
                    val articles = result.value.articles
                    if (articles.isEmpty()) {
                        return RemoteNewsApiSyncResult(
                            inserted = inserted,
                            updated = updated,
                            skipped = skipped,
                            failures = failures,
                            entryRead = true,
                        )
                    }
                    val stored = try {
                        articleSync.syncSourceArticles(
                            remoteSourceId = sourceId,
                            sourceDate = sourceDate,
                            articles = articles,
                            now = now,
                            onArticleProgress = onArticleProgress,
                            enqueueAi = true,
                            owner = runOwner,
                        )
                    } catch (lost: com.dailysatori.service.contentsource.SyncOwnership.Lost) {
                        // A removal or switch during the page: nothing more is stored or queued, and the
                        // next page is never requested.
                        return RemoteNewsApiSyncResult(
                            inserted = inserted, updated = updated, skipped = skipped, failures = failures,
                            entryRead = inserted + updated + skipped > 0, message = "来源已变更，本轮未继续写入",
                        )
                    }
                    inserted += stored.inserted
                    updated += stored.updated
                    skipped += stored.skipped
                    failures += stored.failures
                    lastPageFull = articles.size >= perPage
                    if (!lastPageFull) {
                        return RemoteNewsApiSyncResult(inserted, updated, skipped, failures, entryRead = true)
                    }
                }
            }
        }
        // A full last page means more history exists than this bounded run reads. Saying so is the
        // honest result: the API transport never claims a complete history import.
        return RemoteNewsApiSyncResult(
            inserted = inserted,
            updated = updated,
            skipped = skipped,
            failures = failures,
            entryRead = true,
            message = if (lastPageFull) {
                "API 模式仅同步最近 " + boundedPages + " 页，更早的文章未导入；需要完整历史请使用 RSS"
            } else null,
        )
    }

    companion object {
        const val DEFAULT_MAX_PAGES = 2
        const val DEFAULT_PER_PAGE = 50

        /** True when the source is configured to pull through the JSON API. */
        fun isApiTransport(transport: String?): Boolean = transport == REMOTE_NEWS_TRANSPORT_API
    }
}
