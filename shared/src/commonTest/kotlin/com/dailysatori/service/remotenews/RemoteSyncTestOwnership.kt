package com.dailysatori.service.remotenews

import com.dailysatori.service.contentsource.SyncOwnership

/**
 * Test-only wrapper: forwards the real owner of a live source to the production entry. Production code
 * never acquires ownership implicitly; these helpers exist so tests do not repeat the acquisition.
 */
internal fun RemoteArticleSyncService.ownerOf(sourceId: Long): SyncOwnership = ownerFor(sourceId)

internal suspend fun RemoteArticleSyncService.syncOwned(
    sourceId: Long,
    sourceDate: String,
    articles: List<RemoteArticle>,
    now: Long,
    enqueueAi: Boolean = false,
    onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)? = null,
) = syncSourceArticles(
    remoteSourceId = sourceId,
    sourceDate = sourceDate,
    articles = articles,
    now = now,
    owner = ownerFor(sourceId),
    onArticleProgress = onArticleProgress,
    enqueueAi = enqueueAi,
)

internal suspend fun RemoteFeedSourceSyncService.syncOwned(
    sourceId: Long,
    entryUrl: String,
    config: RemoteNewsConfigValues,
    sourceDate: String,
    now: Long,
    owner: SyncOwnership,
    budget: RemoteFeedSyncBudget = RemoteFeedSyncBudget(),
    onArticleProgress: (suspend (RemoteArticleSyncProgress) -> Unit)? = null,
    historyPolicy: RemoteFeedHistoryStrategy? = null,
    historyBudget: RemoteFeedHistoryBudget = RemoteFeedHistoryBudget(),
) = sync(
    remoteSourceId = sourceId,
    entryUrl = entryUrl,
    config = config,
    sourceDate = sourceDate,
    now = now,
    owner = owner,
    budget = budget,
    onArticleProgress = onArticleProgress,
    historyPolicy = historyPolicy,
    historyBudget = historyBudget,
)
