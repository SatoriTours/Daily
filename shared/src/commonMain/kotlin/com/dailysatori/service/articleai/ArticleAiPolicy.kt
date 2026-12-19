package com.dailysatori.service.articleai

import com.dailysatori.service.externalfavorites.sha256Hex
import com.dailysatori.service.parser.articleNeedsTranslation

enum class ArticleBodyKind { BODY, SOURCE_SUMMARY, PREVIEW, MISSING, ERROR_PAGE, UNVERIFIED }
enum class ArticleLanguage { CHINESE, FOREIGN, UNCERTAIN }
enum class ArticleAiMode(val summary: Boolean, val translation: Boolean) {
    SUMMARY(true, false), TRANSLATION(false, true), BOTH(true, true),
}

data class ArticleBody(
    val kind: ArticleBodyKind,
    val markdown: String = "",
    val hash: String = "",
    val language: ArticleLanguage = ArticleLanguage.UNCERTAIN,
    val units: Int = 0,
) {
    val isShort: Boolean get() = units <= if (language == ArticleLanguage.FOREIGN) 150 else 300

    fun automatic(hasSummary: Boolean): ArticleAiMode? = when {
        kind == ArticleBodyKind.BODY -> readingMode(hasSummary)
        autoTranslatable() -> ArticleAiMode.TRANSLATION
        else -> null
    }

    fun autoTranslatable(): Boolean = markdown.isNotBlank() &&
        kind in setOf(ArticleBodyKind.PREVIEW, ArticleBodyKind.SOURCE_SUMMARY) && language == ArticleLanguage.FOREIGN

    fun readingMode(hasSummary: Boolean): ArticleAiMode? = when {
        language == ArticleLanguage.CHINESE && !isShort && !hasSummary -> ArticleAiMode.SUMMARY
        language == ArticleLanguage.FOREIGN && !isShort && !hasSummary -> ArticleAiMode.BOTH
        language == ArticleLanguage.FOREIGN -> ArticleAiMode.TRANSLATION
        else -> null
    }
}

private val code = Regex("(?ms)^ {0,3}(`{3,}|~{3,})[^\n]*\n.*?^ {0,3}\\1[ \t]*$|`+[^`\n]+`+")
private val links = Regex("!?\\[([^]\\n]*)]\\([^\\n)]*\\)")
private val noise = Regex(
    """(?im)^\s*(?:advertisement|广告|相关阅读|推荐阅读|share this article|subscribe to our newsletter)\s*[：:]?\s*$""",
)
private val errorPage = Regex(
    """(?im)^\s*(?:[#>*]+\s*)?(?:access denied|403 forbidden|404 not found|page not found|just a moment\.{0,3}|verify (?:that )?you are human|please verify you are human|enable javascript and cookies to continue|☁?\s*cloudflare|访问被拒绝|网页无法访问)\s*[.!！。]?\s*$""",
)
// Runs instead of single characters: one match per contiguous run keeps the Matcher count of a long
// body proportional to its runs, not to its characters (the settings history scan ran out of memory).
private val han = Regex("[\\p{IsHan}]+")
private val kana = Regex("[\\p{IsHiragana}\\p{IsKatakana}]+")
private val japaneseHanEvidence = Regex("運転|列車運休|(?:東京|新宿|渋谷|京都|大阪|博多)駅|駅(?:前|構内|弁|周辺)|[働込峠]方")
private val ambiguousHanEvidence = Regex("[駅働込沢辻峠畑咲]|国際|情報|発表")
private val hangul = Regex("[\\p{IsHangul}]+")
private val words = Regex("[\\p{L}\\p{M}]+(?:['’-][\\p{L}\\p{M}]+)*")
private val whitespace = Regex("\\s+")

