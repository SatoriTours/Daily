package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantVectorIndex.Hit
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import java.io.File

/** Offline experiment. No transport, model-generated answers, writing tools or production routing changes. */
internal class AssistantVectorGate(driver: SqlDriver, dir: File, loader: ClassLoader) : AutoCloseable {
    private val index = AssistantVectorIndex(driver, dir, loader)
    private val gateway = AssistantDataGateway(driver)
    private val local = AssistantLocalLookup(driver, AssistantPrivacyRepository(driver), true)
    private val turn = AssistantTurn(1, "bench", "one", 1, 1750000000000L, "UTC", null, false)
    val loads get() = index.loads
    val builds get() = index.builds
    val size get() = index.size
    val count get() = index.count
    fun build(afterBatch: (Int) -> Unit = {}) = index.build(afterBatch)
    fun releaseIdle() = index.releaseIdle()
    fun refresh(key: String) = index.refresh(key)
    fun read(hit: Hit) = index.read(hit)
    fun packet(hits: List<Hit>) = index.packet(hits)
    fun search(text: String) = index.search(text)
    override fun close() = index.close()

    data class Answer(val candidates: List<Hit>, val selected: List<Hit>, val triggered: Boolean, val counter: Boolean)

    private class Scope(val text: String) {
        private val dates = YEAR.findAll(text).toList()
        val named = nouns.mapNotNull { (name, pattern) -> pattern.find(text)?.let { name to it.range.first } }.toMap()
        val sources = named.keys.toList().ifEmpty { AssistantFeatureIndex.sources }
        val needed = maxOf(1, named.size)
        val periods = sources.associateWith { source ->
            val match = dates.singleOrNull() ?: dates.lastOrNull { it.range.first < (named[source] ?: -1) }
            match?.let {
                val y = it.groupValues[1].toInt()
                fun jan(year: Int) = Instant.parse("$year-01-01T00:00:00Z").toEpochMilliseconds()
                jan(y) until jan(y + 1)
            }
        }
        fun allowed(key: String, date: Long): Boolean {
            val source = key.substringBefore("/")
            return source in sources && periods[source]?.contains(date) != false
        }
    }

    private suspend fun first(scope: Scope): List<Hit> {
        val question = scope.text
        val planned = AssistantRetrievalPlan.create(question, turn)?.collect(gateway).orEmpty()
        val result = mutableListOf<Hit>()
        if ("《" in question) {
            local.answer(turn.sessionId, turn.id, question)?.articles?.filter { it.canSendToCloud }?.forEach { article ->
                index.reference("article/${article.id}")?.let(result::add)
            }
        }
        for (item in planned) {
            item.verify(gateway)
            index.reference("${item.source}/${item.id}", item.offset)?.let(result::add)
        }
        for ((range, sources) in scope.sources.groupBy { scope.periods[it] }) {
            val rows = gateway.search(question, sources, 5, range = range).getValue("rows").jsonArray
            for (row in rows) {
                val obj = row.jsonObject
                val offset = if (obj["evidence"]?.jsonPrimitive?.content in setOf("original", "content"))
                    obj.getValue("offset").jsonPrimitive.int else 0
                index.reference(obj.getValue("reference").jsonPrimitive.content, offset)?.let(result::add)
            }
        }
        return result.filter { scope.allowed(it.key, it.date) }.distinctBy { it.key }.take(5)
    }

    private fun confirmed(q: String, hit: Hit, margin: Double): Boolean {
        if (hit.key.startsWith("article/") && hit.field != "original") return false
        val text = read(hit) ?: return false
        val body = text.substringAfter('》')
        if (quoted.findAll(q).any { it.groupValues[1] !in text }) return false
        val name = subject.find(q)?.groupValues?.get(1)
        if (name != null && name !in body) return false
        if (direction.findAll(q).any { it.value !in text }) return false
        if (namedObject.findAll(q).any { it.value !in text }) return false
        if (quantity.containsMatchIn(q) && body.none { it.isDigit() }) return false
        if (amount.findAll(YEAR.replace(q, "")).any { it.value !in body }) return false
        if (polarity.containsMatchIn(q)) {
            val topic = qualifier.find(q)?.groupValues?.get(1)
            if (topic != null && topic !in text) return false
            if (!negated.containsMatchIn(body)) return false
        }
        val fragments = template.split(q).filter { it.length >= 2 }
        val overlap = fragments.flatMap { it.windowed(2) }.distinct().count { it in text }
        val lexical = overlap >= 2 || fragments.any { part -> part.windowed(3).any { it in text } }
        return lexical || (semantic.containsMatchIn(q) && (hit.score ?: 0.0) >= 0.48 && margin >= 0.035)
    }

    private fun select(scope: Scope, hits: List<Hit>): List<Hit> = hits.filterIndexed { i, hit ->
        val margin = if (i == 0) (hit.score ?: 0.0) - (hits.getOrNull(1)?.score ?: 0.0) else 0.0
        confirmed(scope.text, hit, margin)
    }.distinctBy { it.key.substringBefore('/') }.take(scope.needed)

    suspend fun ask(question: String, method: String): Answer {
        require(method in listOf("B", "V", "G"))
        val scope = Scope(question)
        val base = if (method == "V") emptyList() else first(scope)
        val trusted = select(scope, base)
        val trigger = method == "V" || (method == "G" && trusted.size < scope.needed)
        val extra = if (trigger) index.search(question, scope::allowed) else emptyList()
        val candidates = if (trigger) (trusted + extra + base).distinctBy { it.key }.take(5) else base
        val selected = (trusted + select(scope, extra)).distinctBy { it.key.substringBefore('/') }
            .filter { it.key in candidates.map(Hit::key) }.take(scope.needed)
        val complete = selected.takeIf { it.size == scope.needed && packet(it) != null }.orEmpty()
        return Answer(candidates, complete, trigger, complete.isNotEmpty() && polarity.containsMatchIn(question))
    }

    companion object {
        private val nouns = mapOf("article" to Regex("文章|剪藏|长文|报道"), "diary" to Regex("日记"),
            "book_viewpoint" to Regex("读书笔记|书籍观点|读书观点"), "book" to Regex("书籍(?!观点)|图书|哪本书"),
            "idea_topic" to Regex("点子|想法|创意"))
        private val YEAR = Regex("""((?:19|20)\d{2})年""")
        private val quoted = Regex("[《“]([^》”]+)[》”]")
        private val subject = Regex("^(?:请查|我存的)?([^，。？的]{2,12})那篇文章")
        private val direction = Regex("[东西南北][\\p{IsHan}]{2}")
        private val namedObject = Regex("[\\p{IsHan}]{2}(?:项目|公司|产品|展览|大厦|车站|小区)")
        private val qualifier = Regex("(?:里|关于|有关|中)([\\p{IsHan}]{2,12}?)的")
        private val quantity = Regex("多少|几[个年月吨米天箱人次座小时]|比例|金额")
        private val amount = Regex("""\d+(?:\.\d+)?[\p{IsHan}%]""")
        private val polarity = Regex("是否|有没有|已经|已获|吗[？?]?$")
        private val negated = Regex("尚未|没有|并未|还没|未能|不能|不曾|不属")
        private val template = Regex("[^\\p{IsHan}a-zA-Z0-9]+|文章|日记|那篇|里面|我的|怎么|什么|如何|怎样|多少|之前|关于|有没有|是否|已经|比较|对比|创意|点子|记录|读书笔记|上次|原文")
        private val semantic = Regex("怎样|如何|怎么|为什么|办法|做法|谁|哪|有什么|什么")
    }
}
