package com.dailysatori.ui.feature.book

import android.icu.util.Calendar
import android.icu.util.ChineseCalendar
import java.time.LocalDate
import java.time.ZoneId

// Prefer punctuation, then a word boundary near the middle of a short couplet.
// Longer prose and mixed scripts keep Compose's normal line breaking and font fallback.
internal fun quoteLines(text: String, boundaries: List<Int>): String {
    if (text.length !in 9..28 || boundaries.isEmpty() || '\n' in text || text.any { it.isSurrogate() }) return text
    val punctuation = "，。！？、；：,.!?"
    val breaks = mutableListOf<Int>()
    var start = 0
    while (text.length - start > 8) {
        val end = minOf(start + 8, text.length - 3)
        val choices = boundaries.filter { it in (start + 3)..end && text[it] !in punctuation }
        val ideal = start + (text.length - start) / ((text.length - start + 7) / 8)
        start = choices.lastOrNull { text[it - 1] in punctuation }
            ?: choices.minByOrNull { kotlin.math.abs(it - ideal) } ?: return text
        breaks.add(start)
    }
    return buildString {
        text.forEachIndexed { index, c ->
            if (index in breaks) append('\n')
            append(c)
        }
    }
}

internal fun lunarDate(date: LocalDate): String {
    val calendar = ChineseCalendar()
    calendar.timeInMillis = date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    return lunarLabel(calendar[Calendar.MONTH], calendar[Calendar.DAY_OF_MONTH], calendar[Calendar.IS_LEAP_MONTH] == 1)
}

internal fun lunarLabel(month: Int, day: Int, leap: Boolean): String {
    val monthName = "正二三四五六七八九十冬腊"[month]
    val dayName = when (day) {
        10 -> "初十"
        20 -> "二十"
        30 -> "三十"
        else -> "初十廿"[day / 10].toString() + "一二三四五六七八九"[day % 10 - 1]
    }
    return "农历" + (if (leap) "闰" else "") + monthName + "月" + dayName
}

private val previewFenceBlock = Regex("(?s)```.*?```|~~~.*?~~~")
private val previewFenceLine = Regex("^\\s*(?:```|~~~).*")
private val previewImage = Regex("!\\[[^\\]]*]\\([^)]*\\)")
private val previewLink = Regex("\\[([^\\]]+)]\\([^)]*\\)")
private val previewHtmlTag = Regex("<[^>]+>")
private val previewRule = Regex("^(?:[-*_]\\s*){3,}$")
private val previewHeading = Regex("^#{1,6}\\s*")
private val previewQuoteMark = Regex("^>\\s*")
private val previewListMarker = Regex("^(?:[-*+]|\\d+[.)])\\s+")
private val previewItalic = Regex("(?<![A-Za-z0-9])_([^_\\n]+)_(?![A-Za-z0-9])")
private val previewSpaces = Regex("\\s+")

internal fun viewpointPreview(
    title: String, content: String, maxChars: Int = 72, leadingQuote: String = "",
): String {
    if (maxChars <= 0) return ""
    val cleanTitle = markdownPlainText(title)
    val text = stripLeadingCoverQuote(
        stripRepeatedPreviewTitle(markdownPlainText(content), cleanTitle),
        leadingQuote, cleanTitle,
    )
    if (text.isBlank()) return ""
    val sentences = splitPreviewSentences(text)
    if (sentences.isEmpty()) return ""
    val first = sentences.first()
    if (first.length > maxChars) return truncatePreviewSentence(first, maxChars)
    val preview = StringBuilder(first)
    val second = sentences.getOrNull(1)
    if (second != null) {
        if (preview.length + second.length <= maxChars) {
            preview.append(second)
        } else {
            val remaining = maxChars - preview.length
            if (remaining >= minOf(16, maxChars / 2)) preview.append(truncatePreviewSentence(second, remaining))
        }
    }
    return preview.toString().trim()
}

private fun markdownPlainText(content: String): String {
    val withoutBlocks = previewFenceBlock.replace(content.replace("\r\n", "\n"), "\n")
    val lines = withoutBlocks.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { line ->
            if (previewRule.matches(line)) return@map ""
            previewImage.replace(line, "")
                .let { previewLink.replace(it, "$1") }
                .replace(previewHtmlTag, "")
                .replace(previewHeading, "")
                .replace(previewQuoteMark, "")
                .replace(previewListMarker, "")
                .replace(previewFenceLine, "")
                .replace("**", "")
                .replace("__", "")
                .let { previewItalic.replace(it, "$1") }
                .replace("~~", "")
                .replace("`", "")
                .replace("*", "")
                .trim()
        }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.isEmpty()) return ""
    val raw = lines.joinToString("\n")
    val cleaned = raw.lines().joinToString("\n") { previewSpaces.replace(it, " ").trim() }
    return cleaned
}

