package com.dailysatori.ui.feature.home

import com.dailysatori.core.diagnostics.MeasuredUi
import com.dailysatori.core.diagnostics.rememberUiVisit
import com.dailysatori.service.diagnostics.PerformanceScreen
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import com.dailysatori.service.diary.DiaryThought
import kotlin.random.Random
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import android.app.Activity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.dailysatori.R
import com.dailysatori.service.reminder.ReminderSummary
import com.dailysatori.ui.feature.myspace.MySpaceScreen
import com.dailysatori.ui.feature.book.BooksScreen
import com.dailysatori.ui.feature.diary.DiaryScreen
import com.dailysatori.core.recording.DiaryRecordingOpenRequest
import com.dailysatori.core.reminder.ReminderOpenRequest
import com.dailysatori.core.reminder.ReminderAiBatchOpenRequest
import com.dailysatori.core.sms.SmsOpenRequest
import com.dailysatori.ui.feature.unifiednews.UnifiedNewsViewModel
import com.dailysatori.ui.feature.settings.SettingsViewModel
import com.dailysatori.ui.feature.settings.SettingsScreen
import com.dailysatori.ui.feature.reminder.ReminderViewModel
import com.dailysatori.ui.feature.unifiednews.UnifiedNewsScreen
import com.dailysatori.ui.theme.*
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeDefaults
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import org.koin.androidx.compose.koinViewModel
import kotlinx.datetime.todayIn
import com.dailysatori.ui.feature.profile.localDayTicker

data class TabItem(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
)

const val TODAY_TAB_INDEX = 0
const val DIARY_TAB_INDEX = 1
const val READING_TAB_INDEX = 2
const val MY_TAB_INDEX = 3

internal val homeTabStateSaver = Saver<Int, Int>(save = { it },
    restore = { it.coerceIn(TODAY_TAB_INDEX, MY_TAB_INDEX) })

val tabs = listOf(
    TabItem("今日", Icons.Filled.Language, Icons.Outlined.Language),
    TabItem("日记", Icons.Filled.Book, Icons.Outlined.Book),
    TabItem("读书", Icons.Filled.AutoStories, Icons.Outlined.AutoStories),
    TabItem("我的", Icons.Filled.Person, Icons.Outlined.Person),
)

private val HomeBottomBarHeight = Height.touchTarget
private val HomeBottomBarIconSize = IconSize.l
private val HomeBottomBarHazeBlurRadius = 6.dp
private const val HomeBottomBarGlassAlpha = 0.04f
private const val HomeBottomBarHazeTintAlpha = 0.04f
private const val HomeBottomBarShadowAlpha = 0.18f
private const val HomeBottomBarGlassTopHighlightAlpha = 0.34f
private const val HomeBottomBarGlassBottomHighlightAlpha = 0.20f

internal fun isHeadlineTarget(tab: Int, book: Long?, diary: Long?, front: Boolean, redirect: Boolean): Boolean =
    tab == TODAY_TAB_INDEX && book == null && diary == null && front && !redirect

fun homeBottomBarVisibleForTab(index: Int): Boolean = index in tabs.indices

internal fun showReadingCoverNavigation(index: Int, hasCover: Boolean): Boolean =
    index == READING_TAB_INDEX && hasCover

fun shouldShowHomeBottomBar(tabIndex: Int, isDetailHidingBottomBar: Boolean): Boolean {
    if (!homeBottomBarVisibleForTab(tabIndex)) return false
    return if (tabIndex == TODAY_TAB_INDEX) !isDetailHidingBottomBar else true
}

internal fun homeReminderBadgeCount(index: Int, count: Int): Int = if (index == MY_TAB_INDEX) count.coerceAtLeast(0) else 0

