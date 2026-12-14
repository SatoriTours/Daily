package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.*
import com.dailysatori.service.ai.*
import com.dailysatori.service.asynctask.*
import com.dailysatori.service.mcp.RemoteMcpClient
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kotlin.test.*

class KoogAssistantProductTest {
    @Test fun adjacentWeeksUseTheReceivedTimezoneAndDeletedEvidenceCannotBeSent() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = AssistantStore(driver)
            // Monday in Shanghai; still Sunday in UTC.
            val now = kotlinx.datetime.Instant.parse("2025-06-15T17:00:00Z").toEpochMilliseconds()
            val turn = AssistantTurnRepository(driver).accept("times", "1", "比较上周的文章和本周的日记", now, "Asia/Shanghai")
            store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES (1,'旧','旧文章内容',?,1),(2,'新','新文章内容',?,1)",
                now - 7_200_000, now)
            store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(1,'旧日记',?,1),(2,'新日记',?,1)", now - 7_200_000, now)
            val data = com.dailysatori.service.assistant.data.AssistantDataGateway(driver)
            val plan = requireNotNull(AssistantRetrievalPlan.create("比较上周的文章和本周的日记", turn))
            val records = plan.collect(data)
            assertEquals(listOf("article/1", "diary/2"), records.map { it.source + "/" + it.id })
            store.exec("DELETE FROM diary WHERE id=2")
            assertFailsWith<AssistantContextChangedException> { records.last().verify(data) }
            assertNull(AssistantRetrievalPlan.create("请保存这个链接，同时比较日记和文章", turn))
            assertNull(AssistantRetrievalPlan.create("你好，今天写了日记，读了文章", turn))
        }
    }

    @Test fun mobileComparisonScopesSourcesRewritesAndReadsOriginalEvidence() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db).also { it.insert("openai", "https://example.test/v1", "configured-secret", "model", 1) }
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
            val memory = AssistantMemoryService(driver)
            val tasks = AsyncTaskRepository(db)
            val store = AssistantStore(driver)
            val chat = PersistentAssistantConversation(driver, actions, memory) {}
            chat.setCloudConsent(true)
            store.exec("""INSERT INTO article(id,title,ai_content,original_markdown_content,created_at,updated_at) VALUES
                (1,'青岚项目的回款','没有数字的摘要','合同原文约定金额为53万元。',1749988800000,1)""")
            store.exec("""INSERT INTO diary(id,content,created_at,updated_at) VALUES
                (2,'青岚项目预计月底回款35万元。',1749988800000,1),
                (3,'青岚项目的回款是去年90万元。',1718452800000,1),
                (4,'青岚项目的回款是受限71万元。',1749988800000,1)""")
            AssistantPrivacyRepository(driver).exclude("diary", "4")
            val sent = mutableListOf<String>()
            HttpClient(MockEngine { request ->
                sent += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                respond("""{"choices":[{"message":{"content":"资料：article/1 合同53万元，diary/2 预计35万元。推断：两者口径可能不同。"}}]}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }).use { client ->
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory, RemoteMcpClient(client))
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(
                    AssistantTurnTaskHandler(AssistantTurnRepository(driver), tasks, runtime))))
                val turn = chat.send("review", "1", "请比较2025年文章和日记里关于青岚项目的回款的记录，区分资料与推测。")
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
                val body = sent.single()
                assertTrue(body.contains("article/1") && body.contains("53万元"))
                assertTrue(body.contains("diary/2") && body.contains("35万元"))
                assertFalse(body.contains("90万元") || body.contains("71万元"))
                val answer = chat.messages("review").first().last()
                assertEquals(listOf("article/1", "diary/2"), answer.references.map { it.source + "/" + it.id })
                assertTrue(answer.content.contains("推断"))
                val empty = chat.send("absent", "1", "比较2025年文章和日记里关于极地火山的记录")
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(empty.taskId))
                assertTrue(chat.messages("absent").first().last().content.contains("没有找到"))
                assertEquals(1, sent.size)
                val smallTalk = chat.send("chat", "1", "你好")
                runner.run(smallTalk.taskId)
                assertEquals(2, sent.size)
                assertFalse(sent.last().contains("53万元"))
            }
        }
    }

    @Test fun searchSnippetIsNotReplayedAfterRevocation() = runBlocking { checkSnippetPrivacy("search_records") }
    @Test fun querySnippetIsNotReplayedAfterCheckpointResume() = runBlocking { checkSnippetPrivacy("query_data", resume = true) }
    @Test fun unidentifiedQueryResultsCannotBeReplayed() = runBlocking { checkSnippetPrivacy("query_data", omitId = true) }

    private suspend fun checkSnippetPrivacy(tool: String, resume: Boolean = false, omitId: Boolean = false) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val turns = AssistantTurnRepository(driver)
            val configs = AIConfigRepository(db).also { it.insert("openai", "https://example.test/v1", "configured-secret", "model", 1) }
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
            val memory = AssistantMemoryService(driver)
            val chat = PersistentAssistantConversation(driver, actions, memory) {}
            chat.setCloudConsent(true)
            val article = ArticleRepository(db).insert(url = "https://example.org/lab", title = "实验记录",
                aiContent = "实验代号是苍蓝7319", status = "completed")
            val sent = mutableListOf<String>()
            val args = when {
                tool == "search_records" -> """{"query":"实验代号","sources":["article"]}"""
                omitId -> """{"source":"article","fields":["content"]}"""
                else -> """{"source":"article","fields":["id","content"]}"""
            }
            HttpClient(MockEngine { request ->
                sent += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                if (resume && sent.size == 2) return@MockEngine respond("temporary", HttpStatusCode.ServiceUnavailable)
                val message = if (sent.size == 1) buildJsonObject {
                    put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "probe"); put("type", "function")
                        put("function", buildJsonObject { put("name", tool); put("arguments", args) })
                    }) })
                } else buildJsonObject { put("content", "实验代号是苍蓝7319") }
                respond(buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject { put("message", message) }) }) }.toString(),
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }).use { client ->
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory, RemoteMcpClient(client))
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(AssistantTurnTaskHandler(turns, tasks, runtime))))
                val first = chat.send("privacy", "1", "查询实验代号")
                if (resume) {
                    assertEquals(AsyncTaskRunOutcome.RetryScheduled, runner.run(first.taskId))
                    AssistantStore(driver).exec("UPDATE async_task SET run_after_ms=NULL WHERE id=?", first.taskId)
                }
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(first.taskId))
                assertEquals(if (resume) 3 else 2, sent.size)
                assertTrue(sent.last().contains("苍蓝7319"))
                val reply = chat.messages("privacy").first().last()
                assertTrue(reply.references.isEmpty())
                val privacy = AssistantPrivacyRepository(driver)
                assertTrue(recentTurnReferences(AssistantStore(driver), privacy, "privacy", first.id + 10).isEmpty())
                val data = com.dailysatori.service.assistant.data.AssistantDataGateway(driver)
                assertEquals(JsonPrimitive(!omitId), data.read("chat", reply.id.toString())["ok"])
                if (!omitId) privacy.exclude("article", article.toString())
                assertEquals(JsonPrimitive(false), data.read("chat", reply.id.toString())["ok"])
                assertTrue(data.search("苍蓝7319", listOf("chat"))["rows"]!!.jsonArray.isEmpty())
                val follow = chat.send("privacy", "2", "请继续")
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(follow.taskId))
                assertFalse(sent.last().contains("苍蓝7319"), "上轮检索内容在权限变化或无法核验时不得重放")
            }
        }
    }

    @Test fun ordinalFollowupReadsOnlySelectedOriginalAndDoesNotCiteSearchNoise() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val memory = AssistantMemoryService(driver)
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
            val chat = PersistentAssistantConversation(driver, actions, memory) {}
            chat.setCloudConsent(true)
            val articles = ArticleRepository(db)
            val target = articles.insert(url = "https://example.org/a", title = "投资策略", aiContent = "只有概要", status = "completed")
            val other = articles.insert(url = "https://example.org/b", title = "投资策略", aiContent = "另一条候选", status = "completed")
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent("背景资料。".repeat(1500) + "最大回撤为17%。", 1, target)
            chat.send("same", "1", "帮我找一下《投资策略》")
            val turn = chat.send("same", "2", "第二篇的最大回撤是多少？")
            assertNull(turn.responseMessageId)
            val configs = AIConfigRepository(db)
            var requests = 0
            val sent = mutableListOf<String>()
            HttpClient(MockEngine { request ->
                sent += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                val response = if (requests++ == 0) buildJsonObject {
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("id", "search"); put("type", "function")
                            put("function", buildJsonObject {
                                put("name", "search_records")
                                put("arguments", """{"query":"投资策略","sources":["article"]}""")
                            })
                        })
                    })
                } else buildJsonObject { put("content", "最大回撤为17%（article/$target）") }
                respond(buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject { put("message", response) }) }) }.toString(),
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }).use { client ->
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory, RemoteMcpClient(client))
                val handler = AssistantTurnTaskHandler(AssistantTurnRepository(driver), tasks, runtime)
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
                assertEquals(AsyncTaskRunOutcome.Failed, runner.run(turn.taskId))
                assertEquals("assistant_configuration_failed", tasks.getById(turn.taskId)!!.last_error_code)
                configs.insert("openai", "https://example.test/v1", "configured-secret", "model", 1)
                chat.retry(turn.id)
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
                assertTrue(sent.first().contains("17%"))
                assertTrue(sent.first().contains("article/$target"))
                assertFalse(sent.first().contains("article/$other"))
                assertFalse(sent.first().contains("请选择要打开"))
                assertEquals(listOf(target.toString()), chat.messages("same").first().last().references.map { it.id })
                val compare = chat.send("same", "3", "比较第二篇和第一篇的区别")
                assertNull(compare.responseMessageId)
                val lookup = AssistantLocalLookup(driver, AssistantPrivacyRepository(driver), true)
                assertEquals(listOf(target, other), lookup.modelTargets(compare, "比较第二篇和第一篇的区别").map { it.id })
            }
        }
    }

    @Test fun sessionsObserveGeneratedSqlDelightInsertNotificationsWithoutManualBroadcast() = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val memory = AssistantMemoryService(driver)
            val actions = AssistantActionService(driver,RepositoryAssistantBusiness(driver) { _, _ -> })
            val conversation = PersistentAssistantConversation(driver,actions,memory) {}
            conversation.setCloudConsent(true)
            val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
            val received = async {
                conversation.sessions().onEach { ready.complete(Unit) }.first { "new-session" in it }
            }
            ready.await()
            conversation.send("new-session","client","原文落库立即刷新会话")
            assertEquals(listOf("new-session"),kotlinx.coroutines.withTimeout(5000) { received.await() })
        }
    }
    @Test fun explicitContextDoesNotAlterOriginalAndInvalidatesOnSourceDeletionOrExclusion() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            driver.execute(null, "INSERT INTO diary(id,content,created_at,updated_at) VALUES(7,'旧日记依据',1,1)", 0)
            val memory = AssistantMemoryService(driver)
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
            val conversation = PersistentAssistantConversation(driver, actions, memory) {}
            val context = com.dailysatori.service.diary.DiaryThoughtChatContext("参考旧日记，不代表当前指令",
                listOf(com.dailysatori.service.mcp.McpSearchResult(7, "diary", "来源", "旧日记依据", null)))
            val turn = conversation.sendWithContext("s", "context-client", "我的真实问题", context, false)
            assertEquals("我的真实问题", ChatConversationRepository(db).getById(turn.id)?.content)
            assertTrue(AssistantInputContext(driver).prompt(turn.id).contains("参考旧日记"))
            driver.execute(null, "UPDATE diary SET content='已修改来源' WHERE id=7", 0)
            assertEquals("", AssistantInputContext(driver).prompt(turn.id))
            val next = conversation.sendWithContext("s", "next", "另一个问题", context, false)
            AssistantPrivacyRepository(driver).exclude("diary", "7")
            assertEquals("", AssistantInputContext(driver).prompt(next.id))
        }
    }

    @Test fun originalSurvivesDeniedConsentAndAcceptingThenRetryingUsesSameTurn() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val tasks = AsyncTaskRepository(db)
            val memory = AssistantMemoryService(driver)
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
            val scheduled = mutableListOf<Long>()
            val conversation = PersistentAssistantConversation(driver, actions, memory, scheduled::add)
            val turn = conversation.send("s", "client", "离线原文")
            assertEquals("离线原文", ChatConversationRepository(db).getById(turn.id)?.content)
            assertEquals("cloud_consent_required", tasks.getById(turn.taskId)?.last_error_code)
            assertTrue(turn.requiresResume)
            assertFalse(scheduled.contains(turn.taskId))
            assertEquals(turn.id, conversation.send("s", "client", "离线原文").id)
            conversation.setCloudConsent(true)
            conversation.retry(turn.id)
            assertEquals("retrying", tasks.getById(turn.taskId)?.status)
            assertEquals(turn.taskId, scheduled.last())
            assertFalse(AssistantTurnRepository(driver).get(turn.id)!!.requiresResume)
        }
    }

    @Test fun actualKoogRunsFrozenBusinessPlanMemoryAndReadToolsThenReplaysCompletedReply() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val configs = AIConfigRepository(db)
            configs.insert("openai", "https://example.test/v1", "configured-secret", "model", 1)
            val input = "保存 https://example.com/read 。明天下午提醒我读书。我喜欢徒步。"
            val tasks = AsyncTaskRepository(db)
            val turns = AssistantTurnRepository(driver)
            val memory = AssistantMemoryService(driver)
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
            val conversation = PersistentAssistantConversation(driver, actions, memory) { }
            conversation.setCloudConsent(true)
            val turn = conversation.send("s", "client", input)
            var requests = 0
            HttpClient(MockEngine { request ->
                val body = Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject
                assertFalse(body.toString().contains("configured-secret"))
                if (requests == 0) assertFalse(body.toString().contains("https://example.com/read"))
                val message = if (requests++ == 0) buildJsonObject {
                    put("tool_calls", buildJsonArray {
                        fun call(id: String, name: String, args: JsonObject) = add(buildJsonObject {
                            put("id", id); put("type", "function"); put("function", buildJsonObject { put("name", name); put("arguments", args.toString()) })
                        })
                        call("plan", "submit_actions", buildJsonObject { put("plan", Json.encodeToString(listOf(
                            AssistantActionRequest("article", "保存 [input_link_0]", urlRef = "input_link_0"),
                            AssistantActionRequest("reminder", "明天下午提醒我读书", content = "读书", startDate = "2026-10-25", time = "15:00"),
                        ))) })
                        call("memory", "remember_fact", buildJsonObject { put("kind", "preference"); put("content", "用户喜欢徒步"); put("quote", "我喜欢徒步") })
                        call("read", "read_record", buildJsonObject { put("source", "chat"); put("id", turn.id.toString()) })
                    })
                } else buildJsonObject { put("content", "链接已接收处理中；提醒已保存；已记住徒步偏好。") }
                respond(buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject { put("message", message) }) }) }.toString(),
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }).use { client ->
                val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory, RemoteMcpClient(client))
                val handler = AssistantTurnTaskHandler(turns, tasks, runtime)
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(handler)))
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
                assertEquals(2, actions.list(turn.id).size)
                assertEquals(1, memory.list().count { it.active })
                val messages = conversation.messages("s").first()
                assertEquals(2, messages.size)
                assertTrue(messages.last().references.any { it.source == "chat" && it.id == turn.id.toString() })
                conversation.retry(turn.id)
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
                assertEquals(2, requests)
                assertEquals(1, db.dailySatoriQueries.selectAllReminders().executeAsList().size)
                assertEquals(1, ArticleRepository(db).getAllSync().size)
                conversation.deleteSession("s")
                assertTrue(ChatConversationRepository(db).getBySession("s").isEmpty())
                assertEquals(1, db.dailySatoriQueries.selectAllReminders().executeAsList().size)
                assertTrue(memory.list().none { it.active })
            }
        }
    }
}
