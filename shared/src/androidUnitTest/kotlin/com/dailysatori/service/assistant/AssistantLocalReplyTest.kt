package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ChatConversationRepository
import com.dailysatori.data.repository.MemoryRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import com.dailysatori.service.assistant.data.AssistantDataGateway
import kotlin.test.assertTrue

/**
 * The personal assistant must answer local article lookups without any cloud consent or model call,
 * and everything it shows locally must stay out of the model context afterwards.
 */
class AssistantLocalReplyTest {
    private class Env(val driver: JdbcSqliteDriver, val db: DailySatoriDatabase) {
        val chats = ChatConversationRepository(db)
        val turns = AssistantTurnRepository(driver)
        val tasks = AsyncTaskRepository(db)
        val privacy = AssistantPrivacyRepository(driver)
        val articles = ArticleRepository(db)
        val store = AssistantStore(driver)
        val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })
        val memory = AssistantMemoryService(driver)
        val conversation = PersistentAssistantConversation(driver, actions, memory, schedule = {})
    }

    private fun env(block: suspend (Env) -> Unit) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            block(Env(driver, DailySatoriDatabase(driver)))
        }
    }

    private fun Env.answer(sessionId: String, clientId: String, input: String): AssistantTurn {
        val turn = conversation.sendWithContext(sessionId, clientId, input, null, false)
        // No cloud consent: a lookup must still be answered and committed locally.
        assertNotNull(turn.responseMessageId, "本机查找应在无云授权时直接回答 input=" + input +
            " task=" + tasks.getById(turn.taskId)?.status)
        return turn
    }

    private fun Env.reply(turn: AssistantTurn): String =
        chats.getById(requireNotNull(turns.get(turn.id)?.responseMessageId))!!.content

    private fun assertNotHandled(env: Env, sessionId: String, clientId: String, input: String) {
        val turn = env.conversation.sendWithContext(sessionId, clientId, input, null, false)
        assertNull(turn.responseMessageId, "该输入不应被本机查找接管：" + input)
    }

    private fun Env.references(turn: AssistantTurn): List<AssistantReference> = store.rows(
        "SELECT source_type,source_id,title FROM assistant_reference WHERE turn_id=?", turn.id,
    ) { AssistantReference(it.getString(0)!!, it.getString(1)!!, it.getString(2).orEmpty()) }

    @Test
    fun linkLookupAnswersLocallyWithoutConsentOrModelWork() = env { env ->
        val id = env.articles.insert(url = "https://example.com/state-fixture", title = "State of AI, 2026",
            aiContent = "夹具摘要", status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='夹具正文' WHERE id=$id", 0)
        val turn = env.answer("s", "c1", "就是这个链接的，我准备保存的时候提示我链接已经存在 https://example.com/state-fixture")
        val text = env.reply(turn)
        assertTrue(text.contains("State of AI"), text)
        assertEquals(listOf("article/$id"), env.references(turn).map { it.source + "/" + it.id })
        // No model task is left runnable, and nothing wrote business data.
        assertEquals("succeeded", env.tasks.getById(turn.taskId)?.status)
        assertTrue(env.tasks.runnableTasks(Clock.System.now().toEpochMilliseconds(), Long.MAX_VALUE).isEmpty())
        assertTrue(env.actions.list(turn.id).isEmpty())
        val article = env.articles.getById(id)!!
        assertEquals("local", article.source_type)
        assertEquals(null, article.comment)
        // The local reply is readable in the app but never replayed to a model.
        val modelHistory = env.privacy.history("s").map { it.content }
        assertTrue(modelHistory.any { it.contains("就是这个链接") })
        assertFalse(modelHistory.any { it.contains("State of AI") }, "本机答复不得进入模型上下文")
    }

    @Test
    fun onlyUnconfirmedArticleDispatchIsRepeatedAndTerminalChildWins() = env { env ->
        var calls = 0
        val actions = AssistantActionService(env.driver, RepositoryAssistantBusiness(env.driver) { _, _ ->
            if (++calls == 1) error("failed to schedule")
        })
        val turn = env.turns.accept("s", "1", "保存 https://example.com/save/", 1L, "UTC")
        assertTrue(env.tasks.claimForSerialRun(turn.taskId, "assistant_turn", "owner", Long.MAX_VALUE))
        val plan = listOf(AssistantActionRequest("article", "保存 [input_link_0]", urlRef = "input_link_0"))
        val action = actions.submit(turn, "owner", plan).single()
        assertEquals("schedule_pending", action.status)
        val child = requireNotNull(action.taskId)
        assertEquals("save_article:https://example.com/save", env.tasks.getById(child)!!.unique_key)
        assertEquals("submitted", actions.resume(turn, "owner").single().status)
        actions.resume(turn, "owner")
        assertEquals(2, calls)
        assertTrue(env.tasks.claimForRun(child, "child", Long.MAX_VALUE))
        env.tasks.finishFailure(child, "offline", "失败")
        assertEquals("failed", actions.resume(turn, "owner").single().status)
        assertEquals(2, calls)
    }

    @Test
    fun legacyAndNormalizedSavesShareOneTaskAndCancellationIsFinal() = env { env ->
        val url = "https://example.com/legacy"
        val article = env.articles.recordManualIntake(url)
        val old = env.tasks.enqueue("save_article", """{"url":"$url/"}""", "save_article:$article")
        assertTrue(exactSaveTaskQueued(env.store, "$url/"))
        assertEquals(old, env.tasks.enqueue("save_article", """{"url":"$url"}""", "save_article:$url"))
        val turn = env.turns.accept("s", "1", "保存 $url/", 1L, "UTC")
        assertTrue(env.tasks.claimForSerialRun(turn.taskId, "assistant_turn", "owner", Long.MAX_VALUE))
        val plan = listOf(AssistantActionRequest("article", "保存 [input_link_0]", urlRef = "input_link_0"))
        assertEquals(old, env.actions.submit(turn, "owner", plan).single().taskId)
        env.tasks.cancel(old)
        assertEquals("cancelled", env.actions.list(turn.id).single().status)
        assertFalse(exactSaveTaskQueued(env.store, url))
    }

    @Test
    fun singleSelectionKeepsOriginalListPositionsAndSupportsImplicitComparison() = env { env ->
        val second = env.articles.insert(url = "https://example.org/a", title = "投资策略", status = "completed")
        val first = env.articles.insert(url = "https://example.org/b", title = "投资策略", status = "completed")
        env.store.exec("UPDATE article SET original_markdown_content='正文'")
        env.conversation.setCloudConsent(true)
        for (session in listOf("compare", "select")) {
            env.answer(session, "1", "帮我找一下《投资策略》")
            val picked = env.answer(session, "2", "第二篇")
            assertEquals(second.toString(), env.references(picked).single().id)
        }
        assertEquals(first.toString(), env.references(env.answer("select", "3", "第一篇")).single().id)
        val input = "和第一篇比较"
        val turn = env.conversation.send("compare", "3", input)
        assertNull(turn.responseMessageId)
        val lookup = AssistantLocalLookup(env.driver, env.privacy, true)
        assertEquals(listOf(second, first), lookup.modelTargets(turn, input).map { it.id })
        env.store.exec("DELETE FROM article WHERE id=?", second)
        assertTrue(lookup.modelTargets(turn, input).isEmpty())
        assertTrue(env.references(env.answer("another", "1", input)).isEmpty())
    }

    @Test
    fun explicitOtherSourceWinsOverTitleAndQuotedDataIsNotAContentQuestion() = env { env ->
        env.articles.insert(url = "https://example.org/title", title = "投资策略", status = "completed")
        val id = env.articles.insert(url = "https://example.org/data", title = "大数据", status = "completed")
        val marker = env.articles.insert(url = "https://example.org/数据", title = "@article", status = "completed")
        env.store.exec("UPDATE article SET original_markdown_content='真实正文'")
        env.conversation.setCloudConsent(true)
        assertNotHandled(env, "diary", "1", "帮我找一下标题为《投资策略》的日记")
        assertNotHandled(env, "book", "1", "帮我查一下《投资策略》的读书笔记")
        assertEquals(id.toString(), env.references(env.answer("article", "1", "帮我找一下《大数据》")).single().id)
        assertEquals(marker.toString(), env.references(env.answer("link", "1", "https://example.org/数据")).single().id)
        assertNotHandled(env, "article", "2", "《大数据》这篇具体讲了什么？")
    }

    @Test
    fun ordinalUsesDisplayedOrderAndNeverShiftsAfterExclusion() = env { env ->
        val older = env.articles.insert(url = "https://example.com/a", title = "投资分析", status = "completed")
        val newer = env.articles.insert(url = "https://example.com/b", title = "投资分析", status = "completed")
        env.store.exec("UPDATE article SET original_markdown_content='正文'")
        env.conversation.setCloudConsent(true)
        val found = env.answer("s", "1", "帮我找一下《投资分析》")
        assertTrue(env.reply(found).indexOf("article/$newer") < env.reply(found).indexOf("article/$older"))
        val clarify = env.answer("s", "2", "这篇具体讲了什么？")
        assertTrue(env.reply(clarify).contains("选择"))
        env.privacy.exclude("article", newer.toString())
        val first = env.answer("s", "3", "第一篇讲了什么？")
        assertTrue(env.references(first).isEmpty())
        val cross = env.answer("other", "4", "第二篇讲了什么？")
        assertTrue(env.references(cross).isEmpty())
    }

    @Test
    fun articleLookupRequiresArticleIntentAndStripsParticles() = env { env ->
        assertNotHandled(env, "s", "1", "帮我查一下上周的日记")
        assertNotHandled(env, "s", "1b", "帮我查一下提到“香山”的日记")
        assertNotHandled(env, "s", "1c", "帮我查一下提到“投资文章”的日记")
        val id = env.articles.insert(url = "https://example.com/i", title = "投资心得", status = "completed")
        val found = env.answer("s", "2", "帮我找一下关于投资的文章")
        assertEquals(listOf(id.toString()), env.references(found).map { it.id })
        env.store.exec("UPDATE article SET original_markdown_content='有关定投回撤的经验'")
        val byBody = env.answer("s", "3", "帮我找一下关于定投回撤的文章")
        assertEquals(listOf(id.toString()), env.references(byBody).map { it.id })
    }

    @Test
    fun localFollowUpCannotOvertakeQueuedQuestion() = env { env ->
        env.conversation.setCloudConsent(true)
        val first = env.conversation.send("s", "1", "投资的风险有哪些？")
        val follow = env.conversation.send("s", "2", "这篇具体讲了什么？")
        assertNull(follow.responseMessageId)
        assertEquals(first.taskId, env.tasks.assistantSessionBlocker(follow.taskId))
        env.conversation.cancel(first.id)
        val handler = AssistantTurnTaskHandler(env.turns, env.tasks) { error("本机可答，不应调用模型") }
        val runner = com.dailysatori.service.asynctask.AsyncTaskRunner(env.tasks,
            com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry(listOf(handler)))
        runner.run(follow.taskId)
        assertTrue(env.reply(follow).contains("没有找到"))
        assertEquals("succeeded", env.tasks.getById(follow.taskId)!!.status)
    }

    @Test
    fun titleLookupFindsTheSameArticleAndLooksItUpAgainByPronoun() = env { env ->
        val id = env.articles.insert(url = "https://example.com/amber", title = "State of AI, 2026", status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='夹具正文' WHERE id=$id", 0)
        val found = env.answer("s", "t1", "帮我找一下《State of AI》")
        assertTrue(env.reply(found).contains("State of AI"))
        assertEquals(listOf("article/$id"), env.references(found).map { it.source + "/" + it.id })

        val follow = env.answer("s", "t2", "这篇具体讲了什么？")
        val followText = env.reply(follow)
        assertTrue(followText.contains("未启用云端") || followText.contains("无法在这里总结"), followText)
        assertFalse(followText.contains("夹具正文"), "不得声称读过正文")
        assertEquals(listOf("article/$id"), env.references(follow).map { it.source + "/" + it.id })
    }

    @Test
    fun noBodyIsReportedAsHavingNoBodyInsteadOfReadingMetadata() = env { env ->
        val id = env.articles.insert(url = "https://example.com/metadata-only", title = "只有元信息的文章", status = "completed")
        env.driver.execute(null, "UPDATE article SET ai_content='Article URL: https://x Comments: 12' WHERE id=$id", 0)
        val turn = env.answer("s", "b1", "帮我找一下《只有元信息的文章》讲了什么")
        val text = env.reply(turn)
        assertTrue(text.contains("没有") || text.contains("无法"), text)
        assertFalse(text.contains("Article URL"), "不得把占位元信息当作正文")
    }

    @Test
    fun ambiguousTitleOffersAFewCandidatesAndNoMatchDoesNotFabricate() = env { env ->
        val first = env.articles.insert(url = "https://example.com/a", title = "蓝杉计划 2025", status = "completed")
        val second = env.articles.insert(url = "https://example.com/b", title = "蓝杉计划 2026", status = "completed")
        val turn = env.answer("s", "m1", "帮我找一下《蓝杉计划》")
        val text = env.reply(turn)
        assertTrue(text.contains("蓝杉计划"), text)
        val refs = env.references(turn).map { it.id.toLong() }
        assertTrue(refs.containsAll(listOf(first, second)) && refs.size <= 3, refs.toString())
        assertTrue(text.contains("哪一") || text.contains("候选") || text.contains("哪一个"), text)

        val none = env.answer("s", "m2", "帮我找一下《完全不存在的标题》")
        assertTrue(env.references(none).isEmpty())
        assertTrue(env.reply(none).contains("没") || env.reply(none).contains("未找到"))
    }

    @Test
    fun excludedArticleIsNeitherShownNorAdmittedToExist() = env { env ->
        val id = env.articles.insert(url = "https://example.com/secret", title = "受限哨兵文章", status = "completed")
        env.privacy.exclude("article", id.toString())
        val turn = env.answer("s", "x1", "https://example.com/secret 这个链接我存了吗")
        val text = env.reply(turn)
        assertFalse(text.contains("受限哨兵"), text)
        assertFalse(text.contains("article/$id"), text)
        assertFalse(text.contains("未获云端授权"), "被排除项不能通过受保护分支暴露存在：" + text)
        assertTrue(env.references(turn).isEmpty())
    }

    @Test
    fun restrictedArticleIsFoundLocallyByTitleLinkAndFollowUpWithoutCloud() = env { env ->
        // The acceptance case: the same restricted URL/title, no sync mapping.
        val id = env.articles.insert(url = "https://openrouter.ai/state-of-ai/2026", title = "State of AI, 2026",
            status = "completed")
        env.driver.execute(null, "UPDATE article SET source_type='remote_news', original_markdown_content='受限正文' " +
            "WHERE id=$id", 0)

        val byTitle = env.answer("s", "r1", "帮我找一下《State of AI》")
        val titleText = env.reply(byTitle)
        assertTrue(titleText.contains("State of AI"), titleText)
        assertEquals(listOf("article/$id"), env.references(byTitle).map { it.source + "/" + it.id })

        val byLink = env.answer("s", "r2", "https://openrouter.ai/state-of-ai/2026")
        assertTrue(env.reply(byLink).contains("State of AI"), env.reply(byLink))
        assertEquals(listOf("article/$id"), env.references(byLink).map { it.source + "/" + it.id })

        val follow = env.answer("s", "r3", "这篇具体讲了什么？")
        val followText = env.reply(follow)
        assertTrue(followText.contains("State of AI"), followText)
        assertFalse(followText.contains("受限正文"), "本地答复不得声称读过正文")
        assertEquals(listOf("article/$id"), env.references(follow).map { it.source + "/" + it.id })
        listOf(titleText, env.reply(byLink), followText).forEach {
            assertFalse(it.contains("没有找到这条记录"), "已收录受限文章不得误报无记录：" + it)
        }
        // Local display is allowed, but nothing may reach a cloud context.
        assertTrue(recentTurnReferences(env.store, env.privacy, "s", follow.id + 1).isEmpty())
        assertFalse(env.privacy.history("s").any { it.role == "assistant" && it.content.contains("State of AI") },
            "本机答复不得作为模型上下文重放")
    }

    @Test
    fun nonArticleQuestionsAndMixedActionsAreNotIntercepted() = env { env ->
        val id = env.articles.insert(url = "https://example.com/known", title = "已知文章", status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='正文' WHERE id=$id", 0)
        env.answer("s", "a1", "帮我找一下《已知文章》") // anchor exists for the pronoun case

        assertNotHandled(env, "s", "p1", "这个网址的参数是什么意思 https://example.com/known")
        assertNotHandled(env, "s", "p2", "这段代码它为什么报错")
        assertNotHandled(env, "s", "p3", "《已知文章》这本书怎么样")
        assertNotHandled(env, "s", "p4", "请保存这个链接 https://example.com/known")
    }

    @Test
    fun metadataOnlyArticleIsOpenableButHasNoBodyAnywhere() = env { env ->
        // Device-shaped fixture: Article URL / Comments URL / Points, markdown links and blank lines,
        // spread over all three body columns.
        val id = env.articles.insert(url = "https://example.com/metadata-device", title = "元信息文章", status = "completed")
        env.driver.execute(null, "UPDATE article SET " +
            "original_markdown_content='Article URL: https://example.com/metadata-device\n\n" +
            "Comments URL: https://news.example.com/item?id=1\nPoints: 523 # Comments: 173', " +
            "ai_markdown_content='[Article URL](https://example.com/metadata-device)\n[Comments URL](https://news.example.com/item?id=1)', " +
            "ai_content='Article URL: https://example.com/metadata-device Comments URL: https://news.example.com/item?id=1 " +
            "Points: 523 # Comments: 173' WHERE id=$id", 0)

        val turn = env.answer("s", "mdb1", "https://example.com/metadata-device 这个链接我存了吗")
        val text = env.reply(turn)
        assertTrue(text.contains("暂无可用正文"), "只有元信息时不能标为正文可读：" + text)
        assertEquals(listOf("article/$id"), env.references(turn).map { it.source + "/" + it.id }, "仍应可打开")

        // A content follow-up must not reach the model either (no body to read).
        env.driver.execute(null, "INSERT INTO setting(key,value,created_at,updated_at) " +
            "VALUES('assistant.cloud_consent','true',1,1)", 0)
        val follow = env.answer("s", "mdb2", "这篇具体讲了什么？")
        val followText = env.reply(follow)
        assertTrue(followText.contains("没有可用正文") || followText.contains("没有可用"), followText)
        assertFalse(followText.contains("Points: 523"), "不得把元信息当作正文引用：" + followText)
        assertEquals(listOf("article/$id"), env.references(follow).map { it.source + "/" + it.id })
    }

    @Test
    fun bareUrlOnlyCountsAsNoBodyEverywhere() = env { env ->
        val id = env.articles.insert(url = "https://example.com/bare-url-only", title = "裸链接文章", status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='https://example.com/bare-url-only' WHERE id=$id", 0)
        val text = env.reply(env.answer("s", "bare1", "https://example.com/bare-url-only 这个链接我存了吗"))
        assertTrue(text.contains("暂无可用正文"), "只有裸 URL 也不能算正文：" + text)
        assertEquals(listOf("article/$id"), env.references(env.answer("s", "bare1b", "https://example.com/bare-url-only 这个链接我存了吗"))
            .map { it.source + "/" + it.id })
        // The locator must agree, and a content follow-up must not reach the model.
        assertTrue(AssistantLinkLocator(env.driver, env.privacy)
            .facts("https://example.com/bare-url-only").text.contains("暂无可用正文"))
        val follow = env.reply(env.answer("s", "bare2", "这篇具体讲了什么？"))
        assertTrue(follow.contains("没有可用正文") || follow.contains("没有可用"), follow)
        assertEquals(listOf("article/$id"), env.references(env.answer("s", "bare2b", "这篇具体讲了什么？"))
            .map { it.source + "/" + it.id })
    }

    @Test
    fun bodyColumnPrecedenceFollowsOriginalThenAiMarkdownThenSummary() = env { env ->
        // AI markdown holds metadata, the original column holds the real paragraph.
        val id = env.articles.insert(url = "https://example.com/swapped", title = "列互换文章", status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='真正的正文段落。', " +
            "ai_markdown_content='Article URL: https://example.com/swapped\nPoints: 5 # Comments: 1' WHERE id=$id", 0)
        assertTrue(env.reply(env.answer("s", "sw1", "https://example.com/swapped 这个链接我存了吗")).contains("正文可读"))
        assertTrue(AssistantLinkLocator(env.driver, env.privacy).facts("https://example.com/swapped").text.contains("正文可读"))
        // Swapping to a body in ai_markdown with metadata in the original stays readable too.
        env.driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/swapped', " +
            "ai_markdown_content='另一段真正的正文。' WHERE id=$id", 0)
        assertTrue(env.reply(env.answer("s", "sw2", "https://example.com/swapped 这个链接我存了吗")).contains("正文可读"))
        // And a body only in the summary column also counts.
        env.driver.execute(null, "UPDATE article SET original_markdown_content='', ai_markdown_content='', " +
            "ai_content='摘要列里的真正正文。' WHERE id=$id", 0)
        assertTrue(env.reply(env.answer("s", "sw3", "https://example.com/swapped 这个链接我存了吗")).contains("正文可读"))
    }

    @Test
    fun metadataFollowedByRealParagraphsIsStillAReadableBody() = env { env ->
        val id = env.articles.insert(url = "https://example.com/metadata-plus-body", title = "元信息加正文",
            status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/metadata-plus-body\n\n" +
            "Points: 12 # Comments: 3\n\n真正的第一段正文。\n\n真正的第二段正文。' WHERE id=$id", 0)
        val turn = env.answer("s", "mpb1", "https://example.com/metadata-plus-body 这个链接我存了吗")
        val text = env.reply(turn)
        assertTrue(text.contains("正文可读"), "元信息之后有正文仍应可读：" + text)
        assertEquals(listOf("article/$id"), env.references(turn).map { it.source + "/" + it.id })
    }

    @Test
    fun queuedSaveWithoutArticleRowIsReportedAsSavingNotMissing() = env { env ->
        val url = "https://example.com/pending-save"
        env.driver.execute(null, "INSERT INTO async_task(type,status,payload_json,unique_key,created_at,updated_at) " +
            "VALUES ('save_article','queued','{}','save_article:$url',0,0)", 0)
        val turn = env.answer("s", "q1", "https://example.com/pending-save 这个链接我存了吗")
        val text = env.reply(turn)
        assertTrue(text.contains("正在保存"), "排队未落库应答复正在保存：" + text)
        assertFalse(text.contains("没找到"), text)
        assertTrue(env.references(turn).isEmpty(), "还没有文章行时不得造引用")

        // Prefix tasks must not count as this URL's queue.
        val prefix = env.conversation.sendWithContext("s", "q2", "https://example.com/pending", null, false)
        assertNull(prefix.responseMessageId, "前缀相似的任务不能被当成本链接排队")
    }

    @Test
    fun unknownBareLinkKeepsDefaultIntakeAndVisibleBodyQuestionGoesToTheModelQueue() = env { env ->
        // Unknown bare link: the original default intake semantics (cloud queue), never a local "没有".
        val unknown = env.conversation.sendWithContext("s", "u1", "https://example.com/not-saved", null, false)
        assertEquals(null, unknown.responseMessageId)
        assertEquals("failed", env.tasks.getById(unknown.taskId)?.status)
        assertEquals("cloud_consent_required", env.tasks.getById(unknown.taskId)?.last_error_code)

        // With cloud enabled, an authorized article with a body continues on the model path.
        com.dailysatori.data.repository.SettingRepository(env.db)
            .upsert(PersistentAssistantConversation.CONSENT_KEY, "true")
        val id = env.articles.insert(url = "https://example.com/visible", title = "可见文章", status = "completed")
        env.driver.execute(null, "UPDATE article SET original_markdown_content='正文' WHERE id=$id", 0)
        val cloudTurn = env.conversation.sendWithContext("s", "u2", "这篇讲什么 https://example.com/visible", null, false)
        assertEquals(null, cloudTurn.responseMessageId, "应进入云队列由模型回答")
        assertEquals("queued", env.tasks.getById(cloudTurn.taskId)?.status)
    }

    @Test
    fun explicitSaveIsNotShortCircuitedAndWritesNothing() = env { env ->
        val turn = env.conversation.sendWithContext("s", "w1", "请保存这个链接 https://example.com/new-fixture", null, false)
        // Without consent the write path is gated as before, and nothing is written.
        assertEquals(null, turn.responseMessageId)
        assertEquals("failed", env.tasks.getById(turn.taskId)?.status)
        assertTrue(env.articles.findIntakeMatch("https://example.com/new-fixture") == null)
        assertTrue(env.actions.list(turn.id).isEmpty())
    }
}
