package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.data.AssistantDataGateway
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

/** Identical bytecode for JDBC and the isolated Android shell process. Empty in-memory DB only. */
object AssistantHoldoutBenchmark {
    private val sources = listOf("article", "diary", "idea_topic")
    private val padding = "涓涓溪流穿过青石桥，桥边的老柳树已经抽出新芽。".repeat(72)

    private fun seed(driver: SqlDriver, n: Int) {
        val db = AssistantStore(driver)
        check(db.text("SELECT COUNT(*) FROM article") == "0")
        db.transaction {
            for (i in 1..n) {
                val text = when (i) {
                    1 -> "早期样本甲：凌晨难以入睡。"
                    2 -> "早期样本乙：公募基金分批买入。"
                    n - 4 -> "近期样本乙：公募基金分批买入。"
                    n - 3 -> "近期样本丙：恢复数据时使用移动磁盘。"
                    n - 2 -> padding + "尾段样本丙：恢复数据时使用移动磁盘。"
                    n - 1 -> padding + "尾段样本甲：凌晨难以入睡。"
                    n -> "近期样本甲：凌晨难以入睡。"
                    else -> "石阶测绘编号$i。" + if (i % 4 == 0) padding else "收录地形图。"
                }
                db.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(?,'片段',?,?,?)",
                    i, text, i, i)
                db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)", i, text, i, i)
                db.exec("INSERT INTO idea_topic(id,title,description,status,created_at,updated_at) VALUES(?,'备忘',?,'open',?,?)",
                    i.toString(), text, i, i)
            }
        }
    }

    private suspend fun hits(data: AssistantDataGateway, query: String): Set<String> =
        data.search(query, sources, limit = 10).getValue("rows").jsonArray.map { element ->
            val row = element.jsonObject
            row.getValue("source").jsonPrimitive.content + "/" + row.getValue("id").jsonPrimitive.content
        }.toSet()

    private fun keys(vararg ids: Int) = sources.flatMap { s -> ids.map { "$s/$it" } }.toSet()

    @JvmStatic fun measure(driver: SqlDriver, n: Int, platform: String) = runBlocking<Unit> {
        require(n in listOf(24, 144, 576))
        seed(driver, n)
        val expected = if (n <= 96) keys(n, 1) else keys(n)
        val hot = AssistantDataGateway(driver)
        var coldBuilds = 0L
        var firstHotBuilds = 0L
        for (mode in listOf("cold", "hot")) {
            if (mode == "hot") {
                check(hits(hot, "失眠") == expected)
                firstHotBuilds = hot.semanticBuilds
            }
            val times = mutableListOf<Long>()
            repeat(if (mode == "cold") 11 else 25) {
                val gateway = if (mode == "cold") AssistantDataGateway(driver) else hot
                val start = System.nanoTime()
                val result = hits(gateway, "失眠")
                times += (System.nanoTime() - start) / 1000
                check(result == expected) { "Unexpected sample at n=$n: $result" }
                if (mode == "cold") coldBuilds = gateway.semanticBuilds
            }
            val sorted = times.sorted()
            val p95 = sorted[(95 * sorted.size + 99) / 100 - 1]
            println("BENCH $platform n=$n x3 mode=$mode us=$times p50=${sorted[sorted.size / 2]} p95=$p95")
        }
        val hotBuilds = hot.semanticBuilds - firstHotBuilds
        val checks = linkedMapOf("早期样本甲" to keys(1), "尾段样本甲" to keys(n - 1),
            "投资 组合" to if (n <= 96) keys(n - 4, 2) else keys(n - 4), "备份" to keys(n - 3))
        for ((query, gold) in checks) {
            val result = hits(hot, query)
            println("CONTROL $platform n=$n query=$query got=$result expected=$gold")
        }
        println("INDEX $platform n=$n x3 prefix=${padding.length} cold=$coldBuilds warmAdditional=$hotBuilds")
        check(coldBuilds == minOf(96, n).toLong() * sources.size && hotBuilds == 0L)
    }
}
