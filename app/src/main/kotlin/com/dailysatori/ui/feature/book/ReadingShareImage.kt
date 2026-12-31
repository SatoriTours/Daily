package com.dailysatori.ui.feature.book

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.ui.graphics.toArgb
import com.dailysatori.R
import com.dailysatori.core.diagnostics.SafeAndroidLog
import com.dailysatori.ui.theme.ReadingCalendarStyle
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

internal data class ReadingShareQuoteInfo(
    val fontSize: Float,
    val lineCount: Int,
    val lineWidths: List<Float>,
    val height: Float,
)

/** 1080x1440 offline renderer shared by the preview, gallery save and share intent. */
internal object ReadingShareImage {
    const val WIDTH = 1080
    const val HEIGHT = 1440
    private const val MARGIN = 88f
    private const val QUOTE_DATE_TOP = 0.25f
    private const val QUOTE_NO_DATE_TOP = 0.145f
    private const val QUOTE_MAX_WITH_DATE = 104f
    private const val QUOTE_MAX_NO_DATE = 116f
    private const val QUOTE_MIN = 10f
    private const val QUOTE_LINE_HEIGHT = 1.30f
    private const val SOURCE_MAX = 42f
    private const val SOURCE_MIN = 26f
    private const val SOURCE_LINE_HEIGHT = 1.25f
    private const val TEXT_BOTTOM_FRACTION = 0.54f
    private const val PAPER_TOP_SAMPLE_FRACTION = 0.46f
    private const val MAX_EXPLICIT_LINE_CHARS = 16
    private const val TRAILING_BREAK_FORBIDDEN = "。，、；：！？.,;:!?…—–·”’」』）)】]》〉〕〗〙"
    private const val LEADING_BREAK_FORBIDDEN = "“‘「『（(《〈【[〔〘"

