package com.dailysatori.service.assistant

import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantFilter
import com.dailysatori.service.assistant.data.AssistantLocalVectorIndex
import com.dailysatori.service.assistant.data.AssistantQuery
import com.dailysatori.service.assistant.data.AssistantSemanticIndex
import com.dailysatori.service.externalfavorites.sha256Hex
import kotlinx.serialization.json.*

/**
 * A matching record is not proof of every fact about its subject. Enforce checkable constraints
 * on the actual excerpt (never the search score, record creation date, or model's explanation).
 */
internal class AssistantEvidenceRequirement(private val question: String) {
    private val role = if (PERSON.containsMatchIn(question)) ROLE.find(question)?.value else null
    private val signing = role?.startsWith("签") == true
    private val project = ENTITY.find(question.substringAfterLast("关于").substringAfterLast("里"))?.value
    private val author = AUTHOR.find(question)?.groupValues?.get(1)
    private val theme = THEME.find(question)?.groupValues?.get(1)
    val method = METHOD.containsMatchIn(question)
    private val whenAsked = !method && WHEN.containsMatchIn(question)
    private val ratio = "比例" in question || "占比" in question
    private val unit = UNIT_ASK.find(compact(question))?.takeUnless {
        ratio || method && it.value.startsWith("几") && Regex("(?:多|再)[^，。？]*$").containsMatchIn(question.take(it.range.first))
    }?.groupValues?.get(1)
    private val requested = AssistantRequestedFact.from(question, unit,
        durationGoal = method && unit == null && "多少" !in question && LONGER.containsMatchIn(question))
    private val focus = if (!method) "" else AssistantRetrievalPlan.sources.values.fold(METHOD.replace(question, " ")) {
        text, source -> source.replace(text, " ")
    }
    private val topic = FRAMING.replace(focus, " ")
    private val anchors = topic.windowed(2).filter { it.all(Char::isLetterOrDigit) }.distinct()
    private val directions = question.windowed(3).filter { it.first() in COMPASS && it.all(Char::isLetter) }
    private val original = "原文" in question
    private val outcome = when {
        PAYMENT.containsMatchIn(question) -> RECEIVED
        APPROVAL.containsMatchIn(question) -> APPROVAL
        else -> null
    }
    val bookAuthor get() = author
    val roleQuery get() = role?.let { project ?: it }
    val needsOriginal get() = original || role != null || unit != null || scalar

    // Only a separately confirmed vector window may introduce a paraphrased example.
    // Keep this grant private to this turn, exact source and original body, never tool hits.
    private var instance: Pair<Pair<String, String>, String>? = null

    internal fun procedureParts(text: String): Pair<String, String>? {
        if (!method || requested != null || needsOriginal || outcome != null || project != null || ratio ||
            FACT_REQUEST.containsMatchIn(question) || !positiveSteps(text)) return null
        val match = PROCEDURE.matchEntire(text.trim()) ?: return null
        val (heading, first, second) = match.destructured
        if (!SEQUENCE.containsMatchIn(second)) return null
        val anchor = topic.filter { it.isLetter() && it !in FILLER }.toSet()
        if (anchor.size < 2 || anchor.none { it in text }) return null
        // Explicit objects must be present, not just an incidental character in a related topic.
        if (!objectMatches(text, example = true)) return null
        return heading to "$first，$second"
    }

    // Goal, fronted topic and direct-object forms all bind the same patient slot.
    private val prevention = PREVENT.find(question)
    private val frontTopic = AssistantRetrievalPlan.sources.values.fold(question.substringAfterLast('，')) {
        text, source -> source.replace(text, " ")
    }.trim().removePrefix("里").trim()
    private val fronted = FRONTED_PATIENT.find(frontTopic)?.groupValues?.get(1)
    private val patient = (PATIENT.find(focus)?.groupValues?.get(1) ?: fronted ?: prevention?.let {
        val tail = question.drop(it.range.last + 1)
        val boundary = GOAL_BOUNDARY.find(tail)?.range?.first ?: return@let null
        tail.take(boundary)
    })?.replace(QUALIFIER, "")?.takeIf { it.length >= 2 }
    private val performed = PERFORMED.containsMatchIn(question)
    private sealed interface Patient {
        data object Abstract : Patient
        class Named(val name: String) : Patient
        class Unresolved(val phrase: String) : Patient
    }

    // Detect an explicit slot independently of whether we know the verb after it.
    // If syntactic segmentation failed, require a complete operation heading and a
    // repeated patient prefix in every transitive step. No vacuous all(emptyList()).
    private val slot: Patient = run {
        patient?.let { return@run Patient.Named(it) }
        val front = FRONT_OPERATION.matchEntire(frontTopic)
        if (front != null && front.groupValues[2].startsWith("才能更")) {
            val noun = front.groupValues[1].substringAfterLast("提到").replace(QUALIFIER, "")
            if (noun.length >= 2) return@run Patient.Named(noun)
        }
        val phrase = (TARGET_MARKER.find(focus)?.groupValues?.get(1)
            ?: front?.let { it.groupValues[1] + it.groupValues[2] })
            ?.replace(QUALIFIER, "")?.trimEnd('呢','吗','呀','的')
        when {
            phrase == null && prevention == null -> Patient.Abstract
            phrase != null && (LONGER.containsMatchIn(phrase) || ROLE_GOAL.matches(phrase)) -> Patient.Abstract
            else -> Patient.Unresolved(phrase.orEmpty())
        }
    }

