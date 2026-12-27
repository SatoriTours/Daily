package com.dailysatori.service.externalfavorites

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

private val githubRepoName = Regex("""[A-Za-z0-9-]+/[A-Za-z0-9_.-]+""")
private const val githubBase = "https://github.com/"
private const val rawBase = "https://raw.githubusercontent.com/"
private const val projectSourceMarker = "<!-- daily-github-project -->\n"

fun githubProjectName(url: String?): String? {
    val canonical = url?.trim()?.trimEnd('/') ?: return null
    if (!isGitHubRepositoryUrl(canonical)) return null
    return canonical.removePrefix(githubBase).takeIf {
        githubRepoName.matches(it) && it.substringAfter('/') !in setOf(".", "..")
    }
}

internal data class GitHubProject(val name: String, val description: String, val readme: String, val original: String) {
    val aiText: String get() = listOf(description, readme.take(10_000)).filter(String::isNotBlank).joinToString("\n\n")
}

internal fun String?.isSavedGitHubProject(): Boolean = this?.startsWith(projectSourceMarker) == true

fun githubProjectPreview(markdown: String?): String? = githubProjectPreviews(markdown).firstOrNull()

fun githubProjectPreviews(markdown: String?): List<String> = markdown?.takeIf { it.isSavedGitHubProject() }
    ?.let(::githubProjectWithoutAiFeatures)
    ?.removePrefix(projectSourceMarker)?.lineSequence()?.filter(String::isNotBlank)
    ?.takeWhile { it.startsWith("![项目截图](") }
    ?.mapNotNull { markdownImage.matchEntire(it)?.groupValues?.get(2)?.takeIf(::isGitHubPreviewUrl) }
    ?.distinct()?.take(3)?.toList().orEmpty()

private const val featureMarker = "<!-- daily-github-features "

fun githubProjectReadableOriginal(markdown: String): String = githubProjectWithoutAiFeatures(markdown)
    .let { if (it.isSavedGitHubProject()) it.removePrefix(projectSourceMarker)
        .replace("![项目截图](", "[查看项目截图](") else it }
    .let(::removeEmptyGitHubOriginalLinks)

private val emptyGitHubOriginalLink = Regex(
    """(?mi)^ {0,3}<a[ \t]+href[ \t]*=[ \t]*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s>]+)[ \t]*>[ \t\r\n]*</a>[ \t]*(?:\r?\n(?:[ \t]*\r?\n)*|$)""",
)
private val githubOriginalFence = Regex(
    "(?m)^ {0,3}((`|~)\\2{2,})[^\\r\\n]*\\r?\\n[\\s\\S]*?(?:^ {0,3}\\1\\2*[ \\t]*(?=\\r?$)|\\z)",
)

private fun removeEmptyGitHubOriginalLinks(markdown: String): String {
    if (!emptyGitHubOriginalLink.containsMatchIn(markdown)) return markdown
    return buildString {
        var proseStart = 0
        for (code in githubOriginalFence.findAll(markdown)) {
            append(emptyGitHubOriginalLink.replace(markdown.substring(proseStart, code.range.first), ""))
            append(code.value)
            proseStart = code.range.last + 1
        }
        append(emptyGitHubOriginalLink.replace(markdown.substring(proseStart), ""))
    }
}

internal fun githubProjectWithoutAiFeatures(markdown: String): String {
    val metadata = featureMetadata(markdown) ?: return markdown
    return projectSourceMarker + markdown.removePrefix(projectSourceMarker).removePrefix("$metadata\n")
}

internal fun githubProjectWithAiFeatures(markdown: String, features: List<String>): String =
    if (features.isEmpty() || !markdown.isSavedGitHubProject()) markdown
    else projectSourceMarker + featureMarker + features.joinToString("\n") + " -->\n" +
        githubProjectWithoutAiFeatures(markdown).removePrefix(projectSourceMarker)

private fun featureMetadata(markdown: String): String? = markdown.removePrefix(projectSourceMarker)
    .takeIf { markdown.isSavedGitHubProject() && it.startsWith(featureMarker) && " -->\n" in it }
    ?.substringBefore(" -->\n")?.plus(" -->")

fun githubProjectFeatures(
    markdown: String?,
    importedText: String = "",
    legacyMarkdown: String? = null,
): List<String> {
    val original = markdown.orEmpty()
    val readme = githubProjectReadmeBody(original).ifBlank {
        cachedLegacyReadme(importedText).ifBlank { cachedLegacyReadme(legacyGitHubFavorite(legacyMarkdown)?.original.orEmpty()) }
    }
    return featureMetadata(original)?.removePrefix(featureMarker)?.removeSuffix(" -->")?.lines()?.take(5)
        ?: githubReadmeFeatures(readme)
}

