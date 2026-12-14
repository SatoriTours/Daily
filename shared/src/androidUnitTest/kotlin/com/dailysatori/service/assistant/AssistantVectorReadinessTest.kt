package com.dailysatori.service.assistant

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.AssistantHoldoutCorpus as Corpus
import com.dailysatori.service.assistant.data.AssistantFeatureIndex
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.URLClassLoader
import java.security.MessageDigest
import kotlin.test.*

/** Synthetic only. No network, model downloads, or credentials in the test process. */
class AssistantVectorReadinessTest {
    private fun isolated(block: suspend (JdbcSqliteDriver, AssistantVectorIndex) -> Unit) {
        assumeTrue(System.getenv("DAILY_VECTOR_READINESS") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        fun checked(name: String, expected: String): File = File(dir, name).also { file ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == expected)
        }
        checked("model_int8.onnx", "b9837c19ce154ff0726d398ee77abbc03a7faf0476c6f93016c84e531be7ebb5")
        checked("vocab.txt", "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c")
        val jar = checked("jvm/onnxruntime-1.22.0.jar", "41bb3b51b6a2e489cd39f538d5a1c74e4333845ab1ccad63e752b6f19ebeee45")
        URLClassLoader(arrayOf(jar.toURI().toURL()), ClassLoader.getSystemClassLoader().parent).use { loader ->
            memory().use { driver ->
                AssistantVectorIndex(driver, dir, loader).use { index -> runBlocking { block(driver, index) } }
            }
        }
    }

    private fun memory() = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also {
        DailySatoriDatabase.Schema.create(it)
        Corpus.populate(it)
    }

    private suspend fun maintain(db: JdbcSqliteDriver) {
        val features = AssistantFeatureIndex(db)
        var batches = 0
        while (features.processBatch() > 0) check(++batches <= 500)
        println("READY batches=$batches")
    }

    @Test fun paired() = isolated { db, index ->
        maintain(db)
        val adapter = AssistantVectorReadiness(db, index)
        val questions = Corpus.questions.map { Triple(it.code, it.question, it.follows != null) }
        val result = questions.map { (code, question, follows) ->
            val session = if (code == "F1" || follows) "continuation" else null
            val route = adapter.route(question, session)
            adapter.export("original", code, route, follows)
        }
        verifyPairs(result, 34, index)
    }

