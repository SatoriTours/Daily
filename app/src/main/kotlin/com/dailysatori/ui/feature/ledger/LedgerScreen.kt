package com.dailysatori.ui.feature.ledger

import com.dailysatori.core.diagnostics.performanceTab
import com.dailysatori.service.diagnostics.PerformanceScreen
import com.dailysatori.service.diagnostics.PerformanceResult
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.bookkeeping.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.SettingsScaffold
import com.dailysatori.ui.feature.bookkeeping.LedgerEditorDialog
import com.dailysatori.ui.theme.*
import kotlinx.datetime.*
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LedgerScreen(onBack: () -> Unit, viewModel: LedgerViewModel = koinViewModel(), initialPending: Boolean = false) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val navigation = com.dailysatori.core.navigation.LocalPhoneNavigation.current
    val i18n: I18nService = koinInject()
    var pendingOpen by rememberSaveable { mutableStateOf(initialPending) }
    LaunchedEffect(state.loaded, state.pending.size) {
        if (state.loaded && state.pending.isEmpty()) pendingOpen = false
    }
    var editing by remember { mutableStateOf<LedgerEntry?>(null) }
    val detail = editing ?: state.entry
    SettingsScaffold(title = i18n.t("ledger.title"), onBack = onBack) { modifier ->
        LazyColumn(modifier.performanceTab(
            if (state.tab == LedgerTab.DETAIL) PerformanceScreen.LEDGER_DETAIL else PerformanceScreen.LEDGER_ANALYSIS,
            when {
                state.failed -> PerformanceResult.FAILED
                !state.loaded -> null
                state.buckets.all { it.entries.isEmpty() } -> PerformanceResult.EMPTY
                else -> PerformanceResult.OK
            },
        ), contentPadding = PaddingValues(start = Spacing.m, end = Spacing.m, top = Spacing.xs, bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            item { LedgerTabRow(state.tab, viewModel::selectTab) }
            item { LedgerPeriodBar(state, viewModel::selectPeriod, viewModel::shift) }
            item { LedgerSummaryCard(state) }
            if (state.pending.isNotEmpty()) item {
                PendingPill(state.pending.size) { pendingOpen = true }
            }
            if (state.failed) item {
                Text(i18n.t("ledger.failed"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (state.tab == LedgerTab.DETAIL) {
                if (state.buckets.all { it.entries.isEmpty() }) item {
                    Text(i18n.t("ledger.empty"), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                state.buckets.forEach { bucket ->
                    item(key = "head:${bucket.start}") { BucketHeader(state, bucket) }
                    if (bucket.entries.isNotEmpty()) item(key = "rows:${bucket.start}") {
                        Surface(
                            shape = RoundedCornerShape(Radius.card),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
                        ) {
                            Column {
                                bucket.entries.forEachIndexed { index, entry ->
                                    if (index > 0) HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
                                    LedgerRow(entry) { navigation.openLedger(entry.id) }
                                }
                            }
                        }
                    }
                }
            } else {
                item { TrendCard(state) }
                item { CategoryCard(state) }
                if (state.merchants.isNotEmpty()) item { MerchantCard(state) }
            }
        }
    }
    if (pendingOpen && state.pending.isNotEmpty()) PendingSheet(state, viewModel, onDismiss = { pendingOpen = false }, onEdit = { pendingOpen = false; editing = it })
    detail?.let { entry ->
        LedgerDetailSheet(entry, state.busy,
            onDismiss = { editing = null; viewModel.closeEntry() },
            onCategory = { category, remember -> viewModel.setCategory(entry.id, category, remember) },
            onNote = { viewModel.setNote(entry.id, it) },
            onExcluded = { viewModel.setExcluded(entry.id, it) },
            onMoveToTodo = { viewModel.moveToTodo(entry) },
            onDelete = { viewModel.dismiss(entry.id, LedgerStatus.DELETED) })
    }
    editing?.let { entry ->
        LedgerEditorDialog(entry, state.busy, state.failed, onDismiss = { editing = null }) { amount, currency, kind, merchant ->
            viewModel.edit(entry.id, amount, currency, kind, merchant) { editing = null }
        }
    }
}

@Composable
private fun LedgerTabRow(tab: LedgerTab, onTab: (LedgerTab) -> Unit) {
    val i18n: I18nService = koinInject()
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Radius.s)).background(MaterialTheme.colorScheme.surfaceContainer)
        .padding(Spacing.xxs), horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        listOf(LedgerTab.DETAIL to "ledger.tab.detail", LedgerTab.ANALYSIS to "ledger.tab.analysis").forEach { (value, key) ->
            Surface(modifier = Modifier.weight(1f).selectable(value == tab, role = Role.Tab) { onTab(value) },
                shape = RoundedCornerShape(Radius.xs), color = if (value == tab) MaterialTheme.colorScheme.surface else Color.Transparent) {
                Text(i18n.t(key), Modifier.padding(vertical = Spacing.s), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (value == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun LedgerPeriodBar(state: LedgerUiState, onPeriod: (LedgerTab, LedgerPeriod) -> Unit, onShift: (LedgerTab, Int) -> Unit) {
    val i18n: I18nService = koinInject()
    val periods = if (state.tab == LedgerTab.DETAIL) DETAIL_PERIODS else ANALYSIS_PERIODS
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.clip(RoundedCornerShape(Radius.s)).background(MaterialTheme.colorScheme.surfaceContainer).padding(Spacing.xxs),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            periods.forEach { period ->
                Surface(modifier = Modifier.selectable(period == state.period, role = Role.Tab) { onPeriod(state.tab, period) },
                    shape = RoundedCornerShape(Radius.xs), color = if (period == state.period) MaterialTheme.colorScheme.surface else Color.Transparent) {
                    Text(i18n.t("ledger.period.${period.name.lowercase()}"), Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (period == state.period) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = { onShift(state.tab, -1) }) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, i18n.t("ledger.previous_period"), Modifier.size(IconSize.l))
        }
        Text(periodLabel(state.period, state.anchor), style = MaterialTheme.typography.titleSmall)
        IconButton(onClick = { onShift(state.tab, 1) }, enabled = state.anchor < Clock.System.now()
            .toLocalDateTime(TimeZone.currentSystemDefault()).date) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, i18n.t("ledger.next_period"), Modifier.size(IconSize.l))
        }
    }
}

internal fun periodLabel(period: LedgerPeriod, anchor: LocalDate): String = when (period) {
    LedgerPeriod.MONTH -> "${anchor.year}-${anchor.monthNumber.toString().padStart(2, '0')}"
    LedgerPeriod.QUARTER -> "${anchor.year} Q${(anchor.monthNumber - 1) / 3 + 1}"
    LedgerPeriod.YEAR -> "${anchor.year}"
    else -> anchor.toString()
}

@Composable
private fun LedgerSummaryCard(state: LedgerUiState) {
    val i18n: I18nService = koinInject()
    val expense = state.expense(state.primaryCurrency)
    val change = when {
        state.previousExpense <= 0 -> ""
        else -> "${i18n.t("ledger.change")} ${if (expense >= state.previousExpense) "+" else "-"}${
            kotlin.math.abs(expense - state.previousExpense) * 100 / state.previousExpense}%"
    }
    Surface(
        shape = RoundedCornerShape(Radius.card),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(i18n.t("ledger.scope.${state.period.name.lowercase()}"), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                if (change.isNotEmpty()) Text(change, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(LedgerMoney.format(expense, state.primaryCurrency), style = MaterialTheme.typography.headlineMedium)
            val total = state.totals.firstOrNull { it.currency == state.primaryCurrency }
            val balance = (total?.income ?: 0L) + (total?.refund ?: 0L) - (total?.expense ?: 0L)
            val balanceText = if (balance < 0L) {
                "-${LedgerMoney.format(kotlin.math.abs(balance), state.primaryCurrency)}"
            } else {
                LedgerMoney.format(balance, state.primaryCurrency)
            }
            HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
            Row(Modifier.fillMaxWidth()) {
                listOf(
                    i18n.t("ledger.summary.income") to LedgerMoney.format(total?.income ?: 0L, state.primaryCurrency),
                    i18n.t("ledger.summary.refund") to LedgerMoney.format(total?.refund ?: 0L, state.primaryCurrency),
                    i18n.t("ledger.summary.balance") to balanceText,
                ).forEach { (label, value) ->
                    Column(Modifier.weight(1f)) {
                        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingPill(count: Int, onClick: () -> Unit) {
    val i18n: I18nService = koinInject()
    Surface(onClick = onClick, shape = RoundedCornerShape(Radius.m), color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth()) {
        Text(i18n.t("ledger.pending", count), Modifier.padding(Spacing.m), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable
private fun BucketHeader(state: LedgerUiState, bucket: LedgerBucket) {
    val i18n: I18nService = koinInject()
    val expense = state.bucketExpense(bucket, state.primaryCurrency)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(bucketLabel(state.period, bucket) + weekdaySuffix(state.period, bucket, i18n),
            style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Text(if (expense == 0L) i18n.t("ledger.no_records") else LedgerMoney.format(expense, state.primaryCurrency),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun bucketLabel(period: LedgerPeriod, bucket: LedgerBucket): String = when (period) {
    LedgerPeriod.WEEK -> "${bucket.start} ~ ${bucket.end.monthNumber.toString().padStart(2, '0')}-${bucket.end.dayOfMonth.toString().padStart(2, '0')}"
    LedgerPeriod.MONTH -> "${bucket.start.year}-${bucket.start.monthNumber.toString().padStart(2, '0')}"
    else -> bucket.start.toString()
}

private fun weekdaySuffix(period: LedgerPeriod, bucket: LedgerBucket, i18n: I18nService): String =
    if (period == LedgerPeriod.DAY) " " + i18n.t("ledger.weekday.${bucket.start.dayOfWeek.name.lowercase()}") else ""

@Composable
private fun LedgerRow(entry: LedgerEntry, onClick: () -> Unit) {
    val i18n: I18nService = koinInject()
    val zone = TimeZone.currentSystemDefault()
    val time = Instant.fromEpochMilliseconds(entry.receivedAt).toLocalDateTime(zone)
    val meta = listOf(time.hour.toString().padStart(2, '0') + ":" + time.minute.toString().padStart(2, '0'),
        i18n.t("ledger.category.${entry.category.name.lowercase()}"),
        entry.accountTail.takeIf { it.isNotEmpty() }?.let { i18n.t("bookkeeping.account_tail", *arrayOf(it)) }.orEmpty(),
        entry.note).filter { it.isNotBlank() }.joinToString(" · ")
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(Spacing.m),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
        Surface(shape = RoundedCornerShape(Radius.xs), color = MaterialTheme.colorScheme.primaryContainer) {
            Text(i18n.t("ledger.category.short.${entry.category.name.lowercase()}"), Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Column(Modifier.weight(1f)) {
            Text(entry.merchant.ifBlank { i18n.t("ledger.unknown_merchant") }, style = MaterialTheme.typography.bodyMedium)
            Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(signed(entry), style = MaterialTheme.typography.titleSmall,
            color = if (entry.kind == LedgerKind.INCOME || entry.kind == LedgerKind.REFUND) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(IconSize.s),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun signed(entry: LedgerEntry): String {
    val amount = entry.amountMinor ?: return ""
    val text = LedgerMoney.format(amount, entry.currency)
    return when (entry.kind) {
        LedgerKind.INCOME, LedgerKind.REFUND -> "+$text"
        else -> "-$text"
    }
}

@Composable
private fun TrendCard(state: LedgerUiState) {
    val i18n: I18nService = koinInject()
    val values = state.trend.map { state.bucketExpense(it, state.primaryCurrency) }
    val max = values.maxOrNull() ?: 0L
    Surface(shape = RoundedCornerShape(Radius.l), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(i18n.t("ledger.trend"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(i18n.t("ledger.trend_unit.${state.period.name.lowercase()}"), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth().height(96.dp), verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                state.trend.forEachIndexed { index, bucket ->
                    val fraction = if (max == 0L) 0.02f else (state.bucketExpense(bucket, state.primaryCurrency).toFloat() / max).coerceIn(0.02f, 1f)
                    Box(Modifier.weight(1f).fillMaxHeight(fraction).clip(RoundedCornerShape(topStart = Radius.xs, topEnd = Radius.xs))
                        .background(if (index == state.trend.lastIndex) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOfNotNull(state.trend.firstOrNull(), state.trend.getOrNull(state.trend.size / 2), state.trend.lastOrNull())
                    .distinctBy { it.start }.forEach { bucket ->
                        Text(axisLabel(state.period, bucket), maxLines = 1, softWrap = false,
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
            }
            if (max > 0) Text(i18n.t("ledger.trend_max", *arrayOf(LedgerMoney.format(max, state.primaryCurrency))), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun axisLabel(period: LedgerPeriod, bucket: LedgerBucket): String = when (period) {
    LedgerPeriod.YEAR -> bucket.start.monthNumber.toString()
    LedgerPeriod.QUARTER -> bucket.start.dayOfMonth.toString()
    LedgerPeriod.MONTH -> bucket.start.dayOfMonth.toString()
    else -> bucket.start.dayOfMonth.toString()
}

@Composable
private fun CategoryCard(state: LedgerUiState) {
    val i18n: I18nService = koinInject()
    val total = state.categories.sumOf { it.amount }
    Surface(shape = RoundedCornerShape(Radius.l), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(i18n.t("ledger.by_category"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(LedgerMoney.format(total, state.primaryCurrency), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.categories.isEmpty()) Text(i18n.t("ledger.no_records"), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.l)) {
                DonutChart(state.categories.map { it.amount }, total)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    state.categories.take(5).forEachIndexed { index, item ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(IconSize.xs).clip(RoundedCornerShape(Radius.xxs)).background(donutColor(index)))
                            Spacer(Modifier.width(Spacing.s))
                            Text(i18n.t("ledger.category.${item.category.name.lowercase()}"), Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall)
                            Text(if (total == 0L) "0%" else "${item.amount * 100 / total}%", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(Spacing.s))
                            Text(LedgerMoney.format(item.amount, state.primaryCurrency), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun donutColor(index: Int): Color = when (index) {
    0 -> MaterialTheme.colorScheme.primary
    1 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
    2 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
    3 -> MaterialTheme.colorScheme.primary.copy(alpha = 0.32f)
    else -> MaterialTheme.colorScheme.outlineVariant
}

@Composable
private fun DonutChart(amounts: List<Long>, total: Long) {
    val colors = List(5) { donutColor(it) }
    Canvas(Modifier.size(104.dp)) {
        val stroke = Stroke(width = size.minDimension * 0.18f)
        var start = -90f
        amounts.forEachIndexed { index, amount ->
            val sweep = if (total <= 0L) 0f else amount.toFloat() / total * 360f
            drawArc(color = colors[index % colors.size], startAngle = start, sweepAngle = sweep - 2f, useCenter = false,
                style = stroke, topLeft = androidx.compose.ui.geometry.Offset(stroke.width / 2, stroke.width / 2),
                size = Size(size.width - stroke.width, size.height - stroke.width))
            start += sweep
        }
    }
}

@Composable
private fun MerchantCard(state: LedgerUiState) {
    val i18n: I18nService = koinInject()
    val max = state.merchants.maxOfOrNull { it.amount } ?: 1L
    Surface(shape = RoundedCornerShape(Radius.l), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(i18n.t("ledger.by_merchant"), style = MaterialTheme.typography.titleSmall)
            state.merchants.forEachIndexed { index, item ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Text("${index + 1}", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(Spacing.m))
                    Column(Modifier.weight(1f)) {
                        Text(item.merchant, style = MaterialTheme.typography.bodyMedium)
                        Text(i18n.t("ledger.merchant_count", item.count), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Box(Modifier.width(48.dp).height(Spacing.xs).clip(RoundedCornerShape(Radius.xxs))
                        .background(MaterialTheme.colorScheme.surfaceContainer)) {
                        Box(Modifier.fillMaxWidth(item.amount.toFloat() / max).fillMaxHeight()
                            .background(MaterialTheme.colorScheme.primary))
                    }
                    Text(LedgerMoney.format(item.amount, state.primaryCurrency), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PendingSheet(state: LedgerUiState, viewModel: LedgerViewModel, onDismiss: () -> Unit, onEdit: (LedgerEntry) -> Unit) {
    val i18n: I18nService = koinInject()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = Spacing.m).padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            Text(i18n.t("ledger.pending_title"), style = MaterialTheme.typography.titleMedium)
            state.pending.forEach { entry ->
                Surface(shape = RoundedCornerShape(Radius.m), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Text(entry.merchant.ifBlank { i18n.t("ledger.unknown_merchant") }, style = MaterialTheme.typography.bodyMedium)
                        Text(i18n.t("bookkeeping.reason.${entry.reason}"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                            TextButton(onClick = { onEdit(entry) }, enabled = !state.busy) { Text(i18n.t("bookkeeping.confirm")) }
                            TextButton(onClick = { viewModel.dismiss(entry.id, LedgerStatus.IGNORED) }, enabled = !state.busy) {
                                Text(i18n.t("bookkeeping.ignore"))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun LedgerDetailSheet(entry: LedgerEntry, busy: Boolean, onDismiss: () -> Unit,
    onCategory: (LedgerCategory, Boolean) -> Unit, onNote: (String) -> Unit, onExcluded: (Boolean) -> Unit,
    onMoveToTodo: () -> Unit, onDelete: () -> Unit) {
    val i18n: I18nService = koinInject()
    var note by remember(entry.id) { mutableStateOf(entry.note) }
    var remember_rule by remember(entry.id) { mutableStateOf(true) }
    val navigation = com.dailysatori.core.navigation.LocalPhoneNavigation.current
    val zone = TimeZone.currentSystemDefault()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = Spacing.m).padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(signed(entry), style = MaterialTheme.typography.headlineSmall)
                Text("${i18n.t("bookkeeping.kind.${entry.kind.name.lowercase()}")} · ${entry.currency} · ${
                    Instant.fromEpochMilliseconds(entry.receivedAt).toLocalDateTime(zone).toString().replace('T', ' ').take(16)}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(i18n.t("ledger.detail.category"), style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                LedgerCategory.entries.forEach { category ->
                    val selected = category == entry.category
                    Surface(onClick = { onCategory(category, remember_rule) }, shape = RoundedCornerShape(Radius.circular),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
                        Text(i18n.t("ledger.category.${category.name.lowercase()}"),
                            Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s), style = MaterialTheme.typography.bodySmall,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(remember_rule, onCheckedChange = { remember_rule = it }, enabled = !busy)
                Text(i18n.t("ledger.detail.remember"), style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(note, onValueChange = { note = it.take(200) }, label = { Text(i18n.t("ledger.detail.note")) },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            TextButton(onClick = { onNote(note) }, enabled = !busy && note != entry.note) { Text(i18n.t("bookkeeping.save")) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DetailRow(i18n.t("ledger.detail.merchant"), entry.merchant.ifBlank { "-" })
            if (entry.accountTail.isNotEmpty()) DetailRow(i18n.t("ledger.detail.account_tail"), entry.accountTail)
            DetailRow(i18n.t("ledger.detail.source"), entry.source)
            com.dailysatori.ui.feature.phone.PhoneSourcePanel(onOpenSource = { navigation.openHistory(it) }, ledger = entry)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(i18n.t("ledger.detail.excluded"), style = MaterialTheme.typography.bodyMedium)
                    Text(i18n.t("ledger.detail.excluded_hint"), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(entry.excluded, onCheckedChange = onExcluded, enabled = !busy)
            }
            TextButton(onClick = onMoveToTodo, enabled = !busy) { Text(i18n.t("ledger.detail.move_to_todo")) }
            TextButton(onClick = onDelete, enabled = !busy) {
                Text(i18n.t("ledger.detail.delete"), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