// Old API imports may have used a token. Use these excerpts for local reading only.
private fun cachedLegacyReadme(text: String): String =
    Regex("""(?m)^README[：:][ \t]*\r?\n""").find(text)?.let { text.substring(it.range.last + 1).trim() }.orEmpty()

internal fun githubProjectReadmeBody(markdown: String?): String {
    if (!markdown.isSavedGitHubProject()) return ""
    val value = githubProjectWithoutAiFeatures(markdown.orEmpty()).removePrefix(projectSourceMarker)
    val readmeLink = value.lineSequence().firstOrNull { it.startsWith("[GitHub 仓库](") && "[查看 README](" in it }
        ?: return ""
    return value.substringAfter("$readmeLink\n\n", "").trim()
}

fun githubProjectReadmeUrl(markdown: String?, repository: String?): String? {
    if (!markdown.isSavedGitHubProject() || repository == null) return null
    return Regex("""\[查看 README]\(([^\s)]+)\)""").find(markdown.orEmpty())?.groupValues?.get(1)
        ?.takeIf { it.startsWith("$githubBase$repository/blob/", ignoreCase = true) && safeGitHubLink(it) }
}

fun isGitHubImportMarkdown(markdown: String?): Boolean =
    markdown.isSavedGitHubProject() || markdown?.startsWith("[GitHub 仓库](") == true ||
        legacyGitHubFavorite(markdown) != null

@OptIn(ExperimentalEncodingApi::class)
internal fun githubReadme(content: String?, encoding: String?): String {
    if (encoding != "base64" || content.isNullOrBlank()) return ""
    return runCatching { Base64.Mime.decode(content).decodeToString().take(80_000).trim() }.getOrDefault("")
}

