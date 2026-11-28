package com.dailysatori.ui.feature.unifiednews

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import com.dailysatori.ui.feature.settings.hotnews.HotNewsSettingsScreen
import com.dailysatori.ui.theme.Height
import com.dailysatori.ui.theme.IconSize
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import org.koin.compose.koinInject

private const val DEFAULT_PLATFORM_FEED_LIMIT = 3

internal data class HotNewsFeedEntry(
    val item: HotNewsItem,
    val refreshing: Boolean,
    val inlineErrorBoard: HotNewsBoard? = null,
)

internal data class HotNewsFeedModel(
    val items: List<HotNewsFeedEntry>,
    val singlePlatformErrorBoard: HotNewsBoard?,
    val emptyErrorBoards: List<HotNewsBoard>,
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
    val emptyErrorBoards = mutableListOf<HotNewsBoard>()
    var singlePlatformErrorBoard: HotNewsBoard? = null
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
        if (singlePlatformScope && board.error != null) {
            singlePlatformErrorBoard = board
        }
        if (matched.isNotEmpty()) {
            matched.forEachIndexed { index, item ->
                val attachInlineError = !singlePlatformScope && index == 0 && board.error != null
                items += HotNewsFeedEntry(
                    item = item,
                    refreshing = board.refreshing,
                    inlineErrorBoard = board.takeIf { attachInlineError },
                )
            }
        } else if (!singlePlatformScope && board.error != null) {
            emptyErrorBoards += board
        }
    }
    return HotNewsFeedModel(
        items = items,
        singlePlatformErrorBoard = singlePlatformErrorBoard,
        emptyErrorBoards = emptyErrorBoards,
        hasAnyItemsInScope = activeBoards.any { it.items.isNotEmpty() },
        isRefreshing = activeBoards.any { it.refreshing },
    )
}