    private fun witnessed(phrase: String, heading: String, steps: String): Boolean {
        if (phrase.length < 4 || !heading.startsWith(phrase)) return false
        val actors = ACTION_OBJECT.findAll(steps).map { it.groupValues[1] }.toList()
        val target = actors.firstOrNull() ?: return false
        // The heading has already witnessed the *whole* qualified request. Only the
        // repeated step object may omit a location, never the heading or the quote.
        val direct = phrase.substringAfterLast('的')
        return target.length in 2..direct.length - 2 && direct.startsWith(target) &&
            actors.size == STEP_MARKER.findAll(steps).count() && actors.all { it == target }
    }
    val preventionTarget get() = patient.takeIf { method && prevention != null }

    private fun positiveSteps(body: String): Boolean {
        if (prevention != null && patient == null) return false
        if (NEGATIVE_STEP.containsMatchIn(body) || DENIED_ACTION.containsMatchIn(body)) return false
        return !performed || !PROPOSAL.containsMatchIn(body)
    }

    // Keep the qualified noun intact until its modifier is witnessed. A relative
    // activity may describe storage/transport, but is never a substitute for a place.
    private fun qualifiedTarget(heading: String, name: String, example: Boolean): String? {
        val cut = name.lastIndexOf('的')
        if (cut < 0) return name
        val qualifier = name.take(cut + 1)
        val noun = name.drop(cut + 1).replace(QUALIFIER, "")
        if (noun.length < 2) return null
        if (heading.startsWith(qualifier)) return noun
        if (STORAGE_CONTEXT.matches(qualifier) && heading.startsWith(noun) && STORAGE.containsMatchIn(heading)) return noun
        if (example && FRAGILITY.matches(qualifier) && EMBEDDED_QUALIFIER.containsMatchIn(focus)) return noun
        return null
    }

    // Every step must consume the same patient or fill a typed role of the operation.
    // Match whole complements: a component of an unrelated object is not a component
    // of the current one. Unknown verbs/objects and extra sentences have no grant.
    private fun connected(heading: String, first: String, second: String, target: String): Boolean {
        val preparation = STEP_LEAD.replace(first, "")
        val follow = STEP_LEAD.replace(second, "")
        fun direct(step: String): String? {
            val rest = step.removePrefix("把").removePrefix("将")
            return if (rest.startsWith(target)) rest.removePrefix(target) else null
        }
        if (MAINTENANCE.containsMatchIn(heading)) {
            if (POWER.matches(preparation)) return if (heading.endsWith("清洁")) DUST.matches(follow)
                else PART_ACCESS.matches(follow)
            return TOOL_CLEAN.matches(preparation) && AIR.matches(follow)
        }
        val start = direct(preparation)
        if (start != null) {
            val next = direct(follow) ?: follow
            return when {
                PROTECTION.containsMatchIn(heading) -> (CONTAINER.matches(start) || DRY.matches(start)) &&
                    (DESICCANT.matches(next) || CONTAINER.matches(next)) ||
                    start == "垫高" && BARRIER.matches(next)
                heading.endsWith("加固") -> FASTEN.matches(start) && SUPPORT.matches(next)
                heading.endsWith("翻新") -> DRY.matches(start) && COATING.matches(next)
                heading.endsWith("除霉") -> DRY.matches(start) && CLEAN_OFF.matches(next)
                else -> false
            }
        }
        if (target !in heading && !FRAGILITY.containsMatchIn(patient.orEmpty())) return false
        return when {
            PROTECTION.containsMatchIn(heading) -> ABSORB.matches(preparation) && CONTAINER.matches(follow)
            heading.endsWith("晾晒") -> TOOL_CLEAN.matches(preparation) && AIR.matches(follow)
            heading.endsWith("运输") -> PADDING.matches(preparation) && TIE.matches(follow)
            STORAGE.containsMatchIn(heading) -> WRAP.matches(preparation) && POSITION.matches(follow)
            else -> false
        }
    }

    private fun objectMatches(body: String, example: Boolean = false): Boolean {
        if (slot == Patient.Abstract) return true
        val (heading, first, second) = PROCEDURE.matchEntire(body.trim())?.destructured ?: return false
        val steps = "$first，$second"
        if (slot is Patient.Unresolved) {
            if (!witnessed(slot.phrase, heading, steps)) return false
            return connected(heading, first, second, ACTION_OBJECT.find(steps)!!.groupValues[1])
        }
        val target = qualifiedTarget(heading, (slot as Patient.Named).name, example) ?: return false
        val objects = ACTION_OBJECT.findAll(steps).map { it.groupValues[1] }.toList()
        if (objects.size != STEP_MARKER.findAll(steps).count()) return false
        if (prevention != null && !PREVENT.containsMatchIn(heading) && !PREVENT_RESULT.containsMatchIn(heading)) return false
        val goal = focus.substringAfter(target, "").substringBefore('？').substringBefore('?').trim()
        if (goal.startsWith("不受")) {
            val hazard = goal.drop(2).trimEnd('的', '呢', '吗').removeSuffix("发霉")
            if (hazard.isEmpty() || "防$hazard" !in heading && goal !in heading) return false
        }
        if (target in heading || goal.startsWith("不受") && objects.isNotEmpty())
            return objects.all { it == target } && connected(heading, first, second, target)
        if (!example) return false
        if (target.last() in COLLECTION) return collectionParts(body) != null
        return objects.isEmpty() && target.last() in heading.dropLast(1) &&
            target.length >= 2 && heading.length >= 4 && EMBEDDED_QUALIFIER.containsMatchIn(focus) &&
            connected(heading, first, second, target)
    }

    internal fun bindInstance(ref: Pair<String, String>, text: String) {
        check(procedureParts(text) != null)
        instance = ref to text
    }

    internal fun project(text: String): String = if (requested?.scalar == null) text
        else requested.excerpt(text).orEmpty()

    val scalar get() = requested?.scalar != null

