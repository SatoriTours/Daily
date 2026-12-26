package com.dailysatori.ui.feature.myspace

import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.ui.component.appbar.PageAction

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import com.dailysatori.data.repository.IdeaTopicRepository
import com.dailysatori.service.lifearchive.LifeArchiveRepository
import com.dailysatori.ui.feature.reminder.ReminderCompletionSnackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Add
import com.dailysatori.ui.feature.profile.localDayTicker
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.input.pointer.pointerInput
import com.dailysatori.ui.feature.article.openArticleUrl
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.bookkeeping.*
import com.dailysatori.data.repository.BookkeepingRepository
import com.dailysatori.data.repository.PhoneMessageRepository
import com.dailysatori.R
import com.dailysatori.service.diary.DiaryThoughtState
import com.dailysatori.service.diary.DiaryThought
import com.dailysatori.service.reminder.ReminderSummary
import com.dailysatori.service.opportunity.NewsOpportunity
import com.dailysatori.ui.feature.diary.DiaryThoughtViewModel
import com.dailysatori.ui.feature.profile.ProfileUiState
import com.dailysatori.ui.feature.profile.ProfileViewModel
import com.dailysatori.ui.feature.reminder.ReminderListItemUi
import com.dailysatori.ui.feature.reminder.ReminderRepeatLabel
import com.dailysatori.ui.feature.reminder.ReminderViewModel
import com.dailysatori.ui.feature.reminder.repeatLabel
import com.dailysatori.ui.feature.reminder.ReminderDueState
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.feature.settings.taskcenter.TaskCountBreakdown
import com.dailysatori.ui.feature.settings.taskcenter.TaskCountCategory
import org.koin.compose.koinInject
import com.dailysatori.ui.theme.*
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import java.util.Locale
import kotlin.random.Random
import org.koin.androidx.compose.koinViewModel

