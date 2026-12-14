package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.AssistantEvidenceQualityTest.Phone
import com.dailysatori.service.assistant.data.*
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlin.test.*

class AssistantPilotTest {
    private class Encoder(val marker: String) : OfflineVectorEncoder {
        var queries = 0
        var pairedParts = emptySet<String>()
        var lookup: suspend () -> Unit = {}
        override suspend fun encode(text: String, query: Boolean): FloatArray {
            if (query) {
                queries++
                lookup()
            }
            if (pairedParts.isNotEmpty()) {
                if (text == "防潮" || text == "防霉") return floatArrayOf(0f, 1f)
                if (text == "相片") return floatArrayOf(1f, 0f)
            }
            return if (query || marker in text || text in pairedParts) floatArrayOf(1f,0f) else floatArrayOf(0f,1f)
        }
    }

    private fun probe(marker: String, seed: Phone.() -> Unit = {}, check: suspend Phone.(Encoder) -> Unit) = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val phone = Phone(driver).apply(seed)
            val encoder = Encoder(marker)
            val features = AssistantFeatureIndex(driver)
            while (features.processBatch() > 0) Unit
            val index = AssistantLocalVectorIndex.open(driver, LocalVectorModel("test", "unit", 2), encoder)
            while (index.maintain(16) > 0) Unit
            phone.pilot = index
            phone.check(encoder)
        }
    }

    private val procedure = "照片防潮保存：把相片放入密封袋，再放入干燥剂。"
    private val prompt = "日记里，我怎么让老相册在梅雨季不长霉？"

    private fun example(body: String = procedure, check: suspend Phone.() -> Unit) =
        probe(body, { store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(71,?,1,1)", body) }) {
            it.pairedParts = body.trimEnd('。').split('：').toSet()
            check()
        }

    @Test fun procedureParaphraseRequiresARealHeadingAndConnectedActions() = example {
        val answer = selectWindow(prompt)
        assertTrue("密封袋" in packets.first())
        assertTrue("相片" in answer && "干燥剂" in answer && citations == listOf("diary/71"))
    }

    @Test fun procedureCannotPromoteAnUnrelatedTopic() = example("器材保养：先给相机断电，再清洁镜头。") {
        val answer = ask("日记里，怎么把相册整理得不发霉？", "清洁镜头（diary/71）。")
        assertTrue("镜头" !in traffic && "镜头" !in answer && citations.isEmpty())
    }

    @Test fun procedureNeverTransfersNamedSubjectOrNegatedAction() = example("照片防潮保存：并未放入密封袋，再放入干燥剂。") {
        val answer = ask(prompt, "放入密封袋（diary/71）。")
        assertTrue("密封袋" !in traffic && "密封袋" !in answer && citations.isEmpty())
    }

    @Test fun procedureCannotSupplyMeasuredOutcome() = example {
        val answer = ask("日记里这种防潮方法让相片发霉率降低了多少个百分点？", "降低9个百分点（diary/71）。")
        assertTrue("干燥剂" !in traffic && "9个百分点" !in answer && citations.isEmpty())
    }

    @Test fun procedureCannotRepairForeignCitation() = example {
        val answer = ask(prompt, "放入密封袋（diary/72）。")
        assertTrue("密封袋" in packets.first())
        assertTrue("密封袋" !in answer && citations.isEmpty())
    }

    @Test fun citedPartialNumericAnswerPreservesObjectAttributeAndUnit() = probe("出口孔径") {
        val answer = selectWindow(query("B1"))
        assertTrue("铜壶滴漏" in answer && "2.7毫米" in answer && citations == listOf("article/11"))
    }

    @Test fun selectedEffectNeedsBothActionAndOutcome() = probe("吸音板") {
        val answer = selectWindow(query("S5"))
        assertTrue("吸音板" in answer && "缩短混响" in answer && citations == listOf("article/6"))
    }

    @Test fun abstentionIsNotReplacedByAnUnselectedExample() = probe("吸音板") {
        val answer = ask(query("S5"), "没有找到足够证据，无法确认。")
        assertTrue("吸音板" !in answer && citations.isEmpty())
    }

    @Test fun unrelatedNumericClaimCannotRideAValidCitation() = probe("出口孔径") {
        val answer = ask(query("B1"), "所以它重达38吨（article/11）。")
        assertTrue("38吨" !in answer && citations.isEmpty())
    }

    @Test fun matchingObjectWithAnotherAttributeIsNotAnAnswer() = probe("出厂重量", {
        store.exec("UPDATE article SET original_markdown_content='铜壶滴漏的出厂重量为21公斤。' WHERE id=11")
    }) {
        val answer = ask(query("B1"), "它重21公斤（article/11）。")
        assertTrue("21公斤" !in traffic && "21公斤" !in answer && citations.isEmpty())
    }

    @Test fun weakProcedureCannotBorrowAnUnrelatedHeading() = example {
        val question = "日记里，我怎么让老相册在梅雨季不长霉？"
        val index = AssistantLocalVectorIndex.open(driver, LocalVectorModel("test", "unit", 2)) { text, query ->
            if (query || text == procedure || "干燥剂" in text) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
        }
        pilot = index
        val answer = ask(question, "放入密封袋（diary/71）。")
        assertTrue("密封袋" !in traffic && "密封袋" !in answer && citations.isEmpty())
    }

    @Test fun numericClaimCannotAttachAnotherDimension() = probe("出口孔径") {
        val answer = ask(query("B1"), "孔径2.7毫米，重量500磅（article/11）。")
        assertTrue("500磅" !in answer && citations.isEmpty())
    }

    @Test fun incidentalSharedVerbDoesNotLicenseDifferentExplicitObject() =
        example("蔬菜密封保鲜：用厨房纸包裹切面，再把蔬菜放入冷藏室。") {
            val reply = ask("日记里，怎么把药品密封好免得受潮？", "用厨房纸包裹切面（diary/71）。")
            assertTrue("厨房纸" !in traffic && "厨房纸" !in reply && citations.isEmpty())
        }

    @Test fun rejectedStepCannotBeRecastAsPositiveMethod() =
        example("照片防潮保存：并未放入密封袋，再使用干燥剂。") {
            val reply = ask("日记里怎么给照片防潮？", "放入密封袋（diary/71）。")
            assertTrue("密封袋" !in traffic && "密封袋" !in reply && citations.isEmpty())
        }

    @Test fun qualificationAfterCitedOriginalKeepsSupportedInstanceOnly() = probe("斜剪茎端") {
        val answer = selectWindow(query("S1"))
        assertTrue("斜剪" in answer && "换水" in answer && citations == listOf("diary/6"))
    }

    @Test fun numericEvidenceMustNotBeAdoptedForDifferentProperty() = probe("出口孔径") {
        val answer = ask(query("B1"), "杯壁厚度2.7毫米（article/11）。")
        assertTrue("2.7毫米" !in answer && citations.isEmpty())
    }

    @Test fun decoratedSelectedExampleAllowsOnlyItsOwnMetadata() = example {
        val answer = selectWindow(prompt)
        assertTrue("干燥剂" in answer && "相片" in answer && citations == listOf("diary/71"))
        assertTrue(AnswerDecision.SELECTED in decisions && AnswerDecision.RECHECK in decisions)
    }

    @Test fun formattedEvidenceMayQualifyTheLimitsOfAnInstance() = example {
        val answer = selectWindow(prompt)
        assertTrue("干燥剂" in answer && citations == listOf("diary/71"))
    }

    @Test fun citedExampleCannotCoverAnUnrelatedNewStep() = example {
        val answer = ask(prompt, "把相片放入密封袋，再放入干燥剂，最后用微波炉烘干。（diary/71）")
        assertTrue("微波炉" !in answer && citations.isEmpty())
    }

    @Test fun wrongWindowOffsetCannotBeIgnored() = example {
        val answer = ask(prompt, "把相片放入密封袋（diary/71，offset=9）。")
        assertTrue("密封袋" !in answer && citations.isEmpty())
    }

    @Test fun sourcePlusAnotherUnregisteredReferenceIsRejected() = example {
        val answer = ask(prompt, "把相片放入密封袋，再放入干燥剂（diary/71、invented/71）。")
        assertTrue("干燥剂" !in answer && citations.isEmpty())
    }

    @Test fun aQuotedExampleInsideARefusalDoesNotBecomeAnEndorsement() = example {
        val answer = ask(prompt, "无法确认，「照片防潮保存：把相片放入密封袋，再放入干燥剂」与此无关（diary/71）。")
        assertTrue("干燥剂" !in answer && citations.isEmpty())
    }

    @Test fun aNegatingPrefixCannotSelectAPositiveExample() = example {
        val answer = ask(prompt, "不能把相片放入密封袋（diary/71）。")
        assertTrue("密封袋" !in answer && citations.isEmpty())
    }

    @Test fun aRealDateLabelCanAccompanyAnExactQuote() = example {
        val answer = selectWindow(prompt)
        assertTrue("干燥剂" in answer && citations == listOf("diary/71"))
    }

    @Test fun wrongDateLabelIsNotAnAnnotation() = example {
        val answer = ask(prompt, "来源：diary/71，创建日期=2026-05-01，offset=0。$procedure")
        assertTrue("干燥剂" !in answer && citations.isEmpty())
    }

    @Test fun qualifyingWordsCannotHideAnAdditionalClaim() = example {
        val answer = ask(prompt, "$procedure 仅据此无法确认效果但已经成功。（diary/71）")
        assertTrue("成功" !in answer && citations.isEmpty())
    }

    private fun dimensional(answer: String, valid: Boolean) = probe("飞轮轴套", {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(71,'机加工','飞轮轴套内径为3.6厘米。',1,1)")
    }) {
        val reply = ask("我收藏的文章里，飞轮轴套的内径是多少？", answer)
        println("PILOT scalar added=${"仅核此实例" in packets.first()} cited=${citations.size}")
        assertTrue("飞轮轴套" in packets.first())
        if (valid) assertTrue("3.6厘米" in reply && citations == listOf("article/71"))
        else assertTrue("厘米" !in reply && citations.isEmpty())
    }

    @Test fun annotatedChineseDecimalMatchesOnlyTheStatedUnit() =
        dimensional("**飞轮轴套**的内径是三点六 厘米。（article / ID：71）", true)
    @Test fun aDifferentUnitDoesNotLicenseAQuote() =
        dimensional("飞轮轴套的内径是三点六毫米。（article/71）", false)
    @Test fun duplicateCorrectNumberInSummaryAndQuoteDoesNotInvalidateSelection() =
        dimensional("内径为3.6厘米。原文：「飞轮轴套内径为3.6厘米。」（article/71）", true)
    @Test fun contradictoryMagnitudeCannotBeRescuedByOriginal() =
        dimensional("内径为3.6厘米，但是应改为7厘米。（article/71）", false)

    @Test fun scopedInstanceFromVerifiedWindowEntersKoogAndStorage() = probe("斜剪茎端") { enc ->
        val reply = selectWindow(query("S1"))
        assertEquals(1, enc.queries)
        assertTrue("斜剪茎端" in packets.first() && "清晨换水" in packets.first() && "offset=0" in packets.first())
        assertTrue("斜剪" in reply && "换水" in reply && citations == listOf("diary/6"))
    }

    @Test fun articleNeedsVerifiedTitleAndOriginalNotSummary() = probe("吸音板", {
        store.exec("UPDATE article SET ai_content='不实摘要：应安装铜铃。' WHERE id=6")
    }) { enc ->
        val reply = selectWindow(query("S5"))
        assertEquals(1, enc.queries)
        assertTrue("室内声学" in packets.first() && "original" in packets.first() && "吸音板" in packets.first())
        assertFalse("铜铃" in traffic)
        assertTrue("吸音板" in reply && citations == listOf("article/6"))
    }

    @Test fun rejectsLegacySummaryToolBeforeExecution() = probe("吸音板", {
        store.exec("UPDATE article SET ai_content='不实摘要：应安装铜铃。' WHERE id=6")
    }) { enc ->
        val reply = ask(query("S5"), "在墙角铺设吸音板可以缩短混响。（article/6）",
            "read_record" to """{"source":"article","id":"6","evidence":"legacy_summary"}""")
        assertEquals(1, enc.queries)
        assertEquals(1, packets.size)
        assertTrue("室内声学" in packets.first() && "original" in packets.first() && "吸音板" in packets.first())
        assertFalse("铜铃" in traffic)
        assertTrue("吸音板" !in reply && citations.isEmpty())
    }

    @Test fun rejectsLegacyProcedureParaphraseRequiresARealHeadingAndConnectedActions() = example {
        val answer = ask(prompt, "放入密封袋（diary/71）。")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacyCitedPartialNumericAnswerPreservesObjectAttributeAndUnit() = probe("出口孔径") {
        val answer = ask(query("B1"), "孔径为2.7毫米（article/11）。")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacySelectedEffectNeedsBothActionAndOutcome() = probe("吸音板") {
        val answer = ask(query("S5"), "可以在墙角铺设吸音板（article/6）。")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacyQualificationAfterCitedOriginalKeepsSupportedInstanceOnly() = probe("斜剪茎端") {
        val answer = ask(query("S1"), "瓶插玫瑰延寿：斜剪茎端，清晨换水。（diary/6）具体能开多久无法确认。")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacyDecoratedSelectedExampleAllowsOnlyItsOwnMetadata() = example {
        val answer = ask(prompt, "1. **照片防潮保存**：「把相片放入密封袋，再放入干燥剂。」\n来源：\u0060diary / 71\u0060（offset=0）")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacyFormattedEvidenceMayQualifyTheLimitsOfAnInstance() = example {
        val answer = ask(prompt, "根据【diary/71】，**照片防潮保存**：把相片放入密封袋，再放入干燥剂。\n仅据此无法确认效果。")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacyARealDateLabelCanAccompanyAnExactQuote() = example {
        val answer = ask(prompt, "来源：diary/71，创建日期=1970-01-01，offset=0。$procedure")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in answer && citations.isEmpty())
    }

    @Test fun rejectsLegacyScopedInstanceFromVerifiedWindowEntersKoogAndStorage() = probe("斜剪茎端") {
        val reply = ask(query("S1"), "斜剪茎端，清晨换水。（diary/6）")
        assertEquals(1, packets.size)
        assertTrue("PICK:" in packets.single() && "铜铃" !in traffic && "read_record" !in traffic)
        assertTrue("无法确认" in reply && citations.isEmpty())
    }

    @Test fun neitherWrongTopicNorAHighScoreLicensesAProcedure() = probe("银杏叶", {
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(91,'标本保管','银杏叶应当夹在宣纸中。',1,1)")
    }) { enc ->
        val reply = ask(query("S5"), "银杏叶应当夹在宣纸中。（article/91）")
        assertEquals(1, enc.queries)
        assertTrue("宣纸" !in traffic && "宣纸" !in reply && citations.isEmpty())
    }

    @Test fun aMethodCannotSupplyAnEffectSize() = probe("形容词", {
        store.exec("""INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at)
            VALUES(201,2,'访谈设计','诱导性提问：去掉带有褒贬的形容词，再对照两组回答。','',1,1)""")
    }) { enc ->
        val reply = ask("读书笔记里有没有说诱导性提问会让正确率提高多少个百分点？", "提高8个百分点（book_viewpoint/201）。")
        assertEquals(1, enc.queries)
        assertTrue("形容词" !in traffic && "8个百分点" !in reply && citations.isEmpty())
    }

    @Test fun explicitOriginalAndStrongFeeDoNotNeedAnEncoder() = probe("斜剪茎端") { enc ->
        val reply = ask(query("F8"), "86元（diary/4）。")
        assertTrue("86元" in reply && "168元" !in traffic)
        assertEquals(0, enc.queries)
    }

    @Test fun ordinaryConversationDoesNotProbeLocalVectors() = probe("斜剪茎端") { enc ->
        ask("请介绍光合作用。", "植物利用光能。")
        assertEquals(0, enc.queries)
    }

    @Test fun aDifferentDatabaseCannotSupplyCandidatesOrReceiveTheQuery() = probe("斜剪茎端") { enc ->
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { other ->
            DailySatoriDatabase.Schema.create(other)
            val phone = Phone(other)
            phone.pilot = pilot
            phone.ask(query("S1"), "无法确认。")
            assertFalse("斜剪茎端" in phone.traffic)
            assertEquals(0, enc.queries)
        }
    }

    @Test fun timeoutIsOrdinaryFallbackNotTurnCancellation() = probe("斜剪茎端") { enc ->
        enc.lookup = { delay(5000) }
        withTimeout(4000) { ask(query("S1"), "无法确认。") }
        assertEquals(1, enc.queries)
        assertTrue("search_records" in packets.first() && "斜剪" !in packets.first())
    }
}
