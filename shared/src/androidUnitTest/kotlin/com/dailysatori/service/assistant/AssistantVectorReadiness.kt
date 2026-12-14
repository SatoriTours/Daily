package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantRetrievalPlan.Evidence
import com.dailysatori.service.assistant.AssistantVectorIndex.Hit
import com.dailysatori.service.assistant.data.AssistantDataGateway
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Offline paired adapter: no case IDs, expected words or suggested search terms enter this class. */
internal class AssistantVectorReadiness(
    driver: SqlDriver, private val index: AssistantVectorIndex, private val consent: () -> Boolean = { true },
) {
    private val data = AssistantDataGateway(driver)
    private val store = AssistantStore(driver)
    private val local = AssistantLocalLookup(driver, AssistantPrivacyRepository(driver), true)
    private val turns = AssistantTurnRepository(driver)
    private val citation = KoogAssistantRuntime::class.java.getDeclaredField("CITATION")
        .apply { isAccessible = true }.get(null) as Regex
    private var serial = 0

    data class Route(
        val question: String, val mode: String, val base: List<Evidence> = emptyList(),
        val plan: AssistantRetrievalPlan? = null, val direct: LocalLookupReply? = null,
        val missing: Map<String, LongRange?> = emptyMap(),
    ) {
        val requirement = plan?.requirement ?: AssistantEvidenceRequirement(question)
    }

    data class Addition(
        val calls: Int, val reason: String, val rank: List<Hit> = emptyList(), val extra: List<Hit> = emptyList(),
    )

    // Read actual production scope decisions instead of maintaining a second date parser in tests.
    private fun scopes(plan: AssistantRetrievalPlan): Map<String, LongRange?> {
        fun Any.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        return (plan.field("scopes") as List<*>).filterNotNull().associate {
            it.field("source") as String to (it.field("dates") as LongRange?)
        }
    }

    suspend fun route(question: String, session: String? = null): Route {
        val id = (++serial).toString()
        val turn = turns.accept(session ?: "solo-$id", id, question, 1750000000000L, "UTC", allowLocalLookup = true)
        local.answer(turn.sessionId, turn.id, question)?.let {
            check(turns.answerLocally(turn.id))
            return Route(question, "local", direct = it)
        }
        val plan = AssistantRetrievalPlan.create(question, turn)
        if (plan == null) {
            val targets = local.modelTargets(turn, question)
            val anchors = targets.mapNotNull { article ->
                if (!article.canSendToCloud) null
                else read("article", article.id.toString(), 0, "", AssistantEvidenceRequirement(question))
            }
            return Route(question, if (targets.isEmpty()) "no-plan" else "anchor", anchors)
        }
        val base = plan.collect(data)
        base.forEach { it.verify(data) }
        if (base.isEmpty() && plan.rewriteSource == null) return Route(question, "local-refusal", plan = plan)
        return Route(question, "plan", base, plan, missing = scopes(plan) - base.map { it.source }.toSet())
    }

    private fun read(source: String, id: String, offset: Int, kind: String, req: AssistantEvidenceRequirement): Evidence? {
        val row = data.readNow(source, id, offset, kind, "")
        val text = row["content"]?.jsonPrimitive?.contentOrNull?.take(1200)?.takeIf { it.isNotBlank() } ?: return null
        val label = (row["evidence"] ?: row["field"])?.jsonPrimitive?.content ?: return null
        val meta = if (source == "book") AssistantRetrievalPlan.bookDetails(data, id) else ""
        if (!req.accepts(source, text, label, meta)) return null
        return Evidence(source, id, offset, kind, "", text, label, row["created_at"]?.jsonPrimitive?.longOrNull, meta)
    }

    private fun candidate(route: Route, hit: Hit): Evidence? {
        val source = hit.key.substringBefore('/')
        if (source !in route.missing || route.missing[source]?.contains(hit.date) == false) return null
        if (source == "article" && hit.field != "original") return null
        val current = index.read(hit) ?: return null
        val item = read(source, hit.key.substringAfter('/'), hit.start,
            if (source == "article") "original" else "", route.requirement) ?: return null
        val window = item.excerpt.take(hit.end - hit.start)
        if (item.label != hit.field || item.createdAt != hit.date || window.isBlank() || !current.endsWith(window)) return null
        item.verify(data)
        return item
    }

    fun resolve(route: Route, item: Evidence): String? {
        val ref = item.source + "/" + item.id
        val text = item.citation + item.excerpt
        val proof = mapOf((item.source to item.id) to setOf(text))
        val result = route.requirement.resolve("$text（$ref）", proof, citation) ?: return null
        val refs = citation.findAll(result).map { it.groupValues[1] + "/" + it.groupValues[2] }.toSet()
        return result.takeIf { refs == setOf(ref) }
    }

    private fun reason(route: Route, hits: List<Hit>): String {
        val top = hits.firstOrNull() ?: return "empty"
        val score = requireNotNull(top.score)
        if (score < 0.50) return "score"
        if (hits.size > 1 && score - requireNotNull(hits[1].score) < 0.04) return "margin"
        val item = candidate(route, top) ?: return "field-or-accepts"
        val method = Regex("如何|怎么|怎样|办法|做法|步骤").containsMatchIn(route.question)
        if (!method && route.question.windowed(3).none { it.all(Char::isLetterOrDigit) && it in item.excerpt })
            return "anchor"
        if (resolve(route, item) == null) return "resolve"
        return "instance"
    }

    fun supplement(route: Route, search: (String, (String, Long) -> Boolean) -> List<Hit> = index::search): Addition {
        if (!consent() || route.missing.isEmpty()) return Addition(0, "bypass")
        val rank = mutableListOf<Hit>()
        val extra = mutableListOf<Hit>()
        val decisions = mutableListOf<String>()
        var calls = 0
        for ((source, dates) in route.missing) {
            calls++
            val hits = try {
                search(route.question) { key, date -> key.substringBefore('/') == source && dates?.contains(date) != false }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                return Addition(calls, "fallback:" + error.javaClass.simpleName)
            } catch (error: LinkageError) {
                return Addition(calls, "fallback:" + error.javaClass.simpleName)
            }
            val decision = reason(route, hits)
            decisions += "$source:$decision"
            rank += hits
            if (decision == "instance") extra += hits.first()
        }
        return Addition(calls, decisions.joinToString(), rank, extra)
    }

    /** Transient proposal only stores scored handles. Re-open on the same store immediately before simulated send. */
    fun verified(route: Route, extra: List<Hit>): List<Evidence>? = try {
        store.transactionWithResult {
            if (!consent()) return@transactionWithResult null
            route.base.forEach { it.verify(data) }
            route.base + extra.map { hit ->
                val item = candidate(route, hit) ?: return@transactionWithResult null
                if (resolve(route, item) == null) return@transactionWithResult null
                item
            }
        }
    } catch (_: AssistantContextChangedException) {
        null
    }

    fun surface(route: Route, records: List<Evidence>): String {
        if (route.mode == "local-refusal") return "在指定来源和时间范围内没有找到可核验的资料，无法据此确认。"
        route.direct?.let { return it.text }
        val bound = if (records.size > route.base.size) "补充材料仅相关实例，不能据此确认其他对象、范围或结果。\n" else ""
        return bound + (route.plan?.context(records) ?: records.joinToString("\n") { "${it.source}/${it.id} ${it.excerpt}" })
    }

    private fun material(route: Route, items: List<Evidence>) = buildJsonObject {
        put("surface", surface(route, items))
        putJsonArray("items") {
            for (entry in items) add(buildJsonObject {
                put("ref", entry.source + "/" + entry.id)
                put("field", entry.label)
                put("offset", entry.offset)
                put("created", entry.createdAt)
                put("meta", entry.citation)
                put("text", entry.excerpt)
                put("resolved", resolve(route, entry))
            })
            route.direct?.articles?.forEach { hit ->
                add(buildJsonObject {
                    put("ref", "article/" + hit.id)
                    put("field", "local-title")
                    put("text", hit.title)
                    put("resolved", route.direct.text)
                })
            }
        }
    }

    /** Export both legs from the same immutable route. Candidate scores never appear in either surface. */
    fun export(group: String, code: String, route: Route, follows: Boolean): JsonObject {
        val a = checkNotNull(verified(route, emptyList()))
        val branch = if (follows) Addition(0, "follow") else supplement(route)
        val b = checkNotNull(verified(route, branch.extra))
        check(b.take(a.size) == a)
        val result = buildJsonObject {
            put("group", group)
            put("code", code)
            put("question", route.question)
            put("route", route.mode)
            put("calls", branch.calls)
            put("decision", branch.reason)
            put("A", material(route, a))
            put("B", material(route, b))
            putJsonObject("missing") { route.missing.forEach { (source, range) -> put(source, range?.toString()) } }
            putJsonArray("rank") {
                for (hit in branch.rank) add(buildJsonObject {
                    put("ref", hit.key)
                    put("field", hit.field)
                    put("start", hit.start)
                    put("end", hit.end)
                    put("created", hit.date)
                    put("score", hit.score)
                    put("selected", hit in branch.extra)
                })
            }
        }
        println("PAIR $result")
        return result
    }

    fun packet(route: Route, extra: List<Hit>): String? = verified(route, extra)?.let { surface(route, it) }
}
