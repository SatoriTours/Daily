package com.dailysatori.ui.feature.book

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.appbar.PageActions
import com.dailysatori.ui.theme.*
import android.icu.text.BreakIterator
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

@Composable
internal fun ReadingCalendarCover(
    reading: CalendarReading, progress: String, date: LocalDate,
    expanded: Boolean, actions: List<PageAction>, onPick: () -> Unit, onOpen: () -> Unit, onRetry: (Long) -> Unit,
    notices: @Composable () -> Unit,
    sourceIndex: DailyWisdomQuoteIndex = DailyWisdomQuoteIndex.Empty,
) {
    val point = (reading as? LibraryReading)?.viewpoint
    val ready = point?.status != "failed" && point?.status != "generating"
    val coverText = if (reading is LibraryReading && point?.status == "ready") {
        remember(reading.book, reading.quote, reading.content, sourceIndex) {
            viewpointCoverText(reading.book, reading.quote, reading.content, sourceIndex)
        }
    } else null
    val preview = coverText?.preview.orEmpty()
    val coverQuote = coverText?.quote ?: reading.quote
    val open by rememberUpdatedState(onOpen)
    Box(Modifier.fillMaxSize().clickable(enabled = ready && !expanded, onClickLabel = "展开阅读", onClick = onOpen)
        .pointerInput(reading.key, ready, expanded) {
        if (!ready || expanded) return@pointerInput
        var distance = 0f
        val threshold = Spacing.xl.toPx()
        detectVerticalDragGestures(
            onDragStart = { distance = 0f },
            onDragEnd = { if (distance < -threshold) open() },
        ) { _, dy -> distance += dy }
    }) {
        Image(painterResource(reading.artwork), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (reading is WisdomEntry && reading.id == "005") {
            Box(Modifier.fillMaxSize().background(ReadingCalendarStyle.bambooMist))
        }
        if (reading is LibraryReading && reading.painting?.needsMist == true) {
            Box(Modifier.fillMaxSize().background(ReadingCalendarStyle.libraryMist))
        }
        Box(Modifier.fillMaxSize().background(ReadingCalendarStyle.shade))
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val compact = maxHeight < maxWidth || maxHeight < Breakpoint.mobile + Height.touchTarget * 3
            val sky = if (maxWidth > maxHeight) 0.76f else 0.52f
            Column(Modifier.fillMaxWidth().fillMaxHeight(sky).statusBarsPadding()) {
                val author = reading.author.takeIf { reading is LibraryReading }.orEmpty()
                CoverHeader(viewpointBookLine(reading.book, author), reading.progressLabel(progress), actions, onPick)
                notices()
                Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = Spacing.l)) {
                    CalendarDate(date, compact)
                    Spacer(Modifier.height(if (compact) Spacing.s else Spacing.xl))
                    if (ready) {
                        CoverQuotePreview(coverQuote, (reading as? WisdomEntry)?.composedQuote, preview,
                            Modifier.fillMaxWidth().weight(1f))
                    } else if (point?.status == "failed") {
                        Text(point.error_message.ifBlank { "观点生成失败" }, color = ReadingCalendarStyle.ink)
                        Button(onClick = { onRetry(point.id) }) { Text("重新生成这个观点") }
                    } else {
                        Text("正在重新生成这个观点", color = ReadingCalendarStyle.ink)
                    }
                }
            }
            if (ready) Row(
                Modifier.align(Alignment.BottomEnd).navigationBarsPadding()
                    .padding(end = Spacing.l, bottom = FloatingControl.bottomClearance + Spacing.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.KeyboardArrowUp, null, Modifier.size(IconSize.s), tint = ReadingCalendarStyle.ivory)
                Text("上滑阅读", style = MaterialTheme.typography.labelLarge, color = ReadingCalendarStyle.ivory)
            }
        }
    }
}

@Composable
private fun CoverHeader(line: String, progress: String, actions: List<PageAction>, onPick: () -> Unit) {
    val ink = ReadingCalendarStyle.ink
    Row(Modifier.fillMaxWidth().padding(start = Spacing.l, end = Spacing.s), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = Height.touchTarget).clickable(onClickLabel = "切换书籍", onClick = onPick),
            verticalAlignment = Alignment.CenterVertically) {
            Text(line, color = ink, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(IconSize.xs), tint = ReadingCalendarStyle.dateInk)
        }
        Text(progress, color = ink, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            modifier = Modifier.padding(start = Spacing.s))
        MaterialTheme(colorScheme = LightColorScheme) {
            PageActions(actions)
        }
    }
}

@Composable
private fun CalendarDate(date: LocalDate, compact: Boolean) {
    val lunar = remember(date) { lunarDate(date) }
    val month = date.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
    val color = ReadingCalendarStyle.dateInk
    val density = LocalDensity.current
    // Keep the date lockup proportional while the quote and the full reading use the user's scale.
    CompositionLocalProvider(LocalDensity provides androidx.compose.ui.unit.Density(density.density, if (compact) 0.8f else 1f)) {
        Row(Modifier.fillMaxWidth().padding(top = Spacing.s), horizontalArrangement = Arrangement.SpaceBetween) {
            Column {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(date.dayOfMonth.toString().padStart(2, '0'), style = ReadingCalendarStyle.day, color = color,
                        modifier = Modifier.alignByBaseline())
                    Text(" / $month.", style = ReadingCalendarStyle.month, color = color, modifier = Modifier.alignByBaseline())
                }
                Text(date.year.toString(), style = ReadingCalendarStyle.year, color = color)
            }
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(top = Spacing.xs)) {
                Text("周" + "一二三四五六日"[date.dayOfWeek.value - 1],
                    color = color, style = MaterialTheme.typography.titleMedium.editorial())
                Text(lunar, style = MaterialTheme.typography.bodySmall.editorial(),
                    color = color, modifier = Modifier.padding(top = Spacing.xs))
            }
        }
    }
}