@Composable
fun HomeScreen(
    selectedBookId: Long? = null,
    selectedViewpointId: Long? = null,
    bookAnalysisMessage: String? = null,
    onSelectedBookConsumed: () -> Unit = {},
    onBookAnalysisMessageConsumed: () -> Unit = {},
    onArticleClick: (Long) -> Unit = {},
    onProfileClick: () -> Unit = {},
    onConfigureAi: () -> Unit = {},
    onFavorites: () -> Unit = {},
    onTasks: () -> Unit = {},
    onThoughts: () -> Unit = {},
    onThought: (DiaryThought) -> Unit = {},
    onReminders: () -> Unit = {},
    onLifeArchive: () -> Unit = {},
    onReminder: (String) -> Unit = {},
    onAddReminder: () -> Unit = {},
    onOpportunities: () -> Unit = {},
    onBriefing: (Long) -> Unit = {},
    onHeadlineTasks: (Long, Long) -> Unit = { _, _ -> },
    onOpportunity: (String) -> Unit = {},
    onChat: () -> Unit = {},
    onIdeaTopics: () -> Unit = {},
    onIdeaTopic: (String) -> Unit = {},
    onLedger: () -> Unit = {},
    onPendingLedger: () -> Unit = onLedger,
    onTaskFailures: () -> Unit = onTasks,
    onOpenHotNewsSettings: (String?) -> Unit = {},
    onOpenXFavoritesRss: ((Long?) -> Unit)? = null,
    initialHotNewsPlatform: String? = null,
    isFrontDestination: Boolean,
    settingsViewModel: SettingsViewModel,
) {
    var selectedIndex by rememberSaveable(stateSaver = homeTabStateSaver) { mutableStateOf(TODAY_TAB_INDEX) }
    LaunchedEffect(initialHotNewsPlatform) {
        if (initialHotNewsPlatform != null) selectedIndex = TODAY_TAB_INDEX
    }
    var isHotNewsDetailOpen by remember { mutableStateOf(false) }
    var myPreviewSeed by rememberSaveable { mutableIntStateOf(Random.nextInt()) }
    val myListState = rememberLazyListState()
    val reminderViewModel: ReminderViewModel = koinViewModel()
    val reminders by reminderViewModel.reminders.collectAsState()
    val today by remember { localDayTicker() }.collectAsState(initial = kotlinx.datetime.Clock.System.todayIn(kotlinx.datetime.TimeZone.currentSystemDefault()))
    val todayReminderCount = ReminderSummary.todayPendingCount(reminders, today)
    val hazeState = rememberHazeState()
    val requestedDiaryId by DiaryRecordingOpenRequest.diaryId.collectAsState()
    val redirect = ReminderOpenRequest.state.pending.value != null ||
        ReminderAiBatchOpenRequest.state.pending.value != null || SmsOpenRequest.pending.value
    if (isHeadlineTarget(selectedIndex, selectedBookId, requestedDiaryId, isFrontDestination, redirect)) {
        // Same Home back-stack owner as UnifiedNewsScreen. Commit before Scaffold subcomposes the
        // tab: its first layout can consume the real row without waiting for a post-frame effect.
        val headlines: UnifiedNewsViewModel = koinViewModel()
        DisposableEffect(headlines) {
            headlines.loadInitial()
            onDispose { /* The back-stack ViewModel owns and cancels this subscription. */ }
        }
    }

    LaunchedEffect(tabs.size) {
        if (selectedIndex !in tabs.indices) selectedIndex = 0
    }

    LaunchedEffect(requestedDiaryId) {
        if (requestedDiaryId != null) {
            selectedIndex = DIARY_TAB_INDEX
        }
    }

    LaunchedEffect(selectedBookId) {
        if (selectedBookId != null) selectedIndex = READING_TAB_INDEX
    }

    val tabScreen = when (selectedIndex) {
        DIARY_TAB_INDEX -> PerformanceScreen.DIARY
        READING_TAB_INDEX -> PerformanceScreen.READING
        MY_TAB_INDEX -> PerformanceScreen.MY
        else -> PerformanceScreen.TODAY
    }
    val tabVisit = rememberUiVisit(tabScreen)
    var hasReadingCover by remember { mutableStateOf(false) }
    val calendar = showReadingCoverNavigation(selectedIndex, hasReadingCover)
    if (calendar && isFrontDestination) ReadingSystemBars()
    val insets = if (calendar) WindowInsets(0, 0, 0, 0) else WindowInsets.navigationBars
    Scaffold(contentWindowInsets = insets) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            // Include the base background in the captured layer, even for tabs without their own Scaffold.
            Box(modifier = Modifier.fillMaxSize().hazeSource(state = hazeState).background(MaterialTheme.colorScheme.background)) {
                Crossfade(
                    targetState = selectedIndex,
                    modifier = Modifier.fillMaxSize(),
                ) { index ->
                    MeasuredUi(tabVisit.takeIf { index == selectedIndex }) {
                        when (index) {
                            TODAY_TAB_INDEX -> UnifiedNewsScreen(settingsViewModel = settingsViewModel, onArticleClick = onArticleClick,
                                onMyClick = onProfileClick, avatarBadgeCount = todayReminderCount,
                                onBriefing = onBriefing, onOpportunities = onOpportunities, onOpportunity = onOpportunity, onTopic = onIdeaTopic,
                                onHeadlineTasks = onHeadlineTasks,
                                onOpenHotNewsSettings = onOpenHotNewsSettings,
                                onOpenXFavoritesRss = onOpenXFavoritesRss,
                                onHotNewsDetailVisibleChange = { isHotNewsDetailOpen = it },
                                onRecoverArticleAi = { reason ->
                                    if (reason in setOf("configuration", "http_401", "http_403")) onConfigureAi() else onTasks()
                                },
                                initialHotNewsPlatform = initialHotNewsPlatform)
                            DIARY_TAB_INDEX -> DiaryScreen(onMyClick = onConfigureAi) { onIdeaTopic(it) }
                            READING_TAB_INDEX -> BooksScreen(
                                selectedBookId = selectedBookId,
                                selectedViewpointId = selectedViewpointId,
                                bookAnalysisMessage = bookAnalysisMessage,
                                onSelectedBookConsumed = onSelectedBookConsumed,
                                onCoverVisibility = { hasReadingCover = it },
                                onBookAnalysisMessageConsumed = onBookAnalysisMessageConsumed,
                            )
                            MY_TAB_INDEX -> MySpaceScreen(
                                previewSeed = myPreviewSeed,
                                listState = myListState,
                                onThoughts = onThoughts,
                                onThought = onThought,
                                onReminders = onReminders,
                                onLifeArchive = onLifeArchive,
                                onReminder = onReminder,
                                onAddReminder = onAddReminder,
                                onChat = onChat,
                                onSettings = onProfileClick,
                                onFavorites = onFavorites,
                                onTasks = onTasks,
                                onIdeaTopics = onIdeaTopics,
                                onLedger = onLedger,
                                onPendingLedger = onPendingLedger,
                                onTaskFailures = onTaskFailures,
                            )
                            else -> UnifiedNewsScreen(settingsViewModel = settingsViewModel, onArticleClick = onArticleClick, onMyClick = onProfileClick,
                                onBriefing = onBriefing, onOpportunities = onOpportunities, onOpportunity = onOpportunity, onTopic = onIdeaTopic,
                                onHeadlineTasks = onHeadlineTasks,
                                onOpenHotNewsSettings = onOpenHotNewsSettings,
                                onOpenXFavoritesRss = onOpenXFavoritesRss,
                                onHotNewsDetailVisibleChange = { isHotNewsDetailOpen = it },
                                onRecoverArticleAi = { reason ->
                                    if (reason in setOf("configuration", "http_401", "http_403")) onConfigureAi() else onTasks()
                                },
                                initialHotNewsPlatform = initialHotNewsPlatform)
                        }
                    }
                }
            }
            if (shouldShowHomeBottomBar(selectedIndex, isHotNewsDetailOpen)) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    HomeBottomBarSurface(
                        calendar = calendar,
                        selectedIndex = selectedIndex,
                        hazeState = hazeState,
                        onTabSelected = { index ->
                            if (index == MY_TAB_INDEX && selectedIndex != MY_TAB_INDEX) myPreviewSeed = Random.nextInt()
                            selectedIndex = index
                        },
                        todayReminderCount = todayReminderCount,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadingSystemBars() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as Activity).window
        val bars = WindowCompat.getInsetsController(window, view)
        val lightStatus = bars.isAppearanceLightStatusBars
        val lightNavigation = bars.isAppearanceLightNavigationBars
        bars.isAppearanceLightStatusBars = true
        bars.isAppearanceLightNavigationBars = false
        onDispose {
            bars.isAppearanceLightStatusBars = lightStatus
            bars.isAppearanceLightNavigationBars = lightNavigation
        }
    }
}

