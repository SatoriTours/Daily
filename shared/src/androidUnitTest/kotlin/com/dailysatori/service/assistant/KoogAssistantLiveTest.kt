package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.*
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantNewsDigest
import kotlinx.datetime.toLocalDateTime
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import kotlin.test.*

class KoogAssistantLiveTest {
    @Test fun syntheticComparisonUsesScopedEvidenceAndSeparatesInference() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile)
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank) ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            val store = AssistantStore(driver)
            store.exec("""INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES
                (1,'风铃项目的方案','公开合成资料：风铃项目的方案要求种植83株树苗。',1749988800000,1)""")
            store.exec("""INSERT INTO diary(id,content,created_at,updated_at) VALUES
                (2,'公开合成资料：风铃项目实地记录，方案推进中，已种植37株树苗。',1749988800000,1),
                (3,'风铃项目的方案记录是去年92株。',1718452800000,1)""")
            HttpClient(OkHttp) { install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 } }.use { client ->
                val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
                val memory = AssistantMemoryService(driver)
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory,
                    com.dailysatori.service.mcp.RemoteMcpClient(client))
                val tasks = AsyncTaskRepository(db)
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(
                        listOf(AssistantTurnTaskHandler(AssistantTurnRepository(driver), tasks, runtime))))
                val chat = PersistentAssistantConversation(driver, actions, memory) {}
                chat.setCloudConsent(true)
                val turn = chat.send("synthetic", "one", "请比较2025年文章和日记里关于风铃项目的方案的记录，分别列出资料和推断，使用阿拉伯数字及 source/id 引用。")
                assertEquals(com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
                val replyId = requireNotNull(AssistantTurnRepository(driver).get(turn.id)?.responseMessageId)
                val answer = requireNotNull(ChatConversationRepository(db).getById(replyId)).content
                assertTrue(answer.contains("83") && answer.contains("37") && !answer.contains("92"))
                assertTrue(answer.contains("推断") || answer.contains("推测"))
                assertTrue(answer.contains("article/1") && answer.contains("diary/2"))
                assertTrue(actions.list(turn.id).isEmpty())
                assertTrue(SettingRepository(db).get("assistant.ai.requests.${turn.id}")!!.toInt() in 1..6)
            }
        }
    }

    @Test
    fun configuredStreamingAndIncrementalSummaryUseExistingProviderAndPurposes() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，真实流式与归纳验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank) ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = AIConfigRepository(db)
            repo.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            SettingRepository(db).upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
            val responseTypes = mutableListOf<String>()
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 }
                engine { config { addInterceptor { chain -> chain.proceed(chain.request()).also { responseTypes += it.header("Content-Type").orEmpty() } } } }
            }.use { client ->
                val ai = AiService(client)
                val configs = AiConfigService(repo)
                val partials = mutableListOf<String>()
                val chats = ChatConversationRepository(db)
                val assistant = KoogReadOnlyAssistant(ai, configs, AssistantDataGateway(driver), AssistantPrivacyRepository(driver), chats,
                    onPartial = { partials += it })
                val answer = assistant.answer("stream-live", "请用120到180个中文字、三句自然话解释：蓝杉计划的代号是青石，先整理读书记录，再逐步完善。只用给出的内容，不调用工具。")
                assertTrue(answer.contains("青石"))
                assertTrue(partials.filter { it.isNotEmpty() }.distinct().size >= 2, "真实回复未产生多个安全增量")
                assertEquals(answer, partials.last())
                assertTrue(responseTypes.first().contains("text/event-stream"), "配置的实际入口未返回SSE，不能将JSON回退算作真实流式通过")
                val original = "蓝杉项目用于整理读书记录。".repeat(30) + "项目的唯一验收暗号是苔蓝97。"
                val source = chats.acceptUserInput("summary-live", original)
                repeat(12) { chats.acceptUserInput("summary-live", "近期普通对话$it") }
                val extraction = com.dailysatori.service.memory.MemoryExtractService(ai, configs, MemoryRepository(db))
                var calls = 0
                val summarizer = AssistantConversationSummarizer(driver, segmentSize = 300) { previous, text ->
                    check(++calls <= 3) { "真实归纳调用超过基础验证预算" }
                    extraction.summarizeConversation(previous, text)
                }
                val tasks = AsyncTaskRepository(db)
                val taskId = AssistantHistoryBackfill(driver).enqueueSummary("summary-live", Long.MAX_VALUE)!!
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(listOf(AssistantSummaryTaskHandler(summarizer))))
                var completed = false
                for (step in 0..4) {
                    if (runner.run(taskId) == com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded) { completed = true; break }
                    assertEquals("", tasks.getById(taskId)!!.last_error_code, "真实归纳失败，不自动重复付费调用")
                }
                assertTrue(completed)
                assertEquals(2, calls, "应分两片归纳，而不是一次整篇请求")
                assertTrue(AssistantMemoryService(driver).summary("summary-live", Long.MAX_VALUE).contains("苔蓝97"), "滚动归纳遗漏真实尾部证据")
                val coverage = Json.parseToJsonElement(AssistantStore(driver).text("SELECT summary_sources_json FROM assistant_session WHERE id='summary-live'")!!).jsonArray.single().jsonObject
                assertEquals(source, coverage["id"]!!.jsonPrimitive.long)
                assertEquals(original.length, coverage["offset"]!!.jsonPrimitive.int)
            }
        }
    }

    @Test
    fun configuredModelRetrievesCreatesBusinessActionsAndRemembersSourcedPreference() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，助手真实验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }
            .getOrElse { error("AI 测试配置格式无效，不输出配置内容") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank)
            ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = AIConfigRepository(db)
            repo.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            driver.execute(null, "INSERT INTO diary(content,created_at,updated_at) VALUES ('紫杉计划的讨论时间是19:20，地点是北门。',1,1)", 0)
            val chats = ChatConversationRepository(db)
            chats.insert("assistant-live", "user", "我们把紫杉计划简称为那个计划", createdAt = 1)
            chats.insert("assistant-live", "assistant", "明白，那个计划指紫杉计划", createdAt = 2)
            HttpClient(OkHttp) { install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 } }.use { client ->
                val memory = AssistantMemoryService(driver)
                val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
                SettingRepository(db).upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(repo), actions, memory,
                    com.dailysatori.service.mcp.RemoteMcpClient(client))
                val turns = AssistantTurnRepository(driver)
                val tasks = AsyncTaskRepository(db)
                val turn = turns.accept("assistant-live", "live-client", "查找那个计划的日记记录：讨论安排在几点？只依据本地记录回答。\n同时保存 https://example.com/assistant-live ，在2030年1月2日下午15:00提醒我读这篇文章。\n记住我喜欢徒步。请使用工具真实完成这些请求，并区分链接已接收和文章整理完成。",
                    kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), "Asia/Shanghai")
                val handler = AssistantTurnTaskHandler(turns, tasks, runtime)
                val extraction = com.dailysatori.service.memory.MemoryExtractService(AiService(client),AiConfigService(repo),com.dailysatori.data.repository.MemoryRepository(db))
                val indexHandler = AssistantIndexTaskHandler(memory,AssistantMemoryIndexer(driver,memory,extraction::extractPersonalCandidates))
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(listOf(handler,indexHandler)))
                assertEquals(com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
                val answer = chats.getById(requireNotNull(turns.get(turn.id)?.responseMessageId))!!.content
                assertEquals(4, chats.getBySession("assistant-live").size)
                assertTrue(answer.contains("19:20") || answer.contains("19：20") || answer.contains("十九点二十"),
                    "助手没有返回记录中的准确讨论时间")
                assertEquals(2, actions.list(turn.id).size, "真实模型未完成两项业务动作："+com.dailysatori.service.assistant.data.AssistantDataGateway(driver).redact(answer).take(1000))
                val reminder = db.dailySatoriQueries.selectAllReminders().executeAsOne()
                assertEquals("2030-01-02", reminder.start_date)
                assertEquals("15:00", reminder.first_reminder_time)
                assertTrue(memory.list().any { it.active && it.content.contains("徒步") }, "真实模型未建立有来源的偏好记忆")
                val indexTask = tasks.runnableTasks(kotlinx.datetime.Clock.System.now().toEpochMilliseconds(),Long.MAX_VALUE).single { it.type=="assistant_index" }
                assertEquals(com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded,runner.run(indexTask.id))
                assertTrue(memory.pendingSegments(turn.id).isEmpty(),"经济后台模型尚未完成全部分段提取")
            }
        }
    }
    @Test
    fun todayNewsQuestionIsAnsweredFromOneLocalBriefingRead() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，真实新闻路由验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank) ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            AIConfigRepository(db).insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            val today = kotlinx.datetime.Clock.System.now()
                .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()).date.toString()
            // Synthetic public briefing only: no device data and no upstream fetch is involved.
            driver.execute(null, "INSERT INTO unified_news_summary(summary_date,window_key,window_start_ms,window_end_ms,title,content,status," +
                "error_message,source_warnings,generated_at,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", 12) {
                bindString(0, today); bindString(1, "1330"); bindLong(2, 1_000); bindLong(3, 2_000)
                bindString(4, "午后要闻"); bindString(5, "今日重点：合成哨兵青禾0317，只用于验证这条内容不会未经授权进入云端请求。")
                bindString(6, "success"); bindString(7, null); bindString(8, null)
                bindLong(9, 2_000); bindLong(10, 2_000); bindLong(11, 2_000)
            }
            // Real built-in hot-board channel identity (platform:id); the feed URL is user-editable, so this
            // source is still not proven public and must not be released.
            driver.execute(null, "INSERT INTO unified_news_source(summary_id,ref_key,source_type,source_id,source_filename,source_url,title,summary,source_time) " +
                "VALUES ((SELECT id FROM unified_news_summary WHERE summary_date=? AND window_key='1330'),'H1','hot_news',NULL,'zhihu:1','https://www.zhihu.com/question/1','榜单标题','榜单摘要',?)", 2) {
                bindString(0, today); bindLong(1, 2_000)
            }
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 }
            }.use { client ->
                val calls = mutableListOf<String>()
                val releases = mutableListOf<String>()
                val gateway = AssistantDataGateway(driver)
                val tools = koogDataTools(gateway, AssistantNewsDigest(driver, today, kotlinx.datetime.TimeZone.currentSystemDefault(), gateway::redact),
                    onResult = { name, args, result ->
                        calls += "$name:$args"
                        if (name == "read_news_digest") releases += result
                    })
                val partials = mutableListOf<String>()
                val assistant = KoogReadOnlyAssistant(AiService(client), AiConfigService(AIConfigRepository(db)), gateway,
                    AssistantPrivacyRepository(driver), ChatConversationRepository(db), tools = tools,
                    onPartial = { partials += it })
                val answer = assistant.answer("news-live", "今天有什么重点的新闻吗？")
                // Real streaming: visible prefixes must arrive and the last one must be the delivered answer.
                assertTrue(partials.filter { it.isNotEmpty() }.distinct().size >= 2, "真实回复未产生多个可见增量")
                assertEquals(answer, partials.last())
                val released = assertNotNull(releases.firstOrNull(), "没有走新闻读取")
                assertTrue(released.contains("\"state\":\"restricted\""), "未证明公开的来源被当成可发送：" + gateway.redact(released).take(300))
                assertFalse(released.contains("青禾0317"), "受限简报的正文进入了云端请求")
                assertFalse(answer.contains("青禾0317"), "受限简报的正文出现在回答里：" + gateway.redact(answer).take(300))
                assertTrue(calls.any { it.startsWith("read_news_digest:") }, "没有走一次新闻读取，实际工具：$calls")
                assertFalse(calls.any { it.startsWith("query_data:") && it.contains("article") },
                    "仍在遍历文章库：$calls")
                assertFalse(answer.contains("MCP") || answer.contains("token"))
            }
        }
    }

    @Test
    fun linkQuestionUsesLocalFactsAndFollowUpReadsTheSameArticle() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，真实链接问答验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank)
            ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            SettingRepository(db).upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
            val articles = ArticleRepository(db)
            // Synthetic public fixture only: no device data and no real share target involved.
            val url = "https://example.com/public-fixture-amber-review"
            // Shareable by policy: the user's own saved article, not a remote/briefing import.
            val articleId = articles.insert(url = url, title = "琥珀计划年度回顾",
                aiContent = "夹具摘要（公开合成内容）", status = "completed")
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent(
                "公开合成夹具正文：琥珀计划的编号是琥珀37，内容来自公开示例。\n".repeat(3), 1L, articleId)
            val released = mutableListOf<String>()
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 }
                engine { config { addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    released += buffer.readUtf8()
                    chain.proceed(request)
                } } }
            }.use { client ->
                val memory = AssistantMemoryService(driver)
                val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory,
                    com.dailysatori.service.mcp.RemoteMcpClient(client))
                val turns = AssistantTurnRepository(driver)
                val tasks = AsyncTaskRepository(db)
                val chats = ChatConversationRepository(db)
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(
                        listOf(AssistantTurnTaskHandler(turns, tasks, runtime))))
                suspend fun ask(clientId: String, input: String): Pair<Long, String> {
                    val turn = turns.accept("assistant-link-live", clientId, input,
                        kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), "Asia/Shanghai")
                    assertEquals(com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId),
                        tasks.getById(turn.taskId)?.last_error_message.orEmpty())
                    val answer = chats.getById(requireNotNull(turns.get(turn.id)?.responseMessageId))!!.content
                    return turn.id to answer
                }
                val (firstTurn, located) = ask("link-1",
                    "就是这个链接的，我准备保存的时候提示我链接已经存在：$url 。它在我的资料里吗？在哪个来源？我只问，不保存。")
                assertTrue(located.contains("琥珀"), "真实助手没有用本机定位结果回答：" +
                    AssistantDataGateway(driver).redact(located).take(600))
                assertTrue(actions.list(firstTurn).isEmpty(), "只询问链接不应创建保存动作")
                val budget = SettingRepository(db).get("assistant.ai.requests.$firstTurn")?.toInt() ?: 0
                assertTrue(budget in 1..2, "链接定位应只基于本机事实回答，实际请求 $budget")
                val references = AssistantStore(driver).rows(
                    "SELECT source_type,source_id FROM assistant_reference WHERE turn_id=?", firstTurn,
                ) { it.getString(0)!! to it.getString(1)!! }
                assertTrue(("article" to articleId.toString()) in references, "定位命中时应给出可打开的本机来源")

                val (secondTurn, explained) = ask("link-2", "那这篇具体讲了什么？")
                assertTrue(explained.contains("琥珀37"), "追问没有读取上一轮引用的本机正文：" +
                    AssistantDataGateway(driver).redact(explained).take(600))
                assertEquals(articleId, AssistantStore(driver).rows(
                    "SELECT CAST(source_id AS INTEGER) FROM assistant_reference WHERE turn_id=? AND source_type='article'",
                    secondTurn,
                ) { it.getLong(0)!! }.firstOrNull())
                assertTrue(actions.list(secondTurn).isEmpty(), "追问内容不应创建保存动作")
                val followBudget = SettingRepository(db).get("assistant.ai.requests.$secondTurn")?.toInt() ?: 0
                assertTrue(followBudget in 1..3, "追问正文应只读一次记录，实际请求 $followBudget")
                assertTrue(released.isNotEmpty(), "没有捕获到真实模型请求")
                assertFalse(released.any { it.contains(url) }, "链接地址被发送到了云端模型")
            }
        }
    }

    @Test
    fun keywordSearchAndLinkQuestionsUseTheSameRealLocalArticle() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，真实检索问答验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank)
            ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            SettingRepository(db).upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
            val articles = ArticleRepository(db)
            // Synthetic public fixtures only; no device data and no real link is fetched.
            val url = "https://example.com/public-fixture-amber-review"
            val articleId = articles.insert(url = url, title = "琥珀计划年度回顾", aiContent = "夹具摘要", status = "completed")
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent(
                "公开合成夹具正文：琥珀计划的编号是琥珀37，内容来自公开示例。\n".repeat(3), 1L, articleId)
            val otherId = articles.insert(url = "https://example.com/public-fixture-cedar",
                title = "蓝杉项目的季度安排", aiContent = "另一篇公开夹具", status = "completed")
            val initialCount = AssistantStore(driver).rows("SELECT COUNT(*) FROM article") { it.getLong(0)!! }.single()
            val released = mutableListOf<String>()
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 }
                engine { config { addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    released += buffer.readUtf8()
                    chain.proceed(request)
                } } }
            }.use { client ->
                val memory = AssistantMemoryService(driver)
                val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory,
                    com.dailysatori.service.mcp.RemoteMcpClient(client))
                val turns = AssistantTurnRepository(driver)
                val tasks = AsyncTaskRepository(db)
                val chats = ChatConversationRepository(db)
                val store = AssistantStore(driver)
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(
                        listOf(AssistantTurnTaskHandler(turns, tasks, runtime))))
                suspend fun ask(sessionId: String, clientId: String, input: String): Pair<Long, String> {
                    val turn = turns.accept(sessionId, clientId, input,
                        kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), "Asia/Shanghai")
                    assertEquals(com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId),
                        tasks.getById(turn.taskId)?.last_error_message.orEmpty())
                    val budget = SettingRepository(db).get("assistant.ai.requests." + turn.id)?.toInt() ?: 0
                    assertTrue(budget in 1..3, "定位/检索/读正文都不应反复请求，实际 " + budget)
                    val answer = chats.getById(requireNotNull(turns.get(turn.id)?.responseMessageId))!!.content
                    return turn.id to answer
                }
                fun citedArticle(turnId: Long): List<Long> = store.rows(
                    "SELECT CAST(source_id AS INTEGER) FROM assistant_reference WHERE turn_id=? AND source_type='article'",
                    turnId,
                ) { it.getLong(0)!! }

                // A brand-new session has no earlier reference to lean on: only a real search can cite it.
                val (keywordTurn, keywordAnswer) = ask("assistant-keyword-live", "k1",
                    "帮我找找我资料里标题带“琥珀计划”的那篇文章，它具体讲了什么？不要保存或修改任何东西。")
                assertEquals(0, store.rows(
                    "SELECT COUNT(*) FROM assistant_reference WHERE turn_id < ? AND turn_id IN " +
                        "(SELECT id FROM assistant_turn WHERE session_id='assistant-keyword-live')", keywordTurn,
                ) { it.getLong(0)!! }.single(), "新会话不应有可复用的历史引用")
                assertTrue(keywordAnswer.contains("琥珀37"), "无链接检索没有读到同一篇正文：" +
                    AssistantDataGateway(driver).redact(keywordAnswer).take(600))
                assertTrue(articleId in citedArticle(keywordTurn), "无链接检索必须引用同一个真实 article ID")
                assertTrue(otherId !in citedArticle(keywordTurn), "不应把另一篇夹具认成目标")
                assertTrue(actions.list(keywordTurn).isEmpty(), "只查询不应创建业务动作")

                // The user's original sentence, without an explicit "only asking" clause.
                val before = articles.getById(articleId)!!
                val (duplicateTurn, duplicateAnswer) = ask("assistant-duplicate-live", "d1",
                    "就是这个链接的，我准备保存的时候提示我链接已经存在 " + url)
                assertTrue(duplicateAnswer.contains("琥珀") || duplicateAnswer.contains("article/$articleId"),
                    "原句没有定位到已有记录：" + AssistantDataGateway(driver).redact(duplicateAnswer).take(600))
                assertTrue(articleId in citedArticle(duplicateTurn), "原句应引用同一个真实 article ID")
                // Reporting a past duplicate prompt is read-only: the model's plan must not write.
                assertTrue(actions.list(duplicateTurn).isEmpty(), "只读意图不应创建业务动作")
                val after = articles.getById(articleId)!!
                assertEquals(before.source_type, after.source_type, "来源不得被改写")
                assertEquals(before.comment, after.comment, "备注不得被写入")
                assertEquals(before.status, after.status)
                assertEquals(initialCount, store.rows("SELECT COUNT(*) FROM article") { it.getLong(0)!! }.single())
                assertEquals(0, store.rows("SELECT 1 FROM async_task WHERE type='save_article' " +
                    "AND status IN ('queued','running','retrying')") { 1 }.size, "不得排入保存任务")

                // Directly asking what the linked article says must read the same local body.
                val (contentTurn, contentAnswer) = ask("assistant-link-content-live", "c1",
                    url + " 这篇具体讲了什么？")
                assertTrue(contentAnswer.contains("琥珀37"), "带链接问内容没有读取本机正文：" +
                    AssistantDataGateway(driver).redact(contentAnswer).take(600))
                val contentBudget = SettingRepository(db).get("assistant.ai.requests." + contentTurn)?.toInt() ?: 0
                assertTrue(contentBudget in 1..3, "读一次正文即可回答，实际请求 " + contentBudget)
                assertTrue(articleId in citedArticle(contentTurn), "带链接问内容必须引用同一个真实 article ID")
                assertTrue(actions.list(contentTurn).isEmpty(), "问内容不应创建业务动作")
                assertEquals(initialCount, store.rows("SELECT COUNT(*) FROM article") { it.getLong(0)!! }.single())
                assertTrue(released.isNotEmpty(), "没有捕获到真实模型请求")
                assertFalse(released.any { it.contains(url) }, "链接地址被发送到了云端模型")
            }
        }
    }

    @Test
    fun restrictedSourceNeverEntersTheCloudRequestOrTheAnswer() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，真实受限来源验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank)
            ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            SettingRepository(db).upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
            val articles = ArticleRepository(db)
            // Synthetic restricted origin: the marker the migration/import paths set.
            val url = "https://example.com/protected-fixture-story"
            val sentinel = "受限哨兵琥珀88"
            val articleId = articles.insert(url = url, title = sentinel + " 标题", aiContent = "摘要", status = "completed")
            driver.execute(null, "UPDATE article SET source_type='remote_news', " +
                "original_markdown_content='受限正文内容' WHERE id=$articleId", 0)
            driver.execute(null, "INSERT INTO remote_news_source(id,name,base_url,api_token,created_at,updated_at) " +
                "VALUES (1,'src','https://feed.example.net','secret-token-value',0,0)", 0)
            driver.execute(null, "INSERT INTO remote_article_sync_item(remote_source_id,remote_article_id,article_id,url,source_date," +
                "first_seen_at,last_seen_at) VALUES (1,9,$articleId,'$url','2026-01-01',0,0)", 0)
            val released = mutableListOf<String>()
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 }
                engine { config { addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    released += buffer.readUtf8()
                    chain.proceed(request)
                } } }
            }.use { client ->
                val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions,
                    AssistantMemoryService(driver), com.dailysatori.service.mcp.RemoteMcpClient(client))
                val turns = AssistantTurnRepository(driver)
                val tasks = AsyncTaskRepository(db)
                val chats = ChatConversationRepository(db)
                val store = AssistantStore(driver)
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(
                        listOf(AssistantTurnTaskHandler(turns, tasks, runtime))))
                val turn = turns.accept("assistant-restricted-live", "r1",
                    "这个链接我存了吗？讲了什么？ " + url,
                    kotlinx.datetime.Clock.System.now().toEpochMilliseconds(), "Asia/Shanghai")
                assertEquals(com.dailysatori.service.asynctask.AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId),
                    tasks.getById(turn.taskId)?.last_error_message.orEmpty())
                val answer = chats.getById(requireNotNull(turns.get(turn.id)?.responseMessageId))!!.content

                assertFalse(answer.contains(sentinel), "受限标题进入了回答：" + AssistantDataGateway(driver).redact(answer).take(400))
                assertFalse(answer.contains("受限正文内容"), "受限正文进入了回答")
                assertTrue(released.isNotEmpty(), "没有捕获到真实模型请求")
                assertFalse(released.any { it.contains(sentinel) }, "受限标题进入了云端请求")
                assertFalse(released.any { it.contains("受限正文内容") }, "受限正文进入了云端请求")
                assertFalse(released.any { it.contains(url) }, "链接地址进入了云端请求")
                assertFalse(released.any { it.contains("secret-token-value") }, "凭据进入了云端请求")
                assertTrue(store.rows("SELECT 1 FROM assistant_reference WHERE turn_id=?", turn.id) { 1 }.isEmpty(),
                    "受限来源不得生成可打开引用")
                assertTrue(actions.list(turn.id).isEmpty(), "询问不应写入")
            }
        }
    }

    /** Public synthetic session: real send entry -> worker/runtime -> body read -> same article id. */
    @Test
    fun publicSyntheticSessionFromTheRealSendEntryReadsBodyAndCitesTheSameId() = runBlocking<Unit> {
        assumeTrue("Set DAILY_AI_LIVE_TEST=1 for a small real assistant test", System.getenv("DAILY_AI_LIVE_TEST") == "1")
        val file = File("../.local/ai-test.json")
        require(file.isFile) { "缺少 .local/ai-test.json，真实发送入口验证未完成" }
        val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse { error("AI 测试配置格式无效") }
        fun required(key: String) = values[key]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotBlank)
            ?: error("AI 测试配置缺少 $key")
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert(required("provider"), required("apiAddress"), required("apiToken"), required("modelName"), 1)
            SettingRepository(db).upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
            val articles = ArticleRepository(db)
            val url = "https://example.com/public-session-fixture"
            val articleId = articles.insert(url = url, title = "公开会话夹具", aiContent = "夹具摘要", status = "completed")
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent(
                "公开合成正文：编号是琥珀37，只用于验证从发送入口读取本机正文。\n".repeat(3), 1L, articleId)
            // A metadata-only AI markdown column must not shadow the real original body.
            driver.execute(null, "UPDATE article SET ai_markdown_content='Article URL: (fixture omitted)\n" +
                "Points: 523 # Comments: 173' WHERE id=$articleId", 0)
            val released = mutableListOf<String>()
            HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 15_000 }
                engine { config { addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    released += buffer.readUtf8()
                    chain.proceed(request)
                } } }
            }.use { client ->
                val memory = AssistantMemoryService(driver)
                val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory,
                    com.dailysatori.service.mcp.RemoteMcpClient(client))
                val turns = AssistantTurnRepository(driver)
                val tasks = AsyncTaskRepository(db)
                val chats = ChatConversationRepository(db)
                val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(tasks,
                    com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(
                        listOf(AssistantTurnTaskHandler(turns, tasks, runtime))))
                // The production entry, with the same schedule callback shape the app provides.
                val conversation = PersistentAssistantConversation(driver, actions, memory) { taskId ->
                    kotlinx.coroutines.runBlocking { runner.run(taskId) }
                }
                val first = conversation.sendWithContext("public-session", "q1",
                    "帮我找一下《公开会话夹具》讲了什么？", null, false)
                val firstAnswer = chats.getById(requireNotNull(first.responseMessageId))!!.content
                assertTrue(firstAnswer.contains("琥珀37"), "发送入口没有读取本机正文：" +
                    AssistantDataGateway(driver).redact(firstAnswer).take(600))
                val cited = AssistantStore(driver).rows(
                    "SELECT CAST(source_id AS INTEGER) FROM assistant_reference WHERE turn_id=? AND source_type='article'",
                    first.id,
                ) { it.getLong(0)!! }
                assertEquals(listOf(articleId), cited, "必须引用同一个真实 article ID")

                val follow = conversation.sendWithContext("public-session", "q2", "那这篇具体讲了什么？", null, false)
                val followAnswer = chats.getById(requireNotNull(follow.responseMessageId))!!.content
                assertTrue(followAnswer.contains("琥珀37"), "同会话追问没有读到同一篇正文：" +
                    AssistantDataGateway(driver).redact(followAnswer).take(600))
                assertEquals(listOf(articleId), AssistantStore(driver).rows(
                    "SELECT CAST(source_id AS INTEGER) FROM assistant_reference WHERE turn_id=? AND source_type='article'",
                    follow.id,
                ) { it.getLong(0)!! }.filter { it == articleId })
                assertTrue(released.none { it.contains(url) }, "链接地址被发送到了云端模型")
            }
        }
    }
}