private val markdownImage = Regex("""!\[([^]\n]*)]\(\s*<?([^\s)>]+)>?(?:\s+["'][^\n]*?["'])?\s*\)""")
private val htmlImage = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
private val imageAttribute = Regex("""\b(src|alt)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
private val referenceImage = Regex("""!\[([^]\n]*)]\[([^]\n]*)]""")
private val linkDefinition = Regex("""(?m)^ {0,3}\[([^]\n]+)]:\s*<?([^\s>]+)>?""")
private val relatedImage = Regex("""screenshots?|screen[-_ ]?shots?|screen[-_ ]?captures?|preview|demo|interface|app[-_ ]?ui|user[-_ ]?interface|界面|截图""", RegexOption.IGNORE_CASE)
private val decorativeImage = Regex("""badge|shield|avatar|logo|icon|banner|crowdin|app[-_ ]?store|google[-_ ]?play|fdroid|flathub|sponsor""", RegexOption.IGNORE_CASE)
private val imageFormat = Regex("""\.(png|jpe?g|webp|gif|avif)$""", RegexOption.IGNORE_CASE)
private val relativeMarkdownLink = Regex("""(\[[^]\n]+]\(\s*<?|^ {0,3}\[[^]\n]+]:\s*<?)([^\s)>]+)""", RegexOption.MULTILINE)
private val emptiedImageLink = Regex("""\[\]\([^\n)]*\)""")

internal fun githubProject(
    name: String, description: String, readme: String, path: String?, downloadUrl: String?, htmlUrl: String?,
): GitHubProject {
    val repo = "$githubBase$name"
    val readmeLink = htmlUrl?.takeIf { it.startsWith("$repo/blob/", ignoreCase = true) && safeGitHubLink(it) }
    val rawRoot = downloadUrl?.takeIf { it.startsWith("$rawBase$name/", ignoreCase = true) && safeGitHubLink(it) }
        ?.let { raw -> path?.takeIf { raw.endsWith("/$it") }?.let { raw.removeSuffix(it) } }
    val images = linkedSetOf<String>()
    fun image(alt: String, source: String, insideLink: Boolean = false): String {
        val screenshot = githubScreenshot(alt, source, rawRoot, path) ?: return ""
        images.add(screenshot)
        return if (insideLink) "项目截图" else "[项目截图]($screenshot)"
    }
    val definitions = linkDefinition.findAll(readme).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
    val withoutInlineImages = markdownImage.replace(readme) {
        image(it.groupValues[1], it.groupValues[2], readme.getOrNull(it.range.first - 1) == '[')
    }
    val withoutReferenceImages = referenceImage.replace(withoutInlineImages) {
        val alt = it.groupValues[1]
        image(alt, definitions[it.groupValues[2].ifBlank { alt }.lowercase()].orEmpty(),
            withoutInlineImages.getOrNull(it.range.first - 1) == '[')
    }
    val body = htmlImage.replace(withoutReferenceImages) { tag ->
        val attributes = imageAttribute.findAll(tag.value).associate {
            it.groupValues[1].lowercase() to it.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty()
        }
        image(attributes["alt"].orEmpty(), attributes["src"].orEmpty())
    }.replace(emptiedImageLink, "").trim()
    val linkedBody = if (rawRoot == null || readmeLink == null) body else relativeMarkdownLink.replace(body) { match ->
        val target = match.groupValues[2]
        val link = when {
            target.startsWith('#') -> readmeLink + target
            ':' in target || target.startsWith("//") -> null
            else -> resolveGitHubPath(target, path)?.let { "$repo/blob/${rawRoot.removePrefix("$rawBase$name/")}$it" }
        }
        match.groupValues[1] + (link?.takeIf(::safeGitHubLink) ?: target)
    }
    val original = projectSourceMarker + buildList {
        images.take(3).forEach { add("![项目截图]($it)") }
        if (description.isNotBlank()) add(description)
        add(listOfNotNull("[GitHub 仓库]($repo)", readmeLink?.let { "[查看 README]($it)" }).joinToString(" · "))
        if (linkedBody.isNotBlank()) add(linkedBody)
    }.joinToString("\n\n")
    return GitHubProject(name, description, body, original)
}

private fun githubScreenshot(alt: String, source: String, rawRoot: String?, readmePath: String?): String? {
    val location = source.substringBefore('?').substringBefore('#')
    val evidence = "$alt $location"
    if (location.isBlank() || decorativeImage.containsMatchIn(evidence) || !relatedImage.containsMatchIn(evidence)) return null
    val absolute = when {
        location.startsWith(githubBase) && "/blob/" in location ->
            rawBase + location.removePrefix(githubBase).replaceFirst("/blob/", "/")
        location.startsWith("https://") -> location
        rawRoot != null && ':' !in location && !location.startsWith("//") ->
            rawRoot + (resolveGitHubPath(location, readmePath) ?: return null)
        else -> return null
    }
    return absolute.takeIf(::isGitHubPreviewUrl)
}

private fun isGitHubPreviewUrl(url: String): Boolean =
    safeGitHubLink(url) && (url.startsWith("${githubBase}user-attachments/assets/") ||
        (url.startsWith(rawBase) || url.startsWith("https://user-images.githubusercontent.com/")) && imageFormat.containsMatchIn(url))

private fun resolveGitHubPath(location: String, readmePath: String?): String? {
    val segments = mutableListOf<String>()
    val directory = readmePath.orEmpty().substringBeforeLast('/', "")
    val relative = if (location.startsWith('/') || directory.isBlank()) location else "$directory/$location"
    for (segment in relative.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.lastIndex)
            else -> segments.add(segment)
        }
    }
    return segments.joinToString("/")
}

private fun safeGitHubLink(value: String): Boolean =
    value.none { it.isWhitespace() || it in "\\<>()[]\"'" }

internal fun githubImportedSummary(text: String): String = text.substringBefore("\n\nREADME：")
    .lineSequence().map(String::trim)
    .firstOrNull {
        it.isNotBlank() && !it.startsWith("主要语言：") && !it.startsWith("主题：") &&
            !it.startsWith("README：") && !it.startsWith("https://")
    }.orEmpty().take(360)

data class LegacyGitHubFavorite(val original: String, val organized: String?) {
    val description: String get() = original.substringAfter("\n\n", original)
        .takeIf { original.startsWith("- 作者：") } ?: original
}

/** Call only for a linked GitHub favorite. The old organizer used the generated title as its heading. */
fun legacyGitHubFavorite(markdown: String?): LegacyGitHubFavorite? {
    val value = markdown?.trim()?.takeIf { it.startsWith("# ") } ?: return null
    val original = Regex("""(?m)^ {0,12}## 原文[ \t]*$""").find(value) ?: return null
    val end = Regex("""(?m)^ {0,12}## AI 整理[ \t]*$""").findAll(value).lastOrNull() ?: return null
    if (end.range.first <= original.range.last) return null
    val prefix = original.value.takeWhile { it == ' ' }
    val body = value.substring(original.range.last + 1, end.range.first).lines()
        .joinToString("\n") { it.removePrefix(prefix) }.trim()
    val organized = value.substring(end.range.last + 1).lines()
        .joinToString("\n") { it.removePrefix(prefix) }.trim()
    if (!value.startsWith("# GitHub Star\n") && !body.startsWith("- 作者：")) return null
    return LegacyGitHubFavorite(body, organized.takeUnless { it.isBlank() || it == "待整理" })
}

