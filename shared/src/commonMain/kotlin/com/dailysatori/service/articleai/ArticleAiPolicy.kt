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

    /**
     * A foreign preview or source summary with readable prose is worth translating even though it is not a
     * full body. This threshold is independent from [isShort], which still decides summary/translation
     * planning for complete bodies. It stays labeled as a preview; one-line teasers remain manual.
     */
    fun autoTranslatable(): Boolean = readableForeignPreview()

    fun readableForeignPreview(): Boolean = markdown.isNotBlank() &&
        kind in setOf(ArticleBodyKind.PREVIEW, ArticleBodyKind.SOURCE_SUMMARY) &&
        language == ArticleLanguage.FOREIGN && units >= READABLE_PREVIEW_UNITS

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
        Regex("(?i)^<(?:!doctype|html)\\b").containsMatchIn(body)) return ArticleBody(ArticleBodyKind.ERROR_PAGE)
    val prose = body.replace(code, " ").replace(links) { if (it.value.startsWith("!")) " " else it.groupValues[1] }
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
        chinese > 0 && articleNeedsTranslation(body) -> ArticleLanguage.FOREIGN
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
 * Only a title with actual foreign prose needs a translated line. A short product or brand name reads
 * the same in Chinese, and forcing a translation for it would reject a perfectly good translation.
 */
fun articleTitleNeedsTranslation(title: String?): Boolean {
    val value = title?.trim().orEmpty()
    if (value.isEmpty() || analyzeArticleBody(value).language != ArticleLanguage.FOREIGN) return false
    // A short phrase such as "Library Reopens Today" is prose and needs a translated line. A single
    // token such as "GPT-5", "Kindo" or "macOS 26" is a product identifier that reads the same in Chinese.
    return words.findAll(value).take(2).count() >= 2 || kana.containsMatchIn(value) || hangul.containsMatchIn(value)
}

/** The normalized original title that title-aware reading tasks use as their identity. */
fun normalizedArticleTitle(title: String): String = title.trim().replace(whitespace, " ")

/**
 * Identity of the title a reading task covers: the normalized source-title fingerprint, or "" when no
 * translated title is needed. Tasks with the same body and identity may merge; different titles may not,
 * and a title edit must not inherit or overwrite another title's work.
 */
fun articleTitleKey(title: String?): String {
    val value = title?.trim().orEmpty()
    if (!articleTitleNeedsTranslation(value)) return ""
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
)

/** Foreign words that make a preview or source summary readable prose rather than a one-line teaser. */
private const val READABLE_PREVIEW_UNITS = 40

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
    val fixed = JSON_RESERVE + if (mode.summary) SUMMARY_RESERVE else 0
    if (fixed > limits.output) return null
    val titleTokens = title?.takeIf { it.isNotBlank() }?.let(::articleTokenEstimate) ?: 0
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
    // A translated title is requested once, with the first section, not once per section.
    var nextTitle = title
    while (rest.isNotBlank()) {
        val part = articleAiInput(rest, mode, limits, nextTitle) ?: return null
        inputs += mode to part.copy(partial = false)
        nextTitle = null
        rest = rest.substring(part.body.length).trimStart()
    }
    return inputs.takeIf { it.isNotEmpty() }
}

private fun completeArticlePrefix(body: String, limit: Int): String? {
    val chars = body.take(limit + 1)
    val fenced = code.findAll(body).map { it.range }.toList()
    val ends = Regex("""\n\s*\n|[。！？!?](?=\s|[^\p{ASCII}]|$)|\.(?=\s|$)""").findAll(chars)
    return ends.map { if (it.value.startsWith("\n")) it.range.first else it.range.last + 1 }
        .filter { end -> fenced.none { end in it } }
        .lastOrNull { articleTokenEstimate(body.substring(0, it)) <= limit }
        ?.let { body.substring(0, it).trimEnd() }
}
