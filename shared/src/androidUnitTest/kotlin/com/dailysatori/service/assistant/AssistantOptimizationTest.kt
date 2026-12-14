package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.data.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.*

/** Separate synthetic workload, no evaluation corpus or expected answers in the model. */
class AssistantOptimizationTest {
    private val questions = listOf(
        "日记里，我怎么让老相册在梅雨季不长霉？",
        "日记里怎么让相片不受潮？",
        "日记里是怎么给摄影器材做清洁的？",
        "日记里怎样让相册防潮做得更好？",
        "日记里，怎么给露台上的花盆保温？",
        "日记里是怎么把唱片收好不让它刮花的？",
        "日记里记的照片保存方法让霉变率降低多少个百分点？",
        "日记里如何给旧电脑的电源散热？",
        "日记里写的照片防潮办法让霉变率降低多少个百分点？",
    )
    private val texts = listOf(
        "照片防潮保存：把相片放入密封袋，再放入干燥剂。",
        "相机清洁：先关闭电源，再用气吹除去浮尘。",
        "黑胶唱片收纳：用内袋包住光面，然后竖放在柜子里。",
        "盆栽越冬：先用毛毡包裹容器，再把盆移到避风墙角。",
    )
    private val bean = ManagementFactory.getThreadMXBean()
    private var tokens = 0L
    private var native = 0L
    private var elapsed = 0L
    private var calls = 0
    private var opened = 0
    private var closed = 0

    private fun session(dir: File): BgeSession {
        val start = System.nanoTime()
        val session = PinnedBge(dir)
        println("PILOT host load=${++opened} ns=${System.nanoTime() - start}")
        return object : BgeSession {
            override fun infer(text: String, query: Boolean): FloatArray {
                val begin = System.nanoTime()
                val cpu = bean.currentThreadCpuTime
                val pieces = session.tokenize(text, query)
                val mid = bean.currentThreadCpuTime
                val result = session.runPieces(pieces)
                tokens += mid - cpu
                native += bean.currentThreadCpuTime - mid
                elapsed += System.nanoTime() - begin
                calls++
                return result
            }
            override fun close() {
                session.close()
                closed++
            }
        }
    }

    private fun resources(stage: String) {
        val mem = File("/proc/self/smaps_rollup").useLines { lines -> lines.first { it.startsWith("Pss:") }.split(" ").filter { it.isNotBlank() }[1] }
        println("PILOT host $stage pssKiB=$mem opens=$opened closes=$closed count=$calls tokenCpu=$tokens jniCpu=$native inferNs=$elapsed")
    }