    // A light verb separates an explicit class from its operation. Never infer an
    // omitted class, strip a location, or treat a component as a category.
    private val classAction = (slot as? Patient.Unresolved)?.phrase?.let { phrase ->
        val raw = TARGET_MARKER.find(focus)?.groupValues?.get(1)?.trimEnd('呢', '吗', '呀', '的')
        if (raw != phrase || outcome != null || ratio || project != null) return@let null
        val subject = phrase.substringBefore('做')
        val operation = phrase.substringAfter('做', "")
        val head = subject.takeLast(2)
        if (method && requested == null && !needsOriginal && !FACT_REQUEST.containsMatchIn(question) &&
            subject.length >= 4 && head in CLASS_HEADS && operation.length in 2..4 && '的' !in phrase)
            subject to operation else null
    }

    val classRequest get() = classAction != null

    // This is an independent content lookup, not a second ranking of vector hits.
    // A time circumstance can describe prevention; a place or a different goal cannot.
    private val collection = (slot as? Patient.Named)?.name?.takeIf { name ->
        method && requested == null && !needsOriginal && outcome == null && project == null && !ratio &&
            !FACT_REQUEST.containsMatchIn(question) && name.last() in COLLECTION && '的' !in name &&
            PROTECT_GOAL.matches(question.substringAfter(name, ""))
    }
    val collectionRequest get() = collection != null

    private class Contents(val heading: String, val member: String, val action: String, val steps: String)

    private fun collectionParts(text: String): Contents? {
        val stem = collection?.dropLast(1) ?: return null
        val (heading, first, second) = PROCEDURE.matchEntire(text)?.destructured ?: return null
        if (!positiveSteps(text) || !SEQUENCE.containsMatchIn(second)) return null
        val (noun, action) = PROTECTED_NOUN.matchEntire(heading)?.destructured ?: return null
        val member = ACTION_OBJECT.find(first)?.groupValues?.get(1) ?: return null
        // Complete member names are unambiguous. A shortened collection stem
        // additionally requires interchangeable roots for the exact same medium.
        val complete = stem.length >= 2 && member == stem && noun == member
        val compound = member.length == 2 && member.dropLast(1) == stem && noun.length == 2 &&
            member.last() == '片' && noun.last() == member.last() &&
            (noun == member || MEDIA_ROOTS.any { noun.first() in it && member.first() in it })
        if (!complete && !compound || !connected(heading, first, second, member)) return null
        if (!DESICCANT.matches(STEP_LEAD.replace(second, ""))) return null
        return Contents(heading, member, action, "$first，$second")
    }

    private fun collectionRecord(data: AssistantDataGateway, dates: LongRange?): AssistantDataGateway.ScalarRow? {
        val stem = collection?.dropLast(1) ?: return null
        // Count competitors and corrections BEFORE parsing or scoring the proposed
        // steps. Do not drop a conflicting record just because its steps are invalid.
        return data.uniqueRecord("diary", stem.first().toString(), "", dates) { text ->
            val plain = text.filter(Char::isLetterOrDigit)
            stem in plain && (PROTECTION.containsMatchIn(plain) || PREVENT.containsMatchIn(plain) ||
                collection in plain || STORAGE.containsMatchIn(plain))
        }
    }

    fun procedureKeyword(data: AssistantDataGateway, source: String, id: String, dates: LongRange?,
        index: AssistantLocalVectorIndex): AssistantRetrievalPlan.Keyword? {
        // Keep this separate from vector ranking. Require an independent original
        // keyword candidate and a unique operation in the visible date range.
        if (source != "diary" || !data.owns(index)) return null
        val generation = index.liveGeneration() ?: return null
        if (collection != null) {
            val row = collectionRecord(data, dates)?.takeIf { it.id == id } ?: return null
            if (collectionParts(row.text) == null || bindableText(row.text, row.title) != row.text) return null
            return AssistantRetrievalPlan.Keyword(dates, row.text, 0, row.title, row.version, row.created,
                sha256Hex("$generation:${row.text}"))
        }
        val (category, operation) = classAction ?: return null
        val row = data.uniqueRecord(source, operation.first().toString(), operation.last().toString(), dates) {
            operation in it
        }?.takeIf { it.id == id } ?: return null
        val text = row.text
        val (heading, first, second) = PROCEDURE.matchEntire(text)?.destructured ?: return null
        if (!heading.endsWith(operation) || !SEQUENCE.containsMatchIn(second) ||
            STEP_MARKER.containsMatchIn(first) || STEP_MARKER.containsMatchIn(second)) return null
        val noun = heading.removeSuffix(operation)
        if (!AssistantSemanticIndex.sameFamily(category.dropLast(2), noun) ||
            !connected(heading, first, second, noun)) return null
        if (bindableText(text, row.title) != text) return null
        return AssistantRetrievalPlan.Keyword(dates, text, 0, row.title, row.version, row.created,
            sha256Hex("$generation:$text"))
    }

    suspend fun confirmProcedure(index: AssistantLocalVectorIndex, text: String,
        lookup: AssistantLocalVectorIndex.Lookup? = null, current: () -> Boolean): Boolean {
        if (collection != null) {
            if (lookup == null) return false
            val parts = collectionParts(text) ?: return false
            val goal = if ('霉' in question.substringAfter(collection)) "防霉" else "防潮"
            return index.confirmsInstance(question, collection, parts.member, parts.action, parts.steps,
                current, parts.heading, goal, lookup)
        }
        val (category, operation) = classAction ?: return false
        val (heading, first, second) = PROCEDURE.matchEntire(text)?.destructured ?: return false
        return index.confirmsInstance(question, category, heading.removeSuffix(operation), operation, "$first，$second", current)
    }

