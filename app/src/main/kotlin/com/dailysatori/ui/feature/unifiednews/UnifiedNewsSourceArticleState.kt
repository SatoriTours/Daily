package com.dailysatori.ui.feature.unifiednews

import com.dailysatori.service.remotenews.RemoteArticle

internal const val SOURCE_ARTICLE_PAGE_SIZE = 30L

internal data class RemoteSourceArticleRequest(val sourceId: Long, val limit: Long, val readKey: Long)

internal fun UnifiedNewsState.remoteSourceArticleRequest(): RemoteSourceArticleRequest? =
    (sourceSelection as? UnifiedNewsSourceSelection.RemoteSource)?.let {
        RemoteSourceArticleRequest(it.id, sourceArticlesLimit, sourceArticlesReadKey)
    }

internal fun UnifiedNewsState.withRemoteSourceSelected(source: UnifiedNewsRemoteSourceOption): UnifiedNewsState {
    val selected = copy(
        sourceSelection = UnifiedNewsSourceSelection.RemoteSource(source.id, source.name),
        searchQuery = "",
    )
    if (remoteSourceArticleRequest()?.sourceId == source.id) return selected
    return selected.withUnifiedNewsSourceArticleRequestInvalidated().requestSourceArticles(
        source.id, showLoading = !sourceArticlesBySourceId.containsKey(source.id),
    )
}

internal fun UnifiedNewsState.requestSourceArticles(
    sourceId: Long,
    append: Boolean = false,
    showLoading: Boolean = true,
): UnifiedNewsState {
    if (remoteSourceArticleRequest()?.sourceId != sourceId) return this
    if (sourceArticlesLoadingSourceId == sourceId || sourceArticlesLoadingMoreSourceId == sourceId) return this
    if (append && sourceId !in sourceArticlesHasMoreSourceIds) return this
    val cachedCount = sourceArticlesBySourceId[sourceId].orEmpty().size.toLong()
    val current = if (showLoading) withUnifiedNewsSourceArticlesLoading(sourceId, append) else this
    return current.copy(
        sourceArticlesLimit = if (append) cachedCount + SOURCE_ARTICLE_PAGE_SIZE else maxOf(cachedCount, SOURCE_ARTICLE_PAGE_SIZE),
        sourceArticlesReadKey = sourceArticlesReadKey + 1,
    )
}

internal fun shouldResetUnifiedNewsSourceSelection(
    selection: UnifiedNewsSourceSelection,
    remoteSources: List<UnifiedNewsRemoteSourceOption>,
    externalFavoriteSources: List<UnifiedNewsExternalFavoriteSourceOption> = emptyList(),
): Boolean = when (selection) {
    is UnifiedNewsSourceSelection.RemoteSource -> remoteSources.none { it.id == selection.id }
    is UnifiedNewsSourceSelection.ExternalFavoriteSource -> externalFavoriteSources.none { it.id == selection.id }
    else -> false
}

/** Adopts a renamed label for the selected remote source while keeping its stable id. */
internal fun UnifiedNewsSourceSelection.withUpdatedRemoteSourceName(
    remoteSources: List<UnifiedNewsRemoteSourceOption>,
): UnifiedNewsSourceSelection = when (this) {
    is UnifiedNewsSourceSelection.RemoteSource -> remoteSources.firstOrNull { it.id == id }?.let { copy(name = it.name) } ?: this
    else -> this
}

internal fun resolvedUnifiedNewsSourceSelection(
    selection: UnifiedNewsSourceSelection,
    remoteSources: List<UnifiedNewsRemoteSourceOption>,
    externalFavoriteSources: List<UnifiedNewsExternalFavoriteSourceOption> = emptyList(),
): UnifiedNewsSourceSelection = if (shouldResetUnifiedNewsSourceSelection(selection, remoteSources, externalFavoriteSources)) {
    UnifiedNewsSourceSelection.Summary
} else {
    selection
}

internal fun hasUnifiedNewsSourceArticlesCache(
    state: UnifiedNewsState,
    sourceId: Long,
    summaryDate: String,
): Boolean = state.sourceArticlesByCacheKey.containsKey(sourceArticleCacheKey(sourceId, summaryDate))

internal fun cachedUnifiedNewsSourceArticles(
    state: UnifiedNewsState,
    sourceId: Long,
    summaryDate: String,
): List<RemoteArticle> = state.sourceArticlesByCacheKey[sourceArticleCacheKey(sourceId, summaryDate)].orEmpty()

internal fun UnifiedNewsState.withUnifiedNewsSourceArticlesLoading(sourceId: Long, append: Boolean = false): UnifiedNewsState =
    if (append) {
        copy(
            sourceArticlesLoadingMoreSourceId = sourceId,
            sourceArticlesError = null,
        )
    } else {
        copy(
            sourceArticlesLoadingSourceId = sourceId,
            sourceArticlesError = null,
        )
    }

internal fun UnifiedNewsState.withUnifiedNewsSourceArticlesFailure(message: String): UnifiedNewsState = copy(
    sourceArticlesLoadingSourceId = null,
    sourceArticlesLoadingMoreSourceId = null,
    sourceArticlesError = message,
)

internal fun UnifiedNewsState.withUnifiedNewsSourceArticlesLoaded(
    sourceId: Long,
    summaryDate: String,
    articles: List<RemoteArticle>,
): UnifiedNewsState = copy(
    sourceArticlesByCacheKey = sourceArticlesByCacheKey + (sourceArticleCacheKey(sourceId, summaryDate) to articles.associateBy { it.id }.values.toList()),
    sourceArticlesLoadingSourceId = null,
    sourceArticlesError = null,
)

internal fun UnifiedNewsState.withUnifiedNewsSourceArticlesLoaded(
    sourceId: Long,
    articles: List<RemoteArticle>,
    hasMore: Boolean,
    previewReadFailed: Boolean = false,
): UnifiedNewsState = withCachedSourceArticlePage(sourceId, articles, hasMore).copy(
    sourceArticlesLoadingSourceId = null,
    sourceArticlesLoadingMoreSourceId = null,
    sourceArticlesError = if (previewReadFailed) "译文或摘要读取失败，请稍后重试" else null,
)

internal fun UnifiedNewsState.withCachedSourceArticlePage(sourceId: Long, articles: List<RemoteArticle>, hasMore: Boolean): UnifiedNewsState =
    copy(
        sourceArticlesBySourceId = sourceArticlesBySourceId + (sourceId to articles.associateBy { it.id }.values.toList()),
        sourceArticlesHasMoreSourceIds = if (hasMore) {
            sourceArticlesHasMoreSourceIds + sourceId
        } else {
            sourceArticlesHasMoreSourceIds - sourceId
        },
    )

internal fun UnifiedNewsState.withUnifiedNewsSourceArticleRequestInvalidated(): UnifiedNewsState = copy(
    sourceArticlesLoadingSourceId = null,
    sourceArticlesLoadingMoreSourceId = null,
    sourceArticlesError = null,
)
