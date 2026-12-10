package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssistantLinkLocatorTest {
    private fun database(block: (app.cash.sqldelight.db.SqlDriver, DailySatoriDatabase) -> Unit) {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            block(driver, DailySatoriDatabase(driver))
        }
    }

    private fun protectedRemoteArticle(driver: app.cash.sqldelight.db.SqlDriver, db: DailySatoriDatabase,
        url: String, title: String): Long {
        val id = ArticleRepository(db).insert(url = url, title = title, aiContent = "摘要", status = "completed")
        driver.execute(null, "UPDATE article SET source_type='remote_news' WHERE id=$id", 0)
        driver.execute(null, "INSERT INTO remote_news_source(id,name,base_url,api_token,created_at,updated_at) " +
            "VALUES (1,'source','https://feed.example.net','secret',0,0)", 0)
        driver.execute(null, "INSERT INTO remote_article_sync_item(remote_source_id,remote_article_id,article_id,url,source_date," +
            "first_seen_at,last_seen_at) VALUES (1,9,$id,'$url','2026-01-01',0,0)", 0)
        return id
    }

    @Test
    fun shareableArticleIsCitedWithTitleAndOpenableReference() = database { driver, db ->
        val articles = ArticleRepository(db)
        val url = "https://example.com/public-fixture-amber"
        val id = articles.insert(url = url, title = "琥珀计划年度回顾", aiContent = "正文", status = "completed")
        driver.execute(null, "UPDATE article SET original_markdown_content='公开正文' WHERE id=$id", 0)

        val facts = AssistantLinkLocator(driver, AssistantPrivacyRepository(driver))
            .facts("就是这个链接的，我准备保存的时候提示我链接已经存在 " + url)

        assertTrue(facts.text.contains("article/$id"), facts.text)
        assertTrue(facts.text.contains("琥珀计划年度回顾"), facts.text)
        assertTrue(facts.text.contains("正文可读"), facts.text)
        assertFalse(facts.text.contains("example.com"), "链接地址不能进入模型上下文：" + facts.text)
        assertEquals(listOf(id), facts.articles.map { it.id.toLong() })
    }

    @Test
    fun protectedOriginsNeverLeakTitleIdOrBody() = database { driver, db ->
        val locator = AssistantLinkLocator(driver, AssistantPrivacyRepository(driver))

        // Remote/briefing import: the origin stays protected even after it is adopted into 我的文章.
        val url = "https://restricted.example.net/story"
        val id = protectedRemoteArticle(driver, db, url, "受限订阅文章 琥珀99")
        ArticleRepository(db).recordManualIntake(url)
        val facts = locator.facts("这个链接我存了吗 " + url)
        assertFalse(facts.text.contains("受限订阅文章"), facts.text)
        assertFalse(facts.text.contains("琥珀99"), facts.text)
        assertFalse(facts.text.contains("article/$id"), facts.text)
        assertFalse(facts.text.contains("restricted.example.net"), facts.text)
        assertTrue(facts.text.contains("未获云端授权"), facts.text)
        assertTrue(facts.articles.isEmpty(), "受保护来源不能生成可打开引用")

        // Adopting it into 我的文章 must not wash the provenance decision: the sync item still holds.
        assertEquals("manual", db.dailySatoriQueries.selectArticleById(id).executeAsOne().source_type)
        assertTrue(locator.facts(url).articles.isEmpty())
    }

    @Test
    fun favoriteOnlyLinkIsNotPresentedAsAnOpenableArticle() = database { driver, _ ->
        val url = "https://favorite.example.net/b"
        driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
            "VALUES (1, 'x', 'one', 'One', 0, 0)", 0)
        driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, canonical_url, title, " +
            "favorited_at, first_seen_at, last_seen_at, created_at, updated_at) " +
            "VALUES (1, 'x', 'fav', '$url', '收藏里的私密标题', 5, 0, 0, 0, 0)", 0)

        val facts = AssistantLinkLocator(driver, AssistantPrivacyRepository(driver)).facts("这个 " + url + " 在哪")
        assertFalse(facts.text.contains("收藏里的私密标题"), "未获授权的收藏内容不得进入上下文：" + facts.text)
        assertFalse(facts.text.contains("favorite/"), facts.text)
        assertFalse(facts.text.contains("article/"), facts.text)
        assertTrue(facts.text.contains("未获云端授权"), facts.text)
        assertTrue(facts.articles.isEmpty())
    }

    @Test
    fun queuedDetectionUsesTheExactTaskIdentity() = database { driver, _ ->
        driver.execute(null, "INSERT INTO async_task(type,status,payload_json,unique_key,created_at,updated_at) " +
            "VALUES ('save_article','queued','{}','save_article:https://example.com/state-of-ai/2026',0,0)", 0)
        val locator = AssistantLinkLocator(driver, AssistantPrivacyRepository(driver))

        val prefix = locator.facts("https://example.com/state-of-ai")
        assertFalse(prefix.text.contains("正在后台保存"), "前缀 URL 不能误报排队：" + prefix.text)
        val exact = locator.facts("https://example.com/state-of-ai/2026")
        assertTrue(exact.text.contains("正在后台保存"), exact.text)
    }

    @Test
    fun unknownLinkNeverClaimsTheArticleDoesNotExist() = database { driver, _ ->
        val facts = AssistantLinkLocator(driver, AssistantPrivacyRepository(driver)).facts("https://unknown.example.net/a")
        assertTrue(facts.text.contains("不能据此断言文章不存在"), facts.text)
        assertFalse(facts.text.contains("unknown.example.net"), facts.text)
        assertTrue(facts.articles.isEmpty())
    }

    @Test
    fun followUpReferencesAreRevalidatedAgainstTheCurrentDatabase() = database { driver, db ->
        val turns = AssistantTurnRepository(driver)
        val store = AssistantStore(driver)
        val privacy = AssistantPrivacyRepository(driver)
        val articles = ArticleRepository(db)
        val kept = articles.insert(url = "https://example.com/kept", title = "保留的文章", status = "completed")
        val deleted = articles.insert(url = "https://example.com/deleted", title = "已删除文章", status = "completed")
        val protectedId = protectedRemoteArticle(driver, db, "https://example.com/protected", "受限文章 琥珀88")
        val first = turns.accept("session-a", "c1", "第一轮", 1_000, "Asia/Shanghai")
        val second = turns.accept("session-a", "c2", "追问", 2_000, "Asia/Shanghai")
        listOf(kept, deleted, protectedId).forEach { id ->
            store.exec("INSERT INTO assistant_reference(turn_id,source_type,source_id,title) VALUES(?,?,?,?)",
                first.id, "article", id.toString(), "快照里的旧标题")
        }
        driver.execute(null, "DELETE FROM article WHERE id=$deleted", 0)
        driver.execute(null, "UPDATE article SET title='当前标题' WHERE id=$kept", 0)

        val cited = recentTurnReferences(store, privacy, "session-a", second.id)
        assertEquals(listOf("article/$kept"), cited.map { it.source + "/" + it.id })
        assertEquals("当前标题", cited.single().title, "必须使用当前有效对象的标题，而不是快照")
        assertFalse(cited.any { it.title.contains("快照里的旧标题") })

        privacy.exclude("article", kept.toString())
        assertTrue(recentTurnReferences(store, privacy, "session-a", second.id).isEmpty())
    }
}