private val newsCredit = Regex(
    """(?i)^(?:image|photo|picture|video)\s+(?:source|caption|credit)\b|^(?:图片来源|图片说明|图源|摄影)\s*[:：]""",
)
private val listMarkup = Regex("""^\s*(?:#{1,6}|>|[-*])\s+|[*_]{1,3}|<[^>]+>""")
private val htmlPage = Regex("(?i)^<(?:!doctype|html)\\b")

/** Clean the display/AI input, never the stored source. */
fun cleanNewsExcerpt(value: String?, title: String?): String? {
    val source = value?.trim()?.takeUnless(htmlPage::containsMatchIn) ?: return null
    fun plain(line: String) = line.replace(links) { if (it.value.startsWith("!")) "" else it.groupValues[1] }
        .replace(listMarkup, "").trim()
    val heading = normalizedArticleTitle(plain(title.orEmpty()))
    val lines = source.lineSequence().map { plain(it) }.filterNot {
        normalizedArticleTitle(it).equals(heading, ignoreCase = true) || newsCredit.containsMatchIn(it) || noise.matches(it)
    }
    return lines.joinToString("\n").trim().takeIf(String::isNotBlank)
        ?.takeUnless { analyzeArticleBody(it).kind == ArticleBodyKind.ERROR_PAGE }
}

/**
 * [analyzeIncomplete] keeps the origin kind but still derives text, language and fingerprint so a
 * preview the user explicitly asked to process can be queued, cached and displayed as its own version.
 */
fun analyzeArticleBody(
    value: String?,
    origin: ArticleBodyKind = ArticleBodyKind.BODY,
    analyzeIncomplete: Boolean = false,
): ArticleBody {
    if (origin != ArticleBodyKind.BODY && !analyzeIncomplete) return ArticleBody(origin)
    val body = value.orEmpty().replace("\r\n", "\n").replace('\uFEFF', ' ').replace(noise, "").trim()
    if (body.isEmpty()) return ArticleBody(ArticleBodyKind.MISSING)
    if (errorPage.containsMatchIn(body.take(1400)) && body.length < 3000 ||
        htmlPage.containsMatchIn(body)) return ArticleBody(ArticleBodyKind.ERROR_PAGE)
    val languageBody = withoutPublisherSummaryLabels(body)
    val prose = languageBody.replace(code, " ").replace(links) { if (it.value.startsWith("!")) " " else it.groupValues[1] }
        .replace(Regex("""(?i)https?://\S+|<[^>\n]+>|&[a-zA-Z]+;"""), " ")
    val chinese = countCharacters(han, prose)
    val japanese = countCharacters(kana, prose)
    val korean = countCharacters(hangul, prose)
    val other = wordStats(prose.replace(han, " ").replace(kana, " ").replace(hangul, " "))
    val otherLetters = other.letters
    val language = when {
        japanese > 0 && (japanese >= 2 || japanese * 8 >= chinese) && japanese * 7 >= chinese -> ArticleLanguage.FOREIGN
        korean > 0 && korean * 2 >= chinese -> ArticleLanguage.FOREIGN
        chinese > 0 && japaneseHanEvidence.containsMatchIn(prose) &&
            (chinese <= 20 || japaneseHanEvidence.matchesAtLeast(prose, 2)) &&
            otherLetters <= chinese * 3 -> ArticleLanguage.FOREIGN
        other.count == 0 && (japanese > 0 || korean > 0 ||
            chinese <= 20 && ambiguousHanEvidence.containsMatchIn(prose)) -> ArticleLanguage.UNCERTAIN
        chinese > 0 && articleNeedsTranslation(languageBody) -> ArticleLanguage.FOREIGN
        chinese > 0 && (other.count == 0 || chinese * 3 >= otherLetters && chinese >= other.count * 2) ->
            ArticleLanguage.CHINESE
        other.count > 0 && (chinese == 0 || otherLetters >= chinese * 5) -> ArticleLanguage.FOREIGN
        else -> ArticleLanguage.UNCERTAIN
    }
    val kind = if (origin == ArticleBodyKind.BODY) ArticleBodyKind.BODY else origin
    return ArticleBody(kind, body, sha256Hex(fingerprintText(body)), language,
        chinese + other.count + countWords(prose.replace(han, " ").replace(Regex("[^ぁ-ヿ가-힣]+"), " ")))
}

