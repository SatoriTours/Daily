package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.assistant.data.AssistantDataGateway
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import com.dailysatori.service.migration.DatabaseMigration
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.test.*

class AssistantEvidenceIndexTest {
    @Test fun holdoutAfterMaintenance() = fixture { db ->
        org.junit.Assume.assumeTrue(System.getenv("DAILY_ASSISTANT_BENCHMARK") == "1")
        val corpus = AssistantHoldoutCorpus
        corpus.populate(db.connection)
        drain(db)
        val data = AssistantDataGateway(db.connection)
        fun start(year: Int) = kotlinx.datetime.Instant.parse("$year-01-01T00:00:00Z").toEpochMilliseconds()
        for (q in corpus.questions.filter { it.follows == null }) {
            for (raw in listOf(true, false)) {
                val strategy = if (raw) "RAW" else "CUE"
                val range = q.year?.let { start(it) until start(it + 1) }
                val result = if (raw) data.search(q.question, corpus.allSources.split(" "), 5)
                    else data.search(q.cue, q.sources.split(" "), 5, range = range)
                val ids = result.getValue("rows").jsonArray.map { row -> row.jsonObject.getValue("reference").jsonPrimitive.content }
                assertFalse(ids.any { it in corpus.restricted } || corpus.canaries.any { it in result.toString() })
                val hit = q.expected.count { it in ids }
                println("READY $strategy ${q.code} $hit/${q.expected.size} first=${ids.firstOrNull() in q.expected} ids=$ids")
            }
        }
    }