internal fun legacyGitHubFavoriteBody(markdown: String?): String? =
    legacyGitHubFavorite(markdown)?.takeIf { it.organized == null }?.original

fun githubSummaryIsImported(summary: String?, importedText: String, markdown: String?): Boolean =
    summary.isNullOrBlank() || summary.trim() in listOf(importedText.trim(), githubImportedSummary(importedText),
        legacyGitHubFavorite(markdown)?.description)

fun githubOverviewExcerpt(importedText: String, original: String?, repository: String?, shortIntro: Boolean = false): String? {
    val candidates = sequenceOf(importedText, githubProjectReadableOriginal(original.orEmpty()))
        .mapNotNull { firstProjectParagraph(it, repository) }.toList()
    val candidate = candidates.firstOrNull { it.count { char -> char in '\u4e00'..'\u9fff' } >= 6 }
        ?: candidates.firstOrNull() ?: return null
    if (shortIntro) {
        val sentenceEnd = Regex("""[。！？]|[.!?](?=\s|$)""").find(candidate)?.range?.last
        if (sentenceEnd != null && sentenceEnd in 15..115) return candidate.take(sentenceEnd + 1)
    }
    val limit = if (candidate.count { it in '\u4e00'..'\u9fff' } >= 6) 75 else 115
    if (candidate.length <= limit) return candidate
    val excerpt = candidate.take(limit)
    val boundary = excerpt.indexOfLast { it in ".!?。！？,，;；" }
    if (boundary >= limit / 2) return excerpt.take(boundary + 1).trimEnd(',', '，', ';', '；') +
        if (excerpt[boundary] in ",，;；") "…" else ""
    return excerpt.substringBeforeLast(' ', excerpt).trimEnd() + "…"
}

private fun firstProjectParagraph(markdown: String, repository: String?): String? {
    val withoutCode = markdown.replace(Regex("(?ms)^ {0,3}(`{3,}|~{3,}).*?^ {0,3}\\1[ \\t]*$"), "")
    return withoutCode.split(Regex("\\n[ \\t]*\\n")).asSequence().map { block ->
        block.lineSequence().map(String::trim)
            .filterNot { it.isBlank() || it.startsWith('#') || it.startsWith('<') || it.startsWith('|') ||
                it.startsWith("![") || it.startsWith("http") || it.startsWith(listOf("主要语言：", "主题：", "README：")) ||
                it.startsWith("- 作者：") || it.startsWith("- 时间：") || it.startsWith("- 链接：") }
            .joinToString(" ")
            .replace(Regex("""\[([^]]+)]\([^)]+\)"""), "$1")
            .replace(Regex("[*`_]"), "").trim()
    }.firstOrNull { it.count(Char::isLetter) >= 10 && it != repository && it != repository?.substringAfter('/') &&
        !it.startsWith("查看项目截图") && !it.startsWith("GitHub 仓库") }
}

private fun String.startsWith(prefixes: List<String>): Boolean = prefixes.any { startsWith(it) }