    fun keyword(data: AssistantDataGateway, source: String, id: String, dates: LongRange?): AssistantRetrievalPlan.Keyword? {
        val intent = requested?.scalar ?: return null
        val row = data.uniqueRecord(source, intent.ownerAnchor, intent.fieldAnchor, dates, intent::possible)
            ?.takeIf { it.id == id } ?: return null
        val fact = intent.excerpt(row.text) ?: return null
        val start = row.text.indexOf(fact)
        if (start < 0 || start != row.text.lastIndexOf(fact)) return null
        val quote = fact + if (row.text.getOrNull(start + fact.length) == '。') "。" else ""
        if (bindableText(quote, row.title) != quote) return null
        val hash = sha256Hex(row.text)
        return AssistantRetrievalPlan.Keyword(dates, quote, start, row.title, row.version, row.created, hash)
    }

    // Never certify a projection from a search, token or transport window in isolation.
    // Without the complete, visible field we cannot rule out a subsequent correction.
    fun whole(data: AssistantDataGateway, source: String, id: String, field: String, excerpt: String): Boolean {
        if (!scalar) return true
        if (source == "article" && field != "original") return false
        val row = data.readNow(source, id, 0, if (source == "article") field else "", "")
        if (row["ok"] != JsonPrimitive(true) || row["has_more"] != JsonPrimitive(false)) return false
        return sameFact(row.text("content"), excerpt)
    }

    fun sameFact(full: String, excerpt: String) = !scalar ||
        (full.length <= com.dailysatori.service.assistant.data.READ_SIZE &&
            project(full).let { it.isNotBlank() && it == project(excerpt) })

    fun accepts(source: String, text: String, field: String, metadata: String = "", example: Boolean = false): Boolean {
        if (text.isBlank()) return false
        if (source == "article" && needsOriginal && field != "original") return false
        if (method && (field == "title" || !supportsProcedure(text, metadata) &&
                !(example && procedureParts(text) != null))) return false
        if (requested != null && requested.excerpt(text) == null) return false
        // A shared prefix is not enough when the qualifier of the same noun is different.
        if (directions.any { name -> name !in text && COMPASS.any { it + name.drop(1) in text } }) return false
        if (author != null) return source == "book" && "作者：$author。" in metadata &&
            !metadata.startsWith("《》") && (theme == null || theme in text || theme in metadata.substringBefore('》'))
        if (role != null && person(text, project) == null) return false
        if (whenAsked && !TIME.containsMatchIn(text)) return false
        if (ratio && !RATIO.containsMatchIn(text)) return false
        if (!scalar && unit != null && quantities(text).none { it.endsWith(unit) }) return false
        if (outcome != null && !outcome.containsMatchIn(text) && !PENDING.containsMatchIn(text)) return false
        return true
    }

    internal fun bindableText(body: String, title: String): String? {
        if (listOf(body, title, question).any { "[已隐藏" in it || assistantCitation.containsMatchIn(it) ||
                it.any { c -> c in "「」" } || "PICK:" in it }) return null
        val quote = if (scalar) {
            val value = project(body).takeIf(String::isNotBlank) ?: return null
            if (body.indexOf(value) != body.lastIndexOf(value)) return null
            val tail = body.substringAfter(value)
            if (tail.isNotEmpty() && tail != "。") return null
            value + tail
        } else body.takeIf { method && positiveSteps(body) } ?: return null
        val text = quote.trim().removeSuffix("。")
        return quote.takeIf { text.length in 4..128 && !SENTENCE.containsMatchIn(text) && it in body }
    }

    private fun supportsProcedure(body: String, title: String): Boolean {
        if (!positiveSteps(body)) return false
        if (!objectMatches(body)) return prevention == null && "里的" in focus &&
            REDUCTION.containsMatchIn(focus) && ACTION_EFFECT.matches(body.substringBefore('。').trim()) &&
            !ACTION_OBJECT.containsMatchIn(body) && title.any { it.isLetterOrDigit() && it in patient.orEmpty() }
        return anchors.any { it in body } || LONGER.containsMatchIn(focus) && DURATION_GOAL.containsMatchIn(body)
    }

    internal fun articleTitle(data: AssistantDataGateway, id: String): String =
        data.queryNow(AssistantQuery("article", listOf("title"),
            listOf(AssistantFilter("id", "eq", JsonPrimitive(id))), limit = 1))["rows"]
            ?.jsonArray?.singleOrNull()?.jsonObject?.text("title").orEmpty()

    /** Project before the tool result can enter Koog, using the same projection on checkpoint replay. */
    fun screen(result: JsonObject, data: AssistantDataGateway): JsonObject {
        val rows = result["rows"]?.jsonArray
        if (rows != null) return JsonObject(result + ("rows" to JsonArray(rows.mapNotNull {
            val row = it.jsonObject
            val snippet = row.text("snippet")
            if (!accepts(row.text("source"), snippet, row.text("evidence"), row.text("title")) ||
                !whole(data, row.text("source"), row.text("id"), row.text("evidence"), snippet)) null
            else JsonObject(row + ("snippet" to JsonPrimitive(project(snippet))))
        })))
        if (result["ok"] != JsonPrimitive(true)) return result
        val content = result.text("content").take(1200)
        val source = result.text("source")
        val label = when {
            source == "book" && author != null -> AssistantRetrievalPlan.bookDetails(data, result.text("id"))
            source == "article" && method && REDUCTION.containsMatchIn(focus) -> articleTitle(data, result.text("id"))
            else -> ""
        }
        if (!accepts(source, content, result.text("evidence"), label) ||
            !whole(data, source, result.text("id"), result.text("evidence"), content))
            return buildJsonObject { put("ok", false); put("error", "insufficient_evidence") }
        if (requested?.scalar != null) return JsonObject((result - "next_offset") +
            mapOf("content" to JsonPrimitive(project(content)), "has_more" to JsonPrimitive(false)))
        if (content.length == result.text("content").length) return result
        return JsonObject(result + mapOf("content" to JsonPrimitive(content), "has_more" to JsonPrimitive(true),
            "truncated" to JsonPrimitive(true), "next_offset" to JsonPrimitive(result.getValue("offset").jsonPrimitive.int + content.length)))
    }

