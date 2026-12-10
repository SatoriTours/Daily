package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.ChatConversationRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantModelVisibility
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Origin stays denied through adoption/stars/mapping changes; old replies never re-enter a model. */
class AssistantOriginAndHistoryTest {
    private fun protectedHot(path: (ArticleRepository, Long) -> Unit): Pair<JdbcSqliteDriver, Long> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DailySatoriDatabase.Schema.create(driver)
        val db = DailySatoriDatabase(driver)
        val repo = ArticleRepository(db)
        val id = repo.insert(url = "https://example.com/hot-nolink", title = "热榜 琥珀77", aiContent = "摘要",
            status = "completed")
        path(repo, id)
        return driver to id
    }

    @Test
    fun remoteOriginWithoutAnyMappingStaysLocalAfterAdoption() = runBlocking {
        val (driver, id) = protectedHot { repo, id -> repo.markRemoteNewsOrigin(id) }
        driver.use {
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            // Adopting into 我的文章 must not wash the decision; no sync mapping exists at all.
            repo.recordManualIntake("https://example.com/hot-nolink")
            assertEquals("manual", repo.getById(id)?.source_type)
            val gateway = AssistantDataGateway(driver)
            assertEquals("not_found", gateway.read("article", id.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("琥珀77").jsonObject["rows"]!!.jsonArray.isEmpty())
            // Stars and mappings stay irrelevant to the model decision.
            db.dailySatoriQueries.markArticleFavoriteById(1L, id)
            assertTrue(gateway.search("琥珀77").jsonObject["rows"]!!.jsonArray.isEmpty())
            // Local list membership is unaffected: the user still owns and opens this row.
            assertTrue(repo.getCardsSync(searchQuery = "琥珀77").any { it.id == id })
        }
    }

    @Test
    fun hotBoardOriginWithNoBriefingLinkStaysLocalAfterAdoption() = runBlocking {
        val (driver, id) = protectedHot { repo, id -> repo.markHotNewsOrigin(id) }
        driver.use {
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            repo.recordManualIntake("https://example.com/hot-nolink")
            val gateway = AssistantDataGateway(driver)
            assertEquals("not_found", gateway.read("article", id.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("琥珀77").jsonObject["rows"]!!.jsonArray.isEmpty())
            assertTrue(repo.getCardsSync(searchQuery = "琥珀77").any { it.id == id }, "本机仍可见")
        }
    }

    @Test
    fun legacyReplyStaysReadableLocallyButNeverEntersModelContexts() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val chats = ChatConversationRepository(db)
            val store = AssistantStore(driver)
            val privacy = AssistantPrivacyRepository(driver)
            fun assistantMessage(sessionId: String, text: String, at: Long): Long {
                chats.insert(sessionId, "assistant", text, createdAt = at)
                return db.dailySatoriQueries.selectLastInsertedChatId().executeAsOne()
            }
            val legacyUser = chats.acceptUserInput("s", "旧提问 琥珀88")
            val legacyReply = assistantMessage("s", "旧回答含受限标题 琥珀88", 2)
            chats.acceptUserInput("s", "第二轮提问")
            val newReply = assistantMessage("s", "新回答", 4)
            val newTurn = AssistantTurnRepository(driver).accept("s", "new", "新会话提问", 5L, "UTC")
            store.exec("UPDATE assistant_turn SET response_message_id=?, response_policy_version=? WHERE id=?",
                newReply, com.dailysatori.service.assistant.data.AssistantModelVisibility.POLICY_VERSION, newTurn.id)

            // Local UI keeps every message, including legacy replies.
            assertEquals(5, chats.getBySession("s").size)

            // Model-facing history drops replies whose policy revision is unknown.
            val history = privacy.history("s").map { it.content }
            assertTrue(history.none { it.contains("旧回答含受限标题") }, history.toString())
            assertTrue(history.any { it.contains("旧提问") }, "用户原话仍可作为上下文")
            assertTrue(history.any { it.contains("新回答") }, "本轮策略产出的回答可以复用")

            // Gateway chat reads follow the same single owner.
            val gateway = AssistantDataGateway(driver)
            assertEquals("not_found", gateway.read("chat", legacyReply.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("受限标题").jsonObject["rows"]!!.jsonArray.isEmpty())
            assertEquals(JsonPrimitive(true), gateway.read("chat", legacyUser.toString())["ok"])
            assertEquals(JsonPrimitive(true), gateway.read("chat", newReply.toString())["ok"])
            assertTrue(AssistantModelVisibility.sourceVisible(driver, "chat", newReply.toString()))
            assertFalse(AssistantModelVisibility.sourceVisible(driver, "chat", legacyReply.toString()))
            assertTrue(legacyUser > 0)
        }
    }

    @Test
    fun modelReadDoesNotReleaseMetadataAsABody() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val id = ArticleRepository(db).insert(url = "https://example.com/metadata-only", title = "元信息文章",
                status = "completed")
            driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/metadata-only\n" +
                "Comments URL: https://news.example.com/item?id=9\nPoints: 523 # Comments: 173' WHERE id=$id", 0)
            val body = AssistantDataGateway(driver).read("article", id.toString())
            assertEquals(JsonPrimitive(true), body["ok"])
            assertEquals("", body["content"]!!.jsonPrimitive.content, "元信息不能作为正文放行给模型")

            driver.execute(null, "UPDATE article SET original_markdown_content='Article URL: https://example.com/metadata-only\n\n" +
                "真正的正文段落。' WHERE id=$id", 0)
            val real = AssistantDataGateway(driver).read("article", id.toString())
            assertTrue(real["content"]!!.jsonPrimitive.content.contains("真正的正文段落"), "元信息后有正文仍可读")

            // Column precedence: a metadata-only AI markdown must not shadow the real original column.
            driver.execute(null, "UPDATE article SET original_markdown_content='原文里的真正正文。', " +
                "ai_markdown_content='Article URL: https://example.com/metadata-only\nPoints: 9 # Comments: 2' WHERE id=$id", 0)
            val swapped = AssistantDataGateway(driver).read("article", id.toString())
            assertEquals("原文里的真正正文。", swapped["content"]!!.jsonPrimitive.content,
                "读取必须按列取第一个可用正文，而不是被元信息列挡住")

            // Bare URL only is not a body either.
            driver.execute(null, "UPDATE article SET original_markdown_content='https://example.com/metadata-only', " +
                "ai_markdown_content='', ai_content='' WHERE id=$id", 0)
            val bare = AssistantDataGateway(driver).read("article", id.toString())
            assertEquals("", bare["content"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), bare["metadata_only"])
        }
    }

    @Test
    fun importedFavoriteBodyAndProvenanceAreWrittenTogetherAndSurviveMappingLoss() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val items = com.dailysatori.data.repository.ExternalFavoriteItemRepository(db)
            val articles = ArticleRepository(db)
            val importer = com.dailysatori.service.externalfavorites.ExternalFavoriteImporter(items, articles)
            driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
                "VALUES (1,'x','one','One',0,0)", 0)
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, canonical_url, title, text, " +
                "first_seen_at, last_seen_at, created_at, updated_at) " +
                "VALUES (1,'x','fav-1','https://example.com/imported-story','导入文章','导入正文',0,0,0,0)", 0)

            assertEquals(1, importer.importPending())
            val article = requireNotNull(articles.getByUrl("https://example.com/imported-story"))
            assertEquals(1L, db.dailySatoriQueries.selectArticleById(article.id).executeAsOne().origin_cloud_denied,
                "正文写入与来源标记必须同时落库")
            val gateway = AssistantDataGateway(driver)
            assertEquals("not_found", gateway.read("article", article.id.toString()).jsonObject["error"]!!.jsonPrimitive.content)

            // Losing the association must not re-open the body.
            driver.execute(null, "UPDATE external_favorite_item SET article_id=NULL", 0)
            assertEquals("not_found", gateway.read("article", article.id.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            driver.execute(null, "DELETE FROM external_favorite_item", 0)
            assertEquals("not_found", gateway.read("article", article.id.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("导入正文").jsonObject["rows"]!!.jsonArray.isEmpty())

            // Re-importing the same link reuses the row instead of copying it.
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, canonical_url, title, text, " +
                "first_seen_at, last_seen_at, created_at, updated_at) " +
                "VALUES (1,'x','fav-2','https://example.com/imported-story','导入文章','导入正文',0,0,0,0)", 0)
            importer.importPending()
            assertEquals(1, AssistantStore(driver).rows(
                "SELECT 1 FROM article WHERE url='https://example.com/imported-story'") { 1 }.size)
        }
    }

    @Test
    fun excludedArticleLeaksNothingEvenOnAFreshExactUrlLookup() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val id = ArticleRepository(db).insert(url = "https://example.com/excluded", title = "排除哨兵88",
                aiContent = "正文", status = "completed")
            AssistantPrivacyRepository(driver).exclude("article", id.toString())

            val locator = AssistantLinkLocator(driver, AssistantPrivacyRepository(driver))
            val facts = locator.facts("https://example.com/excluded 这个我存了吗")
            assertFalse(facts.text.contains("排除哨兵88"), facts.text)
            assertFalse(facts.text.contains("article/$id"), facts.text)
            assertFalse(facts.text.contains("未获云端授权"), "排除项不能经受保护分支暴露存在：" + facts.text)
            assertTrue(facts.articles.isEmpty())

            val gateway = AssistantDataGateway(driver)
            assertEquals("not_found", gateway.read("article", id.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertTrue(gateway.search("排除哨兵").jsonObject["rows"]!!.jsonArray.isEmpty())
        }
    }

    @Test
    fun replyIsNotReplayedOnceItsSourceIsRevoked() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val id = ArticleRepository(db).insert(url = "https://example.com/linked", title = "来源文章", status = "completed")
            val chats = ChatConversationRepository(db)
            val store = AssistantStore(driver)
            val turns = AssistantTurnRepository(driver)
            val privacy = AssistantPrivacyRepository(driver)
            fun reply(sessionId: String, clientId: String, text: String, refArticle: Long?): Long {
                val turn = turns.accept(sessionId, clientId, "问 " + clientId, 1L, "UTC")
                chats.insert(sessionId, "assistant", text, createdAt = 2)
                val responseId = db.dailySatoriQueries.selectLastInsertedChatId().executeAsOne()
                store.exec("UPDATE assistant_turn SET response_message_id=?, response_policy_version=? WHERE id=?",
                    responseId, AssistantModelVisibility.POLICY_VERSION, turn.id)
                if (refArticle != null) store.exec(
                    "INSERT INTO assistant_reference(turn_id,source_type,source_id,title) VALUES(?,?,?,?)",
                    turn.id, "article", refArticle.toString(), "来源文章")
                return responseId
            }
            val linkedReply = reply("s", "r1", "这篇可以打开", id)
            val plainReply = reply("s", "r2", "普通回答", null)

            assertTrue(privacy.history("s").map { it.content }.containsAll(listOf("这篇可以打开", "普通回答")))

            privacy.exclude("article", id.toString())
            val history = privacy.history("s").map { it.content }
            assertFalse(history.contains("这篇可以打开"), "来源被撤回后不得重放答复：" + history)
            assertTrue(history.contains("普通回答"), "没有引用依赖的答复保持可重放")
            val gateway = AssistantDataGateway(driver)
            assertEquals("not_found", gateway.read("chat", linkedReply.toString()).jsonObject["error"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(true), gateway.read("chat", plainReply.toString())["ok"])
        }
    }

    @Test
    fun allowedArticleWithoutBodyIsReportedAsHavingNoReadableBody() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val id = ArticleRepository(db).insert(url = "https://example.com/empty-body", title = "只有标题", status = "completed")
            val gateway = AssistantDataGateway(driver)
            val body = gateway.read("article", id.toString())
            assertEquals(JsonPrimitive(true), body["ok"], "文章存在，只是没有正文")
            assertEquals("", body["content"]!!.jsonPrimitive.content)
            assertEquals(JsonPrimitive(false), body["has_more"])
        }
    }

    @Test
    fun migrationMarksOnlyProvableOriginsAndKeepsEverythingElseUsable() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            // Raw SQL only: the fixture must be a real v65 shape, without the two new columns.
            fun insertArticle(title: String, url: String, sourceType: String): Long {
                driver.execute(null, "INSERT INTO article(title,url,source_type,status,created_at,updated_at) " +
                    "VALUES (?,?,?,'completed',1,1)", 3) {
                    bindString(0, title); bindString(1, url); bindString(2, sourceType)
                }
                return db.dailySatoriQueries.selectLastInsertedArticleId().executeAsOne()
            }
            val remote = insertArticle("远程无映射", "https://example.com/remote", "remote_news")
            val mapped = insertArticle("收藏映射", "https://example.com/mapped", "local")
            val plain = insertArticle("本地旧文章", "https://example.com/plain", "manual")
            driver.execute(null, "INSERT INTO external_favorite_source(id, provider, account_id, display_name, created_at, updated_at) " +
                "VALUES (1,'x','one','One',0,0)", 0)
            driver.execute(null, "INSERT INTO external_favorite_item(source_id, provider, external_id, article_id, " +
                "favorited_at, first_seen_at, last_seen_at, created_at, updated_at) VALUES (1,'x','f',$mapped,5,0,0,0,0)", 0)
            driver.execute(null, "INSERT INTO assistant_session(id,created_at) VALUES ('legacy',1)", 0)
            driver.execute(null, "INSERT INTO chat_conversation(session_id,role,content,created_at) " +
                "VALUES ('legacy','user','旧提问',1),('legacy','assistant','旧回答',2)", 0)
            driver.execute(null, "INSERT INTO async_task(type,status,payload_json,created_at,updated_at) VALUES ('assistant_turn','succeeded','{}',1,1)", 0)
            driver.execute(null, "INSERT INTO assistant_turn(id,session_id,client_message_id,task_id,received_at,time_zone_id) " +
                "VALUES ((SELECT id FROM chat_conversation WHERE role='user' LIMIT 1),'legacy','c1',(SELECT id FROM async_task LIMIT 1),1,'UTC')", 0)
            driver.execute(null, "ALTER TABLE article DROP COLUMN origin_cloud_denied", 0)
            driver.execute(null, "ALTER TABLE assistant_turn DROP COLUMN response_policy_version", 0)
            com.dailysatori.data.repository.SettingRepository(db)
                .upsert(com.dailysatori.config.SettingKeys.schemaVersion, "65")

            com.dailysatori.service.migration.DatabaseMigration(driver,
                com.dailysatori.data.repository.SettingRepository(db)).runMigrations()

            assertEquals(1L, db.dailySatoriQueries.selectArticleById(remote).executeAsOne().origin_cloud_denied)
            assertEquals(1L, db.dailySatoriQueries.selectArticleById(mapped).executeAsOne().origin_cloud_denied)
            assertEquals(0L, db.dailySatoriQueries.selectArticleById(plain).executeAsOne().origin_cloud_denied,
                "无法证明的旧本地文章保持原有可用性")
            assertEquals("0", AssistantStore(driver).text("SELECT response_policy_version FROM assistant_turn LIMIT 1"))
            assertEquals(2, AssistantStore(driver).rows("SELECT 1 FROM chat_conversation") { 1 }.size)
            assertTrue(ArticleRepository(db).getCardsSync(searchQuery = "本地旧文章").any { it.id == plain },
                "本地可见性不变")
        }
    }

    @Test
    fun protectedArticleInSelectedContextNeverEntersThePrompt() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val repo = ArticleRepository(db)
            val id = repo.insert(url = "https://example.com/protected", title = "受限 琥珀66", aiContent = "正文",
                status = "completed")
            repo.markRemoteNewsOrigin(id)
            val turns = AssistantTurnRepository(driver)
            val turn = turns.accept("ctx", "c1", "看看这篇", 1L, "UTC")
            val context = com.dailysatori.service.diary.DiaryThoughtChatContext(
                prompt = "用户在 App 内选中了文章",
                references = listOf(com.dailysatori.service.mcp.McpSearchResult(
                    id = id, type = "article", title = "受限 琥珀66", summary = null, createdAt = null)),
            )
            AssistantInputContext(driver).capture(turn.id, context)
            assertEquals("", AssistantInputContext(driver).prompt(turn.id), "受限来源不得进入选中快照")
            assertTrue(AssistantStore(driver).rows("SELECT 1 FROM assistant_reference WHERE turn_id=?", turn.id) { 1 }.isEmpty())
        }
    }
}