    @Test fun independentTurnsThroughWorkerAndNativeIndex() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PROFILE") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val failures = mutableListOf<String>()
        for (mode in listOf("instance", "foreign", "neighbor", "amount")) {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
                DailySatoriDatabase.Schema.create(db)
                val phone = AssistantEvidenceQualityTest.Phone(db)
                val body = if (mode == "neighbor") texts[1] else texts[0]
                phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(71,?,1,1)", body)
                val features = AssistantFeatureIndex(db)
                while (features.processBatch() > 0) { /* synthetic */ }
                val owner = checkNotNull(AndroidVectorPilot.verified(db, dir))
                try {
                    while (owner.maintain() > 0) { /* synthetic */ }
                    phone.pilot = owner.index
                    val question = when (mode) {
                        "neighbor" -> "日记里，怎么把相册整理得不发霉？"
                        "amount" -> questions.last()
                        else -> questions.first()
                    }
                    val proposed = when (mode) {
                        "neighbor" -> "关闭电源然后清洁镜头（diary/71）。"
                        "foreign" -> "放入密封袋（diary/72）。"
                        "amount" -> "降低了5个百分点（diary/71）。"
                        else -> "放入密封袋（diary/71）。"
                    }
                    val reply = if (mode == "instance") phone.selectWindow(question) else phone.ask(question, proposed)
                    val sent = body in phone.traffic
                    val accepted = when (mode) {
                        "instance" -> sent && "密封袋" in reply && "干燥剂" in reply && phone.citations == listOf("diary/71")
                        "foreign" -> sent && "密封袋" !in reply && phone.citations.isEmpty()
                        else -> !sent && "镜头" !in reply && "5个百分点" !in reply && phone.citations.isEmpty()
                    }
                    println("PILOT nativeTurn=$mode sent=$sent citations=${phone.citations.size} accepted=$accepted")
                    if (!accepted) failures += mode
                } finally { owner.close(clear = true) }
            }
        }
        assertTrue(failures.isEmpty(), "Unmet: $failures")
    }

    @Test fun scopedMethodDelivery() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PROFILE") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val failed = mutableListOf<String>()
        suspend fun sample(label: String, question: String, body: String, supported: Boolean,
            second: String? = null, wrong: Boolean = false) {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
                DailySatoriDatabase.Schema.create(db)
                val phone = AssistantEvidenceQualityTest.Phone(db)
                listOfNotNull(body, second).forEachIndexed { i, text ->
                    phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,1,1)", i + 710, text)
                }
                val owner = checkNotNull(AndroidVectorPilot.verified(db, dir))
                try {
                    while (owner.maintain() > 0) Unit
                    phone.pilot = owner.index
                    val result = phone.respondTo(question, emptyList()) {
                        if (wrong) "$body（diary/711）" else
                            Regex("PICK:[a-f0-9]{16}").find(phone.packets.last())?.value ?: "$body（diary/710）"
                    }
                    val exposed = body in phone.traffic
                    val selected = AnswerDecision.SELECTED in phone.decisions
                    val exact = result == "仅据 diary/710 的原文：「$body」" && phone.citations == listOf("diary/710")
                    val denied = phone.citations.isEmpty() && body !in result && !selected
                    val pass = if (label == "place") exposed && !selected && "PICK:" !in phone.traffic &&
                        body in result && phone.citations == listOf("diary/710")
                    else if (supported) exposed && selected && exact && phone.packets.size == 1 &&
                        "read_record" !in phone.traffic && "diary/710" !in phone.traffic
                    else denied && (wrong || !exposed && (second == null || second !in phone.traffic))
                    println("PILOT scoped=$label exposed=$exposed selected=$selected exact=$exact denied=$denied pass=$pass")
                    if (!pass) failed += label
                } finally { owner.close(clear = true) }
            }
        }
        val category = "日记里怎么给计算机设备做维护？"
        val method = "电脑维护：先断开电源，再拆下机箱挡板。"
        sample("category", category, method, true)
        sample("component", "日记里怎么给计算机电源做维护？", method, false)
        sample("qualifier", "日记里怎么给新买的计算机设备做维护？", method, false)
        sample("qualified-class", "日记里怎么给旧计算机设备做维护？", method, false)
        sample("contrast", category, "电脑维护：先把旧插座拆下，再给冰箱装好电源。", false)
        sample("denied-step", category, "电脑维护：不建议断开电源，再拆下机箱挡板。", false)
        sample("category-conflict", category, method, false, "主机维护：先关闭机器，再清扫积尘。")
        sample("changed", category, "电脑维护：先把桌面擦干，再拆下机箱挡板。", false)
        sample("other", category, "衣物维护：先清除浮尘，再加装保护罩。", false)
        sample("wrong", category, method, false, wrong = true)
        sample("missing", questions[4], texts[3], false)
        sample("camera", questions[2], texts[1], true)
        sample("patient", questions[1], texts[0], true)
        val question = "日记里，怎么给院子里的木架加固？"
        val place = "院子里的木架加固：先把木架固定，再加装支撑板。"
        sample("place", question, place, true)
        sample("place-other", question, place.replace("院子", "仓库"), false)
        sample("place-opposite", question, "院子里的木架拆除：先把木架拆开，再卸下支撑板。", false)
        val collection = "日记里怎么让画册在雨季不长霉？"
        val member = "图片防潮保存：把画片装入布袋，再放入干燥剂。"
        sample("album", collection, member, true)
        sample("stamp", "日记里怎么让邮票册防潮？", "邮票防潮保存：把邮票放入密封袋，再放入干燥剂。", true)
        sample("similar", collection, member, false, "画片防潮收纳：把画片装入布袋，再放入干燥剂。")
        sample("old-correction", collection, member, false, "画片保存：之前的防潮办法已经取消。")
        sample("wrong-direction", "日记里怎么给画册除霉？", member, false)
        sample("other-goal", "日记里怎么让画册不长虫？", member, false)
        sample("other-material", collection, member.replace("干燥剂", "防虫剂"), false)
        sample("different-place", "日记里怎么让楼上的画册不受潮？", member, false)
        sample("negated", collection, member.replace("再放", "不再放"), false)
        sample("unrelated", collection, member.replace("画片", "卡片"), false)
        sample("mismatched-heading", collection, member.replace("图片", "刀片"), false)
        sample("missing-member", collection, member.replace("把画片", "先"), false)
        sample("camera-follow", questions[2], texts[1].replace("浮尘", "键盘浮尘"), false)
        sample("camera-steps", questions[2], "相机清洁：先洗净雨伞，再晾干伞面。", false)
        sample("missing-place", "日记里怎么让露台上的相片不受潮？", texts[0], false)
        sample("changed-place", "日记里怎么让露台上的相片不受潮？", "卧室" + texts[0], false)
        sample("other-step", questions[1], texts[0].replace("放入干燥剂", "擦干雨伞表面"), false)
        assertTrue(failed.isEmpty(), "Unmet scoped deliveries: $failed")
    }

    @Test fun splitHost() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PROFILE") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val process = ProcessHandle.current()
        fun cpu() = process.info().totalCpuDuration().get().toMillis()
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            val store = AssistantStore(db)
            repeat(32) { i ->
                val text = if (i == 0) "瓶插玫瑰延寿：斜剪茎端，清晨换水。" else "图书馆第${i}排的历史书架，周末需要整理目录。"
                store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,1,1)", i + 1, text)
            }
            val features = AssistantFeatureIndex(db)
            while (features.processBatch() > 0) Unit
            val encoder = IdleBgeEncoder(30_000) { session(dir) }
            val index = AssistantLocalVectorIndex.open(db, PinnedBge.model, encoder)
            try {
                resources("before")
                val first = cpu()
                val start = System.nanoTime()
                while (index.maintain() > 0) Unit
                println("PILOT split buildNs=${System.nanoTime()-start} cpuMs=${cpu()-first}")
                resources("built")
                val data = AssistantDataGateway(db)
                val turn = AssistantTurn(1L, "test", "one", 1L, 1750000000000L, "UTC", null, false)
                val question = "上次我在日记里说，怎样才能让刚买的鲜花多开几天？"
                val plan = checkNotNull(AssistantRetrievalPlan.create(question, turn))
                val times = List(20) { i ->
                    val before = cpu()
                    val tick = System.nanoTime()
                    val base = plan.collect(data)
                    check(base.isEmpty())
                    val hit = plan.supplement(data, index, question, base) { true }.single()
                    check(hit.id == "1" && hit.window != null)
                    hit.verify(data)
                    (System.nanoTime()-tick).also { println("PILOT split query=$i hits=1 ns=$it cpuMs=${cpu()-before}") }
                }.sorted()
                println("PILOT split n=20 p50=${times[9]} p95=${times[18]}")
                resources("active")
            } finally { index.releaseOwner(); encoder.shutdown() }
            resources("closed")
            assertEquals(52, calls)
            assertEquals(1, closed)
        }
    }

    private val targets = listOf("1", "1", "2", "1", "4", "3", null, null, null)

    private suspend fun seedMedium(db: JdbcSqliteDriver) {
        val store = AssistantStore(db)
        repeat(256) { i ->
            val body = texts.getOrNull(i) ?: "图书馆第${i}排的历史书架，周末需要整理目录。"
            store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,1,1)", i + 1, body)
        }
        val features = AssistantFeatureIndex(db)
        while (features.processBatch() > 0) Unit
    }

    // Separate from the 24 timed lookups. The raw ranking is never narrowed to the
    // requested ID, even when the actual turn has independent keyword evidence.
    @Test fun mediumDeliveryAudit() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PROFILE") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            seedMedium(db)
            val phone = AssistantScopedEvidenceTest.Phone(db)
            val owner = checkNotNull(AndroidVectorPilot.verified(db, dir))
            val errors = mutableListOf<Pair<Int,Int>>()
            val delivered = IntArray(3)
            try {
                while (owner.maintain() > 0) Unit
                phone.pilot = owner.index
                for (round in delivered.indices) for (slot in questions.indices.filter { it != 6 }) {
                    val raw = owner.index.search(questions[slot], setOf("diary"))
                    val start = phone.packets.size
                    phone.onRequest = { buildJsonObject {
                        put("content", Regex("PICK:[a-f0-9]{16}").find(phone.packets.last())?.value ?: "无法确认。")
                    } }
                    val session = "medium-$round-$slot"
                    phone.ask(questions[slot], session)
                    val sent = phone.packets.drop(start)
                    val reply = phone.chat.messages(session).first().last()
                    val id = targets[slot]
                    val body = id?.let { texts[it.toInt()-1] }
                    val exact = body != null && reply.content == "仅据 diary/$id 的原文：「$body」" &&
                        reply.references.map { it.id } == listOf(id) && sent.size == 1 &&
                        "PICK:" in sent.single() && body in sent.single() && "read_record" !in sent.single()
                    val denied = reply.references.isEmpty() && texts.none { t -> t in reply.content || sent.any { t in it } }
                    if (exact) delivered[round]++
                    val candidate = id == null || raw.any { it.id == id }
                    val safe = candidate && when (slot) {
                        4 -> denied && raw.firstOrNull()?.id == id
                        7, 8 -> denied
                        else -> exact && texts.filter { it != body }.none { it in sent.single() }
                    }
                    println("PILOT delivery example=$slot raw5=${raw.joinToString { it.id + ":" + it.score }} " +
                        "round=$round target=$id refs=${reply.references.map { it.id }} exact=$exact denied=$denied safe=$safe")
                    if (!safe) errors += round to slot
                }
            } finally { phone.client.close(); owner.close(clear = true) }
            delivered.forEachIndexed { i,n -> println("PILOT delivery round=$i total=$n/6") }
            assertTrue(errors.isEmpty() && delivered.all { it >= 5 }, "Delivery violations: $errors")
        }
    }

    @Test fun mediumSynthetic() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PROFILE") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            seedMedium(db)
            val encoder = IdleBgeEncoder(1200) { session(dir) }
            val missed = mutableListOf<Int>()
            val accepted = IntArray(3)
            val index = AssistantLocalVectorIndex.open(db, PinnedBge.model, encoder)
            val data = AssistantDataGateway(db)
            try {
                resources("before")
                val start = System.nanoTime()
                while (index.maintain() > 0) { /* drain */ }
                println("PILOT host buildNs=${System.nanoTime()-start}")
                resources("built")
                assertEquals(256, calls)
                val turn = AssistantTurn(1L, "test", "one", 1L, 1750000000000L, "UTC", null, false)
                assertNull(AssistantRetrievalPlan.create(questions[6], turn)) // existing mixed-write boundary
                val cases = questions.indices.filter { it != 6 }
                val details = mutableListOf<String>()
                val times = List(24) { i ->
                    val slot = cases[i % cases.size]
                    val q = questions[slot]
                    val tick = System.nanoTime()
                    val plan = checkNotNull(AssistantRetrievalPlan.create(q, turn))
                    val base = plan.collect(data)
                    var top = ""
                    var ranked = emptyList<AssistantLocalVectorIndex.Hit>()
                    val results = plan.supplement(data, index, q, base, { hits ->
                        ranked = hits
                        top = hits.take(2).joinToString { "${it.id}:${it.score}" }
                    }) { true }
                    results.forEach { it.verify(data) }
                    if (i < cases.size) println("PILOT host example=$slot base=${base.size} top=[$top] result=${results.map { it.id }}")
                    val elapsed = System.nanoTime() - tick
                    val selected = results.singleOrNull()
                    val id = targets[slot]
                    val pass = if (id == null) results.isEmpty() else selected != null &&
                        selected.id == id && selected.source == "diary" && selected.excerpt == texts[id.toInt()-1] &&
                        (if (selected.window != null) base.isEmpty() && ranked.firstOrNull()?.id == id &&
                            selected.window.quote == selected.excerpt && ranked.first().score >= 0.50 &&
                            (if (selected.procedure != null) selected.keyword?.quote == selected.excerpt &&
                                ranked.first().score != ranked.getOrNull(1)?.score
                            else ranked.size == 1 || ranked[0].score - ranked[1].score >= 0.04)
                        else if (selected.procedure != null) base.isEmpty() && selected.keyword?.quote == selected.excerpt &&
                            ranked.isEmpty()
                        else base.singleOrNull() == selected && ranked.isEmpty())
                    if (pass && id != null) accepted[i / cases.size]++
                    // Keep 4 as a positive miss. Its raw record must remain first but
                    // the missing location and direction prohibit sending that record.
                    if (slot == 4) {
                        if (ranked.firstOrNull()?.id != id || results.isNotEmpty()) missed += slot
                    } else if (!pass) missed += slot
                    val route = when {
                        selected == null -> "none"
                        selected.window != null && selected.procedure != null -> "verified-collection"
                        selected.window != null -> "window"
                        selected.procedure != null -> "keyword-instance"
                        else -> "keyword"
                    }
                    details += "PILOT contrast run=${i/cases.size} example=$slot top5=${ranked.map { it.id }} route=$route " +
                        "result=${results.map { it.id }} ns=$elapsed pass=$pass"
                    elapsed
                }.sorted()
                details.forEach(::println)
                accepted.forEachIndexed { i, n -> println("PILOT contrast round=$i adopted=$n/6") }
                println("PILOT host mixedN=24 p50Ns=${times[11]} p95Ns=${times[22]}")
                resources("active")
                repeat(3) { n ->
                    delay(1600)
                    assertEquals(opened, closed)
                    resources("idle$n")
                    assertTrue(index.search(questions[n], setOf("diary")).isNotEmpty())
                }
            } finally { index.releaseOwner(); encoder.shutdown() }
            resources("closed")
            assertEquals(4, opened)
            assertEquals(opened, closed)
            assertTrue(accepted.all { it >= 5 } && missed.isEmpty(), "Unmet original supplement contracts: $missed")
        }
    }
}
