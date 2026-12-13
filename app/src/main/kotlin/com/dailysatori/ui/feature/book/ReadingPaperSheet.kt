package com.dailysatori.ui.feature.book

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import com.dailysatori.ui.theme.*
import com.dailysatori.ui.theme.ReadingCalendarStyle as Paper
import com.mikepenz.markdown.m3.Markdown
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun rememberReadingScroll(readingKey: String): ScrollState = key(readingKey) {
    val scroll = remember { ScrollState(0) }
    var progress by rememberSaveable { mutableFloatStateOf(0f) }
    LaunchedEffect(scroll) {
        var previousRange = 0
        snapshotFlow { scroll.maxValue to scroll.value }.collect { (range, offset) ->
            // A wider configuration may temporarily fit the whole reading. Its zero
            // offset must not replace the last anchor from a scrollable layout.
            if (range in 1 until Int.MAX_VALUE) {
                if (range != previousRange && !scroll.isScrollInProgress) {
                    scroll.scrollTo((progress * range).roundToInt())
                } else {
                    progress = offset.toFloat() / range
                }
            }
            previousRange = range
        }
    }
    scroll
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReadingPaperSheet(
    reading: CalendarReading, progress: String, onReflect: () -> Unit, onClose: () -> Unit,
    scroll: ScrollState = rememberReadingScroll(reading.key),
) {
    val night = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val page = if (night) Paper.nightPaper else Paper.paper
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = page, contentColor = if (night) Paper.nightInk else Paper.paperInk,
        dragHandle = null, shape = RectangleShape, contentWindowInsets = { WindowInsets(0) },
    ) {
        key(reading.key) {
            BoxWithConstraints(Modifier.fillMaxSize().background(Paper.grain)) {
                val narrow = maxWidth < Paper.narrowPage
                val gutter = if (narrow) Paper.smallGutter else Paper.gutter
                Column(Modifier.fillMaxWidth().verticalScroll(scroll).navigationBarsPadding()) {
                    PaperPainting(reading, page, if (narrow) Paper.smallHeroHeight else Paper.heroHeight)
                    Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = gutter).padding(top = Spacing.xxs, bottom = Spacing.l)) {
                        ReadingPaperContent(reading, night, narrow)
                    }
                }
                ReadingControls(scroll, page, progress, if (reading is LibraryReading) onReflect else null, onClose)
            }
        }
    }
}

@Composable
private fun PaperPainting(reading: CalendarReading, page: Color, height: Dp) {
    val position = when (reading) {
        is LibraryReading -> reading.painting?.focus ?: Paper.artworkPosition(null)
        is WisdomEntry -> Paper.artworkPosition(reading.id)
    }
    Box(Modifier.fillMaxWidth().height(height)) {
        Image(painterResource(reading.artwork), null, Modifier.fillMaxSize(),
            alignment = BiasAlignment(0f, position * 2 - 1), contentScale = ContentScale.Crop,
            alpha = if (page == Paper.nightPaper) 0.58f else 1f)
        Box(Modifier.matchParentSize().background(remember(page) { Paper.wash(page) }))
    }
}

@Composable
private fun ReadingControls(
    scroll: ScrollState, page: Color, progress: String, onReflect: (() -> Unit)?, onClose: () -> Unit,
) {
    // Include the full halo below the controls so the wash never ends on a horizontal seam.
    Row(Modifier.fillMaxWidth().drawWithCache {
        val radius = Height.touchTarget.toPx()
        val bar = size.height - radius
        fun halo(x: Float) = Brush.radialGradient(
            0f to page.copy(alpha = 0.91f), 1f to Color.Transparent,
            center = Offset(x, bar - radius / 2), radius = radius * 1.5f,
        )
        val left = halo(radius * 0.65f)
        val right = halo(size.width - radius)
        val shade = Brush.verticalGradient(listOf(page, Color.Transparent), startY = bar - radius / 6, endY = bar + radius / 4)
        onDrawBehind {
            drawRect(left)
            drawRect(right)
            drawRect(shade, alpha = (scroll.value / radius).coerceIn(0f, 1f))
        }
    }.padding(bottom = Height.touchTarget)
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .padding(start = Spacing.s, end = Paper.gutter), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClose) { Icon(Icons.Default.KeyboardArrowDown, "收起阅读") }
        Spacer(Modifier.weight(1f))
        if (onReflect != null) {
            TextButton(onClick = onReflect) {
                Icon(Icons.Default.AutoAwesome, null, Modifier.size(IconSize.xs))
                Spacer(Modifier.width(Spacing.xs))
                Text(booksReflectionActionText())
            }
        }
        Text(progress, style = Paper.progress)
    }
}