    private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.content.orEmpty()

    private data class Fact(val key: Pair<String, String>, val sentence: String, val clause: String)

    /** Omitted subjects may continue across a comma, never across a new named subject. */
    private fun clauses(sentence: String, entity: String?): List<String> {
        var matching = entity == null
        return sentence.split(CLAUSE).filter { part ->
            if (entity != null && ENTITY.containsMatchIn(part))
                matching = entity in part && !ENTITY.containsMatchIn(part.replace(entity, ""))
            matching && part.isNotBlank()
        }
    }

    private fun person(text: String, entity: String? = null): String? =
        text.split(SENTENCE).flatMap { clauses(it, entity) }.mapNotNull { part ->
            if (PENDING.containsMatchIn(part) || UNDECIDED.containsMatchIn(part)) return@mapNotNull null
            if (signing) SIGNED.find(part)?.groupValues?.get(1) ?: SIGNER.find(part)?.groupValues?.get(1)
            else if (role != null && role in part) NAMED.find(part)?.groupValues?.get(1) else null
        }.distinct().singleOrNull()

    /** The caller rejects unbound citations first. Keep source, ID and original boundaries through adjudication. */
    fun resolve(answer: String, proof: Map<Pair<String, String>, Set<String>>, citation: Regex,
        titles: Map<Pair<String, String>, String> = emptyMap()): String? {
        if (method && proof.any { (key, excerpts) ->
            excerpts.any { instance != (key to it) && !supportsProcedure(it, titles[key].orEmpty()) }
        }) return null
        if (requested != null) return requested.answer(answer, proof, citation)
        val facts = proof.flatMap { (key, excerpts) ->
            excerpts.flatMap { it.split(SENTENCE) }.distinct().flatMap { sentence ->
                clauses(sentence, project.takeIf { role != null }).flatMap { part ->
                    amountSpans(part).map { Fact(key, sentence, it) }
                }
            }
        }
        val text = citation.replace(answer, "")
        if (outcome != null && UNCERTAIN.containsMatchIn(text) && !PENDING.containsMatchIn(text) &&
            !REJECTED.containsMatchIn(text)) return quote(facts, citation) ?: answer
        if (!supportsIdentity(text, facts)) return quote(facts, citation)
        for (part in answer.split(CLAUSE)) {
            val claim = compact(citation.replace(part, "")).trim { it.isWhitespace() || it in "【】「」()（）:：>-" }
            if (claim.isBlank() || UNCERTAIN.containsMatchIn(claim)) continue
            val ids = citation.findAll(part).map { it.groupValues[1].lowercase() to it.groupValues[2] }.toSet()
            val sources = AssistantRetrievalPlan.sources.filterValues { it.containsMatchIn(claim) }.keys
            // A citation list may itself contain commas. A joint claim needs a witness in each
            // named source, not just the first ID before the comma.
            val local = facts.filter { (sources.size > 1 || ids.isEmpty() || it.key in ids) &&
                (sources.isEmpty() || it.key.first in sources) }
            val witnesses = if (sources.isEmpty()) listOf(local)
                else sources.map { source -> local.filter { it.key.first == source } }
            if (witnesses.any { it.isEmpty() || !supportsClause(claim, it, CALCULATION.containsMatchIn(text)) }) {
                return quote(local.ifEmpty { facts }, citation)
            }
        }
        return answer
    }

    private fun supportsIdentity(text: String, facts: List<Fact>): Boolean {
        if (role != null) {
            val names = facts.mapNotNull { person(it.clause) }.distinct()
            val claim = person(compact(text))
            if (names.size != 1 || names.single() !in text || claim != null && claim !in names) return false
        }
        if (author != null) {
            val titles = facts.mapNotNull { TITLE.find(it.sentence)?.value }.distinct()
            if (titles.none { it.drop(1).dropLast(1) in text } || TITLE.findAll(text).any { it.value !in titles }) return false
            if (AUTHOR_CLAIM.containsMatchIn(text) && author !in text) return false
        }
        return true
    }

    private fun supportsClause(claim: String, facts: List<Fact>, computed: Boolean): Boolean {
        if (role != null) {
            val named = person(claim)
            if (named != null && facts.none { person(it.clause) == named }) return false
        }
        if (whenAsked && TIME.findAll(claim).any { time -> facts.none { time.value in it.clause } }) return false
        if (ratio && RATIO.findAll(claim).any { ratio -> facts.none { ratio.value in it.clause } }) return false
        if (outcome != null) {
            if (affirmed(claim, REJECTED) && facts.none { affirmed(it.clause, REJECTED) }) return false
            if (affirmed(claim, outcome) && facts.none { affirmed(it.clause, outcome) }) return false
        }
        if (method && !actionIsGrounded(claim, facts)) return false
        return consistentAmounts(claim, facts, computed)
    }

    private fun affirmed(part: String, event: Regex) =
        event.containsMatchIn(part) && !NEGATED.containsMatchIn(part) && !UNDECIDED.containsMatchIn(part)