@Composable
internal fun HotNewsContent(state: UnifiedNewsState, viewModel: UnifiedNewsViewModel, isActive: Boolean) {
    val favoriteUrls = remember(state.favoriteArticleIdentities) {
        state.favoriteArticleIdentities.values.filterNotNull().toSet()
    }
    var showSourceSettings by remember { mutableStateOf(false) }
    if (showSourceSettings) {
        BackHandler(enabled = isActive) { showSourceSettings = false }
        HotNewsSettingsScreen(onBack = { showSourceSettings = false })
        return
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
        onRetry = viewModel::retryHotNews,
        onConfigure = { showSourceSettings = true },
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
    onRetry: (HotNewsBoard) -> Unit,
    onConfigure: () -> Unit,
) {
    val i18n: I18nService = koinInject()
    val listState = rememberLazyListState()
    val feed = remember(boards, selectedPlatform, query) {
        hotNewsFeedEntries(boards, selectedPlatform, query)
    }
    BackHandler(enabled = isActive && selectedPlatform != null) { onClearPlatform() }
    LaunchedEffect(selectedPlatform) { listState.scrollToItem(0) }
    LaunchedEffect(scrollToTopRequestKey) {
        if (scrollToTopRequestKey > 0) listState.animateScrollToItem(0)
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
                        onClick = onConfigure,
                        modifier = Modifier.heightIn(min = Height.touchTarget),
                        contentPadding = PaddingValues(horizontal = Spacing.xs),
                    ) { Text(stringResource(R.string.news_hotnews_configure_source)) }
                }
            }
        }
        feed.singlePlatformErrorBoard?.let { board ->
            item(key = "error-single-${board.platform.key}") {
                HotNewsBoardStatusRow(
                    board = board,
                    showPlatformPrefix = false,
                    onRetry = { onRetry(board) },
                    onConfigure = onConfigure,
                )
            }
        }
        items(feed.items, key = { it.item.identity }) { entry ->
            HotNewsFeedRow(
                item = entry.item,
                refreshing = entry.refreshing,
                isFavorite = entry.item.url in favoriteUrls,
                inlineErrorBoard = entry.inlineErrorBoard,
                onOpen = onOpen,
                onRetry = onRetry,
                onConfigure = onConfigure,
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
        if (feed.emptyErrorBoards.isNotEmpty()) {
            items(feed.emptyErrorBoards, key = { "error-empty-${it.platform.key}" }) { board ->
                HotNewsBoardStatusRow(
                    board = board,
                    showPlatformPrefix = true,
                    onRetry = { onRetry(board) },
                    onConfigure = onConfigure,
                )
            }
        }
        if (boards.isNotEmpty() && feed.items.isEmpty() && feed.singlePlatformErrorBoard == null && feed.emptyErrorBoards.isEmpty() && query.isBlank()) {
            item(key = "hotnews-empty") {
                Text(
                    stringResource(if (feed.isRefreshing) R.string.news_hotnews_loading else R.string.news_hotnews_empty),
                    modifier = Modifier.padding(vertical = Spacing.m),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun HotNewsFeedRow(
    item: HotNewsItem,
    refreshing: Boolean,
    isFavorite: Boolean,
    inlineErrorBoard: HotNewsBoard? = null,
    onOpen: (HotNewsItem) -> Unit,
    onRetry: (HotNewsBoard) -> Unit = {},
    onConfigure: () -> Unit = {},
) {
    val sourceRank = hotNewsSourceRankLabel(item)
    val metrics = hotNewsMetrics(item)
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
    val hasInlineAction = inlineErrorBoard?.error != null
    val rowVerticalPadding = Spacing.s + Spacing.xs + Spacing.xxs

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.inset))
            .clickable { onOpen(item) }
            .padding(top = rowVerticalPadding, bottom = if (hasInlineAction) Spacing.xs - Spacing.xs else rowVerticalPadding),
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
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(top = Spacing.xs, bottom = if (hasInlineAction) rowVerticalPadding else Spacing.xs - Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                if (!hasInlineAction && translationShort == null) {
                    Text(
                        text = hotNewsFeedMetaLine(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = sourceRank,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        softWrap = false,
                    )
                    if (metrics.isNotBlank()) {
                        Text(
                            text = "· $metrics",
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (translationShort != null && translationDetail != null) {
                        Text(
                            text = "· $translationShort",
                            modifier = Modifier.semantics { contentDescription = translationDetail },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            if (inlineErrorBoard != null && inlineErrorBoard.error != null) {
                HotNewsInlineBoardAction(
                    board = inlineErrorBoard,
                    onRetry = { onRetry(inlineErrorBoard) },
                    onConfigure = onConfigure,
                )
            }
        }
    }
}

@Composable
private fun HotNewsInlineBoardAction(
    board: HotNewsBoard,
    onRetry: () -> Unit,
    onConfigure: () -> Unit,
) {
    val error = board.error ?: return
    val reason = hotNewsErrorReason(board, error)
    val configure = isConfigureHotNewsError(board, error)
    val actionLabel = when {
        configure -> stringResource(R.string.news_hotnews_configure_short)
        isTranslationHotNewsError(error) -> stringResource(R.string.news_hotnews_retry_translation)
        else -> stringResource(R.string.news_hotnews_retry)
    }
    val accessibilityLabel = "${board.platform.displayName} $actionLabel：$reason"
    Box(
        modifier = Modifier
            .defaultMinSize(minWidth = Height.touchTarget, minHeight = Height.touchTarget)
            .clip(RoundedCornerShape(Radius.xs))
            .clickable(
                enabled = !board.refreshing,
                role = Role.Button,
                onClickLabel = accessibilityLabel,
                onClick = if (configure) onConfigure else onRetry,
            )
            .semantics { contentDescription = accessibilityLabel }
            .padding(start = Spacing.xs, top = Spacing.xs),
        contentAlignment = Alignment.TopEnd,
    ) {
        Text(
            text = actionLabel,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = if (board.refreshing) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HotNewsBoardStatusRow(
    board: HotNewsBoard,
    showPlatformPrefix: Boolean,
    onRetry: () -> Unit,
    onConfigure: () -> Unit,
) {
    val error = board.error ?: return
    val detail = hotNewsErrorReason(board, error)
    val configure = isConfigureHotNewsError(board, error)
    val actionLabel = stringResource(if (configure) R.string.news_hotnews_configure_source else R.string.news_hotnews_retry)
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = if (showPlatformPrefix) "${board.platform.displayName} · $detail" else detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(
            modifier = Modifier
                .heightIn(min = Height.touchTarget)
                .clip(RoundedCornerShape(Radius.xs))
                .clickable(
                    enabled = !board.refreshing,
                    role = Role.Button,
                    onClickLabel = "${board.platform.displayName} $actionLabel",
                    onClick = if (configure) onConfigure else onRetry,
                )
                .padding(end = Spacing.xs),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = if (board.refreshing) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
            )
        }
    }
}

private fun isConfigureHotNewsError(board: HotNewsBoard, error: HotNewsError): Boolean =
    error == HotNewsError.FEED_NOT_CONFIGURED ||
        error == HotNewsError.X_AUTH_REQUIRED ||
        (error == HotNewsError.FETCH_FAILED && board.platform == HotNewsPlatform.XIAOHONGSHU)

private fun isTranslationHotNewsError(error: HotNewsError): Boolean =
    error == HotNewsError.AI_NOT_CONFIGURED ||
        error == HotNewsError.TRANSLATION_FAILED ||
        error == HotNewsError.TRANSLATION_NETWORK_FAILED

@Composable
private fun hotNewsErrorReason(board: HotNewsBoard, error: HotNewsError): String {
    val i18n: I18nService = koinInject()
    val feedOnly = board.platform == HotNewsPlatform.XIAOHONGSHU
    return when (error) {
        HotNewsError.FETCH_FAILED -> stringResource(
            when {
                feedOnly -> R.string.news_hotnews_feed_failed
                board.items.isEmpty() -> R.string.news_hotnews_fetch_failed_empty
                else -> R.string.news_hotnews_fetch_failed
            },
        )
        HotNewsError.AI_NOT_CONFIGURED -> stringResource(R.string.news_hotnews_ai_missing)
        HotNewsError.TRANSLATION_FAILED -> stringResource(R.string.news_hotnews_translation_failed)
        HotNewsError.TRANSLATION_NETWORK_FAILED -> stringResource(R.string.news_hotnews_translation_network_failed)
        HotNewsError.FEED_NOT_CONFIGURED -> i18n.t("news_sources.feed_required")
        HotNewsError.X_AUTH_REQUIRED -> i18n.t("news_sources.x_auth_required")
        HotNewsError.X_ACCESS_DENIED -> i18n.t("news_sources.x_access_denied")
        HotNewsError.X_QUOTA_EXCEEDED -> i18n.t("news_sources.x_quota_exceeded")
        HotNewsError.X_RATE_LIMITED -> i18n.t("news_sources.x_rate_limited")
    }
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
