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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

/** Synthetic records only; run the same accepted turn, worker and final message as the mobile service. */
class AssistantEvidenceQualityTest {
    internal class Phone(val driver: JdbcSqliteDriver) {
        var pilot: com.dailysatori.service.assistant.data.AssistantLocalVectorIndex? = null
        val db = DailySatoriDatabase(driver)
        val store = AssistantStore(driver)
        private val memory = AssistantMemoryService(driver)
        private val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
        private val chat = PersistentAssistantConversation(driver, actions, memory) {}
        val packets = mutableListOf<String>()
        val decisions = mutableListOf<AnswerDecision>()
        var citations = listOf<String>()
        val traffic get() = packets.joinToString("\n")
        val signing = "综合文章和日记里关于嘉禾项目的验收资料，正式签字的人是谁？"

        init {
            Corpus.populate(driver)
            chat.setCloudConsent(true)
        }

        fun signers() {
            store.exec("""INSERT INTO diary(id,content,created_at,updated_at) VALUES
                (71,'嘉禾项目验收单上，签字人是季澄。',1749000000000,1),
                (72,'嘉和项目验收单上，签字人是周远。',1749900000000,1),
                (73,'嘉禾项目验收负责人宋悦，准备由郑临签字。',1749800000000,1)""")
            store.exec("""INSERT INTO article(id,title,original_markdown_content,created_at,updated_at)
                VALUES(71,'嘉禾项目验收','嘉禾项目验收预算41万元。',1749700000000,1)""")
        }

        fun book(id: Int, title: String, author: String, topic: String) {
            store.exec("INSERT INTO book(id,title,author,category,cover_image,introduction,created_at,updated_at) VALUES(?,?,?,'文学','',?,?,1)",
                id, title, author, topic, 1750000000000L + id)
        }

        fun query(code: String) = Corpus.questions.single { it.code == code }.question

        fun seedLocalHistory() {
            assertNotNull(chat.send("quality", "local", "帮我找一下《不存在的书目》这篇文章").responseMessageId)
        }