@Composable
private fun CoverQuotePreview(quote: String, composed: String?, preview: String, modifier: Modifier = Modifier) {
    val previewStyle = MaterialTheme.typography.bodyMedium
    val titleText = remember(quote, composed) { composed ?: brokenQuote(quote) }
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val gap = Spacing.s
        val previewLineHeight = with(density) { previewStyle.lineHeight.toDp() }
        val quoteMinHeight = remember(titleText, maxWidth, density, measurer) {
            val minimum = ReadingCalendarStyle.minQuote.value
            val style = ReadingCalendarStyle.quote.copy(
                fontSize = minimum.sp, lineHeight = (minimum * 1.3f).sp,
            )
            val result = measurer.measure(
                titleText, style,
                constraints = Constraints(maxWidth = with(density) { maxWidth.roundToPx() }),
                softWrap = titleText == quote,
            )
            with(density) { result.size.height.toDp() }
        }
        val previewLines = if (preview.isNotEmpty() && previewLineHeight.value > 0f) {
            ((maxHeight - quoteMinHeight - gap) / previewLineHeight).toInt().coerceIn(0, 4)
        } else 0
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                HandwrittenQuote(quote, composed)
                if (previewLines > 0) {
                    Text(preview, style = previewStyle, color = ReadingCalendarStyle.ink,
                        maxLines = previewLines, overflow = TextOverflow.Ellipsis)
                }
            },
        ) { measurables, constraints ->
            val gapPx = gap.roundToPx()
            val quoteMinPx = quoteMinHeight.roundToPx()
            val previewMaxHeight = (constraints.maxHeight - quoteMinPx - gapPx).coerceAtLeast(0)
            val previewPlaceable = measurables.getOrNull(1)?.measure(
                constraints.copy(minHeight = 0, maxHeight = previewMaxHeight)
            )
            val reserved = if (previewPlaceable != null) previewPlaceable.height + gapPx else 0
            val quoteMaxHeight = (constraints.maxHeight - reserved).coerceAtLeast(0)
            val quotePlaceable = measurables.first().measure(
                constraints.copy(minHeight = 0, maxHeight = quoteMaxHeight)
            )
            val height = (quotePlaceable.height + reserved).coerceAtMost(constraints.maxHeight)
            layout(constraints.maxWidth, height) {
                quotePlaceable.placeRelative(0, 0)
                previewPlaceable?.placeRelative(0, quotePlaceable.height + gapPx)
            }
        }
    }
}

private fun brokenQuote(original: String): String {
    if (original.length !in 9..28 || original.none { it in '一'..'龥' }) return original
    val words = BreakIterator.getWordInstance(Locale.CHINESE).apply { setText(original) }
    return quoteLines(original, buildList {
        while (words.next() != BreakIterator.DONE) add(words.current())
    })
}

@Composable
private fun HandwrittenQuote(original: String, composed: String?) {
    val text = composed ?: remember(original) { brokenQuote(original) }
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val bounds = Constraints(maxWidth = constraints.maxWidth, maxHeight = constraints.maxHeight)
        val style = remember(text, bounds, measurer) {
            val base = ReadingCalendarStyle.quote
            val minimum = ReadingCalendarStyle.minQuote.value.toInt()
            fun scaled(size: Int) = base.copy(fontSize = size.sp, lineHeight = (size * 1.3f).sp)
            var low = minimum
            var high = base.fontSize.value.toInt()
            while (low < high) {
                val mid = (low + high + 1) / 2
                val result = measurer.measure(text, scaled(mid), constraints = bounds, softWrap = text == original)
                if (result.hasVisualOverflow) high = mid - 1 else low = mid
            }
            scaled(low)
        }
        val overflows = remember(text, style, bounds, measurer) {
            measurer.measure(text, style, constraints = bounds).hasVisualOverflow
        }
        var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
        Text(text, style = style, onTextLayout = { layout = it },
            modifier = Modifier.verticalScroll(rememberScrollState(), enabled = overflows).drawBehind {
                val result = layout ?: return@drawBehind
                val end = text.indexOfLast { it !in "。，；：！？.,!?、”》 " }
                if (end < 0) return@drawBehind
                val line = result.getLineForOffset(end)
                val left = result.getBoundingBox(maxOf(result.getLineStart(line), end - 1)).left
                val right = result.getBoundingBox(end).right
                val y = result.getLineBottom(line) - style.fontSize.toPx() * 0.22f
                drawLine(ReadingCalendarStyle.highlight, Offset(left, y), Offset(right, y - BorderWidth.l.toPx()),
                    strokeWidth = style.fontSize.toPx() * 0.14f, cap = StrokeCap.Round)
            })
    }
}
