package com.dailysatori.service.assistant

/**
 * A business write needs a directive in the current input. Reporting that a previous save prompted
 * "already exists", or asking what a link contains, is not authorization — even when the model submits
 * a plan. The check is grammatical (request/object markers, excluding reported, subordinate or
 * interrogative clauses), not a whole-sentence special case.
 */
internal fun hasExplicitArticleSaveDirective(input: String, quote: String): Boolean {
    val base = input.indexOf(quote)
    if (base < 0) return false
    return SAVE_VERB.findAll(quote).any { match ->
        val position = base + match.range.first
        val precedingBreak = if (position == 0) -1 else input.lastIndexOfAny(CLAUSE_BREAKS, position - 1)
        val clauseStart = precedingBreak + 1
        val nextBreak = input.indexOfAny(CLAUSE_BREAKS, position)
        val clauseEnd = if (nextBreak < 0) input.length else nextBreak
        val clause = input.substring(clauseStart, clauseEnd)
        val verbAt = position - clauseStart
        if (verbAt < 0 || verbAt > clause.length) return@any false
        val before = clause.substring((verbAt - 8).coerceAtLeast(0), verbAt)
        val after = clause.substring((verbAt + match.value.length).coerceAtMost(clause.length))
        isDirectiveClause(before, after, clause)
    }
}

private val SAVE_VERB = Regex("保存|收录|收藏|存")
private val CLAUSE_BREAKS = charArrayOf('。', '！', '？', '；', '\n', '，', ',', '!', '?', ';')
private val REPORT_BEFORE = Regex("(准备|打算|本来|上次|之前|刚才|曾经|当时|提示|显示|如果|要是|已经|保存的|存过)")
private val REPORT_AFTER = Regex("^(的时候|时|过|完|了|失败|成功|提示|了吗|吗|么|没有|没)")
private val REQUEST_BEFORE = Regex("(请|帮我|帮忙|麻烦|给我|我要|我想|想要|需要|把)")
private val DIRECT_OBJECT_AFTER = Regex(
    "^(一下|下|这个|这篇|这条|这件|该|它|链接|文章|到我的文章|到文章库|到收藏|起来|进我的文章|\\[input_link_[0-9]+\\])",
)
private val INTERROGATIVE_END = Regex("(吗|么)$")

private fun isDirectiveClause(before: String, after: String, clause: String): Boolean {
    val trimmed = clause.trim()
    if (trimmed.endsWith("？") || trimmed.endsWith("?") || INTERROGATIVE_END.containsMatchIn(trimmed)) return false
    if (REPORT_BEFORE.containsMatchIn(before)) return false
    if (REPORT_AFTER.containsMatchIn(after)) return false
    return REQUEST_BEFORE.containsMatchIn(before) || DIRECT_OBJECT_AFTER.containsMatchIn(after.trimStart())
}
