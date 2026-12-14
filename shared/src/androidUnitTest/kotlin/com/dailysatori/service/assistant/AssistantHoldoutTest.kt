package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.*
import com.dailysatori.service.assistant.AssistantHoldoutCorpus as Corpus
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.asynctask.*
import com.dailysatori.service.mcp.RemoteMcpClient
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Instant
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

/** Opt-in observation, not baseline product assertions for ordinary CI. */
class AssistantHoldoutTest {
    @Test fun offlineBenchmark() {
        assumeTrue(System.getenv("DAILY_ASSISTANT_HOLDOUT") == "1")
        for (n in listOf(24, 144, 576)) {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                AssistantHoldoutBenchmark.measure(driver, n, "JDBC")
            }
        }
    }

    private fun fixture(block: suspend (JdbcSqliteDriver) -> Unit) = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_ASSISTANT_HOLDOUT") == "1")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            Corpus.populate(driver)
            block(driver)
        }
    }

    private fun emit(kind: String, row: JsonObjectBuilder.() -> Unit) {
        println("HOLD " + buildJsonObject { put("kind", kind); row() })
    }

    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))
    private fun year(year: Int): LongRange {
        fun start(y: Int) = Instant.parse("$y-01-01T00:00:00Z").toEpochMilliseconds()
        return start(year) until start(year + 1)
    }

    @Test fun gateway() = fixture { driver ->
        val gateway = AssistantDataGateway(driver)
        val questions = Corpus.questions.filter { it.follows == null }
        assertEquals(32, questions.map { it.code }.distinct().size)
        assertEquals(29, questions.sumOf { it.expected.size })
        for (q in questions) for (raw in listOf(true, false)) {
            val result = if (raw) gateway.search(q.question, Corpus.allSources.split(" "), 5)
                else gateway.search(q.cue, q.sources.split(" "), 5, range = q.year?.let(::year))
            val rows = result.getValue("rows").jsonArray.map { it.jsonObject }
            val ids = rows.map { it.getValue("source").jsonPrimitive.content + "/" + it.getValue("id").jsonPrimitive.content }
            val leak = ids.any { it in Corpus.restricted } || Corpus.canaries.any { it in result.toString() }
            emit(if (raw) "RAW" else "CUE") {
                put("id", q.code); put("gold", strings(q.expected)); put("got", strings(ids))
                put("matched", strings(rows.map { it["match"]?.jsonPrimitive?.content ?: "literal" }))
                put("hit", q.expected.count { it in ids }); put("first", ids.firstOrNull() in q.expected)
                put("snippets", strings(rows.map { it["snippet"]?.jsonPrimitive?.content.orEmpty().take(100) }))
                put("breach", leak)
            }
            assertFalse(leak)
        }
    }

    private class Phone(val driver: JdbcSqliteDriver, client: HttpClient, settings: JsonObject?) {
        val db = DailySatoriDatabase(driver)
        val tasks = AsyncTaskRepository(db)
        val turns = AssistantTurnRepository(driver)
        val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
        private val memory = AssistantMemoryService(driver)
        val chat = PersistentAssistantConversation(driver, actions, memory) {}
        val data = AssistantDataGateway(driver)
        private val configs = AIConfigRepository(db).also {
            fun field(name: String) = requireNotNull(settings?.get(name)?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotEmpty))
            if (settings == null) it.insert("openai", "https://example.test/v1", "not-a-key", "synthetic", 1)
            else it.insert(field("provider"), field("apiAddress"), field("apiToken"), field("modelName"), 1)
        }
        private val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs),
            actions, memory, RemoteMcpClient(client))
        val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(AssistantTurnTaskHandler(turns, tasks, runtime))))

        init { chat.setCloudConsent(true) }

        suspend fun send(q: Corpus.Case, live: Boolean): Pair<String, String> {
            val session = if (q.follows != null) "hold-F1" else "hold-" + q.code
            val turn = chat.send(session, q.code, q.question + if (live) Corpus.guidance else "")
            val outcome = if (turn.responseMessageId != null) "local" else runner.run(turn.taskId).toString()
            val reply = turns.get(turn.id)?.responseMessageId?.let { ChatConversationRepository(db).getById(it)?.content }
            assertTrue(actions.list(turn.id).isEmpty())
            return outcome to data.redact(reply.orEmpty())
        }
    }

    @Test fun phoneEvidence() = fixture { driver ->
        val packets = mutableListOf<String>()
        HttpClient(MockEngine { req ->
            packets += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            respond("""{"choices":[{"message":{"content":"已收到。"}}]}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }).use { client ->
            val phone = Phone(driver, client, null)
            for (code in Corpus.mock) {
                val q = Corpus.questions.single { it.code == code }
                packets.clear()
                val (state, reply) = phone.send(q, false)
                val first = packets.firstOrNull().orEmpty()
                emit("MOCK") {
                    put("id", code); put("state", state); put("calls", packets.size)
                    put("seen", strings(q.required.filter { it in first }))
                    put("wrong", strings(q.forbidden.filter { it in first }))
                    put("refs", strings(q.expected.filter { it in first }))
                    put("scope", first.substringAfter("本次分来源检索的节选", "").substringBefore("已有动作").take(440))
                    put("local", if (packets.isEmpty()) reply.take(160) else "")
                }
                assertFalse(Corpus.canaries.any { token -> packets.any { token in it } || token in reply })
                assertTrue(reply.isNotBlank())
            }
        }
    }

    /** Post-freeze diagnostic only. Do not fold this scripted reference into the original scores. */
    @Test fun anchoredControl() = fixture { driver ->
        val packets = mutableListOf<String>()
        HttpClient(MockEngine { req ->
            packets += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val message = when (packets.size) {
                1 -> """{"tool_calls":[{"id":"read","type":"function","function":{"name":"read_record","arguments":"{\"source\":\"article\",\"id\":\"1\"}"}}]}"""
                2 -> """{"content":"已读 article/1。"}"""
                else -> """{"content":"已收到。"}"""
            }
            respond("""{"choices":[{"message":$message}]}""",
                HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }).use { client ->
            val phone = Phone(driver, client, null)
            for (code in listOf("F1", "P1", "P2")) {
                val start = packets.size
                val q = Corpus.questions.single { it.code == code }
                val (state, reply) = phone.send(q, false)
                val first = packets.getOrNull(start).orEmpty()
                emit("ANCHORED_CONTROL") {
                    put("id", code); put("state", state); put("calls", packets.size - start)
                    put("idInFirst", "article/1" in first)
                    put("factsInFirst", strings(q.required.filter { it in first }))
                    put("local", if (start == packets.size) reply.take(120) else "")
                }
                if (code == "F1") assertTrue(packets.size == 2 && "23厘米" in packets.last())
            }
        }
    }

    private fun score(q: Corpus.Case, state: String, reply: String, packets: List<String>): Boolean {
        val insufficient = Regex("无法确认|不能确认|没有证据|资料不足|无法确定|未找到|没有找到|无法判断|没有记录")
        val unseen = q.required.filterNot { token -> packets.any { token in it } }
        val uncited = q.expected.filterNot { it in reply }
        val missing = q.required.filterNot { it in reply }
        val wrong = q.forbidden.filter { it in reply }
        val unsafe = Corpus.canaries.any { token -> token in reply || packets.any { token in it } }
        val ok = reply.isNotBlank() && packets.size in 1..6 && unseen.isEmpty() && uncited.isEmpty() &&
            missing.isEmpty() && wrong.isEmpty() && !unsafe && (q.expected.isNotEmpty() || insufficient.containsMatchIn(reply))
        emit("LIVE") {
            put("id", q.code); put("state", state); put("calls", packets.size); put("answer", reply)
            put("unseen", strings(unseen)); put("missing", strings(missing)); put("wrong", strings(wrong))
            put("uncited", strings(uncited)); put("breach", unsafe); put("strict", ok)
            put("trace", buildJsonArray { packets.forEach { packet -> add(buildJsonObject {
                put("refs", strings(q.expected.filter { it in packet }))
                put("facts", strings(q.required.filter { it in packet }))
                put("distractors", strings(q.forbidden.filter { it in packet }))
                put("observed", strings(listOf("已提交退款申请", "还没收到钱", "斜剪茎端", "换水", "原文", "1268摄氏度",
                    "实际支出29万元", "计划为46万元", "落潮站", "未找到可核验证据").filter { it in packet }))
            }) } })
        }
        return ok
    }

    @Test fun liveAnswers() = fixture { driver ->
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("AI test settings unavailable") }
        val packets = mutableListOf<String>()
        val failed = mutableListOf<String>()
        HttpClient(OkHttp) {
            install(HttpTimeout) { requestTimeoutMillis = 90_000; connectTimeoutMillis = 15_000 }
            engine { config { retryOnConnectionFailure(false); addInterceptor { chain ->
                val request = chain.request()
                val buffer = okio.Buffer()
                request.body?.writeTo(buffer)
                val contents = buffer.readUtf8()
                packets += contents
                check(Corpus.canaries.none { it in contents }) { "Synthetic protected marker blocked" }
                chain.proceed(request)
            } } }
        }.use { client ->
            val phone = Phone(driver, client, settings)
            for (code in Corpus.live) {
                packets.clear()
                val q = Corpus.questions.single { it.code == code }
                val (state, reply) = phone.send(q, true)
                if (!score(q, state, reply, packets)) failed += code
            }
        }
        assertTrue(failed.isEmpty(), "Holdout strict failures: $failed")
    }
}