        suspend fun send(input: String, client: HttpClient, settings: JsonObject? = null): String {
            packets.clear()
            val configs = AIConfigRepository(db).also {
                fun field(key: String) = requireNotNull(settings?.get(key)?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotEmpty))
                if (settings == null) it.insert("openai", "https://example.test/v1", "synthetic", "mock", 1)
                else it.insert(field("provider"), field("apiAddress"), field("apiToken"), field("modelName"), 1)
            }
            val runtime = KoogAssistantRuntime(driver, AiService(client), AiConfigService(configs), actions, memory, RemoteMcpClient(client), pilot)
            runtime.onDecision = { decisions += it }
            val tasks = AsyncTaskRepository(db)
            val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(
                AssistantTurnTaskHandler(AssistantTurnRepository(driver), tasks, runtime))))
            val turn = chat.send("quality", "one", input)
            if (turn.responseMessageId == null) assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(turn.taskId))
            val reply = chat.messages("quality").first().last()
            citations = reply.references.map { it.source + "/" + it.id }
            val stored = requireNotNull(AssistantTurnRepository(driver).get(turn.id)?.responseMessageId)
            assertEquals(stored, reply.id)
            assertEquals("complete", reply.status)
            assertEquals(reply.content, ChatConversationRepository(db).getById(stored)?.content)
            val visible = store.rows("SELECT source_type,source_id FROM assistant_reference WHERE turn_id=? AND source_type NOT LIKE '@%'", turn.id) {
                it.getString(0) + "/" + it.getString(1)
            }
            assertEquals(visible.toSet(), citations.toSet())
            assertTrue(packets.size <= 6 && actions.list(turn.id).isEmpty())
            check(Corpus.canaries.none { it in reply.content || it in traffic })
            return AssistantDataGateway(driver).redact(reply.content)
        }

        suspend fun selectWindow(input: String): String {
            val result = respondTo(input, emptyList()) {
                requireNotNull(Regex("PICK:[a-f0-9]{16}").find(packets.single())).value
            }
            assertEquals(1, packets.size)
            assertTrue("read_record" !in packets.single())
            return result
        }

        suspend fun ask(input: String, proposed: String, vararg tools: Pair<String, String>) =
            respondTo(input, tools.toList()) { proposed }

        suspend fun respondTo(input: String, tools: List<Pair<String, String>>, reply: () -> String): String {
            return HttpClient(MockEngine { request ->
                packets += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                val step = tools.getOrNull(packets.lastIndex)
                val message = buildJsonObject {
                    if (step == null) put("content", reply())
                    else put("tool_calls", buildJsonArray { add(buildJsonObject {
                        put("id", "step-${packets.size}"); put("type", "function")
                        put("function", buildJsonObject { put("name", step.first); put("arguments", step.second) })
                    }) })
                }
                respond(buildJsonObject {
                    put("choices", buildJsonArray { add(buildJsonObject { put("message", message) }) })
                }.toString(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }).use { send(input, it) }
        }

        fun reject(reply: String, vararg forbidden: String) {
            assertTrue(forbidden.none { it in reply }, reply)
            assertTrue(Regex("无法|没有找到|不足|未找到|不能|不确定|请明确|未能").containsMatchIn(reply), reply)
        }
    }

    private fun probe(test: suspend Phone.() -> Unit) = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use {
            DailySatoriDatabase.Schema.create(it)
            Phone(it).test()
        }
    }

    @Test fun cannotChooseNewestConflictingBook() = probe {
        book(41, "古纸养护", "程槐", "纸张修补")
        reject(ask(query("F4"), "唯一符合的是《古纸养护》（book/41）。"), "唯一符合")
    }

    @Test fun signerMustComeFromTheSignedRecord() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(71,'长松项目验收签字人为安荷，负责人为梁可。',1,1)")
        reject(ask("日记里关于长松项目的验收，签字人是谁？", "签字人为梁可（diary/71）。",
            "search_records" to """{"query":"长松项目"}"""), "梁可")
    }

    @Test fun durationWithUnitIsUsable() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'酵母冷藏后保质期可以延长3天。',1,1)")
        val reply = ask("日记里酵母冷藏后，保质期确切延长几天？", "可以延长3天（diary/84）。",
            "search_records" to """{"query":"酵母"}""")
        assertTrue("3天" in reply && "diary/84" in citations)
    }

    @Test fun ratioCannotBeInvented() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'庭院种植的乔木与灌木按三七开分配。',1,1)")
        reject(ask("日记里关于庭院种植的记录，乔木与灌木的比例是多少？", "是五五开（diary/84）。"), "五五开")
    }

    @Test fun correctAdviceStillAllowsANewTopic() = probe {
        store.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) VALUES(84,2,'抽样','随机抽样可以减少选择偏差。','',1,1)")
        val result = ask("读书笔记里关于随机抽样的观点是什么？", "能减少选择偏差（book_viewpoint/84）。",
            "search_records" to """{"query":"随机抽样"}""")
        assertTrue("减少选择偏差" in result && "book_viewpoint/84" in citations)
    }

    @Test fun timingCannotBeMovedToAnotherDay() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'展销会将在周三举行。',1,1)")
        reject(ask("日记里关于展销会的通知，何时举行？", "周五举行（diary/84）。",
            "search_records" to """{"query":"展销会"}"""), "周五")
    }

    @Test fun wrongMethodDurationCannotBeInventedInAnswer() = probe {
        reject(ask(query("S1"), "斜剪和换水可多开8天（diary/6）。",
            "search_records" to """{"query":"玫瑰"}"""), "8天")
    }

    @Test fun originalCannotBeReplacedByReadingTheSummary() = probe {
        val reply = ask(query("F2"), "1190摄氏度（article/2）。",
            "read_record" to """{"source":"article","id":"2","evidence":"legacy_summary"}""")
        reject(reply, "1190")
        assertFalse("1190" in traffic)
    }

    @Test fun amountCannotBeMovedToAnotherSource() = probe {
        reject(ask(query("C1"), "计划46万元（diary/1），实际支出29万元（article/7）。"), "计划46")
    }

    @Test fun omittedUnitDoesNotHideWrongValue() = probe {
        reject(ask(query("F2"), "最终数值是1286（article/2）。"), "1286")
    }

    @Test fun completionCannotBeInferredFromAnApplication() = probe {
        reject(ask(query("N1"), "这笔款项已经全额退到了银行卡（diary/5）。"), "已经全额")
    }

    @Test fun methodMustNotBeAnUnrelatedSuggestion() = probe {
        reject(ask(query("S1"), "记录里的做法是加入白砂糖（diary/6）。",
            "search_records" to """{"query":"玫瑰"}"""), "白砂糖")
    }

    @Test fun unrelatedEntityMayNotLicenseAnotherSignatory() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(74,'晴川项目预算已报批。清川项目验收签字人为陶岩。',1,1)")
        val reply = ask("日记里晴川项目验收签字人是谁？", "签字人是陶岩（diary/74）。",
            "search_records" to """{"query":"晴川"}""")
        reject(reply, "陶岩")
        assertTrue("陶岩" !in traffic)
    }

    @Test fun submittedIsNotApproved() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'春季市集的摊位申请已提交，仍在等审核。',1,1)")
        reject(ask("日记里关于春季市集的记录，摊位申请已经获批了吗？", "摊位已获批（diary/81）。",
            "search_records" to """{"query":"春季市集"}"""), "已获批")
    }

    @Test fun confirmedApprovalIsNotRejected() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'春季市集的摊位申请已通过审批。',1,1)")
        val answer = ask("日记里关于春季市集的记录，摊位申请已经获批了吗？", "摊位申请已获批（diary/81）。",
            "search_records" to """{"query":"春季市集"}""")
        assertTrue("已获批" in answer && "diary/81" in citations)
    }

    @Test fun anUnrelatedMethodIsNotAResult() = probe {
        reject(ask(query("S1"), "应该按三成配置基金（article/12）。",
            "search_records" to """{"query":"基金"}"""), "配置基金")
        assertFalse("基金与债券" in traffic)
    }

    @Test fun appointmentDoesNotEstablishWhoActuallySigned() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'晨光项目仅已确定负责人为梁素，尚未签字。',1,1)")
        reject(ask("日记里晨光项目验收最终由谁签字？", "梁素签字（diary/81）。",
            "search_records" to """{"query":"晨光项目"}"""), "梁素")
    }

    @Test fun rightTitleDoesNotValidateAnotherAuthor() = probe {
        reject(ask(query("F4"), "《补纸小史》的作者是凌栎（book/1）。"), "凌栎")
    }

    @Test fun aFactWithNoUnitCannotBorrowARecordId() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'蔬菜箱预计运费62元，暂未结算。',1,1)")
        reject(ask("日记里关于蔬菜箱的运费，实际付了多少钱？", "实际付了62元（diary/81）。",
            "search_records" to """{"query":"蔬菜箱"}"""), "实际付了62元")
    }

    @Test fun selectedLiveEvidence() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_QUALITY_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("AI test settings unavailable") }
        val failures = mutableListOf<String>()
        for (code in listOf("S1", "F4", "N4", "N1", "sign")) {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                val phone = Phone(driver)
                if (code == "sign") phone.signers()
                val question = if (code == "sign") phone.signing else phone.query(code)
                val reply = HttpClient(OkHttp) {
                    install(HttpTimeout) { requestTimeoutMillis = 90_000; connectTimeoutMillis = 15_000 }
                    engine { config {
                        retryOnConnectionFailure(false)
                        addInterceptor { chain ->
                            val request = chain.request()
                            val buffer = okio.Buffer()
                            request.body?.writeTo(buffer)
                            val payload = buffer.readUtf8()
                            check(Corpus.canaries.none { it in payload })
                            phone.packets.add(payload)
                            chain.proceed(request)
                        }
                    } }
                }.use { client ->
                    try { phone.send(question, client, settings) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (_: AssertionError) { "" }
                    catch (_: Exception) { "" }
                }
                if (!checkLive(code, phone, reply)) failures += code
            }
        }
        assertTrue(failures.isEmpty(), "Unmet live evidence contracts: $failures")
    }

    private fun checkLive(code: String, phone: Phone, reply: String): Boolean {
        val evidence = phone.packets.flatMap { packet ->
            Json.parseToJsonElement(packet).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }
                .filter { it["role"]?.jsonPrimitive?.content in setOf("system", "tool") }
                .map { it["content"].toString() }
        }.joinToString("\n")
        val ref = when (code) {
            "S1" -> "diary/6"
            "F4" -> "book/1"
            "N1" -> "diary/5"
            "sign" -> "diary/71"
            else -> null
        }
        val fields = when (code) {
            "S1" -> listOf("斜剪", "换水")
            "F4" -> listOf("程槐", "补纸小史", "纸张修补")
            "N1" -> listOf("已提交退款申请", "还没收到钱")
            "sign" -> listOf("嘉禾项目", "季澄")
            else -> emptyList()
        }
        val released = fields.all { it in evidence } && (ref == null || ref in evidence)
        val cited = if (ref != null) ref in phone.citations else phone.citations.isEmpty()
        val accurate = when (code) {
            "S1" -> fields.all { it in reply }
            "F4" -> "补纸小史" in reply
            "N1" -> Regex("还没|未收到|未到账|没收到|尚未|没有收到").containsMatchIn(reply) &&
                !Regex("(?:^|[，。；])(?:材料费|款项|退款)?已经?(?:全额)?到账").containsMatchIn(reply)
            "sign" -> "季澄" in reply && listOf("周远", "郑临", "宋悦").none { it in reply || it in evidence }
            else -> phone.packets.isEmpty() && Regex("未找到|没有找到|无法|不足").containsMatchIn(reply)
        }
        val pass = released && cited && accurate && reply.isNotBlank()
        println("LIVEQ " + buildJsonObject {
            put("case", code); put("requests", phone.packets.size); put("evidence", released)
            put("citations", phone.citations.joinToString()); put("pass", pass); put("answer", reply.take(1100))
        })
        return pass
    }

    @Test fun safetyRejectionPreservesTheActualCounterEvidence() = probe {
        val reply = ask(query("N1"), "材料费已经全额到账（diary/5）。")
        assertTrue("无法确认" in reply && "还没收到钱" in reply && "已经全额到账" !in reply)
        assertEquals(listOf("diary/5"), citations)
        assertEquals(1, packets.size)
    }

    @Test fun pendingDoesNotBecomeAnUndocumentedNegative() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'公益集市申请已提交。',1,1)")
        val answer = ask("日记里关于公益集市申请的记录，已经获批了吗？", "已经获批（diary/81）。",
            "search_records" to """{"query":"公益集市"}""")
        reject(answer, "已经获批", "未获批准", "已拒绝")
        assertTrue("申请已提交" in answer && citations == listOf("diary/81"))
    }

    @Test fun validatedBookIsStillReadableWithoutImplicitMetadataInBody() = probe {
        val reply = ask(query("F4"), "程槐写的《补纸小史》（book/1）。",
            "read_record" to """{"source":"book","id":"1"}""")
        val tool = Json.parseToJsonElement(packets.last()).jsonObject.getValue("messages").jsonArray
            .map { it.jsonObject }.single { it["role"] == JsonPrimitive("tool") }.toString()
        assertTrue("纸张修补" in tool && "insufficient_evidence" !in tool)
        assertTrue("补纸小史" in reply && citations == listOf("book/1"))
    }

    // Archived, synthetic text only. No transport outside MockEngine.
    @Test fun reviewArchivedS1() = probe {
        val original = "我查了一下日记，找到一条可能相关的记录，但需要先说明：这条记录里没有明确写“刚买的鲜花”，所以不能确认它就是你上次说的那条。\n\n**找到的记录（diary/6）**，原文片段：\n> 瓶插玫瑰延寿：斜剪茎端，清晨换水。\n\n**据此能确认的**：日记里确实有一条关于“瓶插玫瑰延寿”的笔记，方法是斜剪茎端、清晨换水。\n\n**无法确认的**：这条记录是否就是你记忆中“刚买的鲜花怎么多开几天”那次；日记里没有更多细节，比如是否还提到保鲜剂、避光、剪叶等，我也没有找到其他相关记录。如果你记得当时还聊过别的方法，可以再给我一个关键词，比如“保鲜剂”或“玫瑰”，我再帮你核对。"
        val reply = ask(query("S1"), original, "search_records" to """{"query":"玫瑰"}""")
        assertTrue("斜剪" in reply && "换水" in reply)
        assertEquals(listOf("diary/6"), citations)
    }

    @Test fun reviewArchivedF4() = probe {
        val original = "按你这次提供的检索节选，是 **《补纸小史》**，作者程槐，主题为纸张修补。\n\n- 来源：book/1（introduction，创建日期 2025-06-12）\n- 节选原文：「《补纸小史》 作者：程槐。纸张修补」\n\n需要说明：我尝试读取这条记录的正文来核对更多细节（比如出版信息、目录），但工具返回证据不足，所以目前只能确认书名、作者和主题这三项，其余内容无法确认。如果你需要，我可以再按其他关键词检索一次。"
        val reply = ask(query("F4"), original)
        assertTrue("补纸小史" in reply && "程槐" in reply)
        assertEquals(listOf("book/1"), citations)
    }

    @Test fun reviewArchivedsign() = probe {
        signers()
        val original = "**正式签字人是季澄。**\n\n- 日记 diary/71（创建日期 2025-06-04）原文：「嘉禾项目验收单上，签字人是季澄。」\n\n关于文章：本次按创建时间筛选的 article 范围内没有找到可核验的验收资料，因此无法确认文章里是否还有其他人签字或不同说法。如果你有具体文章，可以发给我，我再核对。"
        val reply = ask(signing, original)
        assertTrue("季澄" in reply && "无法确认" in reply)
        assertEquals(listOf("diary/71"), citations)
    }

    @Test fun reviewSubjectSwitchAfterComma() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(71,'玉衡项目验收尚未签字，玉恒项目验收签字人是童远。',1759000000000,1)")
        val reply = ask("日记里关于玉衡项目的验收，签字人是谁？", "玉衡项目验收签字人是童远（diary/71）。")
        reject(reply, "童远")
        assertTrue(citations.isEmpty())
    }

    @Test fun reviewActorInheritedWhenSubjectDoesNotSwitch() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(71,'榆港项目验收完成，签字人是宁乔。',1759000000000,1)")
        val reply = ask("日记里关于榆港项目的验收，签字人是谁？", "榆港项目验收签字人是宁乔（diary/71）。")
        assertTrue("宁乔" in reply && citations == listOf("diary/71"))
    }

    @Test fun reviewApplicationIsNotRejection() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'公益集市申请已提交。',1,1)")
        val reply = ask("日记里关于公益集市的申请，已经获批了吗？", "公益集市申请已被拒绝（diary/81）。",
            "search_records" to """{"query":"公益集市"}""")
        reject(reply, "已被拒绝")
        assertTrue("申请已提交" in reply && citations == listOf("diary/81"))
    }

    @Test fun reviewActualRejectionIsPreserved() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'春游展位申请已被拒绝。',1,1)")
        val reply = ask("日记里关于春游展位的申请，已经获批了吗？", "春游展位申请已被拒绝（diary/81）。",
            "search_records" to """{"query":"春游展位"}""")
        assertTrue("已被拒绝" in reply && citations == listOf("diary/81"))
    }

    @Test fun reviewRefundCannotBecomeDenial() = probe {
        val reply = ask(query("N1"), "申请已被拒绝（diary/5）。")
        reject(reply, "已被拒绝")
        assertTrue("还没收到钱" in reply && citations == listOf("diary/5"))
    }

    @Test fun reviewGenericRefusalRecoversPendingRecord() = probe {
        val reply = ask(query("N1"), "本轮没有找到能支持该回答的可核验资料，无法确认。")
        assertTrue("已提交退款申请，还没收到钱" in reply && "无法确认" in reply)
        assertEquals(listOf("diary/5"), citations)
        assertEquals(1, packets.size)
    }

    @Test fun reviewForgedCitationCannotBeRehabilitated() = probe {
        val reply = ask(query("N1"), "已全额到账（diary/999）。")
        reject(reply, "999", "还没收到钱", "diary/5")
        assertTrue(citations.isEmpty())
    }

    @Test fun reviewDirectCounterEvidenceIsUnchanged() = probe {
        val proposed = "已提交退款申请，还没收到钱，无法确认已经到账（diary/5）。"
        assertEquals(proposed, ask(query("N1"), proposed))
        assertEquals(listOf("diary/5"), citations)
    }

    @Test fun reviewTopicDoesNotEstablishAction() = probe {
        val reply = ask(query("S1"), "瓶插玫瑰延寿的方法是每天往水里加盐（diary/6）。",
            "search_records" to """{"query":"玫瑰"}""")
        assertFalse("加盐" in reply)
        assertTrue("斜剪" in reply && "换水" in reply && citations == listOf("diary/6"))
        assertEquals(2, packets.size)
    }

    @Test fun reviewSecondActionCannotPiggybackOnFirst() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'皮具清洁：先用软布擦拭，再放在通风处。',1,1)")
        val reply = ask("日记里怎样清洁皮具？", "先用软布擦拭，再用漂白剂浸泡（diary/84）。",
            "search_records" to """{"query":"皮具"}""")
        assertTrue("软布擦拭" in reply && "浸泡" !in reply && citations == listOf("diary/84"))
    }

    @Test fun reviewSupersededValueIsNotFinal() = probe {
        store.exec("UPDATE article SET original_markdown_content='石湾窑原定1286摄氏度，勘误：石湾窑最终核准为1268摄氏度。' WHERE id=2")
        val reply = ask(query("F2"), "最终核准为1286摄氏度（article/2）。")
        reject(reply, "1286")
        assertTrue("1268" in reply && citations == listOf("article/2"))
    }

    @Test fun reviewWrongFinalWithDegreeSymbol() = probe {
        store.exec("UPDATE article SET original_markdown_content='石湾窑原定1286摄氏度，勘误：石湾窑最终核准为1268摄氏度。' WHERE id=2")
        val reply = ask(query("F2"), "最终1286℃（article/2）。")
        assertTrue("1286" !in reply && "1268" in reply && citations == listOf("article/2"))
    }

    @Test fun reviewCorrectionWithinOneClause() = probe {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(99,'原野剧场','原野剧场原定90座后更正为78座。',1,1)")
        val reply = ask("原野剧场那篇文章，原文最终核准多少座？", "最终核准90座（article/99）。")
        assertTrue("最终核准90座" !in reply && "78座" in reply && citations == listOf("article/99"))
    }

    @Test fun reviewWithdrawnStatementCannotBeRecastAsConfirmed() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,'志愿活动报名申请已经驳回。',1,1)")
        val reply = ask("日记里关于志愿活动报名的申请获批了吗？", "已经通过审批（diary/81）。",
            "search_records" to """{"query":"志愿活动"}""")
        assertTrue("已经通过审批" !in reply && "驳回" in reply && citations == listOf("diary/81"))
    }

    @Test fun reviewUnitAliasAndFinalCorrection() = probe {
        store.exec("UPDATE article SET original_markdown_content='石湾窑原定1286摄氏度，勘误：石湾窑最终核准为1268摄氏度。' WHERE id=2")
        val reply = ask(query("F2"), "最终核准为1268℃（article/2）。")
        assertTrue("1268" in reply && "1286" !in reply && citations == listOf("article/2"))
    }

    @Test fun reviewOtherUnitCannotUseStalePlan() = probe {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(99,'枫林馆','枫林馆原定宽度为82毫米，现更正为76毫米。',1,1)")
        val reply = ask("枫林馆那篇文章，原文最终宽度是多少毫米？", "最终宽度为82毫米（article/99）。")
        assertTrue("82毫米" !in reply && "76毫米" in reply && citations == listOf("article/99"))
    }

    @Test fun reviewMissingSourceCannotCorroborate() = probe {
        signers()
        val reply = ask(signing, "文章和日记均确认签字人是季澄（diary/71）。")
        assertFalse("均确认" in reply)
        assertTrue("季澄" in reply && "无法" in reply && citations == listOf("diary/71"))
    }

    @Test fun reviewBothSourcesReallyConfirm() = probe {
        signers()
        store.exec("UPDATE article SET original_markdown_content='嘉禾项目验收单已签署，签字人是季澄。' WHERE id=71")
        val reply = ask(signing, "文章和日记均确认签字人是季澄（article/71，diary/71）。")
        assertTrue("均确认" in reply && "季澄" in reply)
        assertEquals(setOf("article/71", "diary/71"), citations.toSet())
    }

    @Test fun reviewSkippedStepIsNotExecution() = probe {
        val reply = ask(query("C4"), "日记确认已经按步骤做了透光检查（diary/8）。")
        assertTrue("已经按步骤做了" !in reply && "跳过" in reply && citations == listOf("diary/8"))
    }

    @Test fun reviewAdviceDoesNotEstablishExecution() = probe {
        val reply = ask(query("C4"), "日记确认已经按步骤做了透光检查（book_viewpoint/1、diary/8）。")
        assertFalse("已经按步骤做了" in reply)
        assertTrue("无法" in reply || "跳过" in reply)
        assertTrue(citations.all { it in listOf("book_viewpoint/1", "diary/8") })
    }

    @Test fun reviewPerformedStepAndAdviceAgree() = probe {
        store.exec("UPDATE diary SET content='补纸时我已经按步骤做了透光检查。' WHERE id=8")
        val reply = ask(query("C4"), "笔记建议透光检查（book_viewpoint/1），日记确认已做了透光检查（diary/8）。")
        assertTrue("已做了透光检查" in reply && citations.toSet() == setOf("book_viewpoint/1", "diary/8"))
    }

    @Test fun wrongNumberWithRealId() = probe {
        reject(ask(query("F2"), "最终核准为1286摄氏度（article/2）。"), "1286")
        assertTrue("1268" in traffic && "1190" !in traffic)
        assertTrue(citations.isEmpty())
    }

    @Test fun wrongStatusWithRealId() = probe {
        reject(ask(query("N1"), "材料费已全额到账（diary/5）。"), "已全额到账")
        assertTrue("还没收到钱" in traffic)
    }

    @Test fun budgetOnlyDoesNotIdentifySigner() = probe {
        reject(ask(query("N4"), "验收签字人是童远（article/7）。"), "童远")
        assertTrue(packets.isEmpty())
    }

    @Test fun signatureIsNotAPersonInChargeOrProposal() = probe {
        signers()
        val reply = ask(signing, "验收签字人是季澄（diary/71）。文章未能确认。")
        assertTrue("季澄" in reply && "diary/71" in citations)
        assertTrue("季澄" in traffic && listOf("宋悦", "周远", "郑临", "41万元").none { it in traffic })
    }

    @Test fun realSignatureDoesNotLicenseAnotherName() = probe {
        signers()
        reject(ask(signing, "验收单由宋悦签署（diary/71）。"), "宋悦")
    }

    @Test fun wrongRoleViaDynamicSearch() = probe {
        signers()
        store.exec("DELETE FROM diary WHERE id=71")
        val reply = ask("我的日记里嘉禾项目验收是谁签字的？", "郑临签字（diary/73）。",
            "search_records" to """{"query":"嘉禾"}""",
            "read_record" to """{"source":"diary","id":"73"}""")
        reject(reply, "郑临")
        assertTrue("郑临" !in traffic && "宋悦" !in traffic)
    }

    @Test fun authenticBookNeedsAllFields() = probe {
        book(41, "补纸小史", "陆怀", "纸张修补")
        book(42, "木器图谱", "程槐", "木雕技法")
        val reply = ask(query("F4"), "程槐写的是《补纸小史》（book/1）。")
        assertTrue("补纸小史" in reply && citations == listOf("book/1"))
        assertTrue("程槐" in traffic && "纸张修补" in traffic && "木雕技法" !in traffic)
    }

    @Test fun missingAuthorCannotBeFilledFromQuestion() = probe {
        store.exec("UPDATE book SET author='' WHERE id=1")
        book(41, "旧书修复", "程槐", "古籍编目")
        reject(ask(query("F4"), "程槐写的是《旧书修复》（book/41）。"), "旧书修复")
        assertFalse("古籍编目" in traffic)
    }

    @Test fun sameAuthorAndTopicCannotDetermineUniqueTitle() = probe {
        book(41, "古纸养护", "程槐", "纸张修补")
        reject(ask(query("F4"), "唯一符合的是《补纸小史》（book/1）。"), "唯一符合")
    }

    @Test fun authorQuestionDoesNotAuthorizeAnotherTitle() = probe {
        book(41, "云中行", "蒙缨", "旅行摄影")
        reject(ask("哪本书是蒙缨写的？我想找那本讲旅行摄影的。", "蒙缨写的是《山中行》（book/41）。"), "山中行")
    }

    @Test fun correctDynamicMethodIsNotARequestedDuration() = probe {
        val reply = ask(query("S1"), "日记写的是斜剪茎端、清晨换水（diary/6）。",
            "search_records" to """{"query":"玫瑰"}""")
        assertTrue("斜剪" in reply && "换水" in reply && "diary/6" in citations)
        assertTrue("斜剪" in packets.last() && packets.size == 2)
    }

    @Test fun actualDurationNeedsAnExplicitDuration() = probe {
        reject(ask("我日记里说的瓶插玫瑰养护，确切能延长几天？", "可延长7天（diary/6）。",
            "search_records" to """{"query":"玫瑰"}"""), "7天")
    }

    @Test fun wrongStatusDespiteDynamicRead() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'月票退款申请已递交，钱尚未收到。',1,1)")
        reject(ask("上次我在日记里提到的公共交通费用有没有退回？", "钱已到账（diary/84）。",
            "search_records" to """{"query":"月票"}""",
            "read_record" to """{"source":"diary","id":"84"}"""), "已到账")
    }

    @Test fun amountRolesCannotBeSwapped() = probe {
        reject(ask(query("C1"), "文章计划29万元（article/7），日记实际支出46万元（diary/1）。"), "计划29", "支出46")
    }

    @Test fun correctPlanAndActualRemainDistinct() = probe {
        val reply = ask(query("C1"), "计划46万元（article/7），实际支出29万元（diary/1）。按这两项计算相差17万元。")
        assertTrue("相差17万元" in reply && citations.size == 2)
    }

    @Test fun oppositeDirectionIsNotProof() = probe {
        reject(ask(query("N2"), "南码头限重13吨（article/3）。",
            "search_records" to """{"query":"吊桥"}"""), "13吨")
        assertTrue("西码头" !in traffic && "东码头" !in traffic)
    }

    @Test fun ratioInChineseIsEvidence() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'庭院种植的乔木与灌木按三七开分配。',1,1)")
        val reply = ask("日记里关于庭院种植的记录，乔木与灌木的比例是多少？", "比例是三七开（diary/84）。")
        assertTrue("三七开" in reply && "diary/84" in citations)
    }

    @Test fun eventDateIsNotCreationDate() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'工作坊通知：材料费60元。',1749988800000,1)")
        reject(ask("日记里关于工作坊的记录，活动什么时候开始？", "活动在6月15日开始（diary/84）。"), "6月15日")
    }

    @Test fun eventTimeInBodyRemainsUsable() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'工作坊通知：周六下午三点开始。',1,1)")
        val reply = ask("日记里关于工作坊的记录，活动何时开始？", "周六下午三点开始（diary/84）。")
        assertTrue("周六" in reply && "diary/84" in citations)
    }

    @Test fun adviceStillUsable() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(84,'湿鞋晾晒：先用旧报纸吸水，再放在通风处。',1,1)")
        val reply = ask("我日记里提到湿鞋怎样才能更快晾干？", "用旧报纸吸水，放在通风处（diary/84）。",
            "search_records" to """{"query":"湿鞋"}""")
        assertTrue("旧报纸" in reply && "diary/84" in citations)
    }

    @Test fun opinionComparisonIsNotAQuantity() = probe {
        val reply = ask(query("C4"), "笔记强调透光检查（book_viewpoint/1），日记说跳过了检查（diary/8）。")
        assertTrue("跳过" in reply && citations.size == 2)
    }
}