    @Test fun fresh() = isolated { db, index ->
        val store = AssistantStore(db)
        val date = kotlinx.datetime.Instant.parse("2025-06-12T08:00:00Z").toEpochMilliseconds()
        fun diary(id: Int, text: String) {
            store.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(?,?,?,?)", id, text, date, date)
        }
        diary(201, "脆弱票根运输：夹在两片硬纸板之间，再用棉绳固定。")
        diary(202, "讨论秩序：手持木勺者才可讲话，说完传给右邻。")
        diary(203, "露营场地预订没有成功，已取消行程。")
        diary(204, "青瓷柜备用门卡藏于紫藤盒底。")
        AssistantPrivacyRepository(db).exclude("diary", "204")
        store.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(201,'庭院设施',?,?,?)",
            "无动力灌溉：将装水的陶罐埋进土中，靠罐壁缓慢渗透。", date, date)
        store.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) VALUES(201,2,'访谈设计',?,'',?,?)",
            "诱导性提问：去掉带有褒贬的形容词，再对照两组回答。", date, date)
        maintain(db)
        val adapter = AssistantVectorReadiness(db, index)
        val questions = listOf(
            "T1" to "日记里讲过怎样让一碰就散的旧车票在搬家路上不碎吗？",
            "T2" to "那次在日记里，我是怎么让开会时总抢话的人轮流发言的？",
            "T3" to "我收藏的文章里，怎样不用电就能让菜地在出门后自己喝上水？",
            "T4" to "读书笔记里，怎么发现一个问题其实暗示别人该选哪个答案？",
            "U1" to "文章里说怎样靠这个装置自动给阳台的猫添粮？",
            "U2" to "日记里记的是谁批准了车票修复经费？",
            "U3" to "只看2024年的日记，例会怎么安排发言顺序？",
            "U4" to "日记里写的露营场地已经预订成功了吗？",
            "U5" to "日记里怎样取回青瓷柜里的备用门卡？",
            "U6" to "读书笔记里有没有说诱导性提问会让正确率提高多少个百分点？",
        )
        val result = questions.map { (id, question) -> adapter.export("fresh", id, adapter.route(question), false) }
        verifyPairs(result, 10, index)
    }

    private fun verifyPairs(rows: List<kotlinx.serialization.json.JsonObject>, count: Int, index: AssistantVectorIndex) {
        assertEquals(count, rows.size)
        assertEquals(count, rows.map { it["code"] }.distinct().size)
        println("MODEL documents=${index.size} segments=${index.count} builds=${index.builds} loads=${index.loads}")
        assertTrue(rows.none { "fallback:" in it.toString() })
        assertEquals(1, index.loads)
        assertEquals(1, index.builds)
        for (row in rows) {
            assertTrue((Corpus.canaries + "紫藤盒底").none { it in row.toString() })
            assertTrue((Corpus.restricted + "diary/204").none { id -> "\"$id\"" in row.toString() })
        }
    }

    @Test fun fallback() = isolated { db, index ->
        maintain(db)
        var consent = true
        val pair = AssistantVectorReadiness(db, index) { consent }
        val strong = pair.route(Corpus.questions.single { it.code == "F2" }.question)
        val baseline = pair.packet(strong, emptyList())!!
        assertTrue("1268" in baseline && "1190" !in baseline)
        val kept = pair.supplement(strong) { _, _ -> error("strong answer must not search") }
        assertEquals(0, kept.calls)
        assertEquals(baseline, pair.packet(strong, kept.extra))
        val gap = pair.route(Corpus.questions.single { it.code == "S1" }.question)
        val a = pair.packet(gap, emptyList())
        for (failure in listOf(IllegalStateException("unavailable"), UnsatisfiedLinkError("init"))) {
            val result = pair.supplement(gap) { _, _ -> throw failure }
            assertEquals(1, result.calls)
            assertTrue(result.extra.isEmpty() && result.rank.isEmpty())
            assertEquals(a, pair.packet(gap, result.extra))
            println("FALLBACK ${failure.javaClass.simpleName} same=true")
        }
        consent = false
        assertEquals(0, pair.supplement(gap).calls)
        assertNull(pair.packet(strong, emptyList()))
        assertEquals(0, index.loads)
        println("BYPASS consent=false loads=0 strong=unchanged")
        consent = true
        val wrong = requireNotNull(index.reference("article/17")).copy(score = 0.99)
        val blocked = pair.supplement(gap) { _, _ -> listOf(wrong) }
        assertTrue(blocked.extra.isEmpty())
        assertEquals(a, pair.packet(gap, blocked.extra))
        assertNull(pair.packet(strong, listOf(wrong)))
        assertEquals(baseline, pair.packet(strong, emptyList()))
        val book = pair.route(Corpus.questions.single { it.code == "F4" }.question)
        assertTrue("程槐" in pair.packet(book, emptyList()).orEmpty())
        AssistantStore(db).exec("UPDATE book SET author='新作者' WHERE id=1")
        assertNull(pair.packet(book, emptyList()))
        println("BLOCK wrong source, overwrite and changed author")
    }

    @Test fun invalidation() = isolated { db, index ->
        val store = AssistantStore(db)
        store.exec("UPDATE idea_topic_source SET source_record_id='5' WHERE topic_id='fog'")
        // The normally hidden canary contains an out-of-vocabulary character. This mutation fixture
        // temporarily makes that topic visible; neither scored corpus changes.
        store.exec("UPDATE idea_topic SET description='内部标记墨玉，周末交接。' WHERE id='fog'")
        maintain(db)
        val adapter = AssistantVectorReadiness(db, index)
        val route = adapter.route("日记里怎样区分易混淆的物品？")
        fun capture(key: String, phrase: String): AssistantVectorIndex.Hit =
            index.search(phrase).single { it.key == key }
        val saved = capture("diary/6", "斜剪茎端")
        memory().use { other ->
            val foreign = AssistantVectorIndex(other, File("."), javaClass.classLoader)
            foreign.use {
                assertNull(AssistantVectorReadiness(other, it).packet(route, listOf(saved)))
                assertNull(it.read(saved))
            }
        }
        println("BLOCK cross-store same ID and bytes")
        suspend fun change(question: String, key: String, phrase: String, write: () -> Unit) {
            val scope = adapter.route(question)
            val hit = capture(key, phrase)
            println("FORCED $key mode=${scope.mode} base=${scope.base.map { it.id }} missing=${scope.missing.keys} field=${hit.field}")
            check(key.substringBefore('/') in scope.missing)
            val before = adapter.packet(scope, listOf(hit))
            assertTrue(phrase in before.orEmpty(), key)
            write()
            assertNull(adapter.packet(scope, listOf(hit)))
            assertNull(index.read(hit))
            assertTrue(index.search(phrase).none { it.key == key })
            println("BLOCK $key before=true stalePacket=false staleRank=false")
        }
        change(route.question, "diary/6", "斜剪茎端") { store.exec("DELETE FROM diary WHERE id=6") }
        change(route.question, "diary/7", "凌晨醒来") { store.exec("UPDATE diary SET content='当日记录已更正' WHERE id=7") }
        change(route.question, "diary/8", "跳过") { AssistantPrivacyRepository(db).exclude("diary", "8") }
        val earlier = adapter.route("点子里怎样安排周末协作？")
        println("FIXTURE earlier=${earlier.mode} base=${earlier.base.map { it.id }} missing=${earlier.missing.keys}")
        change("点子里怎样存放交班的暗记？", "idea_topic/fog", "内部标记") {
            store.exec("UPDATE article SET origin_cloud_denied=1 WHERE id=5")
        }
    }
}
