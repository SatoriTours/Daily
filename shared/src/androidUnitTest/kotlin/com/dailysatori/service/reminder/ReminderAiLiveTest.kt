package com.dailysatori.service.reminder

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.service.ai.AiService
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.plus
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Explicitly opt in to paid network requests; ordinary unit test runs skip this test. */
class ReminderAiLiveTest {
    @Test
    fun monthlyRenewalUsesRealAiAndProductionDraftValidation() = runBlocking {
        val now = Clock.System.now()
        val zone = TimeZone.of("Asia/Shanghai")
        val fragments = splitReminderInput("每个月的 2 号提醒我给 DMIT 的日本服务器续费")
        withLiveRemote { remote ->
            val response = remote.interpretBatch(fragments, now, zone)
            // Save the AI response before decoding, so even unexpected decoding failures are inspectable.
            val report = File("../build/ai-live/reminder-response.json")
            report.parentFile?.mkdirs()
            report.writeText(buildJsonObject { put("response", response) }.toString())
            val codec = ReminderDraftCodec(now = { now }, currentTimeZone = { zone })
            val decoded = ReminderBatchCodec(codec).decode(response, zone)
            report.writeText(buildJsonObject {
                put("requestedAt", now.toString())
                put("timezone", zone.id)
                put("response", response)
                put("failure", decoded.failure?.let(::JsonPrimitive) ?: JsonNull)
                put("drafts", JsonArray(decoded.drafts.map { Json.parseToJsonElement(codec.encode(it.draft)) }))
            }.toString())
            assertNull(decoded.failure, "响应结构有误，检查 build/ai-live/reminder-response.json")
            assertEquals(listOf(0), decoded.drafts.map { it.sourceIndex })
            val draft = decoded.drafts.single().draft
            assertTrue(draft.validationErrors.isEmpty(), draft.validationErrors.joinToString("；"))
            assertEquals(ReminderRecurrence.Monthly(2), draft.recurrence)
            assertEquals("09:00", draft.firstReminderTime.toString())
            assertEquals(draft.startDate, draft.endDate)
            assertEquals(2, draft.startDate?.dayOfMonth)
            val localNow = now.toLocalDateTime(zone)
            assertTrue(draft.startDate!! > localNow.date ||
                draft.startDate == localNow.date && draft.firstReminderTime!! > localNow.time)
        }
    }

    @Test
    fun spokenParagraphProducesThreeCorrectIndexedDraftsInOneRequest() = runBlocking {
        val zone = TimeZone.of("Asia/Shanghai")
        val now = Clock.System.now()
        val today = now.toLocalDateTime(zone).date
        val fragments = splitReminderInput("明天上午九点提醒我带蓝色文件夹去开会。后天下午三点提醒我还图书馆的书。每月五号晚上八点提醒我检查水表。")
        assertEquals(3, fragments.size)
        withLiveRemote { remote ->
            val timed = remote.interpretBatchTimed(fragments, now, zone)
            timed.error?.let { throw it }
            val start = System.nanoTime()
            val codec = ReminderDraftCodec(now = { now }, currentTimeZone = { zone })
            val items = ReminderBatchCodec(codec).decode(requireNotNull(timed.response), zone)
            val decodeMs = (System.nanoTime() - start) / 1_000_000
            assertNull(items.failure)
            val drafts = items.drafts.sortedBy { it.sourceIndex }
            assertEquals(listOf(0, 1, 2), drafts.map { it.sourceIndex })
            assertTrue(drafts.all { it.draft.validationErrors.isEmpty() })
            assertEquals(listOf("09:00", "15:00", "20:00"), drafts.map { it.draft.firstReminderTime.toString() })
            assertEquals(listOf(today.plus(DatePeriod(days = 1)), today.plus(DatePeriod(days = 2))), drafts.take(2).map { it.draft.startDate })
            assertEquals(listOf(ReminderRecurrence.Once, ReminderRecurrence.Once, ReminderRecurrence.Monthly(5)), drafts.map { it.draft.recurrence })
            assertEquals(5, drafts.last().draft.startDate?.dayOfMonth)
            listOf("文件夹", "书", "水表").forEachIndexed { index, noun -> assertTrue(noun in drafts[index].draft.content) }
            println("spokenReminder count=${drafts.size} configMs=${timed.configMs} requestMs=${timed.requestMs} decodeMs=$decodeMs")
        }
    }

    private suspend fun withLiveRemote(block: suspend (ReminderAiInterpretationRemote) -> Unit) {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 to run a real AI request", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val config = readConfig()
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            DailySatoriDatabase.Schema.create(driver)
            val configs = AIConfigRepository(DailySatoriDatabase(driver))
            configs.insert(config.required("provider"), config.required("apiAddress"),
                config.required("apiToken"), config.required("modelName"), isDefault = 1)
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 90_000; connectTimeoutMillis = 15_000 }
            }.use { block(ReminderAiInterpretationRemote(AiService(it), configs)) }
        } finally {
            driver.close()
        }
    }

    private fun readConfig(): JsonObject {
        val path = File("../.local/ai-test.json")
        require(path.isFile) { "请创建项目根目录的 .local/ai-test.json" }
        return runCatching { Json.parseToJsonElement(path.readText()).jsonObject }
            .getOrElse { error(".local/ai-test.json 必须是合法 JSON；配置内容不会输出") }
    }

    private fun JsonObject.required(key: String): String =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?.takeIf { it.isNotEmpty() } ?: error("请填写 .local/ai-test.json 的 $key")

}