private fun stripRepeatedPreviewTitle(text: String, title: String): String {
    if (title.isBlank()) return previewSpaces.replace(compactPreviewLines(text), " ").trim()
    val variants = listOf(title.trim(), title.trimEnd('。', '！', '？', '：', ':', '，', ',', '；', ';'))
        .filter { it.isNotBlank() }.distinct()
    var remaining = text.trim()
    val separators = "：:，,。；;、—-_·|"
    var changed = true
    while (changed) {
        changed = false
        for (variant in variants) {
            if (!remaining.startsWith(variant)) continue
            val rest = remaining.substring(variant.length)
            if (rest.isBlank()) return ""
            if (rest.first().isWhitespace() || rest.first() in separators) {
                remaining = rest.trimStart { it.isWhitespace() || it in separators }
                changed = true
                break
            }
        }
    }
    return previewSpaces.replace(compactPreviewLines(remaining), " ").trim()
}

private fun compactPreviewLines(text: String): String =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        .fold(StringBuilder()) { builder, line ->
            if (builder.isNotEmpty() && builder.last().isPreviewAsciiWord() && line.first().isPreviewAsciiWord()) builder.append(' ')
            builder.append(line)
        }.toString()

private fun Char.isPreviewAsciiWord(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

private fun splitPreviewSentences(text: String): List<String> {
    val result = mutableListOf<String>()
    var start = 0
    var index = 0
    while (index < text.length) {
        if (text[index] in "。！？!?") {
            var end = index + 1
            while (end < text.length && (text[end] in "。！？!?" || text[end] in "”’」』）》)\"'")) end++
            result.add(text.substring(start, end).trim())
            start = end
            index = end
        } else index++
    }
    if (start < text.length) result.add(text.substring(start).trim())
    return result.filter { it.isNotEmpty() }
}

private fun stripLeadingCoverQuote(text: String, quote: String, title: String): String {
    if (text.isBlank() || quote.isBlank()) return text
    val cleanQuote = compactPreviewLines(markdownPlainText(quote))
    if (cleanQuote.isBlank()) return text
    val variants = listOf(cleanQuote, stripRepeatedPreviewTitle(cleanQuote, title))
        .filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
    var remaining = text
    for (variant in variants) {
        if (!remaining.startsWith(variant)) continue
        val rest = remaining.substring(variant.length)
        if (rest.isBlank()) return ""
        val core = variant.trimEnd('”', '’', '」', '』', '）', ')', '"', '\'')
        val endsSentence = core.endsWithSentenceEnd()
        if (endsSentence || rest.first().isWhitespace() || rest.first() in "：:，,。；;、—-_·|") {
            remaining = rest.trimStart { it.isWhitespace() || it in "：:，,。；;、—-_·|" }
            break
        }
    }
    return remaining
}

private fun truncatePreviewSentence(sentence: String, maxChars: Int): String {
    if (sentence.length <= maxChars) return sentence
    if (maxChars == 1) return "…"
    val window = sentence.take(maxChars - 1)
    val boundary = window.indices.lastOrNull {
        window[it] in "，；：、,;:" && it >= (maxChars - 1) / 2
    }
    if (boundary != null) return window.take(boundary).trimEnd() + "…"
    var cut = sentence.take(maxChars - 1)
    if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut = cut.dropLast(1)
    return cut.trimEnd() + "…"
}

internal data class ViewpointCoverText(val quote: String, val preview: String)

internal class DailyWisdomQuoteIndex private constructor(private val quotesByBook: Map<String, List<String>>) {
    fun find(book: String, title: String): String? {
        val key = normalizeCoverBook(book)
        val shortTitle = normalizeCoverTitle(title)
        if (shortTitle.length < 4) return null
        return quotesByBook[key].orEmpty().filter { it.contains(shortTitle) }.singleOrNull()
    }

    companion object {
        val Empty = DailyWisdomQuoteIndex(emptyMap())

        fun from(entries: List<WisdomEntry>): DailyWisdomQuoteIndex {
            if (entries.isEmpty()) return Empty
            return DailyWisdomQuoteIndex(
                entries.groupBy({ normalizeCoverBook(it.book) }) { it.quote.trim() }
                    .mapValues { (_, quotes) -> quotes.distinct() }
            )
        }
    }
}

// 出处：《六祖坛经·机缘品》行思问句；不拼接后文“圣谛尚不为，何阶级之有？”。
private val curatedCoverQuotes = mapOf(
    "禅宗公案" to mapOf("不落阶级" to "当何所务，即不落阶级？"),
    "六祖坛经" to mapOf("不落阶级" to "当何所务，即不落阶级？"),
)

private val contextDependentStarts = listOf(
    "这", "那", "它", "他", "她", "其", "此", "该", "这些", "那些", "这种", "那种", "这样", "那样", "如此",
    "因此", "所以", "但是", "但", "不过", "然而", "于是", "而且", "并且", "因为", "由于", "如果", "假如",
    "虽然", "尽管", "只要", "只有", "即使", "无论", "不论", "或者", "或是", "而", "却", "也", "还", "就",
    "才", "便", "即", "则", "总之", "换句话说", "换言之", "例如", "比如", "譬如", "可见", "由此", "从而",
    "进而", "同时", "此外", "另外", "相反", "否则", "不然", "一方面", "另一方面",
)

internal fun viewpointCoverText(
    book: String, title: String, content: String,
    wisdomIndex: DailyWisdomQuoteIndex = DailyWisdomQuoteIndex.Empty,
): ViewpointCoverText {
    val cleanTitle = title.trim()
    val sourced = wisdomIndex.find(book, cleanTitle)
        ?: curatedCoverQuotes[normalizeCoverBook(book)]?.get(normalizeCoverTitle(cleanTitle))
    val extracted = if (sourced == null && cleanTitle.isNotEmpty() && !isCompleteViewpointTitle(cleanTitle)) {
        viewpointSentenceFromContent(cleanTitle, content)
    } else null
    val quote = sourced ?: extracted ?: cleanTitle
    val preview = if (extracted != null) {
        previewAfterExtractedQuote(cleanTitle, content, extracted)
    } else {
        viewpointPreview(cleanTitle, content, leadingQuote = quote)
    }
    return ViewpointCoverText(quote, preview)
}

private fun normalizeCoverBook(book: String): String =
    book.trim().removePrefix("《").removeSuffix("》").trim()

private fun normalizeCoverTitle(title: String): String =
    title.trim().trim('“', '”', '「', '」', '『', '』', '"').trimEnd(
        '。', '！', '？', '!', '?', '：', ':', '，', ',', '；', ';',
    ).trim()

private fun isCompleteViewpointTitle(title: String): Boolean {
    if (title.isEmpty()) return false
    val core = title.trimEnd('”', '’', '」', '』', '）', ')', '"', '\'')
    return core.length >= 8 || core.endsWithSentenceEnd()
}

private fun String.endsWithSentenceEnd(): Boolean = lastOrNull()?.let { it in "。！？!?" } == true

private fun coverContentPlain(title: String, content: String): String {
    val lines = markdownPlainText(content).lines().map { it.trim() }.filter { it.isNotEmpty() }
        .toMutableList()
    val normalizedTitle = normalizeCoverTitle(title)
    while (lines.size > 1 && normalizeCoverTitle(lines.first()) == normalizedTitle) lines.removeAt(0)
    return compactPreviewLines(lines.joinToString("\n"))
}

private fun viewpointSentenceFromContent(title: String, content: String): String? {
    val plain = coverContentPlain(title, content)
    if (plain.isBlank()) return null
    val candidates = splitPreviewSentences(plain).filter { sentence ->
        val core = sentence.trimEnd('”', '’', '」', '』', '）', ')', '"', '\'')
        core.length >= 6 && core.endsWithSentenceEnd() &&
            contextDependentStarts.none { sentence.startsWith(it) }
    }
    return candidates.firstOrNull { it.length <= 44 }
        ?: candidates.firstOrNull { it.length <= 64 }
}

private fun previewAfterExtractedQuote(title: String, content: String, quote: String): String {
    val sentences = splitPreviewSentences(coverContentPlain(title, content))
    val index = sentences.indexOf(quote)
    if (index < 0) return viewpointPreview(title, content, leadingQuote = quote)
    val remainder = sentences.drop(index + 1).joinToString("")
    if (remainder.isBlank()) return ""
    return viewpointPreview(title, remainder, leadingQuote = quote)
}