/** Characters of every run, counted by code point so a supplementary-plane character stays one unit. */
private fun countCharacters(runs: Regex, value: String): Int {
    var total = 0
    for (run in runs.findAll(value)) total += run.value.codePointLength()
    return total
}

private fun countWords(value: String): Int {
    var total = 0
    for (word in words.findAll(value)) total++
    return total
}

private data class WordStats(val count: Int, val letters: Int)

/** Word count and letter count in one pass; the word list itself is never materialised. */
private fun wordStats(value: String): WordStats {
    var count = 0
    var letters = 0
    for (word in words.findAll(value)) {
        count++
        letters += word.value.length
    }
    return WordStats(count, letters)
}

/** Stops at [minimum] matches instead of counting every match in a long body. */
private fun Regex.matchesAtLeast(value: String, minimum: Int): Boolean {
    var found = 0
    var index = 0
    while (found < minimum) {
        val match = find(value, index) ?: return false
        found++
        index = match.range.last + 1
    }
    return true
}

private fun String.codePointLength(): Int {
    var length = 0
    var index = 0
    while (index < this.length) {
        index += if (this[index].code in HIGH_SURROGATE && index + 1 < this.length &&
            this[index + 1].code in LOW_SURROGATE) 2 else 1
        length++
    }
    return length
}

private val HIGH_SURROGATE = 0xD800..0xDBFF
private val LOW_SURROGATE = 0xDC00..0xDFFF

/**
 * Bounds of a publisher-written summary the reader may show instead of a paid local summary. The lower
 * bound only rejects fragments; a one-line summary of a few words is still a summary.
 */
const val PUBLISHER_SUMMARY_MIN_CHARS = 6
const val PUBLISHER_SUMMARY_MAX_CHARS = 500

/** An explicitly marked section may be longer than a description; it is read as it was written. */
const val PUBLISHER_SUMMARY_INLINE_MAX_CHARS = 1200

/**
 * Provenance of a summary. Only text with an explicit meaning is ever treated as one: a dedicated
 * summary element, a trusted upstream summary field, or a section the publisher marked as a summary.
 * An ordinary description or lead has no origin here and is never inferred into a summary.
 */
enum class PublisherSummaryOrigin {
    /** A dedicated summary element or an upstream summary field; it must not quote the article body. */
    EXPLICIT_FIELD,

    /** A section the publisher marked inside the body: it may quote the body as a small part of it. */
    MARKED_IN_SECTION,

    /** A marked summary that is the entry's only text, so quoting it is expected. */
    MARKED_ONLY_TEXT,
}

/** Stored provenance values of [RemoteArticle.summarySource]. */
const val PUBLISHER_SUMMARY_SOURCE_ATOM = "atom_summary"
const val PUBLISHER_SUMMARY_SOURCE_IN_BODY = "marked_in_body"
const val PUBLISHER_SUMMARY_SOURCE_ONLY_TEXT = "marked_only"

/** The publisher marked the summary inside the description while a separate body also exists. */
const val PUBLISHER_SUMMARY_SOURCE_MARKED_DESCRIPTION = "marked_in_description"

/**
 * A verbatim excerpt stays a summary only while it stays a minority of the article it summarises.
 * Short briefs can quote a large part of themselves, but a marked block that covers most of the text
 * is that text, not a summary of it.
 */
private const val PUBLISHER_SUMMARY_MAX_BODY_SHARE = 60

/** Tail markers of a teaser: an ellipsis, or a "read more" call to action the publisher cut off. */
private val publisherSummaryTeaserTail = Regex(
    """(?i)(?:…+|\.{3,}|(?:\[|\b)(?:read more|continue reading|阅读全文|阅读更多|查看全文)(?:[\]）】»›]|\b).*)\s*$""",
)

