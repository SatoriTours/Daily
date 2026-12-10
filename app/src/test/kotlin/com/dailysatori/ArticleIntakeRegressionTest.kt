package com.dailysatori

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.ImageRepository
import com.dailysatori.data.repository.TagRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.core.task.SaveArticleTaskHandler
import com.dailysatori.core.task.saveArticleTaskPayloadJson
import com.dailysatori.platform.FileManager
import com.dailysatori.platform.WebViewLoader
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.asynctask.*
import com.dailysatori.service.externalfavorites.XBookmarksConnector
import com.dailysatori.service.parser.WebpageParserService
import com.dailysatori.service.security.SecretValueCipher
import com.dailysatori.ui.feature.article.articleProcessingCardMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArticleIntakeRegressionTest {
    @Test fun articleListDoesNotReadEntireBodiesAndStillObservesNewSaves() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val body = "长文章正文".repeat(500_000)
            val id = repo.insert(title = "长文章", url = "https://example.com/large",
                aiContent = body, aiMarkdownContent = body)
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent(body, 1L, id)
            val card = repo.getCards().first().single()
            assertTrue(card.ai_content.orEmpty().length <= 512, "列表只需要摘要预览")
            assertTrue(card.ai_markdown_content.orEmpty().length <= 512, "正文不应进入列表游标")
            assertNull(card.original_markdown_content)
            assertEquals(body, repo.getById(id)?.ai_markdown_content, "详情必须保留完整正文")
            val pending = repo.insert(url = "https://example.com/new", status = "pending")
            assertTrue(repo.getCards().first().any { it.id == pending })
        }
    }

    @Test fun cardQueriesKeepLocalFavoriteTagAndFullTextSearchSemantics() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val local = repo.insert(url = "https://example.com/local", title = "本地标题",
                aiContent = "预览".repeat(300) + "正文深处的检索词")
            val remote = repo.insert(url = "https://example.com/remote", title = "远程", isFavorite = 1)
            db.dailySatoriQueries.updateArticleSourceType("remote_news", 1L, remote)
            val tags = TagRepository(db)
            tags.setTagsForArticle(remote, listOf("测试标签"))
            val tagId = tags.getByName("测试标签")!!.id
            assertEquals(listOf(local), repo.getCardsSync().map { it.id })
            assertEquals(listOf(remote), repo.getCardsSync(favoritesOnly = true).map { it.id })
            assertEquals(listOf(remote), repo.getCardsSync(tagId = tagId).map { it.id })
            assertEquals(listOf(local), repo.getCardsSync(searchQuery = "正文深处的检索词").map { it.id })
            assertEquals(listOf(local), repo.getCardsSync(searchQuery = "本地标题").map { it.id })
        }
    }


    @Test fun duplicateLinkInAnotherSourceIsExplainedAndAdoptedWithoutRefetch() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val url = "https://example.com/state-of-the-art-2026"
            val id = repo.insert(url = url, title = "简报里的同一篇文章", aiContent = "简报摘要",
                status = "completed")
            db.dailySatoriQueries.updateArticleSourceType("remote_news", 1L, id)
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent("保留下来的原始正文", 1L, id)
            // The record owns the link but is not listed under 我的文章.
            assertTrue(repo.getCardsSync().none { it.id == id })
            val match = assertNotNull(repo.findIntakeMatch(url + "/"))
            assertEquals(id, match.id)
            assertFalse(match.inMyArticles)
            assertEquals("远程新闻", match.originLabel)
            assertTrue(match.hasBody)
            // Keyword and pasted-URL search find it across scopes, while 收藏 still shows nothing.
            assertEquals(listOf(id), repo.searchArticleMatches("简报里", 10).map { it.id })
            assertEquals(listOf(id), repo.searchArticleMatches(url + "/", 10).map { it.id })
            assertTrue(repo.getCardsSync(searchQuery = url + "/", favoritesOnly = true).isEmpty())
            // Explicit save reuses the same row: original data kept, no second article, now listed.
            val adopted = assertNotNull(repo.adoptIntakeIntoMyArticles(url))
            assertEquals(id, adopted.id)
            assertTrue(adopted.inMyArticles)
            assertEquals(1, repo.getCardsSync().size)
            assertEquals(listOf(id), repo.getCardsSync().map { it.id })
            assertEquals("保留下来的原始正文", repo.getById(id)?.original_markdown_content)
            assertEquals("简报摘要", repo.getById(id)?.ai_content)
            assertEquals("completed", repo.getById(id)?.status)
        }
    }

    @Test fun pastedUrlMatchesNormalizedArticleUrlEvenInsideShareText() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val url = "https://example.com/state-of-ai/2026"
            val id = repo.insert(url = url, title = "与网址无关的标题", aiContent = "正文里没有网址",
                status = "completed")
            // The URL is normally absent from title and body, so only the normalized URL can match it.
            assertEquals(listOf(id), repo.getCardsSync(searchQuery = url).map { it.id })
            assertEquals(listOf(id), repo.getCardsSync(searchQuery = url + "/").map { it.id })
            assertEquals(listOf(id), repo.getCardsSync(searchQuery = "就是这个链接的 " + url + " 我准备保存的时候提示我链接已经存在").map { it.id })
            assertTrue(repo.getCardsSync(favoritesOnly = true, searchQuery = url).isEmpty(),
                "收藏范围不应收录非收藏文章")
            // The active scope owns its own results: 收藏 can discover a non-favorite article, while the
            // default scope must not repeat a row it already lists.
            assertEquals(listOf(id), repo.searchArticleMatches(url, 10, favoritesOnly = true).map { it.id })
            assertTrue(repo.searchArticleMatches(url, 10).isEmpty())
            assertTrue(repo.getCardsSync(searchQuery = "别的关键词").isEmpty())
            assertTrue(repo.searchArticleMatches("", 10).isEmpty(), "空查询不产生命中")
        }
    }

    @Test fun unstarredArticleWithAFavoriteMappingStaysInTheFavoritesScope() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val mapped = repo.insert(url = "https://example.com/mapped", title = "取消星标仍映射", isFavorite = 0)
            val starred = repo.insert(url = "https://example.com/starred", title = "仍然星标", isFavorite = 1)
            driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
                "VALUES (1, 'x', 'one', 'One', 0, 0)", 0)
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, article_id, " +
                "favorited_at, first_seen_at, last_seen_at, created_at, updated_at) " +
                "VALUES (1, 'x', 'fav', $mapped, 5, 0, 0, 0, 0)", 0)

            // 收藏范围仍以星标为准（列表与搜索一致）。
            assertEquals(listOf(starred), repo.getCardsSync(favoritesOnly = true).map { it.id })
            assertEquals(listOf(starred), repo.getCardsSync(favoritesOnly = true, searchQuery = "仍然星标").map { it.id })
            // 取消星标但仍保留映射的文章不能同时在收藏和补充范围消失：它由补充范围给出，可点开。
            assertTrue(repo.getCardsSync(favoritesOnly = true, searchQuery = "映射").isEmpty())
            assertEquals(listOf(mapped),
                repo.searchArticleMatches("取消星标", limit = 5, favoritesOnly = true).map { it.id })
            // 星标行不重复出现在补充范围。
            assertTrue(repo.searchArticleMatches("仍然星标", limit = 5, favoritesOnly = true).isEmpty())
        }
    }

    @Test fun crossScopeSearchExcludesTheActiveScopeBeforeApplyingTheLimit() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            // 25 newer in-scope favorites would consume any "fetch 25 then filter" window.
            val favorites = (1..25).map { i ->
                repo.insert(url = "https://example.com/fav-$i", title = "共同词 收藏 $i", isFavorite = 1)
            }
            val outside = repo.insert(url = "https://example.com/outside", title = "共同词 范围外", isFavorite = 0)

            assertEquals(listOf(outside), repo.searchArticleMatches("共同词", limit = 5, favoritesOnly = true).map { it.id },
                "当前范围必须在 SQL 内先排除，才应用 limit")
            assertEquals(listOf(outside), repo.searchArticleMatches("共同词", limit = 1, favoritesOnly = true).map { it.id })
            assertTrue(outside !in favorites)
            assertTrue(favorites.none { it in repo.searchArticleMatches("共同词", limit = 5, favoritesOnly = true).map { hit -> hit.id } })
        }
    }

    @Test fun favoriteOnlyLinkIsLocatedWithoutCreatingAnArticle() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val url = "https://example.com/favorite-only"
            driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
                "VALUES (1, 'x', 'one', 'One', 0, 0)", 0)
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, canonical_url, title, " +
                "favorited_at, first_seen_at, last_seen_at, created_at, updated_at) VALUES (1, 'x', 'fav', '$url', '收藏里的文章', 5, 0, 0, 0, 0)", 0)
            assertNull(repo.findIntakeMatch(url))
            val favorite = assertNotNull(repo.findFavoriteLinkMatch(url + "/"))
            assertEquals("收藏里的文章", favorite.title)
            assertEquals(1L, favorite.sourceId)
            assertTrue(repo.getCardsSync().isEmpty(), "只存在于收藏的链接不应伪造本机文章")
        }
    }

    @Test fun normalizedIntakeCreatesOneImmediatePlaceholderAndDoesNotResetActiveProcessing() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val repo = ArticleRepository(DailySatoriDatabase(driver))
            val id = repo.createPendingFromUrl(" https://example.com/a/ ")
            assertEquals(id, repo.findIntakeArticle("https://example.com/a")?.id)
            assertEquals(id, repo.createPendingFromUrl("https://example.com/a"))
            repo.updateStatus(id, "aiProcessing")
            repo.createPendingFromUrl("https://example.com/a/")
            assertEquals("aiProcessing", repo.getById(id)?.status)
            repo.updateStatus(id, "error")
            repo.createPendingFromUrl("https://example.com/a")
            assertEquals("pending", repo.getById(id)?.status)
            assertEquals(1, repo.getCardsSync().size)
        }
    }

    @Test fun scopedCardSearchKeepsFavoriteTimeOrderAndDoesNotLeakOtherSources() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val first = repo.insert(url = "https://example.com/first", title = "共同检索词 第一篇")
            val second = repo.insert(url = "https://example.com/second", title = "共同检索词 第二篇")
            val other = repo.insert(url = "https://example.com/other", title = "共同检索词 其他来源")
            driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
                "VALUES (1, 'x', 'one', 'One', 0, 0), (2, 'x', 'two', 'Two', 0, 0)", 0)
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, article_id, " +
                "favorited_at, first_seen_at, last_seen_at, created_at, updated_at) VALUES " +
                "(1, 'x', 'first', $first, 100, 0, 0, 0, 0), " +
                "(1, 'x', 'second', $second, 200, 0, 0, 0, 0), " +
                "(2, 'x', 'other', $other, 300, 0, 0, 0, 0)", 0)
            assertEquals(listOf(second, first), repo.getCardsSync(sourceId = 1).map { it.id })
            assertEquals(listOf(second, first), repo.getCardsSync(searchQuery = "共同检索词", sourceId = 1).map { it.id })
            assertEquals(listOf(other), repo.getCardsSync(sourceId = 2).map { it.id })
        }
    }

    @Test fun saveTaskPausesAtMissingArticleAiConfigurationAndDoesNotRetry() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val tasks = AsyncTaskRepository(db)
            val url = "https://example.com/paused"
            val id = articles.createPendingFromUrl(url)
            val original = "# 测试文章\n" + "这是保存下来的原始正文，需要后台整理。".repeat(20)
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent(original, 1L, id)
            HttpClient(MockEngine { error("缺少文章 AI 配置时不应访问网络") }).use { client ->
                val parser = WebpageParserService(articles, TagRepository(db), ImageRepository(db),
                    AiService(client), AiConfigService(AIConfigRepository(db)), WebViewLoader(), FileManager(),
                    client, ExternalFavoriteSourceRepository(db), XBookmarksConnector(),
                    settingRepo = com.dailysatori.data.repository.SettingRepository(db))
                val taskId = tasks.enqueue("save_article", saveArticleTaskPayloadJson(url),
                    uniqueKey = "save_article:$url", maxAttempts = 2)
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(SaveArticleTaskHandler(parser, tasks))))
                assertEquals(AsyncTaskRunOutcome.Succeeded, runner.run(taskId), "缺配置不是可重试的瞬时失败")
                val saved = assertNotNull(articles.getById(id))
                assertEquals("paused_configuration", saved.status)
                assertEquals(original, saved.original_markdown_content)
                assertEquals(original, saved.ai_markdown_content)
                assertNull(saved.ai_content)
                assertNull(articleProcessingCardMessage("paused_configuration"), "不能继续显示等待自动重试")
                assertEquals("succeeded", tasks.getById(taskId)?.status)
            }
        }
    }

    @Test fun saveTaskKeepsRetryVisibleAndOnlyMarksFinalFailure() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val articles = ArticleRepository(db)
            val tasks = AsyncTaskRepository(db)
            val url = "https://example.com/retry"
            val id = articles.createPendingFromUrl(url)
            val original = "# 测试文章\n" + "这是保存下来的原始正文，需要后台整理。".repeat(20)
            db.dailySatoriQueries.updateArticleOriginalMarkdownContent(original, 1L, id)
            AIConfigRepository(db).insert("deepseek", "https://example.com/v1", "test-key", "deepseek-flash", isDefault = 1)
            HttpClient(MockEngine { error("模拟瞬时网络故障") }).use { client ->
                val parser = WebpageParserService(articles, TagRepository(db), ImageRepository(db),
                    AiService(client), AiConfigService(AIConfigRepository(db)), WebViewLoader(), FileManager(),
                    client, ExternalFavoriteSourceRepository(db), XBookmarksConnector(),
                    settingRepo = com.dailysatori.data.repository.SettingRepository(db))
                val taskId = tasks.enqueue("save_article", saveArticleTaskPayloadJson(url),
                    uniqueKey = "save_article:$url", maxAttempts = 2)
                val runner = AsyncTaskRunner(tasks, AsyncTaskHandlerRegistry(listOf(SaveArticleTaskHandler(parser, tasks))))
                assertTrue(articles.getRecoverableForProcessingSync().isEmpty(), "后台恢复不能抢占已有保存任务")
                assertEquals(AsyncTaskRunOutcome.RetryScheduled, runner.run(taskId))
                assertEquals("retrying", articles.getById(id)?.status)
                assertNull(articles.getById(id)?.ai_content, "重试中的错误不应伪装为文章摘要")
                assertEquals("等待自动重试...", articleProcessingCardMessage("retrying"))
                driver.execute(null, "UPDATE async_task SET run_after_ms = 0 WHERE id = $taskId", 0)
                assertEquals(AsyncTaskRunOutcome.Failed, runner.run(taskId))
                assertEquals("error", articles.getById(id)?.status)
                assertNull(articles.getById(id)?.ai_content, "最终错误也不能存成正文或成功摘要")
                assertEquals("failed", tasks.getById(taskId)?.status)
            }
        }
    }
}
