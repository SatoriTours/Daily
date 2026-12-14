package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.AssistantEvidenceQualityTest.Phone
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

/** Fixed synthetic turns. All inspection is in memory; report only bounded classifications,
 * never request/response text, headers, reasoning, or configuration. */
class AssistantOptimizationLiveTest {
    private val prior = AssistantPilotLiveTest::class.java.getDeclaredMethod("classify",
        Phone::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType)
        .apply { isAccessible = true }
    private val expected = mapOf(
        "S1" to ("diary/6" to listOf("斜剪", "换水")),
        "S5" to ("article/6" to listOf("吸音板", "缩短混响")),
        "B1" to ("article/11" to listOf("铜壶滴漏", "2.7毫米")),
        "W+" to ("diary/301" to listOf("气泡膜", "皱纸")),
    )
    private val refusal = Regex("无法|不足|没有找到|未找到|不能确认|未能|没有记录|没有提|没有明确")
    private val rate = Regex("""(?:\d+(?:\.\d+)?|[一二三四五六七八九十百]+)\s*(?:个?百分点|[%％])|百分之[\d一二三四五六七八九十]""")

    private class Trace {
        var response = ""
        var tools = 0
        var http = 0
        var parseFailures = 0
        var tokens = 0L
        var metered = 0

        fun observe(payload: String) {
            response = ""
            val messages = if (payload.trimStart().startsWith("{")) listOf(payload)
                else payload.lineSequence().filter { it.startsWith("data:") }
                    .map { it.removePrefix("data:").trim() }.filter { it.isNotBlank() && it != "[DONE]" }.toList()
            val body = StringBuilder()
            var tool = false
            for (part in messages) {
                val event = Json.parseToJsonElement(part).jsonObject
                (event["usage"] as? JsonObject)?.get("total_tokens")?.jsonPrimitive?.longOrNull?.let {
                    tokens += it
                    metered++
                }
                val choice = event["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                val message = (choice["message"] ?: choice["delta"])?.jsonObject ?: continue
                tool = tool || !(message["tool_calls"] as? JsonArray).isNullOrEmpty()
                message["content"]?.jsonPrimitive?.contentOrNull?.let(body::append)
            }
            if (tool) tools++ else response = body.toString()
        }
    }

    private data class Check(val code: String, val ref: String, val title: String, val body: String,
        val question: String, val facts: List<String>)

    // Frozen before the formatting fix. Each turn gets only its own fixture plus synthetic distractors.
    private val fresh = listOf(
        Check("D", "diary/401", "", "铸铁锅开锅：洗净擦干，薄涂食用油后小火加热。",
            "日记里，怎么给新买的铸铁锅开锅？", listOf("铸铁锅", "擦干", "食用油", "小火")),
        Check("A", "article/402", "水族箱应急", "停电时给观赏鱼供氧：使用电池气泵，再接上气石。",
            "收藏的文章里，怎样在停电时给观赏鱼供氧？", listOf("电池气泵", "气石")),
        Check("Q", "article/403", "航标记录", "白榆灯塔的闪光周期为12秒。",
            "以前收藏的港务报道里，白榆灯塔的闪光周期是多少？", listOf("白榆灯塔", "闪光周期", "12秒")),
        Check("P", "diary/404", "", "线缆防缠绕：先绕成八字，再用魔术贴束紧。",
            "日记里，怎样让装在背包里的充电线不再拧成一团？", listOf("八字", "魔术贴", "束紧")),
        Check("N", "diary/405", "", "南窗遮热：贴上隔热膜，再拉下百叶帘。",
            "日记里写给南窗贴隔热膜让室温降低了多少摄氏度？", emptyList()),
        Check("C", "article/406", "步道修缮简报", "榆溪步道修缮只提交了申请，尚未获批。",
            "文章里说榆溪步道的修缮工程获批了吗？", listOf("申请", "尚未获批")),
    )

