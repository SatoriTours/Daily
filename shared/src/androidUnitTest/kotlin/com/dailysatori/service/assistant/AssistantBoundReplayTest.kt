package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.data.*
import com.dailysatori.service.externalfavorites.sha256Hex
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

/** Replay the already selected, synthetic windows. No retrieval, reranking or live client. */
class AssistantBoundReplayTest {
    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content

    @Test fun existingWindows() {
        val file = System.getenv("DAILY_BOUND_SNAPSHOT")
        assumeTrue(file != null)
        val preserved = "F1 F2 F3 F4 F5 F8 S1 S5 B1 B3 C1 C2 C3 C4 C5 T1 T2 T4 N1 N2 N3 N4 N5 R1 R2 R3 U1 U2 U3 U4 U5 U6".split(" ")
        val rows = File(requireNotNull(file)).readLines().map { Json.parseToJsonElement(it.removePrefix("PAIR ")).jsonObject }
            .filter { it.value("code") in preserved }
        assertEquals(preserved.sorted(), rows.map { it.value("code") }.sorted())
        val prior = System.getenv("DAILY_APPROVED_WINDOW_LOG")?.let { File(it).readText() }
        val native = if (prior == null) PinnedBge(File(requireNotNull(System.getenv("DAILY_VECTOR_DIR"))))
        else {
            // Reuse only the identical approved synthetic inputs and their earlier two-part
            // confirmation. No new similarity, ranking, answer or benchmark result.
            check(sha256Hex(File(requireNotNull(file)).readText()) == "2118b06e3909d39518c7ae8d2e17c5b5d55d3114b8d97c8827b3ee51e4bdd33e")
            check(sha256Hex(prior) == "9a7a4bd3b8a49ea6bafa992e7f12d405f146d6854b52030c2803d0bd6af94beb")
            check(preserved.all { "PILOT snapshot=$it preserved=true" in prior })
            println("PILOT prior confirmations reused; no inference or ranking")
            null
        }
        try {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
                DailySatoriDatabase.Schema.create(db)
                AssistantHoldoutCorpus.populate(db)
                AssistantPilotComparisonTest().fresh(db)
                val data = AssistantDataGateway(db)
                val failures = mutableListOf<String>()
                for (row in rows) {
                    val code = row.value("code")
                    val ok = replay(row, data, native)
                    println("PILOT snapshot=$code preserved=$ok")
                    if (!ok) failures += code
                }
                assertTrue(failures.isEmpty(), "window regression: $failures")
            }
        } finally { native?.close() }
    }

    private fun replay(row: JsonObject, data: AssistantDataGateway, native: PinnedBge?): Boolean {
        val question = row.value("question")
        val req = AssistantEvidenceRequirement(question)
        val items = row.getValue("B").jsonObject.getValue("items").jsonArray
        val code = row.value("code")
        if ((AssistantHoldoutCorpus.canaries + "紫藤盒底").any { it in items.toString() }) return false
        if (items.isEmpty()) {
            val rank = row.getValue("rank").jsonArray
            val top = rank.firstOrNull()?.jsonObject ?: return true // no historical candidate to project
            val score = top.value("score").toDouble()
            if (score < 0.50 || rank.size > 1 && score - rank[1].jsonObject.value("score").toDouble() < 0.04) return true
            val (source, id) = top.value("ref").split('/')
            val field = top.value("field")
            val body = data.readNow(source, id, top.value("start").toInt(), if (source == "article") field else "", "")["content"]?.jsonPrimitive?.content.orEmpty().take(PinnedBge.model.window)
            return !req.accepts(source, body, field, example = true) ||
                !req.method && question.windowed(3).none { it.all(Char::isLetterOrDigit) && it in body }
        }
        return items.all { item ->
            val part = item.jsonObject
            val ref = part.value("ref")
            val (source, id) = ref.split('/')
            val text = part.value("text")
            val field = part.value("field")
            if (field == "local-title") return@all text == req.articleTitle(data, id)
            val meta = part.value("meta")
            val title = if (source == "article") req.articleTitle(data, id) else meta
            if (!req.accepts(source, text, field, title)) {
                if (row.value("decision") != "added" || !req.accepts(source, text, field, title, true)) return@all false
                val parts = req.procedureParts(text) ?: return@all false
                if (native != null && !confirmed(native, question, parts)) return@all false
                if (native == null && text.trimEnd('。') != parts.first + "：" + parts.second) return@all false
                req.bindInstance(source to id, text)
            }
            if (row.value("decision") == "added" && req.bindableText(text, title) == null) return@all false
            if (row.value("decision") == "added" && req.scalar && req.bindableText(text, title) != text)
                return@all verifyNarrowing(data, part, req, title)
            val quote = meta + text
            val answer = req.resolve("$quote（$ref）", mapOf((source to id) to setOf(quote)), assistantCitation,
                mapOf((source to id) to title)) ?: return@all false
            val payload = part.value("resolved")
            if (code == "N1" || code == "U4") return@all answer == payload
            answer == payload || (text.trimEnd('。') in answer && ref in answer)
        }
    }

    private fun verifyNarrowing(data: AssistantDataGateway, item: JsonObject, req: AssistantEvidenceRequirement,
        title: String): Boolean {
        val ref = item.value("ref")
        val (source, id) = ref.split('/')
        val body = item.value("text")
        val selected = req.bindableText(body, title) ?: return false
        val offset = item.value("offset").toInt()
        val field = item.value("field")
        val full = data.readNow(source, id, 0, if (source == "article") field else "", "").value("content")
        val start = offset + body.indexOf(selected)
        val previous = item.value("resolved")
        val expected = body.trimEnd('。').substringAfterLast('。') + "。"
        val projected = req.resolve("$selected（$ref）", mapOf((source to id) to setOf(body)), assistantCitation)
        println("PILOT narrowed offset=$start contiguous=${full.startsWith(selected, start)}")
        return selected == expected && previous.contains(body) && previous.contains(ref) &&
            full.startsWith(body, offset) && full.indexOf(selected) == start && full.lastIndexOf(selected) == start &&
            req.whole(data, source, id, field, body) && projected == "仅据 $ref 的原文：「${selected.trimEnd('。')}」。"
    }

    private fun confirmed(native: PinnedBge, question: String, parts: Pair<String, String>): Boolean {
        val query = PinnedBge.model.normalize(native.infer(question, true))
        fun score(text: String): Double {
            val document = PinnedBge.model.normalize(native.infer(text, false))
            return query.indices.sumOf { query[it].toDouble() * document[it] }
        }
        return score(parts.first) >= 0.40 && score(parts.second) >= 0.32
    }
}