@Composable
private fun HomeBottomBarSurface(
    calendar: Boolean,
    selectedIndex: Int,
    hazeState: HazeState,
    onTabSelected: (Int) -> Unit,
    todayReminderCount: Int = 0,
) {
    Box(
        modifier = Modifier
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = Spacing.m, vertical = Spacing.xs),
    ) {
        if (calendar) {
            HomeTabNavigationBar(selectedIndex, onTabSelected, todayReminderCount, Modifier.fillMaxWidth(), calendar = true)
        } else HomeGlassSurface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface.copy(alpha = HomeBottomBarGlassAlpha),
            hazeState = hazeState,
        ) {
            HomeTabNavigationBar(
                selectedIndex = selectedIndex,
                onTabSelected = onTabSelected,
                todayReminderCount = todayReminderCount,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

internal fun homeBottomBarHazeStyle(surfaceColor: Color) = HazeDefaults.style(
    // This sits behind the blurred layer; transparency would expose the original, unblurred text.
    backgroundColor = surfaceColor.copy(alpha = 1f),
    tint = HazeDefaults.tint(surfaceColor.copy(alpha = HomeBottomBarHazeTintAlpha)),
    blurRadius = HomeBottomBarHazeBlurRadius,
    noiseFactor = 0f,
).copy(
    fallbackTint = HazeDefaults.tint(surfaceColor.copy(alpha = 1f)),
)

@Composable
private fun HomeGlassSurface(
    modifier: Modifier = Modifier,
    color: Color,
    hazeState: HazeState,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(Radius.xl)
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < colors.onSurface.luminance()
    val highlight = if (dark) colors.onSurface else colors.surface
    val shadowColor = if (dark) colors.scrim else colors.onSurface
    Box(
        modifier = modifier
            .dropShadow(shape, Shadow(radius = Spacing.xs, color = shadowColor.copy(alpha = HomeBottomBarShadowAlpha)))
            .clip(shape)
            .hazeEffect(
                state = hazeState,
                style = homeBottomBarHazeStyle(colors.surface),
            )
            .background(color),
    ) {
        Box(
            modifier = Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to highlight.copy(alpha = HomeBottomBarGlassTopHighlightAlpha),
                    0.085f to highlight.copy(alpha = 0f),
                    0.94f to highlight.copy(alpha = 0f),
                    1f to highlight.copy(alpha = HomeBottomBarGlassBottomHighlightAlpha),
                ),
            ),
        )
        content()
    }
}

