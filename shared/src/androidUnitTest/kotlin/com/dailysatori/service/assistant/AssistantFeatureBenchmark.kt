package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Run after the unchanged 96-record holdout benchmark, on its exact same synthetic rows. */
object AssistantFeatureBenchmark {
    private val sources = listOf("article", "diary", "idea_topic")

    private suspend fun hits(data: AssistantDataGateway, term: String) =
        data.search(term, sources, limit = 10).getValue("rows").jsonArray.map { row ->
            row.jsonObject.getValue("source").jsonPrimitive.content + "/" + row.jsonObject.getValue("id").jsonPrimitive.content
        }.toSet()

    private fun keys(vararg ids: Int) = sources.flatMap { s -> ids.map { "$s/$it" } }.toSet()

    private fun report(name: String, samples: List<Long>) {
        val sorted = samples.sorted()
        println("$name us=$samples p50=${sorted[sorted.size / 2]} p95=${sorted[(95 * sorted.size + 99) / 100 - 1]}")
    }

    @JvmStatic fun measure(driver: SqlDriver, n: Int, platform: String) = runBlocking<Unit> {
        val db = AssistantStore(driver)
        val index = AssistantFeatureIndex(driver)
        val before = db.text("PRAGMA page_count")!!.toLong()
        val times = mutableListOf<Long>()
        val prefix = "$platform n=$n x3"
        while (true) {
            val start = System.nanoTime()
            if (index.processBatch() == 0) break
            times += (System.nanoTime() - start) / 1000
            check(times.size <= n + 32)
        }
        val added = (db.text("PRAGMA page_count")!!.toLong() - before) * db.text("PRAGMA page_size")!!.toLong()
        val rows = db.text("SELECT COUNT(*) FROM assistant_feature_posting")
        println("BUILDINDEX $prefix batches=${times.size} totalUs=${times.sum()} addedBytes=$added postings=$rows")
        report("BATCH $prefix", times)
        val hot = AssistantDataGateway(driver)
        val expected = keys(1, n - 1, n)
        for (mode in listOf("cold", "hot")) {
            if (mode == "hot") check(hits(hot, "失眠") == expected)
            val samples = List(if (mode == "cold") 11 else 25) {
                val data = if (mode == "cold") AssistantDataGateway(driver) else hot
                val start = System.nanoTime()
                val result = hits(data, "失眠")
                val elapsed = (System.nanoTime() - start) / 1000
                check(result == expected && data.semanticBuilds == 0L) { "mismatch $result" }
                elapsed
            }
            report("PERSIST $prefix mode=$mode", samples)
        }
        check(hits(hot, "投资 组合") == keys(2, n - 4))
        check(hits(hot, "备份") == keys(n - 2, n - 3))
        db.exec("UPDATE diary SET content='更改后的记录' WHERE id=1")
        val start = System.nanoTime()
        check(index.processBatch() == 1)
        val edit = (System.nanoTime() - start) / 1000
        check(index.processBatch() == 0 && hits(hot, "失眠") == expected - "diary/1")
        println("EDIT $prefix records=1 us=$edit oldTailControls=PASS")
    }
}
