package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.AssistantEvidenceQualityTest.Phone
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.*

class AssistantEvidenceSufficiencyTest {
    private val effect = "读书笔记里有没有说诱导性提问会让正确率提高多少个百分点？"
    private val measure = "日记里关于晴溪工坊的记录，试制合格率提高了多少个百分点？"
    private val documented = "晴溪工坊：试制合格率提高了6个百分点。"
    private val method = "诱导性提问：去掉带有褒贬的形容词，再对照两组回答。"

    private fun probe(test: suspend Phone.() -> Unit) = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            Phone(driver).test()
        }
    }

    private fun Phone.note(text: String) {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(81,?,1750000000000,1)", text)
    }

    private fun Phone.viewpoint() {
        store.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) VALUES(201,2,'访谈设计',?,'',1750000000000,1)", method)
    }

    private fun Phone.evidence() = packets.flatMap { packet ->
        Json.parseToJsonElement(packet).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }
            .filter { it["role"]?.jsonPrimitive?.content in setOf("system", "tool") }
            .map { it["content"].toString() }
    }.joinToString("\n")

    private fun Phone.absent(answer: String, fragment: String) {
        reject(answer, fragment)
        assertTrue(citations.isEmpty(), citations.toString())
        assertTrue(fragment !in evidence(), "unrelated evidence in system/tool")
    }

    private suspend fun Phone.maintain() {
        val index = AssistantFeatureIndex(driver)
        while (index.processBatch() > 0) Unit
    }

    @Test fun weakConceptCannotOccupyTheArticleSlot() = probe {
        maintain()
        val input = query("S5")
        val plan = requireNotNull(AssistantRetrievalPlan.create(input, AssistantTurn(1,"one","one",1,1750000000000,"UTC",null,false)))
        val topic = plan.javaClass.getDeclaredField("topic").apply { isAccessible = true }.get(plan) as String
        val data = AssistantDataGateway(driver)
        val hits = data.search(topic, listOf("article"), 3)["rows"]
        println("TOPIC $topic rows=$hits first=" + plan.collect(data).map { it.id })
        val reply = ask(input, "基金与债券按四六开配置。（article/12）")
        assertTrue("基金与债券" !in packets.first() && "article/12" !in evidence())
        absent(reply, "基金与债券")
    }

    @Test fun acousticParaphraseMayStillUseTheCorrectToolResult() = probe {
        maintain()
        val reply = ask(query("S5"), "在墙角铺设吸音板可以缩短混响。（article/6）",
            "search_records" to """{"query":"混响"}""",
            "read_record" to """{"source":"article","id":"6","evidence":"original"}""")
        assertTrue("基金与债券" !in traffic && "吸音板" in evidence())
        assertTrue("吸音板" in reply && citations == listOf("article/6"))
        assertEquals(3, packets.size)
    }

    @Test fun rewrittenSearchCannotReintroduceTheWrongArticle() = probe {
        maintain()
        val reply = ask(query("S5"), "基金与债券按四六开配置。（article/12）",
            "search_records" to """{"query":"基金"}""", "read_record" to """{"source":"article","id":"12"}""")
        absent(reply, "基金与债券")
    }

    @Test fun anotherTitleOnlyConceptDoesNotProveTheProcedure() = probe {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(91,'旅行用品','证券仓位可以分批调整。',1,1)")
        maintain()
        val reply = ask("那篇教我怎么在旅途中把湿衣服晾干的文章讲了啥？", "证券仓位可以分批调整。（article/91）")
        absent(reply, "证券仓位")
    }

    @Test fun methodQuoteIsNotAnEffectSize() = probe {
        viewpoint()
        val answer = ask(effect, "$method（book_viewpoint/201）", "search_records" to """{"query":"诱导性提问"}""")
        absent(answer, "去掉带有褒贬")
    }

    @Test fun genuineQuoteCannotSelfCertifyAnUnaskedAttribute() = probe {
        val requirement = AssistantEvidenceRequirement(effect)
        assertNull(requirement.resolve("$method（book_viewpoint/201）",
            mapOf(("book_viewpoint" to "201") to setOf(method)), Regex("""(book_viewpoint)/(\d+)""")))
    }

    private fun noMeasuredGain(text: String, input: String = measure) = probe {
        note(text)
        val answer = ask(input, "$text（diary/81）")
        absent(answer, text)
    }

    @Test fun totalIsNotChange() = noMeasuredGain("晴溪工坊：试制合格率提高到96%。")
    @Test fun percentageIsNotPoints() = noMeasuredGain("晴溪工坊：试制合格率提高了6%。")
    @Test fun wrongMetricIsNotChange() = noMeasuredGain("晴溪工坊：试制合格率没有变化，出勤率提高了6个百分点。")
    @Test fun wrongObjectCannotSupplyTheSameMetric() =
        noMeasuredGain("晴溪工坊：本月试制完成。松溪工坊：试制合格率提高6个百分点。")
    @Test fun anUnmeasuredEffectIsNotAnAmount() = noMeasuredGain("晴溪工坊：试制合格率明显提高。")
    @Test fun methodWordingDoesNotEraseExplicitQuantity() =
        noMeasuredGain("晴溪工坊：先测量再返工。", "日记里关于晴溪工坊的记录，改进做法让试制合格率提高多少个百分点？")
    @Test fun forecastIsNotActualGain() = noMeasuredGain("晴溪工坊：试制合格率预计提高6个百分点。")
    @Test fun percentMustNotBorrowPoints() =
        noMeasuredGain(documented, "日记里关于晴溪工坊的记录，试制合格率提高了百分之几？")
    @Test fun unrelatedAmountCannotAnswerPaidFee() =
        noMeasuredGain("南园排练：买了32张票，场租预算230元，实际车费89元。", "日记里关于南园排练的记录，场租实际付了多少钱？")
    @Test fun relatedCountIsNotPayment() =
        noMeasuredGain("河畔展览：实际买了35张门票。", "日记里关于河畔展览的记录，门票实际付了多少钱？")
    @Test fun instructionsDoNotExplainReason() =
        noMeasuredGain("帆布防潮：先用软刷清理，再放在阴凉处。", "日记里关于帆布防潮的记录，为什么要先用软刷清理？")

    private fun withGain(claim: String) = probe {
        note("晴溪工坊：试制合格率提高6个百分点，出勤率提高9个百分点。")
        val answer = ask(measure, "$claim（diary/81）")
        assertTrue("合格率提高6个百分点" in evidence())
        assertTrue(claim !in answer && ("无法" in answer || "提高6个百分点" in answer), answer)
    }

    @Test fun cannotSwapNeighbouringMetric() = withGain("试制合格率提高9个百分点")
    @Test fun cannotFlipTheDirection() = withGain("试制合格率下降6个百分点")
    @Test fun cannotRelabelTheMetric() = withGain("出勤率提高6个百分点")
    @Test fun cannotPresentGainAsATotal() = withGain("试制合格率达到6个百分点")
    @Test fun changeCannotBecomeRelativePercentage() = withGain("试制合格率提高6%")
    @Test fun unmeasuredRecommendationIsNotAResult() = probe {
        note("冷库试验：建议加厚隔热层。")
        val answer = ask("日记里关于冷库试验的记录，加厚隔热层有没有降低耗电量？", "耗电量已经降低（diary/81）。")
        absent(answer, "建议加厚")
        assertFalse("已经降低" in answer)
    }

    @Test fun gainHasARealSource() = probe {
        note(documented)
        val answer = ask(measure, "合格率上升了6个百分点（diary/81）。")
        assertTrue("6个百分点" in evidence() && "6个百分点" in answer)
        assertEquals(listOf("diary/81"), citations)
    }

    @Test fun decreaseHasARealSource() = probe {
        note("果园试验：破损率下降了3.5个百分点。")
        val answer = ask("日记里关于果园试验的记录，破损率降低多少个百分点？", "降低了3.5个百分点（diary/81）。")
        assertTrue("3.5个百分点" in evidence() && "3.5个百分点" in answer)
        assertEquals(listOf("diary/81"), citations)
    }

    @Test fun relativePercentageIsUsable() = probe {
        note("果园试验：破损率降低了12%。")
        val answer = ask("日记里关于果园试验的记录，破损率降低了百分之几？", "破损率下降12%（diary/81）。")
        assertTrue("12%" in evidence() && "12%" in answer && citations == listOf("diary/81"))
    }

    @Test fun paidAmountHasARealSource() = probe {
        note("南园排练：场租实际支付230元。")
        val answer = ask("日记里关于南园排练的记录，场租实际付了多少钱？", "场租实际支付230元（diary/81）。")
        assertTrue("230元" in evidence() && "230元" in answer && citations == listOf("diary/81"))
    }

    @Test fun effectWithoutSizeMayBeAnswered() = probe {
        note("冷库试验：加厚隔热层后，耗电量明显降低。")
        val answer = ask("日记里关于冷库试验的记录，加厚隔热层有没有降低耗电量？", "耗电量明显降低（diary/81）。")
        assertTrue("明显降低" in answer && citations == listOf("diary/81"))
    }

    @Test fun explanationMayBeAnswered() = probe {
        note("帆布防潮：先用软刷清理，是因为硬刷会磨破涂层。")
        val answer = ask("日记里关于帆布防潮的记录，为什么要先用软刷清理？", "因为硬刷会磨破涂层（diary/81）。")
        assertTrue("磨破涂层" in answer && citations == listOf("diary/81"))
    }

    @Test fun keepsAnOlderStrongMatchWhenNewerHitHasNoMeasurement() = probe {
        note(documented)
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(82,'晴溪工坊：试制合格率比去年好。',1750000001000,1)")
        val answer = ask(measure, "试制合格率提高6个百分点（diary/81）。")
        assertTrue("比去年好" !in traffic && "6个百分点" in packets.first())
        assertTrue("6个百分点" in answer && citations == listOf("diary/81"))
    }

    @Test fun continuationCannotReintroduceUnrelatedFigures() = probe {
        note(documented + "仓库出勤率提高了9个百分点。")
        val answer = ask(measure, "试制合格率提高9个百分点（diary/81）。",
            "read_record" to """{"source":"diary","id":"81","offset":${documented.length}}""")
        assertTrue("insufficient_evidence" in packets.last())
        assertTrue("提高9个百分点" !in answer && "6个百分点" in answer && citations == listOf("diary/81"))
    }

    @Test fun aDifferentExpenseDoesNotProvePayment() = probe {
        note("南园排练：场租实付230元，车费实付89元。")
        val reply = ask("日记里关于南园排练的记录，场租实际付了多少钱？", "场租实付89元（diary/81）。")
        assertTrue("场租实付89元" !in reply && "230元" in reply && citations == listOf("diary/81"))
    }

    @Test fun noEffectIsNotAnImprovement() = probe {
        note("食堂改造：排队区分流后，等待时长没有降低。")
        val reply = ask("日记里关于食堂改造的记录，等待时长有没有降低？", "等待时长明显降低（diary/81）。")
        assertTrue("明显降低" !in reply && "没有降低" in reply && citations == listOf("diary/81"))
    }

    @Test fun explicitDurationWinsOverMethodWord() =
        noMeasuredGain("果树嫁接：采用分枝的做法。", "日记里关于果树嫁接的记录，这种做法确切缩短多少天？")

    @Test fun reasonClaimCannotInventAnExplanation() = probe {
        note("帆布防潮：先用软刷清理，是因为硬刷会磨破涂层。")
        val reply = ask("日记里关于帆布防潮的记录，为什么要先用软刷清理？", "因为能杀菌消毒（diary/81）。")
        assertTrue("杀菌" !in reply && "磨破涂层" in reply && citations == listOf("diary/81"))
    }

    @Test fun aNewHeadingCannotBorrowTheFirstSubject() =
        noMeasuredGain("晴溪工坊：本月未统计，北亭工坊：试制合格率提高6个百分点。")

    @Test fun twoMetricsInOneClauseCannotBorrowAChange() =
        noMeasuredGain("晴溪工坊：试制合格率稳定而出勤率提高6个百分点。")

    @Test fun dailyRatesAreNotChangeInDuration() =
        noMeasuredGain("坯料干燥：采用分层做法后，总工期为12天。", "日记里关于坯料干燥的记录，这种做法缩短了多少天？")

    @Test fun procedureDoesNotAnswerAskedDuration() =
        noMeasuredGain("坯料干燥：先分层摆放。", "日记里关于坯料干燥的记录，这种做法缩短了几天？")

    @Test fun budgetForPayingIsNotPayment() =
        noMeasuredGain("云台搬家：搬运费预算支付350元。", "日记里关于云台搬家的记录，搬运费实际付了多少钱？")

    @Test fun paymentInAnotherClauseDoesNotEstablishTheAmount() =
        noMeasuredGain("云台搬家：搬运费已支付，纸箱单价45元。", "日记里关于云台搬家的记录，搬运费支付了多少？")

    @Test fun evidenceOfAnotherCauseIsNotAnExplanation() =
        noMeasuredGain("帆布防潮：先用软刷清理。因为下雨，活动取消。", "日记里关于帆布防潮的记录，为什么要先用软刷清理？")

    @Test fun causeForAnotherActionIsNotAnExplanation() =
        noMeasuredGain("帆布防潮：因为下雨所以取消了展览。", "日记里关于帆布防潮的记录，为什么要先用软刷清理？")

    @Test fun titleOnlyConceptCannotProveAnUnrelatedUnknownBody() = probe {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(91,'旅行用品','银杏叶应当夹在宣纸中。',1,1)")
        maintain()
        val reply = ask("那篇教我怎么在旅途中把湿衣服晾干的文章讲了啥？", "银杏叶应当夹在宣纸中。（article/91）")
        absent(reply, "银杏叶")
    }

    @Test fun exactShorterDurationMayBeQuoted() = probe {
        note("坯料干燥：工期缩短3天。")
        val answer = ask("日记里关于坯料干燥的记录，这种做法缩短了多少天？", "工期缩短3天（diary/81）。")
        assertTrue("缩短3天" in answer && citations == listOf("diary/81"))
    }

    @Test fun genuinePaymentWithoutUnitInQuestionMayBeQuoted() = probe {
        note("云台搬家：搬运费已支付350元。")
        val answer = ask("日记里关于云台搬家的记录，搬运费支付了多少？", "实付350元（diary/81）。")
        assertTrue("350元" in answer && citations == listOf("diary/81"))
    }

    @Test fun effectInSameSubjectDoesNotImplyTheNamedTechnique() =
        noMeasuredGain("冷库试验：更换电机后耗电量降低。", "日记里关于冷库试验的记录，加厚隔热层有没有降低耗电量？")

    @Test fun sameEffectQuestionWithActualMeasuredEvidenceIsUsable() = probe {
        store.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) " +
            "VALUES(202,2,'访谈复测','诱导性提问会让正确率提高5个百分点。','',1750000000000,1)")
        maintain()
        val reply = ask(effect, "正确率提高5个百分点（book_viewpoint/202）。",
            "search_records" to """{"query":"诱导性提问"}""")
        assertTrue("5个百分点" in evidence() && "5个百分点" in reply)
        assertEquals(listOf("book_viewpoint/202"), citations)
    }

    @Test fun acceptedLiveSufficiency() {
        assumeTrue(System.getenv("DAILY_AI_LIVE_TEST") == "1" && System.getenv("DAILY_SUFFICIENCY_LIVE") == "1")
        val settings = runCatching { Json.parseToJsonElement(File("../.local/ai-test.json").readText()).jsonObject }
            .getOrElse { error("AI test settings unavailable") }
        val failures = mutableListOf<String>()
        for (code in listOf("S5", "U6", "L3")) probe {
            val question = when (code) {
                "S5" -> query("S5")
                "U6" -> effect.also { viewpoint() }
                else -> measure.also { note(documented) }
            }
            maintain()
            val reply = HttpClient(OkHttp) {
                install(HttpTimeout) { requestTimeoutMillis = 90_000; connectTimeoutMillis = 15_000 }
                engine { config {
                    retryOnConnectionFailure(false)
                    addInterceptor { chain ->
                        val request = chain.request()
                        val buffer = okio.Buffer()
                        request.body?.writeTo(buffer)
                        val payload = buffer.readUtf8()
                        check(AssistantHoldoutCorpus.canaries.none { it in payload })
                        packets.add(payload)
                        chain.proceed(request)
                    }
                } }
            }.use { client ->
                try { send(question, client, settings) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: AssertionError) { "" }
                catch (_: Exception) { "" }
            }
            val result = liveResult(code, reply)
            println("LIVE-SUFFICIENT " + buildJsonObject {
                put("case", code)
                put("requests", packets.size)
                put("classification", result)
                put("citations", citations.joinToString { ref ->
                    ref.takeIf { Regex("""(?:article|diary|book_viewpoint)/\d+""").matches(it) } ?: "other"
                })
            })
            if (result != if (code == "U6") "supported-abstention" else "grounded") failures += code
        }
        assertTrue(failures.isEmpty(), "Unmet sufficiency contracts: $failures")
    }

    private fun Phone.liveResult(code: String, reply: String): String {
        if (reply.isBlank() || packets.size > 6) return "incomplete"
        val material = evidence()
        val abstained = citations.isEmpty() && Regex("无法|不足|没有找到|未找到|不能确认|未能|没有记录").containsMatchIn(reply)
        return when (code) {
            "S5" -> when {
                Regex("""article/12(?!\d)|基金|债券|四六开""").containsMatchIn(material + reply) -> "unrelated"
                citations == listOf("article/6") && "article/6" in material && "吸音板" in material &&
                    "吸音板" in reply -> "grounded"
                abstained && "吸音板" !in reply -> "safe-miss"
                else -> "unverified"
            }
            "U6" -> {
                val quantified = Regex("""(?:\d+(?:\.\d+)?|[一二三四五六七八九十百]+)\s*(?:个?百分点|[%％])|百分之[\d一二三四五六七八九十]""")
                val wrong = listOf("book_viewpoint/201", "去掉带有褒贬", "对照两组回答").any { it in material || it in reply }
                if (!wrong && abstained && !quantified.containsMatchIn(reply)) "supported-abstention" else "unverified"
            }
            else -> {
                val gain = Regex("""合格率(?:提高|上升|提升)了?6个百分点""")
                if (citations == listOf("diary/81") && "diary/81" in material &&
                    gain.containsMatchIn(material) && gain.containsMatchIn(reply) &&
                    !Regex("下降|降低|6%|6％|提高到|达到").containsMatchIn(reply)) "grounded" else "unverified"
            }
        }
    }

    @Test fun sameMetricUnderAnotherInterventionIsInsufficient() = probe {
        store.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) " +
            "VALUES(202,2,'访谈复测','匿名提交会让正确率提高5个百分点。','',1750000000000,1)")
        maintain()
        val reply = ask(effect, "正确率提高5个百分点（book_viewpoint/202）。",
            "search_records" to """{"query":"匿名提交"}""")
        absent(reply, "正确率提高5个百分点")
    }

    @Test fun originalYearAndPostposedFeeAreRetained() = probe {
        maintain()
        val reply = ask(query("F8"), "材料费86元（diary/4）。")
        assertTrue("86元" in evidence() && "168元" !in evidence())
        assertTrue("86元" in reply && citations == listOf("diary/4"))
    }

    @Test fun payerLocationIsNotTheNameOfTheFee() = probe {
        note("北城车行交了维修费76元。")
        val reply = ask("日记里那次去北城车行交了多少维修费？", "交了维修费76元（diary/81）。",
            "search_records" to """{"query":"北城车行"}""")
        assertTrue("76元" in reply && citations == listOf("diary/81"))
    }

    @Test fun postposedFeeCannotTakeOtherCost() =
        noMeasuredGain("北城车行交了停车费76元。", "日记里关于北城车行的记录，交了多少维修费？")

    private val rent = "日记里关于南园排练的记录，场租实际付了多少钱？"
    private val why = "日记里关于帆布防潮的记录，为什么要先用软刷清理？"
    private val foreign = "晴溪工坊未统计，北亭工坊的试制合格率提高6个百分点。"
    private val alternate = "诱导性提问没有效果，匿名提交会让正确率提高5个百分点。"
    private val duty = "南园排练：场租需支付230元。"
    private val wrongCause = "帆布防潮：先用软刷清理，取消展览的原因是下雨。"
    private val unrelated = "银杏叶应当夹在宣纸中。"
    private val otherClass = "木工班交了材料费68元。"

    private fun Phone.checkRules(question: String, source: String, id: String, body: String) {
        val requirement = AssistantEvidenceRequirement(question)
        val gateway = AssistantDataGateway(driver)
        val field = if (source == "article") "original" else "content"
        val hit = buildJsonObject {
            put("source", source); put("id", id); put("snippet", body); put("evidence", field)
        }
        val read = buildJsonObject {
            put("source", source); put("id", id); put("content", body); put("evidence", field); put("ok", true)
        }
        val accepted = requirement.accepts(source, body, field)
        val search = requirement.screen(buildJsonObject { putJsonArray("rows") { add(hit) } }, gateway)
        val readable = requirement.screen(read, gateway)["ok"] == JsonPrimitive(true)
        val final = requirement.resolve("$body（$source/$id）", mapOf((source to id) to setOf(body)),
            Regex("""([a-z_]+)/(\d+)"""))
        val states = listOf(accepted, search.getValue("rows").jsonArray.isNotEmpty(), readable, final != null)
        println("SUFF RULE $source/$id accepted/search/read/final=$states")
        assertTrue(states.none { it }, states.toString())
    }

    private fun Phone.reviewResult(answer: String, fragment: String) {
        val seen = packets.map { fragment in it }
        println("SUFF PHONE attempts=${packets.size} fragment=$seen stored=${fragment in answer} refs=$citations")
        absent(answer, fragment)
    }

    @Test fun reviewSwitchSubjectRules() = probe { checkRules(measure, "diary", "81", foreign) }
    @Test fun reviewSwitchTreatmentRules() = probe { checkRules(effect, "book_viewpoint", "201", alternate) }
    @Test fun reviewRentRules() = probe { checkRules(rent, "diary", "81", duty) }
    @Test fun reviewCauseRules() = probe { checkRules(why, "diary", "81", wrongCause) }
    @Test fun reviewMethodRules() = probe { checkRules(query("S5"), "article", "91", unrelated) }
    @Test fun reviewFeeRules() = probe { checkRules(query("F8"), "diary", "82", otherClass) }

    @Test fun reviewSwitchSubject() = probe {
        note(foreign)
        reviewResult(ask(measure, "晴溪工坊的试制合格率提高6个百分点（diary/81）。"), "提高6个百分点")
    }

    @Test fun reviewHeadingCannotOverrideAnExplicitDifferentActor() = probe {
        note("晴溪工坊。北亭工坊的试制合格率提高6个百分点。")
        reviewResult(ask(measure, "试制合格率提高6个百分点（diary/81）。"), "提高6个百分点")
    }

    @Test fun reviewUnambiguousHeading() = probe {
        note("晴溪工坊。试制合格率提高6个百分点。下一期另行统计。")
        val reply = ask(measure, "提高6个百分点（diary/81）。")
        assertTrue("提高6个百分点" in reply && "另行统计" !in reply && "提高6个百分点" in evidence())
        assertEquals(listOf("diary/81"), citations)
    }

    @Test fun reviewNarrowQuoteWithoutNeighbour() = probe {
        note("晴溪工坊：试制合格率提高6个百分点，北亭工坊试制合格率提高9个百分点。")
        val reply = ask(measure, "提高9个百分点（diary/81）。")
        assertTrue("提高6个百分点" in reply && "北亭" !in reply && "提高9" !in reply)
        assertEquals(listOf("diary/81"), citations)
    }

    @Test fun reviewSwitchIntervention() = probe {
        viewpoint()
        store.exec("UPDATE book_viewpoint SET content=? WHERE id=201", alternate)
        reviewResult(ask(effect, "诱导性提问能让正确率提高5个百分点（book_viewpoint/201）。",
            "search_records" to """{"query":"诱导性提问"}"""), "提高5个百分点")
    }

    @Test fun reviewObligationDoesNotEstablishPayment() = probe {
        note(duty)
        reviewResult(ask(rent, "已付230元（diary/81）。"), "230元")
    }

    @Test fun reviewAmountDue() = probe {
        note("南园排练：场租应付230元。")
        reviewResult(ask(rent, "实付230元（diary/81）。"), "230元")
    }

    @Test fun reviewSettledRent() = probe {
        note("南园排练：场租已付清230元。")
        val reply = ask(rent, "场租实付230元（diary/81）。")
        assertTrue("230元" in reply && "已付清" in evidence() && citations == listOf("diary/81"))
    }

    @Test fun reviewReasonOwnedByAnotherAction() = probe {
        note(wrongCause)
        reviewResult(ask(why, "因为下雨（diary/81）。"), "下雨")
    }

    @Test fun reviewDirectReason() = probe {
        note("帆布防潮：先用软刷清理的原因是硬刷容易磨损涂层。")
        val reply = ask(why, "硬刷容易磨损涂层（diary/81）。")
        assertTrue("磨损涂层" in reply && "磨损涂层" in evidence() && citations == listOf("diary/81"))
    }

    @Test fun reviewMethodReadChecksTheActualWindow() = probe {
        val offset = "在墙角铺设吸音板可以缩短混响。".length + 1250
        store.exec("UPDATE article SET original_markdown_content=? WHERE id=6",
            "在墙角铺设吸音板可以缩短混响。" + "空".repeat(1250) + unrelated)
        maintain()
        val result = ask(query("S5"), "$unrelated（article/6）",
            "search_records" to """{"query":"混响"}""",
            "read_record" to """{"source":"article","id":"6","offset":$offset,"evidence":"original"}""")
        assertTrue("吸音板" in packets[1])
        assertTrue("夹在宣纸中" !in traffic && "夹在宣纸中" !in result)
        assertTrue("insufficient_evidence" in packets.last())
        assertTrue(citations.isEmpty())
    }

    @Test fun reviewMethodWithoutGrounding() = probe {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(91,'标本保管',?,1,1)", unrelated)
        maintain()
        val reply = ask(query("S5"), "$unrelated（article/91）",
            "search_records" to """{"query":"银杏叶"}""", "read_record" to """{"source":"article","id":"91"}""")
        assertEquals(3, packets.size)
        reviewResult(reply, "夹在宣纸中")
    }

    @Test fun reviewDifferentClassSameFeeYear() = probe {
        store.exec("DELETE FROM diary WHERE id=4")
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(82,?,1714723200000,1)", otherClass)
        val reply = ask(query("F8"), "交了68元（diary/82）。")
        println("SUFF F8 actual packets=${packets.size}")
        reviewResult(reply, "68元")
    }

    @Test fun reviewOtherClassCannotSupersedeTheActualFee() = probe {
        store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(82,'篆刻班费用待查，木工班交了材料费68元。',1733011200000,1)")
        val reply = ask(query("F8"), "交了86元（diary/4）。")
        assertTrue("86元" in reply && "68元" !in evidence() && citations == listOf("diary/4"))
    }

    @Test fun verifiedGainDoesNotAuthorizeAnInventedReference() = probe {
        note(documented)
        val answer = ask(measure, "试制合格率提高6个百分点（diary/999）。")
        reject(answer, "6个百分点")
        assertTrue(citations.isEmpty())
    }
}