@Composable
fun MySpaceScreen(
    previewSeed: Int,
    listState: LazyListState,
    onThoughts: () -> Unit,
    onThought: (DiaryThought) -> Unit,
    onReminders: () -> Unit,
    onReminder: (String) -> Unit,
    onAddReminder: () -> Unit,
    onChat: () -> Unit,
    onSettings: () -> Unit,
    onFavorites: () -> Unit,
    onTasks: () -> Unit,
    onLifeArchive: () -> Unit = {},
    onIdeaTopics: () -> Unit = {},
    onLedger: () -> Unit = {},
    onPendingLedger: () -> Unit = onLedger,
    onTaskFailures: () -> Unit = onTasks,
) {
    val thoughts: DiaryThoughtViewModel = koinViewModel()
    val reminders: ReminderViewModel = koinViewModel()
    val profile: ProfileViewModel = koinViewModel()
    val profileState by profile.state.collectAsStateWithLifecycle()
    val thoughtState by thoughts.state.collectAsStateWithLifecycle()
    val allReminders by reminders.displayReminders.collectAsStateWithLifecycle()
    val today by remember { localDayTicker() }.collectAsState(initial = Clock.System.todayIn(TimeZone.currentSystemDefault()))
    val phoneMessages: PhoneMessageRepository = koinInject()
    val intake by produceState(initialValue = emptyList<com.dailysatori.service.phone.PhoneMessage>(), key1 = Unit) {
        phoneMessages.observe().collect { value = it }
    }
    val reminderSources = remember(intake) { com.dailysatori.ui.feature.reminder.ReminderSources.labels(intake) }
    val upcoming = remember(allReminders, today) { myUpcomingReminders(allReminders, today) }
    val todayPendingCount = remember(allReminders, today) { ReminderSummary.todayPendingCount(allReminders, today) }
    // The home screen owns the saved seed and scroll state across detail navigation.
    val previews = remember(thoughtState.archive.thoughts, previewSeed) {
        myThoughtPreviews(thoughtState.archive.thoughts, Random(previewSeed))
    }
    val locale = LocalConfiguration.current.locales[0]
    val isScrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }
    com.dailysatori.ui.component.scaffold.AppScaffold(
        title = mySpaceDateTitle(today, locale),
        titleMeta = mySpaceWeekdayMeta(today, locale),
        isMainPage = true,
        showHeaderDivider = isScrolled,
        pageActions = listOf(PageAction(stringResource(R.string.personal_settings_title), Icons.Outlined.Settings, onClick = onSettings)),
    ) { contentModifier ->
        val reminderUi by reminders.state.collectAsStateWithLifecycle()
        val loaded by reminders.remindersLoaded.collectAsStateWithLifecycle()
        Box(contentModifier.fillMaxSize().performanceContent()) {
            LazyColumn(
                Modifier.fillMaxSize(), state = listState,
                contentPadding = PaddingValues(start = Spacing.m, end = Spacing.m, top = Spacing.xs,
                    bottom = Height.navBar + Spacing.xxl),
                verticalArrangement = Arrangement.spacedBy(Spacing.s + Spacing.xs),
            ) {
                item(key = "quick-actions") {
                    MyQuickActions(profileState, onAddReminder, onChat, onFavorites, onTasks, onTaskFailures)
                }
                item(key = "reminders") {
                    MySectionCard {
                        MySectionHeading(stringResource(R.string.my_space_reminders), onReminders, todayPendingCount)
                        if (!loaded) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else if (upcoming.isEmpty()) {
                            Text(stringResource(R.string.my_space_reminder_empty), style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else upcoming.forEachIndexed { index, item ->
                            if (index > 0) MyDivider()
                            MyReminderRow(item, today, reminderSources[item.id], item.id in reminderUi.completingIds,
                                { reminders.complete(item.id, item.version) }, { onReminder(item.id) })
                        }
                    }
                }
                item(key = "ledger") { MyLedger(today, onLedger, onPendingLedger) }
                item(key = "thoughts") {
                    MySectionCard(landscape = true) {
                        MySectionHeading(stringResource(R.string.my_space_thoughts), onThoughts)
                        MyThoughtSummary(thoughtState, previews, onThoughts, onThought)
                    }
                }
                item(key = "library") { MyLibrary(onIdeaTopics, onLifeArchive) }
            }
            ReminderCompletionSnackbar(reminderUi, reminders, Modifier.align(Alignment.BottomCenter)
                .padding(bottom = Height.navBar + Spacing.xl))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MyLedger(today: LocalDate, onLedger: () -> Unit, onPending: () -> Unit) {
    val i18n = koinInject<I18nService>()
    val repository = koinInject<BookkeepingRepository>()
    val cached = remember(repository) { repository.cachedSnapshot() }
    val ledger by remember(repository) { repository.observe() }.collectAsStateWithLifecycle(initialValue = cached)
    val state = ledger
    MySectionCard {
        MySectionHeading(i18n.t("ledger.title"), onLedger)
        if (state == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (state.entries.isEmpty()) Text(i18n.t("myspace.ledger_empty"), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else {
            val expense = remember(state, today) {
                val range = LedgerEngine().range(LedgerPeriod.MONTH, today, TimeZone.currentSystemDefault())
                LedgerEngine().totals(state, range.first, range.second).firstOrNull { it.currency == "CNY" }?.expense ?: 0L
            }
            val pending = state.entries.count { it.status == LedgerStatus.PENDING }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.s),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Row(Modifier.weight(1f).heightIn(min = Height.touchTarget).clickable(role = Role.Button, onClick = onLedger),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text(i18n.t("settings_home.expense"), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(LedgerMoney.format(expense, "CNY"), style = MaterialTheme.typography.titleLarge.editorial())
                }
                if (pending > 0) TextButton(onClick = onPending) {
                    Text(i18n.t("settings_home.pending", pending), color = MaterialTheme.colorScheme.secondary)
                }
            }
        }
    }
}

@Composable
private fun MyLibrary(onIdeas: () -> Unit, onArchive: () -> Unit) {
    val i18n = koinInject<I18nService>()
    val ideas = koinInject<IdeaTopicRepository>()
    val archive = koinInject<LifeArchiveRepository>()
    val count by remember(ideas) { ideas.observeSummaries().map { it.size } }.collectAsStateWithLifecycle(initialValue = null)
    val records by produceState<Int?>(null, archive) {
        value = try { archive.records().size } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
    }
    MySectionCard {
        LibraryRow(Icons.Outlined.Lightbulb, i18n.t("idea_topic.title"),
            count?.let { i18n.t("settings_home.idea_count", it) }, MaterialTheme.colorScheme.secondary, onIdeas)
        MyDivider()
        LibraryRow(Icons.Outlined.Folder, stringResource(R.string.life_archive_title),
            records?.let { i18n.t("settings_home.life_count", it) }, MaterialTheme.colorScheme.primary, onArchive)
    }
}

@Composable
private fun LibraryRow(icon: ImageVector, title: String, count: String?, tint: Color, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Height.listItem).clickable(role = Role.Button, onClick = open),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Icon(icon, null, tint = tint)
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        count?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MyDivider() = HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)

private fun mySpaceDateTitle(today: LocalDate, locale: Locale): String =
    if (locale.language == "zh") "${today.monthNumber}月${today.dayOfMonth}日"
    else "${today.monthNumber}/${today.dayOfMonth}"

private fun mySpaceWeekdayMeta(today: LocalDate, locale: Locale): String = if (locale.language == "zh") {
    when (today.dayOfWeek) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }
} else {
    today.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MyQuickActions(
    state: ProfileUiState,
    onAddReminder: () -> Unit,
    onChat: () -> Unit,
    onFavorites: () -> Unit,
    onTasks: () -> Unit,
    onTaskFailures: () -> Unit = onTasks,
) {
    val i18n: I18nService = koinInject()
    val taskCounts = TaskCountBreakdown(
        pending = state.pendingTaskCount,
        running = state.runningTaskCount,
        queued = state.queuedTaskCount,
        paused = state.pausedTaskCount,
    )
    val statuses = taskCounts.nonZeroCategories(includePending = true).map { category ->
        val text = i18n.t(
            when (category) {
                TaskCountCategory.Pending -> "attention.task_pending_compact"
                TaskCountCategory.Running -> "attention.task_active_compact"
                TaskCountCategory.Queued -> "attention.task_queued_compact"
                TaskCountCategory.Paused -> "attention.task_paused_compact"
            },
            taskCounts.count(category),
        )
        MyTaskQuickStatus(category, text)
    }
    val separator = if (i18n.getCurrentLanguage() == "en") ", " else "，"
    val taskStatus = statuses.joinToString(separator) { it.text }
        .ifEmpty { i18n.t("attention.task_none_compact") }
    val columns = if (LocalDensity.current.fontScale > 1.3f) 2 else 4
    Column(
        Modifier.fillMaxWidth().padding(vertical = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
    ) {
        FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = columns,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
            verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            MyQuickAction(Icons.Outlined.ChatBubbleOutline, stringResource(R.string.my_space_chat_shortcut), onChat, Modifier.weight(1f))
            MyQuickAction(Icons.Outlined.BookmarkBorder, stringResource(R.string.my_space_favorites_shortcut), onFavorites, Modifier.weight(1f))
            MyQuickAction(Icons.Default.Add, stringResource(R.string.my_space_add_reminder), onAddReminder, Modifier.weight(1f))
            MyQuickAction(Icons.Outlined.TaskAlt, stringResource(R.string.personal_settings_tasks), onTasks,
                Modifier.weight(1f).semantics { stateDescription = taskStatus },
                attentionCount = state.taskAttentionCount)
        }
        if (statuses.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.s, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                statuses.forEach { status ->
                    val open = if (status.category == TaskCountCategory.Pending) onTaskFailures else onTasks
                    Text(
                        status.text,
                        modifier = Modifier
                            .semantics { hideFromAccessibility() }
                            .pointerInput(status, open) { detectTapGestures(onTap = { open() }) },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (status.category == TaskCountCategory.Pending) {
                            MaterialTheme.colorScheme.secondary
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        softWrap = false,
                    )
                }
            }
        }
    }
}

private data class MyTaskQuickStatus(val category: TaskCountCategory, val text: String)

@Composable
private fun MyQuickAction(
    icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier,
    attentionCount: Int = 0,
) {
    Column(modifier.clip(RoundedCornerShape(Radius.m)).clickable(role = Role.Button, onClick = onClick).padding(vertical = Spacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        BadgedBox(badge = {
            if (attentionCount > 0) Badge(containerColor = MaterialTheme.colorScheme.secondary)
        }) {
            Surface(shape = RoundedCornerShape(Radius.circular), color = MaterialTheme.colorScheme.primaryContainer) {
                Box(Modifier.size(Height.touchTarget), contentAlignment = Alignment.Center) {
                    Icon(icon, null, Modifier.size(IconSize.l), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
    }
}

@Composable
private fun MySectionCard(landscape: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface, border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline)) {
        Box {
            if (landscape) ThoughtLandscape(Modifier.align(Alignment.BottomEnd))
            Column(Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s), content = content)
        }
    }
}

@Composable
private fun ThoughtLandscape(modifier: Modifier) {
    val blue = MaterialTheme.colorScheme.primary
    val rust = MaterialTheme.colorScheme.secondary
    Canvas(modifier.fillMaxWidth(0.58f).height(Height.navBar)) {
        val w = size.width
        val h = size.height
        drawCircle(rust.copy(alpha = .28f), h * .18f, Offset(w * .79f, h * .38f))
        fun ridge(offset: Float, alpha: Float) {
            val path = Path().apply {
                moveTo(0f, h)
                lineTo(w * .4f, h * (.68f + offset))
                lineTo(w * .56f, h * (.72f + offset))
                lineTo(w * .7f, h * (.51f + offset))
                lineTo(w * .81f, h * (.59f + offset))
                lineTo(w, h * (.17f + offset))
                lineTo(w, h)
                close()
            }
            drawPath(path, blue.copy(alpha = alpha))
        }
        ridge(0f, .07f)
        ridge(.19f, .09f)
    }
}

@Composable
private fun MySectionHeading(title: String, onAll: () -> Unit, pendingCount: Int = 0) {
    Row(Modifier.fillMaxWidth().heightIn(min = Height.touchTarget).clickable(role = Role.Button, onClick = onAll),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Text(title, style = MaterialTheme.typography.headlineSmall.editorial())
        if (pendingCount > 0) {
            val description = stringResource(R.string.my_space_today_pending_count, pendingCount)
            Text(pendingCount.toString(), Modifier.semantics { contentDescription = description },
                color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.weight(1f))
        Icon(Icons.Default.ChevronRight, stringResource(R.string.my_space_view_all), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MyThoughtSummary(state: DiaryThoughtState, previews: List<DiaryThought>, onAll: () -> Unit, onThought: (DiaryThought) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        if (previews.isEmpty()) {
            MyEmptyBlock(stringResource(R.string.my_space_thought_empty), stringResource(R.string.my_space_thought_empty_hint), stringResource(R.string.my_space_organize), onAll)
        } else {
            val preview = previews.first()
            Text(preview.statement, Modifier.fillMaxWidth().clickable { onThought(preview) }.padding(vertical = Spacing.xs),
                style = MaterialTheme.typography.bodyLarge.editorial())
            Text(stringResource(R.string.my_space_thought_meta, state.archive.diaryCount), modifier = Modifier.padding(bottom = Spacing.s), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.isUpdating || state.error != null || state.isPaused) Text(state.error ?: state.progress, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun MyEmptyBlock(title: String, hint: String, action: String, onClick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (hint.isNotBlank()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (action.isNotBlank()) TextButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun MyReminderRow(item: ReminderListItemUi, today: LocalDate, sourceKey: String?, completing: Boolean,
    complete: () -> Unit, onClick: () -> Unit) {
    val i18n = koinInject<I18nService>()
    Row(Modifier.fillMaxWidth().heightIn(min = Height.listItem), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = complete, enabled = item.canComplete && !completing) {
            if (completing) CircularProgressIndicator(Modifier.size(IconSize.m), strokeWidth = BorderWidth.l)
            else Icon(Icons.Outlined.RadioButtonUnchecked, i18n.t("reminder_ui.complete_access", item.content))
        }
        Row(Modifier.weight(1f).heightIn(min = Height.listItem).clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = Spacing.s), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            MyReminderBody(item, today, sourceKey, Modifier.weight(1f))
        }
    }
}

@Composable
private fun MyReminderBody(item: ReminderListItemUi, today: LocalDate, sourceKey: String?, modifier: Modifier = Modifier) {
    val i18n: I18nService = koinInject()
    val day = when (item.daysUntil) {
        0 -> stringResource(R.string.reminder_list_today)
        1 -> stringResource(R.string.reminder_list_tomorrow)
        else -> stringResource(R.string.reminder_date_month_day, item.occurrenceDate.monthNumber, item.occurrenceDate.dayOfMonth)
    }
    val date = if (item.occurrenceDate.year == today.year) day else
        "${stringResource(R.string.reminder_year_value, item.occurrenceDate.year)} $day"
    val timing = when {
        item.deadlineAt != null -> i18n.t("sms.deadline") + " " +
            com.dailysatori.ui.feature.settings.sms.formatSmsTime(item.deadlineAt)
        else -> listOfNotNull(date.takeIf { item.daysUntil != 0 }, item.displayTime).joinToString(" ")
    }
    val repeat = if (!item.isSingleDate) reminderRepeatText(item.repeatLabel()) else null
    val source = sourceKey?.let { i18n.t(it) }
    val overdue = item.dueState == ReminderDueState.OVERDUE
    val metadata = listOfNotNull(timing.takeIf { it.isNotBlank() }, repeat, source,
        stringResource(R.string.reminder_overdue).takeIf { overdue }).joinToString(" · ")
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(item.content, style = MaterialTheme.typography.bodyMedium,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (metadata.isNotBlank()) Text(metadata, style = MaterialTheme.typography.bodySmall,
            color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun reminderRepeatText(label: ReminderRepeatLabel): String = stringResource(when (label) {
    ReminderRepeatLabel.ONCE -> R.string.reminder_list_repeat_once
    ReminderRepeatLabel.DAILY -> R.string.reminder_rule_daily
    ReminderRepeatLabel.WEEKDAYS -> R.string.reminder_rule_weekdays
    ReminderRepeatLabel.WEEKLY -> R.string.reminder_list_repeat_weekly
    ReminderRepeatLabel.MONTHLY -> R.string.reminder_list_repeat_monthly
    ReminderRepeatLabel.YEARLY -> R.string.reminder_list_repeat_yearly
})

@Composable
internal fun OpportunitySummary(item: NewsOpportunity, onArticle: (Long) -> Unit, onClick: () -> Unit) {
    val context = LocalContext.current
    val localArticleId = item.article.localArticleId
    val hasSource = localArticleId != null || item.article.url?.startsWith("https://") == true || item.article.url?.startsWith("http://") == true
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(item.fact, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
        Text(item.relevance, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(item.article.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${item.category} · ${item.article.source}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
            TextButton(onClick = onClick) { Text(stringResource(R.string.my_space_view_opportunity)) }
            if (hasSource) TextButton(onClick = { localArticleId?.let(onArticle) ?: openArticleUrl(context, item.article.url) }) {
                Text(stringResource(R.string.my_space_original))
            }
        }
    }
}
