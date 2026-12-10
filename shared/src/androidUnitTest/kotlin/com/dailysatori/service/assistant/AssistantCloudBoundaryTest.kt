package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Model-facing article/favorite paths share the briefing provenance gate. */
class AssistantCloudBoundaryTest {
    private fun protected(driver: app.cash.sqldelight.db.SqlDriver, url: String, title: String): Long {
        val db = DailySatoriDatabase(driver)
        val id = ArticleRepository(db).insert(url = url, title = title, aiContent = "受限摘要", status = "completed")
        driver.execute(null, "UPDATE article SET source_type='remote_news' WHERE id=$id", 0)
        driver.execute(null, "INSERT INTO remote_news_source(id,name,base_url,api_token,created_at,updated_at) " +
            "VALUES (1,'src','https://feed.example.net','secret',0,0)", 0)
        driver.execute(null, "INSERT INTO remote_article_sync_item(remote_source_id,remote_article_id,article_id,url,source_date," +
            "first_seen_at,last_seen_at) VALUES (1,9,$id,'$url','2026-01-01',0,0)", 0)
        return id
    }

    @Test
    fun articleReadsAndSearchSkipProtectedOriginsAndAdoptionDoesNotWashThem() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val shareable = articles.insert(url = "https://example.com/public", title = "公开 琥珀01", aiContent = "公开正文", status = "completed")
            driver.execute(null, "UPDATE article SET original_markdown_content='公开正文内容' WHERE id=$shareable", 0)
            val protectedId = protected(driver, "https://example.com/protected", "受限 琥珀02")
            driver.execute(null, "UPDATE article SET original_markdown_content='受限正文内容' WHERE id=$protectedId", 0)
            val gateway = AssistantDataGateway(driver)

            assertTrue(gateway.read("article", shareable.toString()).toString().contains("公开正文内容"))
            assertEquals("not_found", gateway.read("article", protectedId.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            val rows = gateway.search("琥珀").jsonObject["rows"]!!.jsonArray
            assertEquals(listOf(shareable.toString()), rows.map { it.jsonObject["id"]!!.jsonPrimitive.content })

            // Adoption into 我的文章 keeps the provenance marker, so the record stays out of the cloud context.
            articles.recordManualIntake("https://example.com/protected")
            assertEquals("manual", articles.getById(protectedId)?.source_type)
            assertEquals("not_found", gateway.read("article", protectedId.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("受限").jsonObject["rows"]!!.jsonArray.isEmpty())
        }
    }

    @Test
    fun authenticatedFavoritesAreNotAModelDataSource() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
                "VALUES (1, 'x', 'one', 'One', 0, 0)", 0)
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, canonical_url, title, text, " +
                "favorited_at, first_seen_at, last_seen_at, created_at, updated_at) " +
                "VALUES (1,'x','fav','https://favorite.example.net/a','私密收藏标题','私密正文',5,0,0,0,0)", 0)
            val gateway = AssistantDataGateway(driver)

            assertFalse(gateway.catalog().toString().contains("external_favorite_item"), "目录不应再宣传已拒绝的来源")
            assertEquals("not_found", gateway.read("external_favorite_item", "1").jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("私密收藏").jsonObject["rows"]!!.jsonArray.isEmpty())
            assertTrue(gateway.search("私密收藏", sources = listOf("external_favorite_item")).jsonObject["rows"]!!.jsonArray.isEmpty())
        }
    }
}
