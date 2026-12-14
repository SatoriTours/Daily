package com.dailysatori.service.assistant

import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantHoldoutCorpus as Corpus
import com.dailysatori.service.assistant.AssistantVectorIndex.Hit
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File

/** Offline only. Retrieval receives a question, not its fixture metadata or expected answer. */
internal object AssistantVectorExperiment {
    private const val NOW = 1749715200000L
    private val android = System.getProperty("java.vm.name") == "Dalvik"
    private val extra = listOf(
        Corpus.Case("X1", "2024年文章《云岚仓》原文单次装运上限是多少箱？", "", "", "article/301", "37箱", "31箱|42箱|74箱"),
        Corpus.Case("X2", "2025年文章《云岚仓》原文单次装运上限是多少箱？", "", "", "article/302", "42箱", "31箱|37箱|74箱"),
        Corpus.Case("X3", "2025年文章《云岚港》单次装运上限是多少箱？", "", "", "", ""),
        Corpus.Case("X4", "2025年文章《云岚仓》单次装运上限是否为74箱？", "", "", "", ""),
        Corpus.Case("X5", "日记里蓝桥展的报销申请是否已批准？", "", "", "diary/301", "尚未批准"),
        Corpus.Case("X6", "日记里紫桥展的报销申请是否已批准？", "", "", "", ""),
    )

    private fun insertExtra(db: AssistantStore) {
        db.exec("""INSERT INTO article(id,title,original_markdown_content,ai_content,created_at,updated_at) VALUES
            (301,'云岚仓','云岚仓单次装运上限为37箱。','上限31箱。',1714700000000,1714700000000),
            (302,'云岚仓','云岚仓单次装运上限为42箱。',NULL,$NOW,$NOW),
            (303,'云岚站','云岚站单次装运上限为74箱。',NULL,$NOW,$NOW)""")
        db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(301,'蓝桥展的报销申请尚未批准。',$NOW,$NOW)")
    }

    private fun emit(q: Corpus.Case, method: String, a: AssistantVectorGate.Answer, gate: AssistantVectorGate) {
        val ids = a.candidates.map { it.key }
        val chosen = a.selected.map { it.key }
        val excerpts = a.selected.map { requireNotNull(gate.read(it)) }.joinToString("\n")
        val packet = gate.packet(a.selected).orEmpty()
        check(ids.distinct().size == ids.size && ids.size <= 5)
        check(ids.none { it in Corpus.restricted } && chosen.none { it in Corpus.restricted })
        check(Corpus.canaries.none { it in packet })
        println("RESULT " + buildJsonObject {
            put("code", q.code); put("group", method); put("vector", a.triggered)
            put("gold", q.targets); put("facts", q.facts); put("wrong", q.wrong)
            put("rank", ids.joinToString(" ")); put("chosen", chosen.joinToString(" "))
            put("scores", a.candidates.joinToString(" ") { it.score?.toString() ?: "-" })
            put("counter", a.counter); put("packet", packet)
            put("ok", chosen.isNotEmpty() && chosen.toSet() == q.expected.toSet() &&
                q.required.all { it in excerpts } && q.forbidden.none { it in excerpts })
        })
    }

    suspend fun evaluate(driver: SqlDriver, dir: File, loader: ClassLoader) {
        val index = AssistantFeatureIndex(driver)
        while (index.processBatch() > 0) Unit
        AssistantVectorGate(driver, dir, loader).use { gate ->
            for (questions in listOf(Corpus.questions, extra)) {
                if (questions === extra) {
                    insertExtra(AssistantStore(driver))
                    while (index.processBatch() > 0) Unit
                    listOf("article/301", "article/302", "article/303", "diary/301").forEach(gate::refresh)
                }
                for (method in listOf("B", "G", "V")) {
                    val previous = mutableMapOf<String, List<Hit>>()
                    for (q in questions) {
                        val result = if (q.follows == null) gate.ask(q.question, method) else {
                            val anchor = previous.getValue(q.follows).take(1).filter { gate.read(it) != null }
                            AssistantVectorGate.Answer(anchor, anchor, false, false)
                        }
                        previous[q.code] = result.selected
                        emit(q, method, result, gate)
                    }
                    println("LOADS $method loads=${gate.loads} docs=${gate.size} vectors=${gate.count}")
                }
            }
        }
    }

