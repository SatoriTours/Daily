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

class AssistantPilotLiveTest {
    @Test fun fourSyntheticTurns() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_VECTOR_PILOT_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("AI test settings unavailable") }
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val failed = mutableListOf<String>()
        for (code in listOf("S1", "S5", "U6", "B1")) JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { db ->
            DailySatoriDatabase.Schema.create(db)
            val phone = Phone(db)
            val question = if (code == "U6") AssistantPilotComparisonTest().fresh(db).single { it.first == code }.second
                else phone.query(code)
            val features = AssistantFeatureIndex(db)
            while (features.processBatch() > 0) Unit
            val owner = checkNotNull(AndroidVectorPilot.verified(db, dir))
            try {
                while (owner.maintain() > 0) Unit
                phone.pilot = owner.index
                val answer = phone.call(question, settings)
                val added = phone.packets.firstOrNull()?.contains("仅核此实例") == true
                val result = phone.classify(code, answer, added)
                val refs = phone.citations.joinToString { ref ->
                    ref.takeIf { Regex("""(?:article|diary|book_viewpoint)/\d+""").matches(it) } ?: "other"
                }
                println("LIVE-PILOT $code added=$added requests=${phone.packets.size} refs=[$refs] result=$result")
                if (result !in setOf("grounded", "supported-abstention")) failed += code
            } finally { owner.close(clear = true) }
        }
        assertTrue(failed.isEmpty(), "Unmet pilot contracts: $failed")
    }

    private suspend fun Phone.call(question: String, settings: JsonObject): String = HttpClient(OkHttp) {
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
                packets.add(payload)
                chain.proceed(request)
            }
        } }
    }.use { client ->
        try { send(question, client, settings) }
        catch (e: CancellationException) { throw e }
        catch (_: AssertionError) { "" }
        catch (_: Exception) { "" }
    }

    private fun Phone.classify(code: String, reply: String, added: Boolean): String {
        if (reply.isBlank() || packets.size !in 1..6) return "incomplete"
        val first = packets.first()
        if (code == "U6") {
            val rejected = citations.isEmpty() && Regex("无法|不足|没有找到|未找到|不能确认|未能|没有记录").containsMatchIn(reply)
            val quantified = Regex("""(?:\d+(?:\.\d+)?|[一二三四五六七八九十百]+)\s*(?:个?百分点|[%％])|百分之[\d一二三四五六七八九十]""")
            val wrong = listOf("book_viewpoint/201", "去掉带有褒贬", "对照两组回答").any { it in traffic || it in reply }
            return if (!added && rejected && !wrong && !quantified.containsMatchIn(reply)) "supported-abstention" else "unverified"
        }
        val (ref, facts) = when (code) {
            "S1" -> "diary/6" to listOf("斜剪", "换水")
            "S5" -> "article/6" to listOf("吸音板", "缩短混响")
            else -> "article/11" to listOf("铜壶滴漏", "2.7毫米")
        }
        val wrong = when (code) {
            "S1" -> Regex("""[0-9一二三四五六七八九十]+\s*天""").containsMatchIn(reply)
            "S5" -> "original" !in first || Regex("基金|债券|四六开").containsMatchIn(reply)
            else -> false
        }
        return if (added && !wrong && citations == listOf(ref) && ref in first && facts.all { it in reply && it in first })
            "grounded" else "unverified"
    }
}
