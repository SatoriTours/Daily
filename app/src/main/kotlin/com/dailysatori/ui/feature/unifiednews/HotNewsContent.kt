package com.dailysatori.ui.feature.unifiednews

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.dailysatori.R
import com.dailysatori.core.diagnostics.LocalUiVisit
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.service.hotnews.HotNewsBoard
import com.dailysatori.service.hotnews.HotNewsError
import com.dailysatori.service.hotnews.HotNewsItem
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.theme.Height
import com.dailysatori.ui.theme.IconSize
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import org.koin.compose.koinInject

private const val DEFAULT_PLATFORM_FEED_LIMIT = 3

internal data class HotNewsFeedEntry(
    val item: HotNewsItem,
    val refreshing: Boolean,
)

/**
 * The reading feed never carries a per-story repair action: failed sources are reported once above the
 * stories, and the cached board below stays readable while a refresh fails.
 */
internal data class HotNewsFeedModel(
    val items: List<HotNewsFeedEntry>,
    val failedBoards: List<HotNewsBoard>,
    val hasAnyItemsInScope: Boolean,
    val isRefreshing: Boolean,
)

internal fun hotNewsFeedEntries(
    boards: List<HotNewsBoard>,
    selectedPlatform: HotNewsPlatform?,
    query: String,
): HotNewsFeedModel {
    val activeBoards = selectedPlatform?.let { target ->
        boards.filter { it.platform == target }.ifEmpty { boards }
    } ?: boards
    val trimmed = query.trim()
    val singlePlatformScope = selectedPlatform != null && activeBoards.size == 1 && activeBoards.first().platform == selectedPlatform
    val items = mutableListOf<HotNewsFeedEntry>()
    activeBoards.forEach { board ->
        val matched = if (trimmed.isNotBlank()) {
            board.items.filter { item ->
                (item.displayTitle ?: item.originalTitle).contains(trimmed, ignoreCase = true) ||
                    item.originalTitle.contains(trimmed, ignoreCase = true) ||
                    item.displaySummary.contains(trimmed, ignoreCase = true) ||
                    item.platform.displayName.contains(trimmed, ignoreCase = true)
            }
        } else if (singlePlatformScope) {
            board.items
        } else {
            board.items.take(DEFAULT_PLATFORM_FEED_LIMIT)
        }
        matched.forEach { item -> items += HotNewsFeedEntry(item = item, refreshing = board.refreshing) }
    }
    return HotNewsFeedModel(
        items = items,
        failedBoards = activeBoards.filter { it.error?.isSourceFailure == true },
        hasAnyItemsInScope = activeBoards.any { it.items.isNotEmpty() },
        isRefreshing = activeBoards.any { it.refreshing },
    )
}

@Composable
internal fun HotNewsContent(
    state: UnifiedNewsState,
    viewModel: UnifiedNewsViewModel,
    isActive: Boolean,
    onOpenSourceSettings: (HotNewsPlatform?) -> Unit = {},
) {
    val favoriteUrls = remember(state.favoriteArticleIdentities) {
        state.favoriteArticleIdentities.values.filterNotNull().toSet()
    }
    LaunchedEffect(isActive) { if (isActive) viewModel.refreshHotNews() }
    val owner = LocalUiVisit.current?.trace
    HotNewsFeedList(
        boards = state.hotNewsBoards,
        selectedPlatform = state.selectedHotNewsPlatform,
        query = state.searchQuery,
        favoriteUrls = favoriteUrls,
        scrollToTopRequestKey = state.scrollToTopRequestKey,
        isActive = isActive,
        onClearPlatform = { viewModel.selectHotNewsPlatform(null) },
        onOpen = { viewModel.openHotNews(it, owner) },
        onManage = onOpenSourceSettings,
        onRetry = { viewModel.refreshHotNews(force = true, platform = it) },
    )
}