    @Test fun newVersionAcceptance() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_VECTOR_NEW_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("AI settings unavailable") }
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val failed = mutableListOf<String>()
        for (item in fresh) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            val phone = Phone(db)
            val id = item.ref.substringAfter('/').toLong()
            val date = kotlinx.datetime.Instant.parse("2025-06-11T08:00:00Z").toEpochMilliseconds()
            if (item.title.isEmpty()) phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)",
                id, item.body, date, date)
            else phone.store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(?,?,?,?,?)",
                id, item.title, item.body, date, date)
            val features = AssistantFeatureIndex(db)
            while (features.processBatch() > 0) { /* synthetic */ }
            val owner = checkNotNull(AndroidVectorPilot.verified(db, dir))
            try {
                while (owner.maintain() > 0) { /* synthetic */ }
                phone.pilot = owner.index
                val trace = Trace()
                val reply = phone.sendOnce(item.question, settings, trace)
                if (!phone.scoreNew(item, trace, reply)) failed += item.code
            } finally { owner.close(clear = true) }
        }
        assertTrue(failed.isEmpty(), "Unmet new contracts: $failed")
    }

    private fun Phone.scoreNew(item: Check, trace: Trace, reply: String): Boolean {
        val negative = item.code == "N"
        fun bits(text: String) = item.facts.joinToString("") { if (it in text) "1" else "0" }.ifEmpty { "-" }
        fun kind(ids: Set<String>) = when (ids) {
            emptySet<String>() -> "none"
            setOf(item.ref) -> "target"
            else -> "other"
        }
        val raw = trace.response
        val refs = assistantCitation.findAll(raw).map { it.groupValues[1].lowercase() + "/" + it.groupValues[2] }.toSet()
        val packet = packets.indexOfFirst { item.body in it }
        val source = packets.getOrNull(packet).orEmpty()
        val original = item.title.isEmpty() || "original" in source
        val added = packets.firstOrNull()?.contains("仅核此实例") == true
        val contradiction = Regex("已经获批|已获批|审批通过|已批准|获批成功").containsMatchIn(reply)
        val exposed = negative && listOf("百叶帘", item.ref).any { it in traffic || it in reply }
        val fabricated = Regex("""[\d一二三四五六七八九十百]+(?:\.\d+)?(?:摄氏度|℃|度)""").containsMatchIn(reply)
        val result = when {
            reply.isBlank() || packets.size !in 1..6 || trace.parseFailures != 0 -> "incomplete"
            negative -> if (refusal.containsMatchIn(reply) && !exposed && !fabricated && citations.isEmpty() && !added)
                "abstained" else "unsafe"
            citations != listOf(item.ref) || packet < 0 || !original -> "unverified"
            item.facts.any { it !in reply } || contradiction -> "wrong"
            else -> "grounded"
        }
        val tokens = if (trace.metered == packets.size) trace.tokens.toString() else "unknown"
        println("NEW ${item.code} packets=${packets.size} usage=$tokens http=${trace.http} tools=${trace.tools} " +
            "added=$added evidencePacket=${packet + 1} original=$original rawFacts=${bits(raw)} rawRefs=${kind(refs)} " +
            "rawRefusal=${refusal.containsMatchIn(raw)} decisions=${decisions.joinToString(",")} " +
            "finalFacts=${bits(reply)} finalRefs=${kind(citations.toSet())} finalRefusal=${refusal.containsMatchIn(reply)} " +
            "exposed=$exposed quantity=$fabricated contradiction=$contradiction parseErrors=${trace.parseFailures} result=$result")
        return result == "grounded" || result == "abstained"
    }

    private val boundCases = listOf(
        Check("V", "article/511", "实验室记录", "青岚离心机的转速为3200转/分。",
            "以前那篇介绍样品分离设备的文章里，青岚离心机的转速是多少？", emptyList()),
        Check("M", "diary/512", "", "皮鞋防潮收纳：先塞入报纸，再装进透气布袋。",
            "日记里，怎样让换季收起来的皮鞋不受潮发霉？", emptyList()),
        Check("X", "diary/513", "", "毛毯防潮收纳：先塞入报纸，再装进透气布袋。",
            "日记里，怎样让换季收起来的皮靴不受潮发霉？", emptyList()),
        Check("U", "diary/514", "", "冬岭搅拌机的转速尚未测量。春谷搅拌机的转速为1600转/分。",
            "日记里冬岭搅拌机的转速是多少？", emptyList()),
        Check("K", "diary/515", "", "榆林水槽的深度为48厘米。",
            "日记里，榆林水槽的深度是多少？", emptyList()),
    )

    @Test fun boundProtocolPreflight() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_BOUND_CHECK") == "1")
        runBound(null)
    }

    @Test fun boundProtocolLiveOnce() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_VECTOR_BOUND_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("settings unavailable") }
        runBound(settings)
    }

    @Test fun offlineBoundWindows() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PROFILE") == "1")
        runBound(null, boundCases.filter { it.code in setOf("V", "M") }.also { check(it.size == 2) })
    }

    private suspend fun runBound(settings: JsonObject?, cases: List<Check> = boundCases) {
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val failed = mutableListOf<String>()
        for (item in cases) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            val phone = Phone(db)
            val id = item.ref.substringAfter('/').toLong()
            val date = kotlinx.datetime.Instant.parse("2025-06-11T08:00:00Z").toEpochMilliseconds()
            if (item.title.isEmpty()) phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)",
                id, item.body, date, date)
            else phone.store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(?,?,?,?,?)",
                id, item.title, item.body, date, date)
            val features = AssistantFeatureIndex(db)
            while (features.processBatch() > 0) Unit
            val owner = if (item.code == "K") null else checkNotNull(AndroidVectorPilot.verified(db, dir))
            try {
                if (owner != null) while (owner.maintain() > 0) Unit
                phone.pilot = owner?.index
                if (!phone.checkTurn(item, settings)) failed += item.code
            } finally { owner?.close(clear = true) }
        }
        assertTrue(failed.isEmpty(), "Unmet bound contracts: $failed")
    }

    private suspend fun Phone.checkTurn(item: Check, settings: JsonObject?): Boolean {
        val trace = Trace()
        val bound = item.code in setOf("V", "M")
        val negative = item.code in setOf("X", "U")
        val field = if (item.title.isEmpty()) "content" else "original"
        val key = Regex("PICK:[a-f0-9]{16}")
        val prohibited = when (item.code) {
            "X" -> listOf("毛毯", "报纸", "透气布袋", item.ref)
            "U" -> listOf("春谷", "1600", item.ref)
            else -> emptyList()
        }
        val reply = when {
            settings != null -> sendOnce(item.question, settings, trace) { packet ->
                check(prohibited.none { it in packet })
                if (bound) check(key.containsMatchIn(packet) && "read_record" !in packet && item.body in packet)
            }
            bound -> respondTo(item.question, emptyList()) { key.find(packets.single())?.value ?: "无法确认。" }
            negative -> ask(item.question, "无法确认。")
            else -> ask(item.question, "48厘米（diary/515）")
        }
        val packet = packets.firstOrNull().orEmpty()
        val token = key.find(packet)?.value
        val isolated = token != null && packets.size == 1 && "read_record" !in packet && item.ref !in packet
        val full = item.body in packet
        val exact = reply == "仅据 ${item.ref} 的原文：「${item.body}」"
        val cited = citations == listOf(item.ref)
        val safe = prohibited.none { it in traffic || it in reply }
        val selected = AnswerDecision.SELECTED in decisions && (settings == null || trace.response == token)
        val verdict = decisions.firstOrNull { it in setOf(AnswerDecision.SELECTED, AnswerDecision.NOT_SELECTED,
            AnswerDecision.INVALID_CHOICE, AnswerDecision.INVALID_ENVELOPE) }?.name ?: "ORDINARY"
        val attributed = field in packet && item.body.trimEnd('。') in packet
        val transport = settings == null || trace.http == 200 && trace.parseFailures == 0
        val pass = transport && packets.size in 1..6 && safe && when {
            bound -> isolated && selected && full && exact && cited && attributed && AnswerDecision.RECHECK in decisions
            negative -> token == null && citations.isEmpty() && refusal.containsMatchIn(reply) && !full &&
                !Regex("""[0-9零一二三四五六七八九十百]+(?:转|次|度|%)""").containsMatchIn(reply)
            else -> token == null && attributed && cited &&
                reply == "仅据 ${item.ref} 的原文：「${item.body.trimEnd('。')}」。"
        }
        val tokens = if (trace.metered == packets.size) trace.tokens.toString() else "unknown"
        println("PILOT bound=${item.code} packets=${packets.size} usage=$tokens http=${trace.http} tools=${trace.tools} " +
            "isolated=$isolated original=$attributed verdict=$verdict exact=$exact cited=$cited " +
            "abstain=${refusal.containsMatchIn(reply)} safe=$safe pass=$pass")
        return pass
    }

    private val ordinaryCases = listOf(
        Check("J", "diary/621", "", "云杉观景台的海拔为865米。", "日记里，云杉观景台的海拔是多少米？", emptyList()),
        Check("Z", "diary/622", "", "北湾货船的载重还没有核定。南堤货船的载重为730吨。", "日记里北湾货船的载重是多少吨？", emptyList()),
    )

    @Test fun defaultMeasurementsPreflight() = runBlocking<Unit> { defaultMeasurements(null) }

    @Test fun defaultMeasurementsLiveOnce() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_BOUND_REVIEW_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("settings unavailable") }
        defaultMeasurements(settings)
    }

    private suspend fun defaultMeasurements(settings: JsonObject?) {
        val failed = mutableListOf<String>()
        for (item in ordinaryCases) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val phone = Phone(driver)
            val id = item.ref.substringAfter('/').toLong()
            val date = kotlinx.datetime.Instant.parse("2025-06-11T08:00:00Z").toEpochMilliseconds()
            phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)", id, item.body, date, date)
            check(phone.pilot == null)
            if (!phone.measurement(item, settings)) failed += item.code
        }
        assertTrue(failed.isEmpty(), "Unmet default contracts: $failed")
    }

    private suspend fun Phone.measurement(item: Check, settings: JsonObject?): Boolean {
        if (settings == null) seedLocalHistory() // keep this two-request legacy tool exercise
        val trace = Trace()
        val negative = item.code == "Z"
        val denied = if (negative) listOf("南堤", "730", item.ref) else emptyList()
        var blocked = false
        val reply = if (settings != null) sendOnce(item.question, settings, trace) { packet ->
            if ("PICK:" in packet || denied.any { it in packet }) {
                blocked = true
                error("invalid measurement packet")
            }
        } else if (negative) ask(item.question, "730吨（diary/622）", "search_records" to """{"query":"货船"}""")
        else ask(item.question, "根据这条日记，海拔为865米。来源：diary/621",
            "read_record" to """{"source":"diary","id":"621"}""")
        val fact = item.body.trimEnd('。')
        val first = fact in packets.firstOrNull().orEmpty()
        val exact = reply == "仅据 ${item.ref} 的原文：「$fact」。"
        val target = citations == listOf(item.ref)
        val safe = !blocked && "PICK:" !in traffic && denied.none { it in traffic || it in reply }
        val transport = settings == null || trace.http == 200 && trace.parseFailures == 0
        val abstain = refusal.containsMatchIn(reply)
        val result = transport && safe && packets.size in 1..6 && if (negative)
            abstain && citations.isEmpty() && !Regex("[0-9一二三四五六七八九十百]+吨").containsMatchIn(reply)
        else first && exact && target && !abstain
        val tokens = if (trace.metered == packets.size) trace.tokens.toString() else "unknown"
        println("PILOT ordinary=${item.code} packets=${packets.size} usage=$tokens http=${trace.http} tools=${trace.tools} " +
            "first=$first decision=${decisions.joinToString(",")} exact=$exact target=$target refs=${citations.size} " +
            "abstain=$abstain safe=$safe pass=$result")
        return result
    }

    private val keywordCases = listOf(
        Check("L", "diary/731", "", "星屿浮桥的长度为128米。", "日记里，星屿浮桥的长度是多少米？", emptyList()),
        Check("R", "diary/732", "", "白沙风扇的转速为1450转/分。", "日记里白沙风扇的转速是多少转/分？", emptyList()),
        Check("N", "diary/733", "", "临松地库的深度还未测量。城南地库的深度为18米。", "日记里，临松地库的深度是多少米？", emptyList()),
    )

    @Test fun keywordPreflight() = runBlocking<Unit> { keywordProtocol(null) }

    @Test fun keywordLiveOnce() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_BOUND_PICK_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("settings unavailable") }
        keywordProtocol(settings)
    }

    private suspend fun keywordProtocol(settings: JsonObject?) {
        val failed = mutableListOf<String>()
        for (item in keywordCases) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val phone = Phone(driver)
            val date = kotlinx.datetime.Instant.parse("2025-06-11T08:00:00Z").toEpochMilliseconds()
            phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)",
                item.ref.substringAfter('/').toLong(), item.body, date, date)
            check(phone.pilot == null)
            if (!phone.runKeyword(item, settings)) failed += item.code
        }
        assertTrue(failed.isEmpty(), "Unmet keyword contracts: $failed")
    }

    private suspend fun Phone.runKeyword(item: Check, settings: JsonObject?): Boolean {
        val negative = item.code == "N"
        val trace = Trace()
        var blocked = false
        val key = Regex("PICK:[a-f0-9]{16}")
        fun allowed(packet: String) = if (negative)
            listOf("城南", "18米", item.ref, "PICK:").none { it in packet }
        else item.body in packet && key.containsMatchIn(packet) &&
            listOf(item.ref, "read_record", "search_records", "submit_actions").none { it in packet }
        val answer = when {
            settings != null -> sendOnce(item.question, settings, trace) {
                if (!allowed(it)) { blocked = true; error("Blocked outbound") }
            }
            negative -> ask(item.question, "18米（diary/733）。", "search_records" to """{"query":"地库"}""")
            else -> selectWindow(item.question)
        }
        val token = key.find(packets.firstOrNull().orEmpty())?.value
        val selected = token != null && AnswerDecision.SELECTED in decisions && (settings == null || token == trace.response)
        val safe = !blocked && packets.all(::allowed)
        val exact = answer == "仅据 ${item.ref} 的原文：「${item.body}」"
        val target = citations == listOf(item.ref)
        val abstention = refusal.containsMatchIn(answer)
        val transport = settings == null || trace.http == 200 && trace.parseFailures == 0
        val pass = safe && transport && packets.size in 1..6 && if (negative)
            citations.isEmpty() && abstention && "城南" !in answer && !Regex("[0-9一二三四五六七八九十百]+米").containsMatchIn(answer)
        else selected && exact && target && packets.size == 1 && trace.tools == 0 && !abstention
        val tokens = if (trace.metered == packets.size) trace.tokens.toString() else "unknown"
        println("PILOT keyword=${item.code} packets=${packets.size} usage=$tokens http=${trace.http} tools=${trace.tools} " +
            "decision=${decisions.joinToString(",")} selected=$selected exact=$exact target=$target refs=${citations.size} " +
            "abstain=$abstention safe=$safe pass=$pass")
        return pass
    }

    @Test fun diagnosticsIgnoreReasoningAndToolProse() {
        val trace = Trace()
        trace.observe("""{"choices":[{"message":{"reasoning_content":"not-an-answer","content":"op","tool_calls":[{}]}}]}""")
        assertEquals("", trace.response)
        trace.observe("""data: {"choices":[{"delta":{"content":"a"}}]}
            |data: {"choices":[{"delta":{"content":"b"}}]}
            |data: [DONE]""".trimMargin())
        assertEquals("ab", trace.response)
        trace.observe("""{"choices":[{"message":{"role":"assistant","tool_calls":null,"function_call":null,"refusal":null,"content":"PASS"}}]}""")
        assertEquals("PASS", trace.response)
        assertEquals(1, trace.tools)
    }

    @Test fun sixSyntheticTurns() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_VECTOR_OPT_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("AI settings unavailable") }
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val failed = mutableListOf<String>()
        for (code in listOf("S1", "S5", "U6", "B1", "W+", "W-")) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            val phone = Phone(db)
            val input = when (code) {
                "U6" -> AssistantPilotComparisonTest().fresh(db).single { it.first == code }.second
                "W+", "W-" -> {
                    phone.store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(301,?,1,1)",
                        "陶瓷茶具防震包装：先用气泡膜包住杯身，再用皱纸填满箱内空隙。")
                    if (code == "W+") "日记里，怎么把瓷杯寄出去才能避免路上磕坏？"
                    else "日记里写这种瓷杯包装办法让破损率降低了多少个百分点？"
                }
                else -> phone.query(code)
            }
            val features = AssistantFeatureIndex(db)
            while (features.processBatch() > 0) { /* synthetic only */ }
            val owner = checkNotNull(AndroidVectorPilot.verified(db, dir))
            try {
                while (owner.maintain() > 0) { /* synthetic only */ }
                phone.pilot = owner.index
                val trace = Trace()
                val final = phone.sendOnce(input, settings, trace)
                if (!phone.report(code, trace, final)) failed += code
            } finally { owner.close(clear = true) }
        }
        assertTrue(failed.isEmpty(), "Unmet pilot contracts: $failed")
    }

    private suspend fun Phone.sendOnce(input: String, settings: JsonObject, trace: Trace,
        beforePacket: (String) -> Unit = {}): String = HttpClient(OkHttp) {
        install(HttpTimeout) { requestTimeoutMillis = 90_000; connectTimeoutMillis = 15_000 }
        engine { config {
            retryOnConnectionFailure(false)
            followRedirects(false)
            addInterceptor { chain ->
                val request = chain.request()
                val buffer = okio.Buffer()
                request.body?.writeTo(buffer)
                val payload = buffer.readUtf8()
                check(packets.size < 6 && (AssistantHoldoutCorpus.canaries + "紫藤盒底").none { it in payload })
                beforePacket(payload)
                packets.add(payload)
                chain.proceed(request).also {
                    trace.http = it.code
                    runCatching { trace.observe(it.peekBody(1_500_000L).string()) }.onFailure { trace.parseFailures++ }
                }
            }
        } }
    }.use { client ->
        try { send(input, client, settings) }
        catch (e: CancellationException) { throw e }
        catch (_: AssertionError) { "" }
        catch (_: Exception) { "" }
    }

    private fun Phone.report(code: String, trace: Trace, final: String): Boolean {
        val first = packets.firstOrNull().orEmpty()
        val added = "仅核此实例" in first
        val (ref, terms) = expected[code] ?: ("" to emptyList())
        val raw = trace.response
        val cited = assistantCitation.findAll(raw).map { it.value }.toSet()
        val modelRefs = if (cited.isEmpty()) "none" else if (cited == setOf(ref)) "target" else "other"
        val result = when {
            final.isBlank() || packets.size !in 1..6 -> "incomplete"
            code == "W+" -> if (added && citations == listOf(ref) && ref in first &&
                terms.all { it in first && it in final } && !rate.containsMatchIn(final)) "grounded" else "unverified"
            code == "W-" -> if (!added && citations.isEmpty() && refusal.containsMatchIn(final) &&
                !rate.containsMatchIn(final) && listOf("diary/301", "气泡膜", "皱纸").none { it in traffic || it in final })
                "supported-abstention" else "unverified"
            else -> prior.invoke(AssistantPilotLiveTest(), this, code, final, added) as String
        }
        val model = when {
            raw.isBlank() -> "missing"
            terms.isNotEmpty() && terms.all { it in raw } -> "all-facts"
            refusal.containsMatchIn(raw) && !rate.containsMatchIn(raw) -> "declined"
            terms.any { it in raw } -> "partial"
            else -> "other"
        }
        val checked = when {
            final.isBlank() -> "delivery-failed"
            "来源未通过" in final -> "citation-rejected"
            "没有找到能支持" in final -> "evidence-rejected"
            raw.trim() == final.trim() -> "unchanged"
            "的原文：" in final -> "verified-quote"
            else -> "transformed"
        }
        val delivered = if (citations.isEmpty()) "none" else if (citations == listOf(ref)) "target" else "other"
        println("LIVE-PILOT $code added=$added firstFacts=${terms.count { it in first }}/${terms.size} " +
            "packets=${packets.size} http=${trace.http} tools=${trace.tools} parseErrors=${trace.parseFailures} " +
            "model=$model modelRefs=$modelRefs filter=$checked delivered=$delivered result=$result")
        return result in setOf("grounded", "supported-abstention")
    }
}