private val featureHeading = Regex("""(?i)\b(features?|highlights?|capabilities|what (?:it|you) can do)\b|功能|特[点色性]|亮点""")
private val otherHeading = Regex("""(?i)\b(install\w*|setup|usage|getting started|license|roadmap|planned|upcoming|limitations|requirements|comparisons?|without|navigation|donat\w*|contributors?|screenshots?)\b|安装|使用方法|许可证|路线图|计划|限制|截图""")
private val readmeHeading = Regex("""^ {0,3}(#{1,6})\s+(.+?)\s*#*\s*$""")
private val featureBullet = Regex("""^\s*(?:[-*+]|\d{1,4}[.)])\s+(?:\[([ xX])]\s+)?(.+)$""")
private val featureLink = Regex("""(?<!!)\[([^]\n]+)](?:\((?:[^()\n]|\([^()\n]*\))*\)|\[[^]\n]*])""")
private val nonFeature = Regex("""(?i)^(?:install\b|download\b|get (?:it|the app)\b|see\b|read\b|visit\b|follow\b|star\b|click\b|join\b|buy\b|sponsor\b|donate\b|and (?:much )?more\b|beautiful\b|a beautiful\b|awesome\b|coming soon\b|尚未|敬请期待|安装|下载|查看|参见|加入|赞助|订阅|更多|许可证)|\b(?:badge|license|licensed under|app store|contribution|pull requests?|coming soon)\b|徽章|许可证""")
private val platformLabel = Regex("""(?i)(?:for )?(?:android|ios|windows|linux|macos|web|browsers?|desktop|documentation|wiki|readme|demo|github|features?|screenshots?)|文档|截图|主要功能""")
private val concreteOutcome = Regex("""(?i)\b(?:auto[ -]?fill\w*|fills? logins?|passkeys?|offline|reused passwords?|pwned passwords?|leaked passwords?)\b|自动填充|通行密钥|离线|泄露|重复密码""")

internal fun githubReadmeFeatures(readme: String): List<String> {
    val clean = readme.replace(Regex("""(?s)<!--.*?(?:-->|$)"""), "")
        .replace(Regex("(?ms)^ {0,3}(" + "\u0060{3,}|~{3,}).*?(?:^ {0,3}\\1[ \\t]*$|\\z)"), "")
        .replace(Regex("""(?m)^(.+)\n(={3,}|-{3,})[ \t]*$""")) {
            (if (it.groupValues[2].startsWith('=')) "# " else "## ") + it.groupValues[1]
        }
    val candidates = mutableListOf<String>()
    var section: Int? = null
    var skipped: Int? = null
    var pending: String? = null
    for (line in clean.lineSequence()) {
        val heading = readmeHeading.matchEntire(line)
        if (heading != null) {
            pending = null
            val level = heading.groupValues[1].length
            val title = heading.groupValues[2]
            if (section?.let { level <= it } == true) section = null
            if (skipped?.let { level <= it } == true) skipped = null
            if (otherHeading.containsMatchIn(title)) skipped = level
            else if (skipped == null && featureHeading.containsMatchIn(title)) section = level
            continue
        }
        if (section == null || skipped != null) continue
        val bullet = featureBullet.matchEntire(line)
        if (bullet?.groupValues?.get(1) == " ") {
            pending = null
        } else if (bullet != null) {
            pending = bullet.groupValues[2].take(750)
            candidates.add(pending)
        } else if (pending != null && line.firstOrNull()?.isWhitespace() == true && line.isNotBlank() &&
            !line.trimStart().startsWith("<") && !line.trimStart().startsWith("|") && !line.trimStart().startsWith("[")) {
            pending = (pending + " " + line.trim()).take(750)
            candidates[candidates.lastIndex] = pending
        } else {
            pending = null
        }
    }
    val references = linkDefinition.findAll(clean).map { it.groupValues[1].lowercase() }.toSet()
    return candidates.mapNotNull { featureLine(it, references) }
        .distinctBy { it.filter(Char::isLetterOrDigit).lowercase() }
        .sortedByDescending { concreteOutcome.containsMatchIn(it) }.take(5)
}

private fun featureLine(markdown: String, references: Set<String>): String? {
    val plain = featureLink.replace(markdownImage.replace(markdown, "")) { it.groupValues[1] }
        .replace(Regex("""\[([^]\n]+)]""")) {
            if (it.groupValues[1].lowercase() in references) it.groupValues[1] else it.value
        }
        .replace(Regex("""<[^>]+>|https?://\S+"""), "")
        .replace(Regex("[*\u0060]|(?<!\\w)_+|_+(?!\\w)"), "").replace(Regex("""\s+"""), " ")
        .trim().trimEnd(';', '；', ':', '：')
    if (plain.count(Char::isLetter) < 6 || !plain.first().isLetter() || nonFeature.containsMatchIn(plain) ||
        platformLabel.matches(plain) || Regex("""^(?:sudo|npm|pip|brew|cargo|git|docker)\s""", RegexOption.IGNORE_CASE)
            .containsMatchIn(plain)) return null
    if (plain.length <= 138) return plain
    val prefix = plain.take(138)
    val split = prefix.indexOfLast { it in ",，、;；" }
    return (if (split >= 75) prefix.take(split) else prefix.substringBeforeLast(' ', prefix)).trimEnd() + "…"
}
