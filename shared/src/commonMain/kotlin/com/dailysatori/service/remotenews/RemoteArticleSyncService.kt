package com.dailysatori.service.remotenews

import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.RemoteArticleSyncRepository
import com.dailysatori.data.repository.needsLocalAiReprocessingForChineseOutput
import com.dailysatori.data.repository.sourceContentHash
import com.dailysatori.service.articleai.ArticleBodyKind
import com.dailysatori.service.articleai.analyzeArticleBody
import com.dailysatori.shared.db.Article
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class RemoteArticleSyncResult(
    val inserted: Int,
    val updated: Int,
    val skipped: Int,
    val failures: List<String> = emptyList(),
)

/** Progress after each article attempt in one store call; [skipped] includes failed writes. */
data class RemoteArticleSyncProgress(
    val processed: Int,
    val total: Int,
    val inserted: Int,
    val updated: Int,
    val skipped: Int,
)

class RemoteArticleSyncService(
    private val articleRepo: ArticleRepository,
    private val syncRepo: RemoteArticleSyncRepository,
    private val articleAi: com.dailysatori.data.repository.ArticleAiRepository? = null,
    private val onNewBody: (com.dailysatori.shared.db.Article) -> Unit = {},
) {
    /** The one write boundary for pull results: the owner is re-read inside each article's transaction. */
    private val ownership = com.dailysatori.service.contentsource.ContentSourceOwnershipGate(syncRepo.db)

    /** The live owner of one subscription, for callers that did not receive it from the task root. */
    fun ownerFor(sourceId: Long): com.dailysatori.service.contentsource.SyncOwnership =
        ownership.remoteSource(sourceId)?.let(ownership::remoteOwnerOf) ?: error("来源已删除或停用")

    internal fun liveOwner(sourceId: Long): com.dailysatori.service.contentsource.SyncOwnership? =
        ownership.remote(sourceId)
    private enum class FeedAdmission { HISTORICAL, PASSIVE, INCREMENTAL, REFRESH }

    /** Reading never depends on the network once an article has been saved. */
    suspend fun readLocalArticle(
        remoteSourceId: Long?,
        remoteArticleId: Long,
        sourceDate: String,
        url: String? = null,
        download: suspend () -> RemoteArticle,
    ): com.dailysatori.shared.db.Article {
        val mapped = remoteSourceId?.let { syncRepo.findByRemoteIdentity(it, remoteArticleId) }
        val local = mapped?.article_id?.let(articleRepo::getById) ?: url?.let(articleRepo::getByUrl)
        if (local != null) return local
        val downloaded = download()
        if (remoteSourceId != null) {
            // A user-triggered read is not a sync task: it owns the source for this one write.
            val owner = ownership.remoteOwnerOf(ownership.remoteSource(remoteSourceId) ?: error("来源已删除或停用"))
                ?: error("来源已删除或停用")
            val result = syncSourceArticles(remoteSourceId, sourceDate, listOf(downloaded),
                kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), enqueueAi = true, owner = owner)
            check(result.failures.isEmpty()) { "文章保存失败" }
            return syncRepo.findByRemoteIdentity(remoteSourceId, downloaded.id)?.article_id?.let(articleRepo::getById)
                ?: error("文章保存失败")
        }
        val (saved, localArticle) = syncRepo.transaction {
            val saved = articleRepo.saveRemoteArticleForSync(downloaded) ?: error("文章保存失败")
            val row = articleRepo.getById(saved.article.id) ?: error("文章保存失败")
            if (row.source_type == "remote_news") articleAi?.record(row, downloaded)
            saved to row
        }
        if (saved.inserted) onNewBody(localArticle)
        return localArticle
    }

    /**
     * Saves a source article by article. Each article commits its own transaction (article + mapping +
     * source snapshot), so a later failure or cancellation can never roll back an article that already
     * landed, and a failed article leaves no half-written state behind.
     */
    suspend fun syncSourceArticles(
        remoteSourceId: Long,
        sourceDate: String,
        articles: List<RemoteArticle>,
        now: Long,
        /** Required: the configuration this write belongs to, taken once at the sync root. */
        owner: com.dailysatori.service.contentsource.SyncOwnership,
        onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)? = null,
    ): RemoteArticleSyncResult = store(
        remoteSourceId, sourceDate, articles, now, onArticleProgress, FeedAdmission.HISTORICAL, owner,
    )

    suspend fun syncSourceArticles(
        remoteSourceId: Long,
        sourceDate: String,
        articles: List<RemoteArticle>,
        now: Long,
        /** Required: the configuration this write belongs to, taken once at the sync root. */
        owner: com.dailysatori.service.contentsource.SyncOwnership,
        onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)? = null,
        enqueueAi: Boolean,
    ): RemoteArticleSyncResult = store(remoteSourceId, sourceDate, articles, now, onArticleProgress,
        if (enqueueAi) FeedAdmission.INCREMENTAL else FeedAdmission.HISTORICAL, owner)

    /** Lists can land data early without claiming the feed cursor or authorizing AI. */
    suspend fun storePassively(remoteSourceId: Long, sourceDate: String, articles: List<RemoteArticle>, now: Long) =
        // A list read is not a sync task: it takes its own owner at entry and is still fenced by it.
        ownership.remoteSource(remoteSourceId)?.let(ownership::remoteOwnerOf)?.let { owner ->
            store(remoteSourceId, sourceDate, articles, now, null, FeedAdmission.PASSIVE, owner)
        } ?: RemoteArticleSyncResult(inserted = 0, updated = 0, skipped = 0, failures = emptyList())

    /** Refresh already mapped entries below the boundary; never import a new historical row here. */
    internal suspend fun refreshMapped(
        remoteSourceId: Long, sourceDate: String, articles: List<RemoteArticle>, now: Long,
        owner: com.dailysatori.service.contentsource.SyncOwnership,
        onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)? = null,
    ) = store(remoteSourceId, sourceDate, articles, now, onArticleProgress, FeedAdmission.REFRESH, owner)

    private suspend fun store(
        remoteSourceId: Long,
        sourceDate: String,
        articles: List<RemoteArticle>,
        now: Long,
        onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)?,
        admission: FeedAdmission,
        owner: com.dailysatori.service.contentsource.SyncOwnership,
    ): RemoteArticleSyncResult {
        var inserted = 0
        var updated = 0
        var skipped = 0
        val failures = mutableListOf<String>()

        articles.forEachIndexed { index, article ->
            // Cancellation is honoured at the article boundary, before this article starts a transaction.
            currentCoroutineContext().ensureActive()
            try {
                // Article row, mapping, snapshot and the queued AI job are one write group: the owner is
                // re-read inside it, so a switch or removal between two articles drops the late one.
                val (outcome, _) = ownership.write(owner, "remote.article") {
                    val saved = saveArticle(remoteSourceId, sourceDate, article, now, admission)
                    saved.second?.let(onNewBody)
                    saved
                }
                when (outcome) {
                    SaveOutcome.INSERTED -> inserted += 1
                    SaveOutcome.UPDATED -> updated += 1
                    SaveOutcome.SKIPPED -> skipped += 1
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (lost: com.dailysatori.service.contentsource.SyncOwnership.Lost) {
                // The configuration changed under this run: stop without counting a failure or writing more.
                throw lost
            } catch (error: Exception) {
                skipped += 1
                failures += "${article.id}: ${error.message.orEmpty().ifBlank { "save failed" }}"
            }
            // Reported outside the transaction, so a slow reporter never holds a database transaction open.
            onArticleProgress?.invoke(
                RemoteArticleSyncProgress(index + 1, articles.size, inserted, updated, skipped),
            )
        }

        return RemoteArticleSyncResult(inserted = inserted, updated = updated, skipped = skipped, failures = failures)
    }

    private enum class SaveOutcome { INSERTED, UPDATED, SKIPPED }

    /**
     * Follow the reading plan instead of the raw kind: a substantive foreign preview is queued too,
     * while short teasers, error pages and anything already read stay out of the automatic queue.
     */
    private fun autoProcessable(article: com.dailysatori.shared.db.Article, bodyKind: ArticleBodyKind): Boolean =
        articleAi?.let { it.plan(article) != null } ?: (bodyKind == ArticleBodyKind.BODY)

    private fun saveArticle(
        remoteSourceId: Long,
        sourceDate: String,
        article: RemoteArticle,
        now: Long,
        admission: FeedAdmission,
    ): Pair<SaveOutcome, Article?> {
        val existingMapping = syncRepo.findByRemoteIdentity(remoteSourceId, article.id)
            ?: article.url?.trim()?.takeIf { it.isNotBlank() }?.let { syncRepo.findByUrl(remoteSourceId, it) }
        if (admission == FeedAdmission.REFRESH && existingMapping == null) return SaveOutcome.SKIPPED to null
        val nextAdmission = existingMapping?.ai_feed_admission?.takeUnless { it == "passive" }
            ?: when (admission) {
                FeedAdmission.REFRESH, FeedAdmission.HISTORICAL -> "historical"
                FeedAdmission.PASSIVE -> "passive"
                FeedAdmission.INCREMENTAL -> "incremental"
            }
        val candidateKind = analyzeArticleBody(article.content, article.bodyKind).kind
        val sourceHash = article.sourceContentHash()
        val existingArticle = existingMapping?.article_id?.let(articleRepo::getById)
        if (admission == FeedAdmission.REFRESH && existingMapping?.ai_feed_admission == nextAdmission &&
            existingMapping.source_content_hash == sourceHash &&
            existingArticle != null && (articleAi == null || articleAi.input(existingArticle).kind == candidateKind)) {
            articleAi?.record(existingArticle, article)
            return SaveOutcome.SKIPPED to existingArticle.takeIf {
                nextAdmission == "incremental" && autoProcessable(existingArticle, candidateKind)
            }
        }
        val preserveAiContent = existingMapping?.let { mapping ->
            mapping.processed_content_hash.isNotBlank() ||
                articleRepo.getById(mapping.article_id)?.is_favorite == 1L
        } == true
        val saved = articleRepo.saveRemoteArticleForSync(
            remoteArticle = article,
            existingArticleId = existingMapping?.article_id,
            preserveAiContent = preserveAiContent,
            preserveOriginal = existingMapping?.article_id?.let { articleAi?.keepVerifiedOriginal(it) } == true &&
                candidateKind != ArticleBodyKind.BODY,
        ) ?: return SaveOutcome.SKIPPED to null
        val row = articleRepo.getById(saved.article.id)?.takeIf { it.source_type == "remote_news" }
        if (row != null) articleAi?.record(row, article)
        syncRepo.upsertMapping(
            remoteSourceId = remoteSourceId,
            remoteArticleId = article.id,
            articleId = saved.article.id,
            url = article.url,
            sourceDate = if (admission == FeedAdmission.REFRESH) requireNotNull(existingMapping).source_date else sourceDate,
            now = now,
            aiAdmission = nextAdmission,
        )
        syncRepo.recordSourceSnapshot(
            articleId = saved.article.id,
            sourceHash = sourceHash,
            requiresProcessing = article.needsLocalAiReprocessingForChineseOutput(),
            hasBody = !article.content.isNullOrBlank(),
        )
        val outcome = when {
            saved.inserted -> SaveOutcome.INSERTED
            saved.updated -> SaveOutcome.UPDATED
            else -> SaveOutcome.SKIPPED
        }
        val automatic = nextAdmission == "incremental" && admission in setOf(FeedAdmission.INCREMENTAL, FeedAdmission.REFRESH)
        return outcome to row.takeIf { it != null && automatic && autoProcessable(it, candidateKind) }
    }
}