    fun render(
        resources: Resources,
        reading: CalendarReading,
        date: LocalDate,
        sourceIndex: DailyWisdomQuoteIndex = DailyWisdomQuoteIndex.Empty,
        showDate: Boolean = true,
    ): Bitmap? {
        val quote = readingShareQuote(reading, sourceIndex)
        if (quote.isBlank()) return null
        val quoteTypeface = runCatching { resources.getFont(R.font.ma_shan_zheng) }.getOrNull() ?: return null
        val numerals = runCatching { resources.getFont(R.font.newsreader_regular) }.getOrNull() ?: return null
        val artwork = decodeArtwork(resources, reading.artwork) ?: return null
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val paper = ReadingCalendarStyle.sharePaper.toArgb()
            canvas.drawColor(paper)
            val paperTop = artworkHasPaperTop(artwork)
            drawArtwork(canvas, artwork, paper, paperTop)
            if (showDate) drawDate(canvas, date, numerals)
            drawQuoteAndSource(canvas, quote, reading, quoteTypeface, showDate)
            bitmap
        } catch (e: Throwable) {
            bitmap?.recycle()
            SafeAndroidLog.w("ReadingShareImage", "Failed to render reading share card", e)
            null
        } finally {
            artwork.recycle()
        }
    }

    private fun decodeArtwork(resources: Resources, resId: Int): Bitmap? {
        if (resId == 0) return null
        return runCatching {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            BitmapFactory.decodeResource(resources, resId, options)
        }.getOrNull()
    }

    /** True when the artwork already carries blank warm paper in its upper text area. */
    private fun artworkHasPaperTop(artwork: Bitmap): Boolean {
        val maxY = (artwork.height * PAPER_TOP_SAMPLE_FRACTION).toInt().coerceAtLeast(1)
        val columns = 16
        val rows = 12
        val stepX = (artwork.width / columns).coerceAtLeast(1)
        val stepY = (maxY / rows).coerceAtLeast(1)
        var sum = 0.0
        var sumSq = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0
        var count = 0
        for (row in 0 until rows) {
            val y = (row * stepY + stepY / 2).coerceAtMost(artwork.height - 1)
            for (column in 0 until columns) {
                val x = (column * stepX + stepX / 2).coerceAtMost(artwork.width - 1)
                val pixel = artwork.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                val lum = (0.299 * r + 0.587 * g + 0.114 * b) / 255.0
                sum += lum
                sumSq += lum * lum
                sumR += r
                sumG += g
                sumB += b
                count++
            }
        }
        val mean = sum / count
        val variance = (sumSq / count - mean * mean).coerceAtLeast(0.0)
        val meanR = sumR / count
        val meanG = sumG / count
        val meanB = sumB / count
        val warmPaper = meanR > meanG && meanG > meanB && meanR - meanB in 10.0..60.0
        return warmPaper && mean >= 0.76 && sqrt(variance) <= 0.075
    }

    private fun drawPaperFiber(canvas: Canvas, maxY: Float) {
        val random = Random(20261231)
        val fiber = ReadingCalendarStyle.sharePaperFiber.toArgb()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val limitY = min(HEIGHT.toFloat(), maxY.coerceAtLeast(1f))
        val count = (3200 * limitY / HEIGHT).toInt().coerceAtLeast(1)
        repeat(count) {
            val x = random.nextFloat() * WIDTH
            val y = random.nextFloat() * limitY
            val length = 2f + random.nextFloat() * 9f
            val alpha = 3 + random.nextInt(7)
            paint.color = (fiber and 0x00FFFFFF) or (alpha shl 24)
            paint.strokeWidth = 0.8f + random.nextFloat() * 1.2f
            canvas.drawLine(x, y, x + length, y + (random.nextFloat() - 0.5f) * 2.4f, paint)
        }
    }

    private fun drawPaperWash(canvas: Canvas, paper: Int) {
        fun alphaColor(alpha: Float) = (paper and 0x00FFFFFF) or ((alpha * 255f).toInt() shl 24)
        val paint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, 0f, HEIGHT.toFloat(),
                intArrayOf(alphaColor(0.96f), alphaColor(0.94f), alphaColor(0.86f), alphaColor(0f)),
                floatArrayOf(0f, 0.40f, TEXT_BOTTOM_FRACTION, 0.67f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), paint)
    }

    /**
     * Fits the whole portrait artwork into the 3:4 card instead of cropping a narrow focus band.
     * Paintings with their own blank upper paper keep that texture; other artworks get a paper wash
     * behind the text so the complete subject remains visible without losing readability.
     */
    private fun drawArtwork(canvas: Canvas, artwork: Bitmap, paper: Int, paperTop: Boolean) {
        canvas.drawBitmap(artwork, null, RectF(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        if (!paperTop) {
            drawPaperWash(canvas, paper)
            drawPaperFiber(canvas, HEIGHT * 0.58f)
        }
    }

    private fun drawDate(canvas: Canvas, date: LocalDate, numerals: Typeface) {
        val color = ReadingCalendarStyle.dateInk.toArgb()
        val ink = ReadingCalendarStyle.quoteInk.toArgb()
        val dayPaint = textPaint(numerals, 172f, color)
        val monthPaint = textPaint(numerals, 62f, color)
        val yearPaint = textPaint(numerals, 38f, color)
        val day = date.dayOfMonth.toString().padStart(2, '0')
        val month = date.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
        val baseline = 252f
        val dayWidth = dayPaint.measureText(day)
        canvas.drawText(day, MARGIN, baseline, dayPaint)
        canvas.drawText("/ $month.", MARGIN + dayWidth + 20f, baseline, monthPaint)
        var yearX = MARGIN + 4f
        date.year.toString().forEach { digit ->
            val text = digit.toString()
            canvas.drawText(text, yearX, 312f, yearPaint)
            yearX += yearPaint.measureText(text) + 10f
        }
        val serif = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        val serifBold = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        val weekdayPaint = textPaint(serifBold, 58f, ink).apply { textAlign = Paint.Align.RIGHT }
        val lunarPaint = textPaint(serif, 40f, color).apply { textAlign = Paint.Align.RIGHT }
        val weekday = "周" + "一二三四五六日"[date.dayOfWeek.value - 1]
        canvas.drawText(weekday, WIDTH - MARGIN, 198f, weekdayPaint)
        canvas.drawText(lunarDate(date), WIDTH - MARGIN, 262f, lunarPaint)
    }

    internal fun measureQuote(
        resources: Resources, reading: CalendarReading, showDate: Boolean,
        sourceIndex: DailyWisdomQuoteIndex = DailyWisdomQuoteIndex.Empty,
    ): ReadingShareQuoteInfo? {
        val quote = readingShareQuote(reading, sourceIndex)
        if (quote.isBlank()) return null
        val typeface = runCatching { resources.getFont(R.font.ma_shan_zheng) }.getOrNull() ?: return null
        val block = buildQuoteBlock(quote, reading, typeface, showDate)
        val widths = block.text.split('\n').map { block.paint.measureText(it) }
        return ReadingShareQuoteInfo(block.size, block.layout.lineCount, widths, block.layout.height.toFloat())
    }

    private data class QuoteBlock(
        val text: String, val layout: StaticLayout, val paint: TextPaint, val size: Float, val top: Float,
        val source: StaticLayout?, val sourceTop: Float,
    )

    private fun buildQuoteBlock(
        quote: String, reading: CalendarReading, quoteTypeface: Typeface, showDate: Boolean,
    ): QuoteBlock {
        val contentWidth = (WIDTH - MARGIN * 2f).toInt()
        val source = buildSourceLayout(reading, contentWidth)
        val sourceHeight = source?.height?.toFloat() ?: 0f
        val sourceBottom = HEIGHT * TEXT_BOTTOM_FRACTION
        val sourceTop = sourceBottom - sourceHeight
        val quoteTop = HEIGHT * if (showDate) QUOTE_DATE_TOP else QUOTE_NO_DATE_TOP
        val maxQuoteHeight = (sourceTop - 36f - quoteTop).coerceAtLeast(1f)
        val quotePaint = textPaint(quoteTypeface, QUOTE_MIN, ReadingCalendarStyle.quoteInk.toArgb())
        val quoteMax = if (showDate) QUOTE_MAX_WITH_DATE else QUOTE_MAX_NO_DATE
        val chosenSize = fitQuoteSize(quote, quotePaint, contentWidth, quoteMax, maxQuoteHeight)
        quotePaint.textSize = chosenSize
        val laidOutText = wrapQuoteForWidth(quote, quotePaint, contentWidth)
        val layout = buildLayout(laidOutText, quotePaint, contentWidth, Layout.Alignment.ALIGN_NORMAL, QUOTE_LINE_HEIGHT)
        val placedSourceTop = min(quoteTop + layout.height + 36f, sourceTop)
        return QuoteBlock(laidOutText, layout, quotePaint, chosenSize, quoteTop, source, placedSourceTop)
    }

    private fun drawQuoteAndSource(
        canvas: Canvas, quote: String, reading: CalendarReading,
        quoteTypeface: Typeface, showDate: Boolean,
    ) {
        val block = buildQuoteBlock(quote, reading, quoteTypeface, showDate)
        drawQuote(canvas, block.text, block.layout, block.paint, block.top, block.size)
        block.source?.let { source ->
            canvas.save()
            canvas.translate(MARGIN, block.sourceTop)
            source.draw(canvas)
            canvas.restore()
        }
    }

    private fun fitQuoteSize(
        quote: String, paint: TextPaint, width: Int, maxSize: Float, maxHeight: Float,
    ): Float {
        fun fits(size: Float): Boolean {
            paint.textSize = size
            val wrapped = wrapQuoteForWidth(quote, paint, width)
            if (wrapped.split('\n').any { paint.measureText(it) > width.toFloat() }) return false
            return buildLayout(wrapped, paint, width, Layout.Alignment.ALIGN_NORMAL, QUOTE_LINE_HEIGHT).height <= maxHeight
        }
        if (fits(maxSize)) return maxSize
        if (!fits(QUOTE_MIN)) {
            var size = QUOTE_MIN
            while (size > 3f && !fits(size)) size *= 0.9f
            return size
        }
        var low = QUOTE_MIN
        var high = maxSize
        while (high - low > 0.5f) {
            val mid = (low + high) / 2f
            if (fits(mid)) low = mid else high = mid
        }
        return low
    }

    private fun wrapQuoteForWidth(quote: String, paint: TextPaint, width: Int): String {
        val explicit = quote.split('\n')
        if (explicit.size > 1 && explicit.maxOf { it.length } <= MAX_EXPLICIT_LINE_CHARS) return quote
        return explicit.joinToString("\n") { paragraph ->
            if (paragraph.length <= MAX_EXPLICIT_LINE_CHARS || paint.measureText(paragraph) <= width) {
                paragraph
            } else {
                wrapSoftParagraph(paragraph, paint, width)
            }
        }
    }

    private fun wrapSoftParagraph(paragraph: String, paint: TextPaint, maxWidth: Int): String {
        val fullWidth = paint.measureText(paragraph)
        if (fullWidth <= maxWidth) return paragraph
        val greedy = breakParagraph(paragraph, paint, maxWidth, maxWidth.toFloat())
        if (greedy.size <= 1) return paragraph
        val tail = greedy.last().trimEnd { it in TRAILING_BREAK_FORBIDDEN || it == ' ' }
        if (tail.length <= 2) {
            val target = (fullWidth / greedy.size + paint.textSize * 0.25f).coerceAtMost(maxWidth.toFloat())
            val balanced = breakParagraph(paragraph, paint, maxWidth, target)
            if (balanced.size <= greedy.size) return balanced.joinToString("\n")
        }
        return greedy.joinToString("\n")
    }

    private fun breakParagraph(
        text: String, paint: TextPaint, maxWidth: Int, targetWidth: Float,
    ): List<String> {
        val lines = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var count = paint.breakText(text, start, text.length, true, targetWidth, null)
            if (count <= 0) count = 1
            count = count.coerceAtMost(text.length - start)
            var guard = 0
            while (start + count < text.length && text[start + count] in TRAILING_BREAK_FORBIDDEN && guard++ < 4) {
                if (start + count + 1 <= text.length &&
                    paint.measureText(text, start, start + count + 1) <= maxWidth.toFloat()) {
                    count++
                } else if (count > 1) {
                    count--
                } else break
            }
            while (count > 1 && text[start + count - 1] in LEADING_BREAK_FORBIDDEN) count--
            while (count > 1 && paint.measureText(text, start, start + count) > maxWidth.toFloat()) count--
            lines.add(text.substring(start, start + count))
            start += count
        }
        return lines
    }

    private fun drawQuote(
        canvas: Canvas, quote: String, layout: StaticLayout, paint: TextPaint,
        quoteTop: Float, fontSize: Float,
    ) {
        canvas.save()
        canvas.translate(MARGIN, quoteTop)
        val end = quoteUnderlineEnd(quote)
        if (end >= 0) {
            val line = layout.getLineForOffset(end)
            val lineStart = layout.getLineStart(line)
            val start = maxOf(lineStart, end - 1)
            val left = layout.getLineLeft(line) + paint.measureText(quote, lineStart, start)
            val right = layout.getLineLeft(line) + paint.measureText(quote, lineStart, end + 1)
            val glyphBounds = Rect()
            paint.getTextBounds(quote, start, end + 1, glyphBounds)
            val baseline = layout.getLineBaseline(line).toFloat()
            val y = baseline + max(glyphBounds.bottom.toFloat(), 0f) + fontSize * 0.10f
            val underline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = ReadingCalendarStyle.highlight.toArgb()
                strokeWidth = fontSize * 0.14f
                strokeCap = Paint.Cap.ROUND
            }
            canvas.drawLine(left, y, right, y - 4f, underline)
        }
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildSourceLayout(reading: CalendarReading, width: Int): StaticLayout? {
        val text = viewpointBookLine(reading.book, reading.author)
        if (text.isBlank()) return null
        val paint = textPaint(Typeface.create(Typeface.SERIF, Typeface.NORMAL), SOURCE_MAX, ReadingCalendarStyle.ink.toArgb())
        var size = SOURCE_MAX
        while (size > SOURCE_MIN && paint.measureText(text) > width) {
            size -= 2f
            paint.textSize = size
        }
        paint.textSize = size
        return buildLayout(text, paint, width, Layout.Alignment.ALIGN_OPPOSITE, SOURCE_LINE_HEIGHT)
    }

    private fun buildLayout(
        text: String, paint: TextPaint, width: Int, alignment: Layout.Alignment, lineHeight: Float,
    ): StaticLayout {
        val metrics = paint.fontMetrics
        val natural = (metrics.descent - metrics.ascent + metrics.leading).coerceAtLeast(1f)
        val factor = (paint.textSize * lineHeight) / natural
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(alignment)
            .setLineSpacing(0f, factor)
            .setIncludePad(false)
            .build()
    }

    private fun textPaint(typeface: Typeface, size: Float, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        this.typeface = typeface
        textSize = size
        this.color = color
    }
}