/** Whitespace-normalized form used for every comparison, so line wrapping never changes a decision. */
fun publisherSummaryPlain(value: String): String =
    value.replace('\uFEFF', ' ').replace(whitespace, " ").trim()

/** True when the text ends in an ellipsis or a "read more" call to action, i.e. it was cut off. */
internal fun summaryEndsTruncated(text: String): Boolean = publisherSummaryTeaserTail.containsMatchIn(text)

/**
 * A summary the publisher wrote and marked in the text itself: "TL;DR", "摘要", "总结", "Summary",
 * either inline after the marker or in the section right below it. Only a marker that owns its own
 * line (or introduces the summary with a separator) counts, so prose that merely mentions a summary
 * product never matches. [origin] decides whether quoting the surrounding text is acceptable: an
 * explicitly marked section may, an ordinary description may not.
 */
internal fun markedPublisherSummary(
    text: String,
    title: String?,
    origin: PublisherSummaryOrigin,
    maxChars: Int = PUBLISHER_SUMMARY_MAX_CHARS,
): String? {
    val lines = text.replace("\r\n", "\n").split('\n')
    for ((index, raw) in lines.withIndex()) {
        val marker = markedSummaryMarker.find(raw.trimEnd()) ?: continue
        val separator = marker.groupValues[1]
        val tail = marker.groupValues[2].trim().trim('*', '_', ' ', '\t')
        // A summary may follow the marker on the same line, but only behind a separator; a tail that is
        // really a generation parameter ("Size: 320 words", "字数：320") introduces the section below.
        if (tail.isNotEmpty() && separator.isNotEmpty()) {
            usablePublisherSummary(tail, text, title, origin, maxChars)?.let { return it }
        }
        if (tail.isNotEmpty() && separator.isEmpty() && !summaryParameterLine.matches(tail)) continue
        val section = markedSummarySection(lines, index + 1, maxChars) ?: continue
        usablePublisherSummary(section, text, title, origin, maxChars)?.let { return it }
    }
    return null
}

/**
 * "TL;DR", "TL;DR:", "**摘要**", "Summary — …". The marker must be its own word at the start of a
 * line; a line that keeps talking after it is prose and is rejected before any text is taken.
 */
private val markedSummaryMarker = Regex(
    """(?im)^[ \t]{0,3}(?:#{1,6}[ \t]+)?(?:[*_]{1,2})?[ \t]*""" +
        """(?:tl[ \t]*[;:]?[ \t]*dr\b|内容摘要|摘要要点|摘要|总结|summary)""" +
        """[ \t]*(?:[*_]{1,2})?[ \t]*([:：\-–—|])?[ \t]*(.*)$""",
)

/**
 * Lines that state how the summary itself was produced ("Size: 3 sentences", "字数：320"). They are
 * generation parameters, not summary text, and are only skipped while they are the first line under
 * the marker, never inside the summary.
 */
private val summaryParameterLine = Regex(
    """(?i)^\**(?:size|length|words?|word count|reading time|tokens?|max(?:imum)? (?:words?|tokens?)|字数|长度|全文|篇幅)\**\s*[:：].{0,32}$""",
)

/** Publisher labels and summary-length parameters are not prose. Keep the source text untouched. */
internal fun withoutPublisherSummaryLabels(markdown: String): String {
    if (!markedSummaryMarker.containsMatchIn(markdown)) return markdown
    var afterMarker = false
    return markdown.lineSequence().joinToString("\n") { line ->
        val marker = markedSummaryMarker.matchEntire(line.trimEnd())
        val tail = marker?.groupValues?.get(2)?.trim().orEmpty()
        val parameter = afterMarker && summaryParameterLine.matches(line.trim())
        if (line.isNotBlank()) afterMarker = marker != null && (tail.isEmpty() || summaryParameterLine.matches(tail))
        when {
            parameter || marker != null && afterMarker -> ""
            marker != null && marker.groupValues[1].isNotEmpty() -> tail
            else -> line
        }
    }
}