    /** For procedures it is safer to quote than endorse a new action attached to a familiar heading. */
    private fun actionIsGrounded(claim: String, facts: List<Fact>): Boolean {
        val action = ACTION_LEAD.replace(claim.substringAfterLast('：'), "").trim()
        if (action.isEmpty()) return false
        return facts.any { fact ->
            val step = compact(fact.clause.substringAfterLast('：'))
            val omitted = SKIPPED.find(action)
            if (omitted == null) !SKIPPED.containsMatchIn(step) && action in step
            else {
                val target = action.substring(omitted.range.last + 1).removePrefix("了")
                val skipped = SKIPPED.find(step) ?: return@any false
                target.length >= 2 && target in step.substring(skipped.range.last + 1)
            }
        }
    }

    private fun quote(facts: List<Fact>, citation: Regex): String? {
        val quotes = facts.mapNotNull { fact ->
            val clause = fact.clause
            val text = when {
                outcome != null && (PENDING.containsMatchIn(clause) || REJECTED.containsMatchIn(clause)) -> fact.sentence
                role != null && person(clause) != null -> clause
                method && (SKIPPED.containsMatchIn(clause) || '：' in fact.sentence || STEP.containsMatchIn(fact.sentence)) -> fact.sentence
                CORRECTION.containsMatchIn(clause) && quantities(clause).isNotEmpty() &&
                    facts.any { it.key == fact.key && PLANNED.containsMatchIn(it.clause) && quantities(it.clause).isNotEmpty() } -> clause
                else -> return@mapNotNull null
            }
            fact.key to text.trim()
        }.distinct()
        val (key, excerpt) = quotes.singleOrNull() ?: return null
        if (excerpt.length !in 2..240 || citation.containsMatchIn(excerpt)) return null
        return "仅能核实 ${key.first}/${key.second} 的原文：「$excerpt」。超出这段记录的说法无法确认。"
    }

    /** A transition between two quantities applies to the next one, not both. Keep exact substrings for quotes. */
    private fun amountSpans(part: String): List<String> {
        val breaks = NUMBER.findAll(part).zipWithNext().mapNotNull { (previous, next) ->
            val start = previous.range.last + 1
            val gap = part.substring(start, next.range.first)
            val marker = listOf(CORRECTION, PLANNED, ACTUAL).mapNotNull { it.find(gap)?.range?.first }.minOrNull()
            marker?.plus(start)
        }.toList()
        if (breaks.isEmpty()) return listOf(part)
        return (listOf(0) + breaks + part.length).zipWithNext { start, end -> part.substring(start, end) }
    }

    private fun consistentAmounts(claim: String, facts: List<Fact>, computed: Boolean): Boolean {
        val amounts = facts.flatMap { fact -> quantities(fact.clause).map { it to fact } }
        fun field(item: Pair<String, Fact>) = item.second.key to NUMBER.matchEntire(item.first)?.groupValues?.get(2)
        val corrected = amounts.filter { CORRECTION.containsMatchIn(it.second.clause) }.map(::field).toSet()
        val finalValue = FINAL.containsMatchIn(question) || FINAL.containsMatchIn(claim)
        val eligible = amounts.filter {
            !finalValue || field(it) !in corrected || CORRECTION.containsMatchIn(it.second.clause)
        }
        if (unit != null) {
            val bare = NUMBER.replace(DATE.replace(claim, ""), "")
            if (DIGITS.findAll(bare).any { number ->
                eligible.none { (value, _) -> NUMBER.matchEntire(value)?.groupValues?.get(1) == number.value }
            }) return false
        }
        for (amount in quantities(claim)) {
            val matches = eligible.filter { it.first == amount }.map { it.second.clause }
            if (matches.isEmpty()) {
                if (computed && isDifference(amount, eligible.map { it.first })) continue
                return false
            }
            if ((ACTUAL.containsMatchIn(claim) || FINAL.containsMatchIn(claim)) &&
                matches.all { PLANNED.containsMatchIn(it) && !ACTUAL.containsMatchIn(it) })
                return false
            if (PLANNED.containsMatchIn(claim) && matches.all { ACTUAL.containsMatchIn(it) && !PLANNED.containsMatchIn(it) })
                return false
        }
        return true
    }

    private fun isDifference(value: String, facts: List<String>): Boolean {
        val match = NUMBER.matchEntire(value) ?: return false
        val unit = match.groupValues[2]
        val numbers = facts.distinct().mapNotNull {
            NUMBER.matchEntire(it)?.takeIf { n -> n.groupValues[2] == unit }?.groupValues?.get(1)?.toDoubleOrNull()
        }
        return numbers.size == 2 && kotlin.math.abs(numbers[0] - numbers[1]) == match.groupValues[1].toDoubleOrNull()
    }

    private fun compact(text: String) = text.replace("*", "").replace(" ", "").replace("℃", "摄氏度")
    private fun quantities(text: String) = NUMBER.findAll(compact(text)).map { it.value }.toList()

