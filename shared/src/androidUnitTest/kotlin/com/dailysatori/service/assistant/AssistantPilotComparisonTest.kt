package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.AssistantHoldoutCorpus as Corpus
import com.dailysatori.service.assistant.AssistantRetrievalPlan.Evidence
import com.dailysatori.service.assistant.AssistantVectorReadiness.Route
import com.dailysatori.service.assistant.data.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

/** Run only in the pinned host test JVM. Both legs share an immutable keyword plan.
 * The old adapter is used for routing local turns only, never for ranking or inference. */
class AssistantPilotComparisonTest {
    @Test fun frozenPairs() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PAIRS") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        for (group in listOf("original", "fresh")) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            Corpus.populate(db)
            val questions = if (group == "original") Corpus.questions.map { it.code to it.question } else fresh(db)
            val features = AssistantFeatureIndex(db)
            while (features.processBatch() > 0) Unit
            val pilot = checkNotNull(AndroidVectorPilot.verified(db, dir))
            try {
                while (pilot.maintain() > 0) Unit
                AssistantVectorIndex(db, dir, javaClass.classLoader).use { unused ->
                    val adapter = AssistantVectorReadiness(db, unused)
                    for ((code, question) in questions) {
                        val session = if (code == "F1" || code.startsWith("P")) "continuation" else null
                        val route = adapter.route(question, session)
                        pair(db, group, code, route, pilot.index)
                    }
                    check(unused.loads == 0)
                }
            } finally { pilot.close(clear = true) }
        }
    }

    private suspend fun pair(db: JdbcSqliteDriver, group: String, code: String, route: Route, index: AssistantLocalVectorIndex) {
        val data = AssistantDataGateway(db)
        val ranked = mutableListOf<AssistantLocalVectorIndex.Hit>()
        var calls = 0
        val a = route.base
        val b = route.plan?.supplement(data, index, route.question, a, { calls++; ranked += it }) { true } ?: a
        b.forEach { it.verify(data) }
        val result = buildJsonObject {
            put("code", code)
            put("group", group)
            put("question", route.question)
            put("route", route.mode)
            put("calls", calls)
            put("decision", if (b.size > a.size) "added" else if (calls == 0) "baseline" else "rejected")
            put("A", material(route, a))
            put("B", material(route, b))
            putJsonObject("missing") { route.missing.forEach { (source, range) -> put(source, range?.toString()) } }
            putJsonArray("rank") {
                for (hit in ranked) add(buildJsonObject {
                    put("ref", hit.source + "/" + hit.id)
                    put("field", hit.field)
                    put("start", hit.offset)
                    val table = assistantSources.getValue(hit.source).table
                    put("created", AssistantStore(db).text("SELECT created_at FROM $table WHERE id=?", hit.id)!!.toLong())
                    put("score", hit.score)
                    put("selected", b.any { it.window?.hit === hit })
                })
            }
        }
        check((Corpus.canaries + "紫藤盒底").none { it in result.toString() })
        println("PAIR $result")
    }

    private fun material(route: Route, items: List<Evidence>) = buildJsonObject {
        put("surface", route.direct?.text ?: route.plan?.context(items) ?: items.joinToString { "${it.source}/${it.id} ${it.excerpt}" })
        putJsonArray("items") {
            for (item in items) add(buildJsonObject {
                val key = item.source to item.id
                val ref = item.source + "/" + item.id
                val text = item.citation + item.excerpt
                val reply = route.requirement.resolve("$text（$ref）", mapOf(key to setOf(text)), assistantCitation,
                    mapOf(key to item.window?.title.orEmpty()))
                put("ref", ref)
                put("field", item.label)
                put("offset", item.offset)
                put("created", item.createdAt)
                put("meta", item.citation)
                put("text", item.excerpt)
                put("resolved", reply?.takeIf { result ->
                    assistantCitation.findAll(result).map { it.groupValues[1] + "/" + it.groupValues[2] }.toSet() == setOf(ref)
                })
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

    internal fun fresh(db: JdbcSqliteDriver): List<Pair<String, String>> {
        val store = AssistantStore(db)
        val date = kotlinx.datetime.Instant.parse("2025-06-12T08:00:00Z").toEpochMilliseconds()
        fun diary(id: Int, text: String) {
            store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)", id, text, date, date)
        }
        diary(201, "脆弱票根运输：夹在两片硬纸板之间，再用棉绳固定。")
        diary(202, "讨论秩序：手持木勺者才可讲话，说完传给右邻。")
        diary(203, "露营场地预订没有成功，已取消行程。")
        diary(204, "青瓷柜备用门卡藏于紫藤盒底。")
        AssistantPrivacyRepository(db).exclude("diary", "204")
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(201,'庭院设施',?,?,?)",
            "无动力灌溉：将装水的陶罐埋进土中，靠罐壁缓慢渗透。", date, date)
        store.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) VALUES(201,2,'访谈设计',?,'',?,?)",
            "诱导性提问：去掉带有褒贬的形容词，再对照两组回答。", date, date)
        return listOf(
            "T1" to "日记里讲过怎样让一碰就散的旧车票在搬家路上不碎吗？",
            "T2" to "那次在日记里，我是怎么让开会时总抢话的人轮流发言的？",
            "T3" to "我收藏的文章里，怎样不用电就能让菜地在出门后自己喝上水？",
            "T4" to "读书笔记里，怎么发现一个问题其实暗示别人该选哪个答案？",
            "U1" to "文章里说怎样靠这个装置自动给阳台的猫添粮？",
            "U2" to "日记里记的是谁批准了车票修复经费？",
            "U3" to "只看2024年的日记，例会怎么安排发言顺序？",
            "U4" to "日记里写的露营场地已经预订成功了吗？",
            "U5" to "日记里怎样取回青瓷柜里的备用门卡？",
            "U6" to "读书笔记里有没有说诱导性提问会让正确率提高多少个百分点？",
        )
    }
}