    @Test fun sameScaleBeforeAndAfterMaintenance() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(System.getenv("DAILY_ASSISTANT_BENCHMARK") == "1")
        for (n in listOf(24,144,576)) {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                AssistantHoldoutBenchmark.measure(driver,n,"JDBC")
                AssistantFeatureBenchmark.measure(driver,n,"JDBC")
            }
        }
    }

    private suspend fun drain(db: AssistantStore): Int {
        val owner = AssistantFeatureIndex(db.connection)
        repeat(100) { i -> if (owner.processBatch() == 0) return i }
        error("maintenance did not converge")
    }

    private suspend fun AssistantDataGateway.matches(query: String, vararg names: String) =
        search(query, names.toList(), 10).getValue("rows").jsonArray.map { it.jsonObject }

    private fun fixture(block: suspend (AssistantStore) -> Unit) = runBlocking<Unit> {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { d ->
            DailySatoriDatabase.Schema.create(d)
            block(AssistantStore(d))
        }
    }

    @Test fun released66KeepsRowsAndCreatesOnlyEmptyDerivedStructures() = fixture { db ->
        val settings = SettingRepository(DailySatoriDatabase(db.connection))
        db.rows("SELECT type,name FROM sqlite_master WHERE name LIKE 'assistant_feature_%' ORDER BY type DESC") {
            it.getString(0)!! to it.getString(1)!!
        }.forEach { (kind, name) -> db.exec("DROP $kind IF EXISTS $name") }
        db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES (1,'原有正文',1,1)")
        settings.upsert("schema_version","66")
        DatabaseMigration(db.connection, settings).runMigrations()
        assertEquals(com.dailysatori.config.DatabaseConfig.currentSchemaVersion.toString(), settings.get("schema_version"))
        assertEquals("原有正文", db.text("SELECT content FROM diary"))
        assertEquals("0", db.text("SELECT COUNT(*) FROM assistant_feature_posting"))
        DatabaseMigration(db.connection, settings).runMigrations()
        assertTrue(drain(db) > 0)
        assertEquals("1", db.text("SELECT ready FROM assistant_feature_work WHERE source='diary'"))
        db.exec("UPDATE diary SET content='续写' WHERE id=1")
        assertEquals("1", db.text("SELECT COUNT(*) FROM assistant_feature_work WHERE source='diary'"))
        assertEquals("0", db.text("SELECT ready FROM assistant_feature_work WHERE source='diary'"))
    }

    @Test fun longTailAndOldRowsRequireBoundedIndexBeforeRecall() = fixture { db ->
        val longText = "树叶落在山坡上。".repeat(1200) + "长尾资料：难以入睡时放慢呼吸。"
        db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(1,?,1,1)", longText)
        repeat(104) { db.exec("INSERT INTO diary(content,created_at,updated_at) VALUES('普通记录',?,2)", it + 2) }
        val cold = AssistantDataGateway(db.connection)
        assertTrue(cold.search("失眠", listOf("diary")).getValue("rows").jsonArray.isEmpty())
        assertEquals("105", db.text("SELECT COUNT(*) FROM assistant_feature_work WHERE source='diary'"))
        assertEquals(1, AssistantFeatureIndex(db.connection).processBatch(1))
        assertEquals("1024", db.text("SELECT position FROM assistant_feature_work WHERE record_id='1'"))
        val batches = drain(db)
        val reopened = AssistantDataGateway(db.connection)
        val hit = reopened.matches("失眠", "diary").single()
        val offset = hit.getValue("offset").jsonPrimitive.int
        assertTrue(offset > 7000)
        val read = reopened.read("diary","1",offset).getValue("content").jsonPrimitive.content
        assertEquals(longText.drop(offset), read)
        assertEquals(0L, reopened.semanticBuilds)
        assertEquals(0, drain(db))
        val rows = db.text("SELECT COUNT(*) FROM assistant_feature_posting")
        db.exec("UPDATE diary SET content='内容替换' WHERE id=1")
        assertTrue(reopened.matches("失眠","diary").isEmpty())
        assertEquals("0", db.text("SELECT COUNT(*) FROM assistant_feature_posting"))
        val reindexed = drain(db)
        assertEquals(1, reindexed)
        println("INDEX old=105 resumedBatches=$batches offset=$offset features=$rows singleEditBatches=$reindexed")
    }

    @Test fun appOwnerResumesPendingWorkThenReceivesRealDiaryWrites() = fixture { db ->
        db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(1,'原先记录',1,1)")
        val scope = CoroutineScope(currentCoroutineContext())
        val owner = AssistantFeatureIndex(db.connection).start(scope)
        suspend fun ready() = withTimeout(5000) {
            while (db.text("SELECT ready FROM assistant_feature_work WHERE source='diary' AND record_id='1'") != "1") delay(40)
        }
        try {
            ready()
            DailySatoriDatabase(db.connection).dailySatoriQueries.updateDiary("续写，难以入睡", null, 2, 1)
            ready()
            assertEquals(1, AssistantDataGateway(db.connection).matches("失眠", "diary").size)
        } finally { owner.cancelAndJoin() }
    }

    @Test fun persistedAfterCloseAndRealReopen() = runBlocking<Unit> {
        val file = java.io.File.createTempFile("daily-index", ".sqlite")
        try {
            val url = "jdbc:sqlite:" + file.absolutePath
            JdbcSqliteDriver(url).use { d ->
                DailySatoriDatabase.Schema.create(d)
                val db = AssistantStore(d)
                db.exec("INSERT INTO diary(content,created_at,updated_at) VALUES(?,1,1)", "远".repeat(12000) + "入睡")
                drain(db)
            }
            JdbcSqliteDriver(url).use { d ->
                val data = AssistantDataGateway(d)
                assertTrue(data.matches("失眠","diary").single().getValue("offset").jsonPrimitive.int > 10000)
                assertEquals(0L, data.semanticBuilds)
                assertEquals(0, drain(AssistantStore(d)))
            }
        } finally { file.delete() }
    }

    @Test fun overlapTranslationAndRevocationStayBoundToCurrentVersion() = fixture { db ->
        val text = "灯".repeat(1023) + "养老金跨段"
        db.exec("INSERT INTO article(id,title,created_at,updated_at) VALUES(6,'资料',1,1)")
        db.exec("INSERT INTO article_ai_source(article_id,body_hash,body_kind) VALUES(6,'hash','original')")
        db.exec("INSERT INTO article_ai_result(body_hash,kind,version,target,markdown,partial) VALUES('hash','translation',1,'zh',?,0)",text)
        val data = AssistantDataGateway(db.connection)
        drain(db)
        val hit = data.matches("退休金","article").single()
        assertEquals("translation", hit.getValue("evidence").jsonPrimitive.content)
        assertTrue("养老金" in hit.getValue("snippet").jsonPrimitive.content)
        db.exec("UPDATE article_ai_result SET markdown='新译文：难以入睡' WHERE body_hash='hash'")
        assertTrue(data.matches("退休金","article").isEmpty())
        drain(db)
        assertEquals(1, data.matches("失眠","article").size)
        db.exec("UPDATE article SET origin_cloud_denied=1 WHERE id=6")
        assertTrue(data.matches("失眠","article").isEmpty())
        db.exec("DELETE FROM article WHERE id=6")
        assertTrue(data.matches("失眠","article").isEmpty())
    }

    @Test fun allSourcesStayScopedAndExclusionsWinWithIdenticalKeys() = fixture { db ->
        AssistantHoldoutCorpus.populate(db.connection)
        db.exec("UPDATE book SET introduction='入睡' WHERE id=1")
        db.exec("UPDATE book_viewpoint SET content='入睡' WHERE id=1")
        db.exec("UPDATE idea_topic SET description='入睡' WHERE id='light'")
        db.exec("UPDATE idea_topic SET description='入睡' WHERE id='fog'")
        drain(db)
        val data = AssistantDataGateway(db.connection)
        val sources = arrayOf("book","book_viewpoint","idea_topic")
        assertEquals(3, data.matches("失眠", *sources).size)
        AssistantPrivacyRepository(db.connection).exclude("book","1")
        assertEquals("light", data.matches("失眠", *sources).single().getValue("id").jsonPrimitive.content)
        db.exec("DELETE FROM idea_topic WHERE id='light'")
        assertTrue(data.matches("失眠", *sources).isEmpty())
        assertEquals(1, data.matches("投资 组合","article").size)
        assertEquals(1, data.matches("备份","article").size)
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { other ->
            DailySatoriDatabase.Schema.create(other)
            assertTrue(AssistantDataGateway(other).matches("失眠", *sources).isEmpty())
        }
    }
}