private val markedSummaryHeading = Regex("""^#{1,6}\s""")

/**
 * The run of lines directly under the marker, stopped by a blank line or by the next heading. A
 * section that keeps growing past [maxChars] is refused instead of being silently cut, so no valid
 * summary content is ever deleted to fit a bound.
 */
private fun markedSummarySection(lines: List<String>, from: Int, maxChars: Int): String? {
    val collected = StringBuilder()
    for (index in from until lines.size) {
        val line = lines[index].trim()
        if (line.isEmpty() || markedSummaryHeading.containsMatchIn(line)) {
            if (collected.isNotEmpty()) break else continue
        }
        if (collected.isEmpty() && summaryParameterLine.matches(line)) continue
        if (collected.isNotEmpty()) collected.append('\n')
        collected.append(line)
        if (collected.length > maxChars) return null
    }
    return collected.toString().trim().takeIf(String::isNotEmpty)
}

/**
 * The summary this device may show without a paid request, or null when the text is not a summary.
 *
 * No language is required or preferred: a Chinese or an English published summary is reading material
 * exactly the same way, and neither costs a local request. The publisher language marker is never
 * trusted, and the text itself must be bounded in length, free of truncation markers, and must not be
 * the article itself. A description that repeats the article's own opening is a lead, not a summary;
 * only an excerpt the publisher marked inline survives that test, because it is a small part of the body.
 */
fun usablePublisherSummary(
    summary: String?,
    body: String,
    title: String? = null,
    origin: PublisherSummaryOrigin = PublisherSummaryOrigin.EXPLICIT_FIELD,
    maxChars: Int = PUBLISHER_SUMMARY_MAX_CHARS,
): String? {
    val candidate = summary?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val plain = publisherSummaryPlain(candidate)
    if (plain.length !in PUBLISHER_SUMMARY_MIN_CHARS..maxChars) return null
    val plainBody = publisherSummaryPlain(body)
    // A dedicated summary element may be the entry's only text; a body section cannot be.
    if (plainBody.isEmpty()) return candidate.takeIf {
        origin == PublisherSummaryOrigin.EXPLICIT_FIELD && !summaryEndsTruncated(plain)
    }
    if (plain.equals(plainBody, ignoreCase = true)) return null
    if (summaryEndsTruncated(plain)) return null
    val plainTitle = publisherSummaryPlain(title.orEmpty())
    if (plainTitle.isNotEmpty() && plain.startsWith(plainTitle) && plain.length <= plainTitle.length + 8) return null
    val copiedFromBody = plainBody.contains(plain, ignoreCase = true)
    // A description that repeats the article's own opening is a lead, not a summary of it. Only a
    // section the publisher marked may quote the body; inside a longer body it must stay a small part
    // of it and must not be its opening, so the article can never be relabelled as its own summary.
    if (copiedFromBody && origin == PublisherSummaryOrigin.EXPLICIT_FIELD) return null
    if (copiedFromBody && origin == PublisherSummaryOrigin.MARKED_IN_SECTION) {
        if (plainBody.startsWith(plain, ignoreCase = true)) return null
        if (plain.length * 100 >= plainBody.length * PUBLISHER_SUMMARY_MAX_BODY_SHARE) return null
    }
    if (plain.none(Char::isLetterOrDigit)) return null
    return candidate
}

/** A dedicated summary element or upstream summary field: explicit meaning, never a copy of the body. */
fun dedicatedPublisherSummary(summary: String?, body: String, title: String? = null): String? =
    usablePublisherSummary(summary, body, title, PublisherSummaryOrigin.EXPLICIT_FIELD, PUBLISHER_SUMMARY_MAX_CHARS)

