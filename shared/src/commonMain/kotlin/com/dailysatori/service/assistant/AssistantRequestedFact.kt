package com.dailysatori.service.assistant

/**
 * A verbatim quote establishes provenance, not relevance. For explicit single-fact questions
 * choose the supporting span before admitting a record, and use that same span for delivery.
 */
internal class AssistantRequestedFact private constructor(
    private val subject: String?,
    private val attribute: String? = null,
    private val continues: (String, String) -> Boolean = { _, _ -> false },
    val scalar: Scalar? = null,
    private val matches: (String) -> Boolean,
) {
    fun excerpt(text: String): String? {
        if (scalar != null) return scalar.excerpt(text)
        val candidates = linkedSetOf<String>()
        var previous: MatchResult? = null
        for (unit in UNIT.findAll(text)) {
            val part = unit.value.trim().takeIf { it.isNotEmpty() } ?: continue
            val before = previous
            previous = unit
            val lead = before?.value?.trim().orEmpty()
            // Do not propagate a subject across a report about that subject. Only a bare
            // heading or a grammatical continuation can bind two adjacent text spans.
            val heading = lead.trimEnd('：', ':') == subject && attribute != null && part.startsWith(attribute)
            val comma = before != null && text.substring(before.range.last + 1, unit.range.first).trim() in setOf("，", ",")
            val span = if (before != null && (heading || comma && continues(lead, part))) {
                text.substring(before.range.first, unit.range.last + 1).trim()
            } else part
            if ((subject == null || subject in span) && matches(span)) candidates += span
        }
        return candidates.singleOrNull()
    }

    fun answer(answer: String, proof: Map<Pair<String, String>, Set<String>>, citation: Regex): String? {
        val (key, passages) = proof.entries.singleOrNull() ?: return null
        val original = passages.mapNotNull(::excerpt).distinct().singleOrNull() ?: return null
        if (original.length > 240 || citation.containsMatchIn(original)) return null
        val quote = "仅据 ${key.first}/${key.second} 的原文：「$original」。"
        // A restored node already contains the screened quote. Rebuild it from current
        // evidence and require byte-for-byte equality, not a second free-text interpretation.
        if (scalar != null && answer != quote && !scalar.selected(answer, original, citation, key.first)) return null
        return quote
    }

    /** An unresolved scalar stays a scalar: a missing owner/unit is never a generic quantity. */
    internal class Scalar private constructor(private val owner: String, private val field: String, private val unit: String) {
        private val supported = owner.isNotEmpty() && field.isNotEmpty()
        // SQL can only require characters clean() cannot synthesize (℃ and decimal
        // expansion). The actual owner/property test always uses the fact normalizer.
        private fun anchor(text: String) = text.firstOrNull { it.isLetter() && it !in "摄氏度" }?.toString().orEmpty()
        val ownerAnchor = anchor(owner)
        val fieldAnchor = anchor(field)

        fun possible(text: String): Boolean {
            val normalized = clean(text)
            return supported && owner in normalized && field in normalized
        }
        private val subject = Regex.escape(owner)
        private val attribute = Regex.escape(field)
        private val predicate = Regex("^(?:实测|经测量|记录显示)?$subject(?:的)?(?:入口|出口|中心|实际|实测|至少)?$attribute")
        private val claim = Regex("^(?:${subject}的?)?$attribute(?:是|为|[:：])?")
        private val dimension = DIMENSIONS.entries.firstOrNull { field in it.value }?.key

        private fun amount(value: String): String? {
            val (number, suffix) = VALUE.matchEntire(value)?.destructured ?: return null
            if (unit.isNotEmpty() && suffix != unit || dimension != null && suffix !in dimension) return null
            return number + suffix
        }

        fun excerpt(text: String): String? {
            if (!supported) return null
            var found: String? = null
            for (part in UNIT.findAll(text)) {
                val fact = part.value.trim()
                val compact = clean(fact)
                if (found != null && revisesValue(compact)) return null
                val prefix = predicate.find(compact) ?: continue
                if (text.getOrNull(part.range.last + 1) in listOf('？', '?')) return null
                if (found != null || amount(compact.drop(prefix.value.length)) == null) return null
                found = fact
            }
            return found
        }

        fun selected(answer: String, original: String, citation: Regex, source: String): Boolean {
            if (REF in answer) return false
            val fact = clean(original)
            val prefix = predicate.find(fact) ?: return false
            val value = amount(fact.drop(prefix.value.length)) ?: return false
            val sourceNames = AssistantRetrievalPlan.sources[source] ?: return false
            var seen = false
            for (part in answer.split('。', '\n')) {
                val clause = clean(citation.replace(part, REF))
                if (clause.isEmpty() || clause == REF || SOURCE_LABEL.matches(clause)) continue
                val words = SOURCE_LABEL.replace(clause, "").removeSuffix(REF)
                val intro = INTRO.find(words)
                if (intro != null && !sourceNames.matches(intro.groupValues[1])) return false
                val statement = words.drop(intro?.value?.length ?: 0).removePrefix("原文：")
                if (statement != fact && claim.replaceFirst(statement, "") != value) return false
                seen = true
            }
            return seen
        }

        companion object {
            private const val REF = "\u0001"
            private val SOURCE_LABEL = Regex("来源[:：]$REF$")
            private val INTRO = Regex("^(?:根据(?:这条|这篇)?|据)?(日记|文章|报道|读书笔记|点子|书籍)(?:中记录的|里记录的|中记载的|[，,])")
            private val DECIMAL = Regex("([零〇一二三四五六七八九])点([零〇一二三四五六七八九]+)")
            private val MARKUP = Regex("[\u0060*_「」『』“”【】()（）\\[\\]\\s]+")
            private fun clean(text: String): String = DECIMAL.replace(MARKUP.replace(text, "").replace("℃", "摄氏度")) {
                fun digits(s: String) = s.map { c -> "零一二三四五六七八九".indexOf(if (c == '〇') '零' else c) }.joinToString("")
                digits(it.groupValues[1]) + "." + digits(it.groupValues[2])
            }

            private val DIMENSIONS = mapOf(
                setOf("毫米","厘米","分米","米","千米","公里","英寸","mm","cm","m","km") to
                    setOf("长度","宽度","高度","深度","厚度","海拔","直径","半径","内径","外径","孔径","距离","周长","跨度"),
                setOf("毫克","克","公斤","千克","斤","吨","万吨","kg","g") to setOf("重量","质量","载重","限重"),
                setOf("转/分","转/分钟","转/秒","rpm") to setOf("转速"),
                setOf("秒","毫秒","分钟","小时","天","周","月","年") to setOf("时长","周期","闪光周期"),
                setOf("摄氏度","度","华氏度") to setOf("温度","水温","气温"),
            )
            private val UNITS = DIMENSIONS.keys.flatten() + listOf("公里/小时","米/秒","千米/小时","元","万元","亿元",
                "升","毫升","平方米","立方米","瓦","千瓦","伏","安","赫兹","兆赫","%","％","次","箱","座","人","件")
            private val VALUE = Regex("(?:为|是|[:：]|测得为?|实测为?)?($NUMBER)(" + UNITS.joinToString("|") + ")")
            // A correction can refer back without repeating the owner/attribute. Reject
            // unqualified reversals and references to the preceding value, not an unrelated
            // subject's later status.
            private val REFERENCE = Regex("(?:这(?:条|个|组|次)?|该|此|上述|前述|原|以上|其|上次|那)(?:数据|读数|记录|数值|结果|数字|测量值|值|结论|说法)")
            private val LEADING_STATUS = Regex("^(?:这|那|此)?(?:随后|后来|现在|最终|但|然而|经核实|经复查|只是|仍然|实际|仅为|已|还|尚|仍|暂|被|现|重新|仅|是|为)*")
            private val INVALID = Regex("作废|撤销|撤回|废弃|无效|失效|有误|错|待|不|没|未|并非|预[计期]|估计|计划|暂定|假设|目标|更正|修正|改为|更新|改成|存疑|取消|推翻|覆盖|取代|更改")
            private fun revisesValue(clause: String): Boolean {
                val state = INVALID.find(clause) ?: return false
                return REFERENCE.containsMatchIn(clause) ||
                    state.range.first <= LEADING_STATUS.find(clause)!!.value.length
            }
            private val SOURCE = Regex("^.*?(?:日记|文章|报道|笔记|点子|资料)(?:里|中)(?:记载的|写的|提到的|说的)?")
            private val POINTER = Regex("(?:第[一二三四五六七八九十0-9]+|这|那|该|上|下)(?:篇|条|本)(?:文章|日记|记录|书)?")
            private val ASK = Regex("多少|几(?=.{0,8}$)")
            private val CLAUSES = Regex("[，,。；;？！?!]")
            private val PROPERTY = Regex("(" + DIMENSIONS.values.flatten().sortedByDescending { it.length }.joinToString("|") + ")$")
            fun parse(question: String): Scalar? {
                val text = clean(question).trimEnd('？','?','！','!','。','呀','呢','啊','吗','嘛')
                val clauses = text.split(CLAUSES).filter(ASK::containsMatchIn)
                if (clauses.isEmpty()) return null
                if (clauses.size != 1) return Scalar("", "", "")
                val focus = SOURCE.replaceFirst(clauses.single(), "")
                val ask = ASK.find(focus) ?: return Scalar("", "", "")
                val prefix = focus.take(ask.range.first).replace(Regex("(?:是|有|为|到底|究竟|具体)+$"), "")
                val unit = focus.drop(ask.range.last + 1)
                if (POINTER.matches(prefix.substringBefore('的')) || prefix.endsWith("比例") || prefix.endsWith("占比") ||
                    CHANGE.containsMatchIn(prefix) || "百分点" in unit || "百分之" in prefix ||
                    AssistantRetrievalPlan.sources.values.count { it.containsMatchIn(question) } > 1 ||
                    prefix.startsWith("原文") && "那篇" in text || text.startsWith("那篇里面")) return null
                val action = prefix.substringAfterLast("写的").split('要', limit = 2)
                if (action.size == 2 && unit in setOf("小时","分钟","天","秒"))
                    return Scalar(action.first(), action.last(), unit)
                val field = if ('的' in prefix) prefix.substringAfterLast('的') else PROPERTY.find(prefix)?.value.orEmpty()
                val owner = prefix.removeSuffix(field).removeSuffix("的")
                if (owner.length !in 2..30 || field.length !in 2..8 || unit.isNotEmpty() && unit !in UNITS)
                    return Scalar("", "", "")
                return Scalar(owner, field, unit)
            }
        }
    }

    companion object {
        private val UNIT = Regex("[^，,。！？?；;\\n]+")
        private val SUBJECT = Regex("关于([^，。？]+?)的(?:记录|资料|说明)")
        private val WHY = Regex("为什么|为何|什么原因|原因是什么")
        private val CAUSE = Regex("因为|由于|原因|为了|以免|免得|避免|否则|导致|防止")
        private val CONNECTOR = Regex("^(?:是?因为|由于|为了|以免|免得|否则|避免|防止)")
        private val CHANGE = Regex("提高|提升|上升|增加|增长|下降|降低|减少|缩短|延长")
        private val UP = Regex("提高|提升|上升|增加|增长|延长")
        private val METRIC = Regex("""[\p{IsHan}]+?(?:率|量|时长|占比|得分)""")
        private val QUESTION = Regex("有没有|是否|有无")
        private val BOUNDARY = Regex("关于|记录|的|让|使|是否|有没有|已经|实际|会|[，,：:。？]")
        private val PROPOSED = Regex("预计|预期|计划|目标|建议|拟定|有望|可能|预算|待付")
        private val NEGATIVE = Regex("尚未|没有|并未|未能|未曾|并非|未见|未付|未支付")
        private val PAID = Regex("实付|已付|付了|支付|已交|交了|花了|已花|实缴|已结算")
        private val SETTLED = Regex("实付|已付|付了|(?:已|已经|实际)支付|支付完|已交|交了|花了|已花|实缴|已结算|付清")
        private val RELATIVE = Regex("""百分之(\d+(?:\.\d+)?|[零一二三四五六七八九十百两]+)""")
        private const val NUMBER = """(?:\d+(?:\.\d+)?|[零一二三四五六七八九十百两]+)"""
        private val PRICE = Regex("""$NUMBER(?:亿|万)?元""")
        private val RATE = Regex("""$NUMBER(?:个?百分点|[%％])""")

        fun from(question: String, unit: String?, durationGoal: Boolean): AssistantRequestedFact? {
            val subject = SUBJECT.find(question)?.groupValues?.get(1)
            val focus = question.substringAfterLast('，').substringAfterLast(',')
            WHY.find(question)?.let { why ->
                val action = question.substring(why.range.last + 1).trim('？','?','要','先','做')
                return AssistantRequestedFact(subject, action, { _, next -> CONNECTOR.containsMatchIn(next) }) { sentence ->
                    CAUSE.containsMatchIn(sentence) && (action.length < 2 ||
                        action.windowed(2).any { it.all(Char::isLetterOrDigit) && it in sentence })
                }
            }
            if ("多少钱" in focus || "多少" in focus && PAID.containsMatchIn(focus)) return payment(subject, focus)
            if (!durationGoal) Scalar.parse(question)?.let { return AssistantRequestedFact(null, scalar = it) { true } }
            val change = CHANGE.findAll(focus).lastOrNull()?.value
            val points = when {
                "百分点" in question -> true
                "百分之几" in question || "百分之多少" in question || "多少%" in question -> false
                else -> null
            }
            if (points == null && (change == null || unit == null && !QUESTION.containsMatchIn(focus))) return null
            val metric = BOUNDARY.split(CHANGE.replace(focus, "，")).mapNotNull { METRIC.find(it)?.value }.lastOrNull()
            val condition = intervention(focus)?.takeUnless { it == metric || it == subject }
            val size = if (points != null) RATE else unit?.let { Regex(NUMBER + Regex.escape(it)) }
            return AssistantRequestedFact(subject, metric, { lead, next ->
                lead.endsWith((condition ?: "") + "后") && metric != null && next.startsWith(metric)
            }) { part ->
                val normalized = RELATIVE.replace(part.replace(" ", ""), "$1%")
                if (condition != null && condition !in normalized) false
                else if (size == null) supportsChange(normalized, metric, change, false)
                else measured(normalized, size) { prefix, amount ->
                    (points == null || amount.endsWith("百分点") == points) && supportsChange(prefix, metric, change, true)
                }
            }
        }

        // Separate the intervention from the source framing ("笔记里有没有说…") and the metric.
        private fun intervention(focus: String): String? {
            val ask = QUESTION.find(focus)
            val cause = Regex("会?[让使]").find(focus)
            val name = when {
                cause != null -> focus.take(cause.range.first).substringAfterLast("说").substringAfterLast("里")
                ask != null -> focus.take(ask.range.first)
                else -> return null
            }
            return name.takeIf {
                it.isNotBlank() && "记录" !in it && !it.startsWith("这种") &&
                    AssistantRetrievalPlan.sources.values.none { source -> source.containsMatchIn(it) }
            }
        }

        private fun payment(subject: String?, focus: String): AssistantRequestedFact {
            val prefix = focus.substringBefore("多少")
            val what = PAID.find(prefix)?.let { prefix.take(it.range.first) } ?: prefix
            // In “在…交了多少…费” the location precedes the verb; the fee follows the interrogative.
            val fee = Regex("""^[\p{IsHan}]+?费""").find(focus.substringAfter("多少"))?.value
            val name = fee ?: BOUNDARY.split(what).lastOrNull(String::isNotBlank)?.removeSuffix("已")
            val payerContext = if (fee != null) Regex("[在去向给]([^，,。？]+)$").find(what)?.groupValues?.get(1) else null
            return AssistantRequestedFact(subject ?: payerContext, name) { part ->
                measured(part, PRICE) { context, _ ->
                    (name.isNullOrBlank() || name in context) && SETTLED.containsMatchIn(context) &&
                        !PROPOSED.containsMatchIn(context) && !NEGATIVE.containsMatchIn(context)
                }
            }
        }

        // A second amount in a clause cannot borrow the metric/direction from before the first.
        private fun measured(text: String, number: Regex, check: (String, String) -> Boolean): Boolean {
            var start = 0
            for (value in number.findAll(text)) {
                if (check(text.substring(start, value.range.first), value.value)) return true
                start = value.range.last + 1
            }
            return false
        }

        private fun supportsChange(text: String, metric: String?, change: String?, size: Boolean): Boolean {
            if (PROPOSED.containsMatchIn(text) || size && NEGATIVE.containsMatchIn(text)) return false
            val event = CHANGE.findAll(text).lastOrNull()
            if (change != null && (event == null || UP.matches(change) != UP.matches(event.value))) return false
            if (metric != null) {
                val end = text.lastIndexOf(metric)
                if (end < 0 || METRIC.containsMatchIn(text.substring(end + metric.length))) return false
            }
            if (!size || event == null) return true
            // "increased to 90%" is a level, not the size of the increase.
            return text.substring(event.range.last + 1).none { it == '到' || it == '至' }
        }
    }
}