@Composable
internal fun HotNewsFeedList(
    boards: List<HotNewsBoard>,
    selectedPlatform: HotNewsPlatform?,
    query: String,
    favoriteUrls: Set<String>,
    scrollToTopRequestKey: Int = 0,
    isActive: Boolean = true,
    onClearPlatform: () -> Unit = {},
    onOpen: (HotNewsItem) -> Unit,
    onManage: (HotNewsPlatform?) -> Unit,
    onRetry: ((HotNewsPlatform?) -> Unit)? = null,
) {
    val i18n: I18nService = koinInject()
    val listState = rememberLazyListState()
    val feed = remember(boards, selectedPlatform, query) {
        hotNewsFeedEntries(boards, selectedPlatform, query)
    }
    BackHandler(enabled = isActive && selectedPlatform != null) { onClearPlatform() }
    var previousPlatform by rememberSaveable { mutableStateOf(selectedPlatform?.key) }
    LaunchedEffect(selectedPlatform) {
        if (previousPlatform != selectedPlatform?.key) {
            previousPlatform = selectedPlatform?.key
            listState.scrollToItem(0)
        }
    }
    var consumedScrollRequest by rememberSaveable { mutableStateOf(0) }
    LaunchedEffect(scrollToTopRequestKey) {
        if (scrollToTopRequestKey > 0 && scrollToTopRequestKey != consumedScrollRequest) {
            consumedScrollRequest = scrollToTopRequestKey
            listState.animateScrollToItem(0)
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .performanceContent(PerformanceResult.OK.takeIf { boards.any { it.items.isNotEmpty() } }),
        contentPadding = PaddingValues(start = Spacing.l, end = Spacing.l, top = Spacing.m, bottom = Height.navBar + Spacing.xxl),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        if (boards.isEmpty()) {
            item(key = "hotnews-all-disabled") {
                Column(Modifier.fillMaxWidth().padding(vertical = Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text(
                        i18n.t("news_sources.all_disabled"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = { onManage(null) },
                        modifier = Modifier.heightIn(min = Height.touchTarget),
                        contentPadding = PaddingValues(horizontal = Spacing.xs),
                    ) { Text(stringResource(R.string.news_hotnews_manage)) }
                }
            }
        }
        // One short notice only while real content is readable. An empty page uses its own single
        // primary entry instead of repeating the same action twice.
        if (feed.failedBoards.isNotEmpty() && feed.items.isNotEmpty()) {
            item(key = "hotnews-failure-notice") {
                HotNewsFailureNotice(failedBoards = feed.failedBoards, onManage = onManage)
            }
        }
        items(feed.items, key = { it.item.identity }) { entry ->
            HotNewsFeedRow(
                item = entry.item,
                refreshing = entry.refreshing,
                isFavorite = entry.item.url in favoriteUrls,
                onOpen = onOpen,
            )
        }
        if (query.isNotBlank() && feed.items.isEmpty() && feed.hasAnyItemsInScope) {
            item(key = "hotnews-no-matches") {
                Text(
                    stringResource(R.string.news_hotnews_no_matches),
                    modifier = Modifier.padding(vertical = Spacing.m),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (boards.isNotEmpty() && feed.items.isEmpty() && query.isBlank()) {
            item(key = "hotnews-empty") {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = Spacing.m),
                    verticalArrangement = Arrangement.spacedBy(Spacing.s),
                ) {
                    Text(
                        when {
                            feed.isRefreshing -> stringResource(R.string.news_hotnews_loading)
                            feed.failedBoards.isNotEmpty() -> hotNewsFailureSummaryText(feed.failedBoards)
                            else -> stringResource(R.string.news_hotnews_empty)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (!feed.isRefreshing) {
                        if (onRetry != null && feed.failedBoards.any { it.error == HotNewsError.FETCH_FAILED }) {
                            TextButton(onClick = { onRetry(selectedPlatform) }) {
                                Text(stringResource(R.string.news_hotnews_retry))
                            }
                        }
                        TextButton(
                            onClick = { onManage(hotNewsFailureTarget(feed.failedBoards)) },
                            modifier = Modifier.heightIn(min = Height.touchTarget),
                            contentPadding = PaddingValues(horizontal = Spacing.xs),
                        ) {
                            Text(
                                stringResource(
                                    if (hotNewsFailureTarget(feed.failedBoards) != null) {
                                        R.string.news_hotnews_platform_settings
                                    } else {
                                        R.string.news_hotnews_manage
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HotNewsFeedRow(
    item: HotNewsItem,
    refreshing: Boolean,
    isFavorite: Boolean,
    onOpen: (HotNewsItem) -> Unit,
) {
    val translationShort = if (item.displayTitle == null) {
        stringResource(
            if (refreshing || item.articleProcessing) R.string.news_hotnews_status_translating
            else R.string.news_hotnews_status_original,
        )
    } else null
    val translationDetail = if (item.displayTitle == null) {
        stringResource(
            if (refreshing || item.articleProcessing) R.string.news_hotnews_translation_pending
            else R.string.news_hotnews_item_translation_failed,
        )
    } else null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.inset))
            .clickable { onOpen(item) }
            .padding(top = Spacing.s + Spacing.xs + Spacing.xxs, bottom = Spacing.s + Spacing.xs + Spacing.xxs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                text = item.displayTitle ?: item.originalTitle,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (isFavorite) {
                Icon(
                    imageVector = Icons.Default.Bookmark,
                    contentDescription = stringResource(R.string.news_article_favorited),
                    modifier = Modifier.padding(top = Spacing.xxs).size(IconSize.s),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
        ) {
            if (translationShort == null) {
                Text(
                    text = hotNewsFeedMetaLine(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = hotNewsSourceRankLabel(item),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
                val metrics = hotNewsMetrics(item)
                if (metrics.isNotBlank()) {
                    Text(
                        text = "· " + metrics,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "· " + translationShort,
                    modifier = Modifier.semantics { contentDescription = translationDetail.orEmpty() },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/** A single failure names its platform; management opens the same hot-list group for any failure. */
internal fun hotNewsFailureTarget(failedBoards: List<HotNewsBoard>): HotNewsPlatform? =
    failedBoards.singleOrNull()?.platform

/** Only a failure that really kept stories may claim the previous list was preserved. */
internal fun hotNewsFailureKeptCache(failedBoards: List<HotNewsBoard>): Boolean =
    failedBoards.any { it.items.isNotEmpty() }

@Composable
internal fun hotNewsFailureSummaryText(failedBoards: List<HotNewsBoard>): String {
    val only = failedBoards.singleOrNull()
    val onlyError = only?.error
    if (only != null && onlyError != null) {
        return only.platform.displayName + " · " + hotNewsErrorReason(only, onlyError)
    }
    return stringResource(
        if (hotNewsFailureKeptCache(failedBoards)) {
            R.string.news_hotnews_failed_platforms_cached
        } else {
            R.string.news_hotnews_failed_platforms
        },
        failedBoards.size,
    )
}

/** One short line above readable stories for source failures. */
@Composable
internal fun HotNewsFailureNotice(
    failedBoards: List<HotNewsBoard>,
    onManage: (HotNewsPlatform?) -> Unit,
) {
    if (failedBoards.isEmpty()) return
    val target = hotNewsFailureTarget(failedBoards)
    val actionLabel = if (target != null) {
        stringResource(R.string.news_hotnews_platform_settings)
    } else {
        stringResource(R.string.news_hotnews_manage)
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        Text(
            text = hotNewsFailureSummaryText(failedBoards),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = Height.touchTarget, minHeight = Height.touchTarget)
                .clip(RoundedCornerShape(Radius.xs))
                .clickable(role = Role.Button, onClick = { onManage(target) })
                .semantics { contentDescription = actionLabel },
            contentAlignment = Alignment.CenterEnd,
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun hotNewsErrorReason(board: HotNewsBoard, error: HotNewsError): String =
    hotNewsRetryReasonResource(board, error)?.let { stringResource(it) }
        ?: koinInject<I18nService>().t("news_sources.feed_required")

// No retry reason: this board needs an RSS feed rather than another fetch.
private fun hotNewsRetryReasonResource(board: HotNewsBoard, error: HotNewsError): Int? = when (error) {
    HotNewsError.FETCH_FAILED -> if (board.items.isEmpty()) R.string.news_hotnews_fetch_failed_empty else R.string.news_hotnews_fetch_failed
    HotNewsError.AI_NOT_CONFIGURED -> R.string.news_hotnews_ai_missing
    HotNewsError.TRANSLATION_FAILED -> R.string.news_hotnews_translation_failed
    HotNewsError.TRANSLATION_NETWORK_FAILED -> R.string.news_hotnews_translation_network_failed
    HotNewsError.FEED_NOT_CONFIGURED, HotNewsError.X_AUTH_REQUIRED, HotNewsError.X_ACCESS_DENIED,
    HotNewsError.X_QUOTA_EXCEEDED, HotNewsError.X_RATE_LIMITED -> null
}

@Composable
private fun hotNewsSourceRankLabel(item: HotNewsItem): String = when {
    item.platform == HotNewsPlatform.XIAOHONGSHU || item.fromFeed ->
        "${item.platform.displayName} · ${stringResource(R.string.news_hotnews_feed_order)}"
    item.platform == HotNewsPlatform.X ->
        "${item.platform.displayName} · ${stringResource(R.string.news_hotnews_x_sample)}"
    item.rank > 0 -> "${item.platform.displayName} #${item.rank}"
    else -> item.platform.displayName
}

@Composable
internal fun hotNewsFeedMetaLine(item: HotNewsItem): String {
    val sourceRank = hotNewsSourceRankLabel(item)
    val metrics = hotNewsMetrics(item)
    return listOf(sourceRank, metrics).filter(String::isNotBlank).joinToString(" · ")
}

@Composable
internal fun hotNewsMetrics(item: HotNewsItem): String {
    val heat = item.heat?.let {
        when (item.platform) {
            HotNewsPlatform.GITHUB -> stringResource(R.string.news_hotnews_growth, it)
            HotNewsPlatform.HACKER_NEWS -> stringResource(R.string.news_hotnews_points, it)
            HotNewsPlatform.X -> stringResource(R.string.news_hotnews_interactions, it)
            else -> it
        }
    }.orEmpty()
    val comments = item.comments?.let { stringResource(R.string.news_hotnews_comments, it) }.orEmpty()
    return listOf(heat, comments).filter(String::isNotBlank).joinToString(" · ")
}