/** Upper bound that belongs to one provenance: marked sections may be longer than a summary field. */
fun publisherSummaryMaxChars(origin: PublisherSummaryOrigin): Int = when (origin) {
    PublisherSummaryOrigin.EXPLICIT_FIELD -> PUBLISHER_SUMMARY_MAX_CHARS
    PublisherSummaryOrigin.MARKED_IN_SECTION -> PUBLISHER_SUMMARY_INLINE_MAX_CHARS
    PublisherSummaryOrigin.MARKED_ONLY_TEXT -> PUBLISHER_SUMMARY_MAX_CHARS
}

/**
 * Only a title with actual foreign prose needs a translated line. A short product or brand name reads
 * the same in Chinese, and forcing a translation for it would reject a perfectly good translation.
 */
fun articleTitleNeedsTranslation(title: String?, standalone: Boolean = false): Boolean {
    val value = title?.trim().orEmpty()
    if (value.isEmpty() || analyzeArticleBody(value).language != ArticleLanguage.FOREIGN) return false
    // A short phrase such as "Library Reopens Today" is prose and needs a translated line. A single
    // token such as "GPT-5", "Kindo" or "macOS 26" is a product identifier that reads the same in Chinese.
    return words.findAll(value).take(2).count() >= 2 || kana.containsMatchIn(value) ||
        hangul.containsMatchIn(value) || japaneseHanEvidence.containsMatchIn(value) ||
        standalone && words.matches(value) && value.any(Char::isLowerCase)
}

/** The normalized original title that title-aware reading tasks use as their identity. */
fun normalizedArticleTitle(title: String): String = title.trim().replace(whitespace, " ")

/**
 * Identity of the title a reading task covers: the normalized source-title fingerprint, or "" when no
 * translated title is needed. Tasks with the same body and identity may merge; different titles may not,
 * and a title edit must not inherit or overwrite another title's work.
 */
fun articleTitleKey(title: String?, standalone: Boolean = false): String {
    val value = title?.trim().orEmpty()
    if (!articleTitleNeedsTranslation(value, standalone)) return ""
    return sha256Hex(normalizedArticleTitle(value))
}

/** A stored display title is usable when it is not itself a foreign prose title. */
fun isUsableTranslatedTitle(title: String?): Boolean =
    !title.isNullOrBlank() && !articleTitleNeedsTranslation(title)

/** A foreign prose title needs its own translated line unless a Chinese display title is already stored. */
fun articleDisplayTitleNeedsTranslation(sourceTitle: String?, storedTitle: String?): Boolean =
    articleTitleNeedsTranslation(sourceTitle) && !isUsableTranslatedTitle(storedTitle)

/** A preview or unverified snapshot still carries paragraphs the user may explicitly process. */
fun ArticleBody.manualProcessable(): Boolean =
    markdown.isNotBlank() && (kind == ArticleBodyKind.BODY || kind == ArticleBodyKind.PREVIEW ||
        kind == ArticleBodyKind.SOURCE_SUMMARY || kind == ArticleBodyKind.UNVERIFIED)

private fun fingerprintText(body: String): String = buildString {
    var offset = 0
    code.findAll(body).forEach { block ->
        append(body.substring(offset, block.range.first).replace(whitespace, " "))
        append(block.value) // Changes in code indentation can change meaning.
        offset = block.range.last + 1
    }
    append(body.substring(offset).replace(whitespace, " "))
}.trim()

data class ArticleModelLimits(val context: Int, val output: Int)
data class ArticleAiInput(
    val body: String,
    val partial: Boolean,
    val estimatedTokens: Int,
    val maxOutput: Int,
    /** Source title, present only when the same request must also return its translation. */
    val title: String? = null,
    /** Original whitespace preceding this section, used only to join translated sections. */
    internal val separatorBefore: String = "",
)

private const val ARTICLE_HARD_LIMIT = 12_000
private const val PROMPT_RESERVE = 1024
private const val SUMMARY_RESERVE = 768
private const val JSON_RESERVE = 128