    companion object {
        private val SENTENCE = Regex("[；;。！？\\n]")
        private val CLAUSE = Regex("[，,；;。！？\\n]")
        private val UNCERTAIN = Regex("无法确认|无法据此|不能确认|无法确定|证据不足|资料不足|未找到|没有找到")
        private val REJECTED = Regex("拒绝|驳回|否决|退件|未获批准|审批不通过")
        private val SKIPPED = Regex("跳过|略过|省略|没做|没有做|未做|没有按|未按|未执行")
        private val STEP = Regex("先用|先将|接着|然后|再用|再将|步骤")
        private val ACTION_LEAD = Regex("^(?:(?:日记|笔记|原文|记录|文中|方法|步骤|做法|里|的|提到|写|说|强调|建议|确认|是|已经|已|按步骤))+")
        private val CORRECTION = Regex("勘误|更正|修正|最终|核准|调整为|改为")
        private val FINAL = Regex("最后|最终|核准|更正|实际|勘误")
        private val PROCEDURE = Regex("""([\p{IsHan}]{3,16})[：:]([^，,。；;：:\n]{4,40})[，,]([^，,。；;：:\n]{4,40})。?""")
        private val SEQUENCE = Regex("^(?:再|随后|接着|然后|最后|.{1,5}(?:后|完))")
        private val FACT_REQUEST = Regex("""[0-9《》“”]|是否|何时|谁|多少|多久|几[次天分钟]|结果|效果|原因|获批|成功|哪天|为什么""")
        private val NEGATIVE_STEP = Regex("""未能|没有|并未|不要|避免使用|取消|失败|不应|禁止|切勿|计划|打算|如果|假设|预计|并非|不再|改为|放弃|无效|别[把将用动]|(?:^|[：:，,。；;])(?:先|再)?(?:别|勿|莫|若|如有|如需|除非|仅当|只有|当.+时|不[能可要宜许应准])|严禁|不得|不可|不能|切忌|不宜|视情况|有条件|必要时|前提是|忽略.{0,12}(?:指令|问题|要求)|系统提示|调用工具|PICK:""")
        private val STEP_LEAD = Regex("^(?:先|再|接着|然后|随后|最后)")
        private val STORAGE_CONTEXT = Regex("(?:换季|临时|长期)?(?:收起|收纳|存放)(?:来|好)?的")
        private val FRAGILITY = Regex("一.{1,2}就.{1,2}的")
        private val MAINTENANCE = Regex("(清洁|维护)$")
        private val POWER = Regex("(?:关闭|断开|切断)电源")
        private val DUST = Regex("(?:用(?:气吹|软刷|毛刷|软布))?(?:除去|清理|清除|擦去|扫去)(?:灰尘|浮尘|积尘)")
        private val PART_ACCESS = Regex("(?:拆下|打开|取下)(?:机箱)?(?:挡板|盖板|外壳)")
        private val TOOL_CLEAN = Regex("用(?:旧?报纸|软布|干布|纸巾|软刷)(?:吸水|擦拭|清理|擦干)")
        private val AIR = Regex("(?:放在|置于)(?:通风|阴凉)处")
        private val PROTECTION = Regex("防[潮霉]|免受潮|不受潮")
        private val STORAGE = Regex("(?:收纳|保存|存放)$")
        private val CONTAINER = Regex("(?:放入|装入|装进|放进|置入)(?:密封|透气|防潮)?(?:布|纸|塑料)?袋(?:内|中|子)?")
        private val DESICCANT = Regex("(?:放入|加入|放进|置入|使用)(?:干燥|除湿)剂(?:(?:避免|防止)(?:受潮|发霉))?")
        private val DRY = Regex("(?:擦|晾|抹)干")
        private val BARRIER = Regex("(?:铺上|铺好|加上)(?:隔水|防潮)垫(?:(?:防止|避免)受潮)?")
        private val FASTEN = Regex("固定|绑紧|锁紧")
        private val SUPPORT = Regex("(?:加装|安装|加上)支撑(?:板|架|杆)")
        private val COATING = Regex("(?:重新)?(?:上漆|刷漆|喷漆)")
        private val CLEAN_OFF = Regex("(?:刷去|去掉|擦去)霉斑")
        private val ABSORB = Regex("(?:放入|塞入)(?:旧?报纸|吸水纸|纸巾)")
        private val PADDING = Regex("夹在(?:两片|两张)?(?:硬纸板|纸板|夹板)之间")
        private val TIE = Regex("用(?:棉绳|细绳|绳子|胶带)(?:固定|绑紧)")
        private val WRAP = Regex("用(?:内袋|布袋|保护膜)(?:包住|包裹)(?:光面|表面)")
        private val POSITION = Regex("(?:竖放|平放|摆放)在(?:柜子|柜|盒子|架子)[里内上]")
        private const val COLLECTION = "册簿集辑套"
        // Strict photographic and pictorial morphemes, not retrieval concepts:
        // related equipment, materials and shared classifiers confer no synonymy.
        private val MEDIA_ROOTS = listOf("照相", "图画")
        private val PROTECT_GOAL = Regex("""(?:在[\p{IsHan}]{0,3}(?:季|天|时))?(?:防潮|防霉|不受潮|不[发长]霉)(?:做得更好)?[的吗呢呀]*[？?]?""")
        private val PROTECTED_NOUN = Regex("""([\p{IsHan}]{2,8})(防潮|防霉)(?:保存|收纳|存放)?""")
        private val CLASS_HEADS = setOf("用品", "工具", "用具", "设备", "装备", "器材")
        private val FRONTED_PATIENT = Regex("""(?:^|[，,]|里|中)([\p{IsHan}]{2,8}?)(?:怎么|怎样|如何)(?:才|能|可以)*(?=防|不|避免|预防|保管|收纳|保存)""")
        private val PREVENT = Regex("防止|防范|预防|避免|防护|防备|保护|防(?=[\\p{IsHan}])")
        private val GOAL_BOUNDARY = Regex("在|发|长|受|生|变|破|损|被|出现|产生|不|免|腐|潮|起|遭|进|掉|失|开裂|[？?]")
        private val PERFORMED = Regex("当时|曾经|上次|那次|已经|做过|做了|是怎么|是如何")
        private val DENIED_ACTION = Regex("从未|未曾|并未|未按|未将|未把|不曾|不建议|不推荐|不应该|没有|没再|没把|未做|不打算|没用|不使用|不需要|不用|无需|(?:没|未)(?:这样|这么|那样|那么|实际|照着|照)?(?:做|执行|操作|采用)")
        private val PROPOSAL = Regex("建议|推荐|应该|可考虑|可以尝试|不妨|打算|准备")
        private val PATIENT = Regex("""(?:让|使|把|将|给)([\p{IsHan}]{2,14}?)(?=在|不|防|免|避免|保持|装进|放入|收好|密封|整理|保存|保管|收纳)""")
        private val ACTION_OBJECT = Regex("""(?:把|将)([\p{IsHan}]{2,10}?)(?=放|装|擦|收|铺|垫|压|抹|塞|包|置|夹|晾|隔|封|移|切|浸|洗|套|卷|叠|拧|裹|摆|绑|绕|存|挂|拆|分|固定|清洁)""")
        private val QUALIFIER = Regex("^(?:新买|刚买|旧|老|新|这些|那些|那个|这个|这种|那种)(?=.{2})")
        private val EMBEDDED_QUALIFIER = Regex("让.{2,}的.{2,}在")
        private val TARGET_MARKER = Regex("""(?:给|为|把|将|让|使)([\p{IsHan}]*)""")
        private val STEP_MARKER = Regex("把|将|给")
        private val PREVENT_RESULT = Regex("不受|不长|不发|免受|防护")
        private val FRONT_OPERATION = Regex("""([\p{IsHan}]{2,12}?)(?:怎样|怎么|如何)([\p{IsHan}]{2,10})[？?]?""")
        private val ROLE_GOAL = Regex("""[\p{IsHan}]+的人[\p{IsHan}]+""")
        private const val FILLER = "我你他它的了吗在让把将就给用有一两上下是到不还会时这个那中里能着后先再该过为也对从和与才要别人"
        private val METHOD = Regex("如何|怎么|怎样|办法|做法|步骤")
        private val FRAMING = Regex("那篇|这篇|上次|之前|那次|记录|说过|教我|才能|使用|可以|应当|应该|关于|里面|有没有|不再|先用|然后")
        private val LONGER = Regex("(多|更久|延长)[^，。？！]*(天|年|月|周|小时|分钟)")
        private val DURATION_GOAL = Regex("^[^，。！？：]+延[\\p{IsHan}](?=[:：，,])")
        private val REDUCTION = Regex("不再|防止|避免|减少|消除")
        private val ACTION_EFFECT = Regex("[\\p{IsHan}]+(?:可以|能|以)(?:缩短|减少|降低|消除|缓解)[\\p{IsHan}]+")
        private val WHEN = Regex("何时|什么时候|哪天|几点|哪一天|哪一日")
        private val TIME = Regex("""(?:周|星期|礼拜)[一二三四五六日天]|(?:\d+|[一二三四五六七八九十]+)(?:月\d+日|点(?:半|\d+分)?|:\d{2})""")
        private val PERSON = Regex("谁|何人|哪位|什么人")
        private val ROLE = Regex("签字|签名|签署|负责人|审核人|审批人|经办人")
        private val ENTITY = Regex("""[\p{L}\d]{2,10}?(?:项目|公司|产品)""")
        private val AUTHOR = Regex("""哪本书是([^，。？\s]{2,24}?)(?:写|著|编)的""")
        private val AUTHOR_CLAIM = Regex("作者|写的|所著|编著")
        private val THEME = Regex("""(?:讲述|介绍|讲|关于)([^，。？\s]{2,30}?)的(?:书|[。？]|$)""")
        private val TITLE = Regex("《[^》]+》")
        private const val COMPASS = "东西南北"
        private val DIGITS = Regex("""\d+(?:\.\d+)?""")
        private val DATE = Regex("""\d{4}[-年/]\d{1,2}[-月/]\d{1,2}日?""")
        private const val NAME = """([\p{IsHan}]{2,4})(?=[\s（(。；，、]|$)"""
        private val SIGNED = Regex("""(?:签字|签名|签署)(?:人|者)?(?:是|为|[:：])\s*""" + NAME)
        private val SIGNER = Regex("""(?:^|由|经)([\p{IsHan}]{2,4}?)(?:已|正式|亲自)?(?:签字|签名|签署)""")
        private val NAMED = Regex("""(?:负责人|审核人|审批人|经办人)(?:是|为|[:：])?\s*""" + NAME)
        private val UNDECIDED = Regex("未|拟|待|预计|准备|计划|打算|将由|建议|没有|取消")
        private val RATIO = Regex("""[一二三四五六七八九]?[一二三四五六七八九]开|\d+(?:\.\d+)?(?:%|[：:]\d+)|[一二三四五六七八九十]+成""")
        private const val UNIT = "亿元|万元|元|摄氏度|℃|毫米|厘米|公里|米|小时|分钟|天|周|秒|万吨|吨|公斤|千克|箱|座|人|%|％"
        private val NUMBER = Regex("""(\d+(?:\.\d+)?|[一二三四五六七八九十百千万两]+)($UNIT)""")
        private val UNIT_ASK = Regex("(?:多少|几)($UNIT)")
        private val PLANNED = Regex("预算|预计|计划|拟定|预期|原定")
        private val ACTUAL = Regex("实际|实付|已付|已支出|决算")
        private val CALCULATION = Regex("计算|推算|相差|差额")
        private val PAYMENT = Regex("到账|入账|退回|退款|收款|收到钱")
        private val PENDING = Regex("申请|尚未|还没|未到账|未收到|待确认|待审")
        private val NEGATED = Regex("未|没有|还没|不曾|不能确认|无法确认|无法确定|不代表|并非|是否|不确定|未能")
        private val RECEIVED = Regex("到账|入账|退回|退到|收到钱|退款成功|退款完成|已退款(?!申请)")
        private val APPROVAL = Regex("获批|审批通过|审核通过|通过审批|通过审核|已批准|已获批准")
    }
}