@Composable
private fun HomeTabNavigationBar(
    selectedIndex: Int,
    onTabSelected: (Int) -> Unit,
    todayReminderCount: Int,
    modifier: Modifier = Modifier,
    calendar: Boolean = false,
) {
    Row(
        modifier = (if (calendar) modifier else modifier.height(HomeBottomBarHeight)).padding(horizontal = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { index, tab ->
            val badgeCount = homeReminderBadgeCount(index, todayReminderCount)
            val selected = selectedIndex == index
            val ink = if (selected) ReadingCalendarStyle.gold else ReadingCalendarStyle.ivory
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(if (calendar) Modifier else Modifier.fillMaxHeight())
                    .clip(RoundedCornerShape(Radius.card))
                    .selectable(selected = selected, role = Role.Tab, onClick = { onTabSelected(index) })
                    .padding(horizontal = Spacing.s, vertical = Spacing.xs)
                    .clip(RoundedCornerShape(Radius.card))
                    .background(if (selected && !calendar) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                BadgedBox(badge = {
                    if (badgeCount > 0) Badge(containerColor = MaterialTheme.colorScheme.error) {
                        Text(if (badgeCount > 99) "99+" else badgeCount.toString())
                    }
                }) {
                    Icon(
                        if (selected) tab.selectedIcon else tab.unselectedIcon,
                        contentDescription = when {
                            calendar && badgeCount == 0 -> null
                            badgeCount > 0 -> stringResource(R.string.diary_feed_reminder_badge, badgeCount)
                            index == MY_TAB_INDEX -> stringResource(R.string.my_space_title)
                            else -> tab.label
                        },
                        modifier = Modifier.size(HomeBottomBarIconSize),
                        tint = if (calendar) ink else if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (calendar) {
                    Text(tab.label, color = ink, style = MaterialTheme.typography.labelSmall)
                    Box(Modifier.size(Spacing.xs).background(if (selected) ink else Color.Transparent, CircleShape))
                }
            }
        }
    }
}