// No matching tokenizer ships in the app. Byte length conservatively bounds byte-level tokenizers.
fun articleTokenEstimate(value: String): Int = value.encodeToByteArray().size

fun articleAiInput(
    body: String,
    mode: ArticleAiMode,
    limits: ArticleModelLimits,
    title: String? = null,
): ArticleAiInput? {
    val titleTokens = title?.takeIf { it.isNotBlank() }?.let(::articleTokenEstimate) ?: 0
    val fixed = JSON_RESERVE + (if (mode.summary) SUMMARY_RESERVE else 0) + titleTokens * 2
    if (fixed > limits.output) return null
    // Translation may grow (Chinese UTF-8, escaping, preserved Markdown). Reserve twice the input.
    val limit = minOf(ARTICLE_HARD_LIMIT,
        (limits.context - PROMPT_RESERVE - fixed - titleTokens) / if (mode.translation) 3 else 1,
        if (mode.translation) (limits.output - fixed) / 2 else ARTICLE_HARD_LIMIT)
    if (limit <= 0) return null
    val tokens = articleTokenEstimate(body)
    val prefix = if (tokens <= limit) body else completeArticlePrefix(body, limit) ?: return null
    val used = articleTokenEstimate(prefix)
    return ArticleAiInput(prefix, tokens > limit, used + titleTokens,
        fixed + if (mode.translation) used * 2 else 0, title?.takeIf { it.isNotBlank() })
}

/** Partition an over-budget document without treating a valid prefix as a full translation. */
internal fun articleReadingInputs(
    body: String,
    mode: ArticleAiMode,
    limits: ArticleModelLimits,
    title: String? = null,
): List<Pair<ArticleAiMode, ArticleAiInput>>? {
    articleAiInput(body, mode, limits, title)?.takeUnless { it.partial }?.let { return listOf(mode to it) }
    val inputs = mutableListOf<Pair<ArticleAiMode, ArticleAiInput>>()
    var rest = body
    var separator = ""
    // A translated title is requested once, with the first section, not once per section.
    var nextTitle = title
    while (rest.isNotBlank()) {
        val part = articleAiInput(rest, mode, limits, nextTitle) ?: return null
        inputs += mode to part.copy(partial = false, separatorBefore = separator)
        nextTitle = null
        rest = rest.substring(part.body.length)
        separator = rest.takeWhile(Char::isWhitespace)
        rest = rest.drop(separator.length)
    }
    return inputs.takeIf { it.isNotEmpty() }
}

private val paragraphBreak = Regex("""\r?\n[ \t]*(?:\r?\n[ \t]*)+""")
private val sentenceEnd = Regex("""[。！？!?](?=\s|[^\p{ASCII}]|$)|\.(?=\s|$)""")
private val numberedLine = Regex("""(?m)^[ \t]*[0-9]+\.(?=\s|$)""")

private fun completeArticlePrefix(body: String, limit: Int): String? {
    fun fits(end: Int) = end <= limit && articleTokenEstimate(body.substring(0, end)) <= limit
    val protected = code.findAll(body).takeWhile { it.range.first <= limit }.map { it.range }.toList()
    val paragraph = paragraphBreak.findAll(body).map { it.range.first }.takeWhile(::fits)
        .lastOrNull { end -> end > 0 && protected.none { end in it } }
    if (paragraph != null) return body.substring(0, paragraph).trimEnd().takeIf(String::isNotEmpty)

    // No full paragraph fits. Do not end a fragment at the period in a line-leading number.
    val markers = numberedLine.findAll(body).takeWhile { it.range.first <= limit }.map { it.range.last }.toSet()
    return sentenceEnd.findAll(body).map { it.range.last }.takeWhile { fits(it + 1) }
        .lastOrNull { stop -> stop !in markers && protected.none { stop in it } }
        ?.let { body.substring(0, it + 1).trimEnd() }
}
