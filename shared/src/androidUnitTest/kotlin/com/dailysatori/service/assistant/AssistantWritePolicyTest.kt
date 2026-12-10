package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssistantWritePolicyTest {
    @Test
    fun reportsAndQuestionsAreNotSaveAuthorization() {
        val url = "https://example.com/public-fixture"
        assertFalse(hasExplicitArticleSaveDirective(
            "就是这个链接的，我准备保存的时候提示我链接已经存在 [input_link_0]",
            "我准备保存的时候提示我链接已经存在 [input_link_0]",
        ), "陈述以往提示不是当前保存授权")
        assertFalse(hasExplicitArticleSaveDirective("这个链接已经保存过了", "已经保存过了"))
        assertFalse(hasExplicitArticleSaveDirective("上次保存的时候失败了 [input_link_0]", "上次保存的时候失败了"))
        assertFalse(hasExplicitArticleSaveDirective("它已经收录到文章库了", "已经收录到文章库了"))
        assertFalse(hasExplicitArticleSaveDirective("保存链接会提示已存在吗", "保存链接会提示已存在吗"))
        assertFalse(hasExplicitArticleSaveDirective("帮我保存这个链接好吗", "帮我保存这个链接好吗"))

        assertTrue(hasExplicitArticleSaveDirective("请保存这个链接 [input_link_0]", "请保存这个链接 [input_link_0]"))
        assertTrue(hasExplicitArticleSaveDirective("保存这个链接 [input_link_0]", "保存这个链接 [input_link_0]"))
        assertTrue(hasExplicitArticleSaveDirective("帮我收藏这篇文章 [input_link_0]", "帮我收藏这篇文章 [input_link_0]"))
        assertTrue(hasExplicitArticleSaveDirective("把这个链接保存到我的文章 [input_link_0]", "把这个链接保存到我的文章 [input_link_0]"))
        assertTrue(hasExplicitArticleSaveDirective("先告诉我讲了什么，然后把这篇收录一下 [input_link_0]",
            "把这篇收录一下 [input_link_0]"))
        assertFalse(hasExplicitArticleSaveDirective("请保存这个链接 [input_link_0]", "这个链接"), "证据必须覆盖指令本身")
    }

    @Test
    fun reportedDuplicateCannotWriteEvenWhenTheModelSubmitsAPlan() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val url = "https://example.com/public-fixture"
            val id = articles.insert(url = url, title = "已存在文章", aiContent = "正文", status = "completed")
            val before = articles.getById(id)!!
            val input = "就是这个链接的，我准备保存的时候提示我链接已经存在 $url"
            val turns = AssistantTurnRepository(driver)
            val tasks = AsyncTaskRepository(db)
            val turn = turns.accept("s", "reported", input, 1L, "UTC")
            tasks.claimForRun(turn.taskId, "owner", Long.MAX_VALUE)
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })

            assertFails {
                actions.submit(turn, "owner", listOf(AssistantActionRequest("article",
                    "我准备保存的时候提示我链接已经存在 [input_link_0]", urlRef = "input_link_0")))
            }
            val after = articles.getById(id)!!
            assertEquals(before.source_type, after.source_type, "只读意图不得改写来源")
            assertEquals(before.comment, after.comment, "只读意图不得写入备注")
            assertEquals(before.status, after.status)
            assertEquals(0, AssistantStore(driver).rows("SELECT 1 FROM assistant_action") { 1 }.size, "不得冻结保存计划")
            assertEquals(0, AssistantStore(driver).rows(
                "SELECT 1 FROM async_task WHERE type='save_article' AND status IN ('queued','running','retrying')") { 1 }.size,
                "不得创建保存任务")
        }
    }

    @Test
    fun explicitDirectiveStillSavesThroughTheSameBoundary() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val url = "https://example.com/new-fixture"
            val turns = AssistantTurnRepository(driver)
            val tasks = AsyncTaskRepository(db)
            val turn = turns.accept("s", "explicit", "请保存这个链接 $url", 1L, "UTC")
            tasks.claimForRun(turn.taskId, "owner", Long.MAX_VALUE)
            val actions = AssistantActionService(driver, RepositoryAssistantBusiness(driver) { _, _ -> })

            val views = actions.submit(turn, "owner", listOf(AssistantActionRequest("article",
                "请保存这个链接 [input_link_0]", urlRef = "input_link_0")))
            assertEquals(1, views.size)
            assertTrue(views.single().targetId!!.toLong() > 0)
            assertEquals("manual", articles.findIntakeMatch(url)?.let { articles.getById(it.id) }?.source_type)
        }
    }
}