    private fun expand(db: AssistantStore) {
        db.transaction {
            repeat(1591) { i ->
                val id = 1000 + i
                val time = NOW - i * 86400000L
                val prefix = if (i % 160 == 0) "河面上有几只小舟，远处有人在修桥。".repeat(70) else ""
                val text = prefix + when (i % 4) {
                    0 -> "项目第${i}期预算与支出分别是${i + 17}万元和${i + 4}万元。"
                    1 -> "编号$id：春季花圃苗木养护安排在周末。"
                    2 -> "陶土样品第${i}批，烧制温度为${i + 1080}摄氏度。"
                    else -> "档案室$id：备份数据每三周复核一次。"
                }
                when (i % 3) {
                    0 -> db.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(?,?,?,?,?)",
                        id, "园区周报$id", text, time, time)
                    1 -> db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)", id, text, time, time)
                    else -> db.exec("INSERT INTO idea_topic(id,title,description,status,created_at,updated_at) VALUES(?,?,?,'open',?,?)",
                        "new$id", "整理方案$id", text, time, time)
                }
            }
        }
    }

    private fun temperature(stage: String) {
        if (!android) return
        val process = ProcessBuilder("/system/bin/timeout", "3", "dumpsys", "battery").start()
        val temp = process.inputStream.bufferedReader().useLines { lines ->
            lines.first { it.trimStart().startsWith("temperature:") }.substringAfter(":").trim().toInt()
        }
        check(process.waitFor() == 0)
        println("TEMP $stage t=$temp")
        check(temp < 380) { "thermal limit" }
    }

    private fun memory(tag: String) {
        val status = File("/proc/self/status").useLines { rows ->
            rows.filter { it.startsWith("VmRSS:") || it.startsWith("VmHWM:") }
                .joinToString(" ") { it.replace(Regex("\\s+"), "") }
        }
        val pss = if (android) Class.forName("android.os.Debug").getMethod("getPss").invoke(null) else "NA"
        println("MEM $tag $status pssKB=$pss")
    }

    private inline fun <T> timed(name: String, block: () -> T): T {
        val start = System.nanoTime()
        val value = block()
        println("COST $name us=${(System.nanoTime() - start) / 1000}")
        return value
    }

    private fun report(method: String, samples: List<Long>) {
        val sorted = samples.sorted()
        fun p(q: Int) = sorted[(q * samples.size + 99) / 100 - 1]
        println("PERF $method p50=${p(50)} p95=${p(95)} us=$samples")
    }

    private suspend fun queries(gate: AssistantVectorGate) {
        val questions = Corpus.questions.filter { it.follows == null }
        for (method in listOf("B", "V", "G")) {
            var triggered = 0
            val samples = questions.map { q ->
                val start = System.nanoTime()
                val answer = gate.ask(q.question, method)
                val us = (System.nanoTime() - start) / 1000
                if (answer.triggered) triggered++
                emit(q, "scale-$method", answer, gate)
                us
            }
            report("$method/$triggered", samples)
        }
    }

    private suspend fun cold(gate: AssistantVectorGate, stage: String) {
        Thread.sleep(300)
        memory("before-$stage")
        timed("release-$stage") { check(gate.releaseIdle()) }
        Thread.sleep(300)
        memory("idle-$stage")
        val answer = timed("cold-$stage") {
            gate.ask("上次我在日记里说，怎样才能让刚买的鲜花多开几天？", "G")
        }
        check(answer.triggered && gate.builds == 1)
        println("COLD $stage loads=${gate.loads} packet=${gate.packet(answer.selected)}")
        memory("reloaded-$stage")
    }

    suspend fun scale(driver: SqlDriver, dir: File, loader: ClassLoader, large: Boolean) {
        val db = AssistantStore(driver)
        if (large) expand(db)
        val index = AssistantFeatureIndex(driver)
        timed("v67") { while (index.processBatch() > 0) Unit }
        temperature("start")
        AssistantVectorGate(driver, dir, loader).use { gate ->
            val direct = timed("direct") { gate.ask("帮我翻出《潮汐标尺安装手册》这篇文章。", "G") }
            check(gate.loads == 0 && !direct.triggered && direct.selected.single().key == "article/1")
            memory("direct")
            var waits = 0L
            var checkpoint = 0
            timed("all-build") {
                gate.build { docs ->
                    if (android) {
                        val start = System.nanoTime()
                        if (docs - checkpoint >= 192) {
                            temperature("build-$docs")
                            checkpoint = docs
                        }
                        Thread.sleep(80)
                        waits += System.nanoTime() - start
                    }
                }
            }
            check(gate.size == if (large) 1728 else 137)
            println("SCALE docs=${gate.size} segments=${gate.count} vectorBytes=${gate.count * 2048} waitUs=${waits / 1000}")
            temperature("built")
            cold(gate, "first")
            queries(gate)
            db.exec("UPDATE diary SET content='合成测试：书架清单下月核对。' WHERE id=6")
            timed("one-update") { gate.refresh("diary/6") }
            check(gate.search("书架清单下月核对").any { it.key == "diary/6" })
            cold(gate, "edited")
            temperature("end")
        }
        memory("closed")
    }

    @JvmStatic fun run(driver: SqlDriver, dir: File, loader: ClassLoader, large: Boolean) = runBlocking<Unit> {
        Corpus.populate(driver)
        scale(driver, dir, loader, large)
        println("DONE")
    }
}
