package com.dailysatori.service.assistant.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.service.assistant.AssistantHoldoutCorpus
import com.dailysatori.service.assistant.AssistantStore
import com.dailysatori.service.assistant.AssistantVectorEncoder
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.URLClassLoader
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** No downloader or runtime dependency. Only accepts an explicitly supplied, preverified JVM fixture. */
class AssistantLocalVectorOfflineTest {
    @Test fun pinnedBgePersistsAndSearchesSyntheticRecords() = runBlocking<Unit> {
        assumeTrue(System.getenv("DAILY_VECTOR_PERSIST_TEST") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        val jar = File(dir, "jvm/onnxruntime-1.22.0.jar")
        val root = createTempDirectory(dir.toPath(), "synthetic-").toFile()
        val url = "jdbc:sqlite:" + File(root, "fixture.db").path
        try {
            URLClassLoader(arrayOf(jar.toURI().toURL()), javaClass.classLoader).use { loader ->
                AssistantVectorEncoder(dir, loader).use { runFixture(url, it) }
            }
        } finally { root.deleteRecursively() }
    }

    private suspend fun runFixture(url: String, encoder: AssistantVectorEncoder) {
        val model = LocalVectorModel("bge-small-zh-v1.5:int8:75c43b06:cls", "wordpiece:ca4f9781", 512)
        var encoded = 0
        val offline = OfflineVectorEncoder { text, query ->
            if (query) encoder.query(text) else {
                encoded++
                encoder.encode(encoder.tokenizer.tokens(text))
            }
        }
        JdbcSqliteDriver(url).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            AssistantHoldoutCorpus.populate(driver)
            val index = AssistantLocalVectorIndex.open(driver, model, offline)
            index.drain()
            val db = AssistantStore(driver)
            val records = db.text("SELECT COUNT(*) FROM assistant_vector_record WHERE ready=1")
            val segments = db.text("SELECT COUNT(*) FROM assistant_vector_segment")
            println("PERSIST build records=$records segments=$segments encodes=$encoded")
            assertEquals(encoded.toString(), segments)
        }
        JdbcSqliteDriver(url).use { driver ->
            val index = AssistantLocalVectorIndex.open(driver, model, offline)
            val before = encoded
            index.drain()
            println("PERSIST reopen additional=${encoded - before}")
            assertEquals(before, encoded)
            exercise(index, AssistantStore(driver))
        }
    }

    private suspend fun AssistantLocalVectorIndex.drain() {
        repeat(1000) { if (maintain(16) == 0) return }
        fail("maintenance stalled")
    }

    private suspend fun exercise(index: AssistantLocalVectorIndex, store: AssistantStore) {
        suspend fun rank(code: String, source: String, dates: LongRange = Long.MIN_VALUE..Long.MAX_VALUE) =
            index.search(AssistantHoldoutCorpus.questions.single { it.code == code }.question,
                setOf(source), dates, 5).also { hits ->
                println("PERSIST $code $source dates=$dates n=${hits.size} " +
                    hits.map { "${it.source}/${it.id}:${it.field}@${it.offset}=${it.score}" })
                assertTrue(hits.all { it.source == source && index.read(it) != null })
            }
        val first = rank("S1", "diary")
        val second = rank("S5", "article")
        fun target(code: String, hits: List<AssistantLocalVectorIndex.Hit>, facts: List<String>) {
            val position = hits.indexOfFirst { it.id == "6" }
            val body = hits.getOrNull(position)?.let(index::read).orEmpty()
            val grounded = facts.all { it in body }
            println("PERSIST target=$code id=6 rank=${if (position < 0) "miss" else position + 1} facts=$grounded text=$body")
        }
        target("S1", first, listOf("斜剪", "换水"))
        target("S5", second, listOf("吸音板", "混响"))
        assertTrue(first.isNotEmpty() && second.isNotEmpty())
        assertTrue(rank("S1", "diary", 0L..0L).isEmpty())
        val target = first.first()
        store.exec("UPDATE diary SET content='改为记录夏季降雨。' WHERE id=?", target.id)
        assertNull(index.read(target))
        index.drain()
        val updated = rank("S1", "diary")
        assertTrue(updated.none { it.id == target.id && index.read(it) != "改为记录夏季降雨。" })
        val removed = second.first()
        store.exec("DELETE FROM article WHERE id=?", removed.id)
        assertNull(index.read(removed))
        assertTrue(rank("S5", "article").none { it.id == removed.id })
        println("PERSIST rechecked update=diary/${target.id} delete=article/${removed.id}")
    }
}