@Composable
private fun ReadingPaperContent(reading: CalendarReading, night: Boolean, narrow: Boolean) {
    val wisdom = reading as? WisdomEntry
    val heading = if (night) Paper.nightHeadingInk else Paper.headingInk
    val type = MaterialTheme.typography
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val style = if (reading.quote.length > 18) Paper.longQuote else Paper.paperQuote
        val capacity = with(LocalDensity.current) { (maxWidth.toPx() / (style.fontSize.toPx() + style.letterSpacing.toPx())).toInt() }
        val text = remember(reading.quote, capacity) {
            if (wisdom == null) reading.quote else wisdom.composedQuote ?: paperQuote(reading.quote, capacity)
        }
        Text(text, style = style, color = heading)
    }
    ReadingSignature(reading, if (night) Paper.nightDash else Paper.dash)
    Spacer(Modifier.height(Spacing.m))
    ReadingBody(reading.content, markdown = wisdom == null, lead = !narrow)
    if (reading.story.isNotBlank()) {
        Text(wisdom?.storyTitle ?: "故事", Modifier.padding(top = Paper.storyGap), color = heading,
            style = type.titleMedium.editorial().copy(fontSize = Paper.storySize, lineBreak = LineBreak.Heading))
        Spacer(Modifier.height(Spacing.s))
        ReadingBody(reading.story, markdown = wisdom == null)
    }
    if (wisdom != null) ReadingSources(wisdom)
}

@Composable
private fun ReadingSignature(reading: CalendarReading, gold: Color) {
    val wisdom = reading as? WisdomEntry
    val name = if (wisdom == null) viewpointBookLine(reading.book, reading.author)
        else "《${wisdom.book}·${wisdom.ref}》 · ${wisdom.author}"
    val label = buildAnnotatedString {
        append(name)
        if (wisdom?.selfTranslated == true) withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary)) {
            append(" · 自译")
        }
    }
    Row(Modifier.padding(top = Spacing.s), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(Paper.dashWidth).height(BorderWidth.m).background(gold, CircleShape))
        Spacer(Modifier.width(Spacing.s))
        val base = MaterialTheme.typography.bodySmall
        val wrap = if (wisdom?.selfTranslated == true) LineBreak.Heading else base.lineBreak
        Text(label, style = base.copy(fontSize = Paper.creditSize, lineBreak = wrap),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ReadingBody(text: String, markdown: Boolean, lead: Boolean = false) {
    if (markdown) {
        Markdown(content = text, typography = MarkdownStyles.bookTypography(), padding = MarkdownStyles.cardPadding())
    } else {
        val body = MaterialTheme.typography.bodyLarge
        val style = body.copy(fontSize = if (lead) Paper.leadSize else body.fontSize,
            lineHeight = Paper.proseHeight, lineBreak = LineBreak.Paragraph)
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            remember(text) { paperParagraphs(text) }.forEach {
                Text(it, Modifier.fillMaxWidth(), style = style, textAlign = TextAlign.Justify)
            }
        }
    }
}

@Composable
private fun ReadingSources(entry: WisdomEntry) {
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = Paper.noteSize, lineHeight = Paper.noteHeight,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    val edition = "底本 · ${entry.edition}" + if (entry.selfTranslated) "（自译）" else ""
    FlowRow(Modifier.fillMaxWidth().padding(top = Paper.sourceGap),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (entry.story.isNotBlank()) Text(entry.storyNote, Modifier.padding(end = Spacing.s), style = style)
        Text(edition, style = style)
    }
}

// Break only at existing punctuation. Let the text engine wrap unusually long clauses.
internal fun paperQuote(text: String, capacity: Int): String {
    val clauses = text.split(Regex("(?<=[，：；])"))
    if (clauses.size == 4) {
        val pair = clauses.chunked(2).map { it.joinToString("") }
        if (pair.all { it.length <= capacity }) return pair.joinToString("\n")
    }
    return clauses.joinToString("\n")
}

internal fun paperParagraphs(text: String): List<String> {
    val third = text.length / 3
    if (third == 0) return listOf(text)
    val cut = (third until text.length - third)
        .filter { text[it] in "。！？" && text[it + 1] !in "”’」』" }
        .minByOrNull { abs(it - text.length * 0.56f) } ?: return listOf(text)
    return listOf(text.take(cut + 1), text.drop(cut + 1))
}
