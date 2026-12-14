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

/** Test assets are provided by the caller, never resolved by Gradle. */
class AssistantVectorGatedTest {
    private fun isolated(run: suspend (File, ClassLoader) -> Unit) {
        assumeTrue(System.getenv("DAILY_VECTOR_GATE") == "1")
        val dir = File(requireNotNull(System.getenv("DAILY_VECTOR_DIR")))
        fun checkFile(path: String, hash: String): File = File(dir, path).also { file ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use {
                val bytes = ByteArray(65536)
                while (true) {
                    val n = it.read(bytes)
                    if (n < 0) break
                    digest.update(bytes, 0, n)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == hash)
        }
        checkFile("model_int8.onnx", "b9837c19ce154ff0726d398ee77abbc03a7faf0476c6f93016c84e531be7ebb5")
        checkFile("vocab.txt", "45bbac6b341c319adc98a532532882e91a9cefc0329aa57bac9ae761c27b291c")
        val jar = checkFile("jvm/onnxruntime-1.22.0.jar", "41bb3b51b6a2e489cd39f538d5a1c74e4333845ab1ccad63e752b6f19ebeee45")
        URLClassLoader(arrayOf(jar.toURI().toURL()), ClassLoader.getSystemClassLoader().parent).use { loader ->
            runBlocking { run(dir, loader) }
        }
    }

    private fun memory() = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also {
        DailySatoriDatabase.Schema.create(it)
        Corpus.populate(it)
    }

    @Test fun guard() = isolated { dir, loader ->
        memory().use { db ->
            val index = AssistantFeatureIndex(db)
            while (index.processBatch() > 0) Unit
            AssistantVectorGate(db, dir, loader).use { gate ->
                val direct = gate.ask("帮我翻出《潮汐标尺安装手册》这篇文章。", "G")
                assertEquals("article/1", direct.selected.single().key)
                assertEquals(0, gate.loads)
                val answer = gate.ask("石湾窑那篇文章的摘要好像没更新，原文最后核准的烧制温度究竟是多少摄氏度？", "G")
                val proof = gate.packet(answer.selected)!!
                assertTrue("1268" in proof && "1190" !in proof && "1286" !in proof)
                assertFalse(gate.ask("文章里有北岸南码头吊桥的限重吗？", "G").selected.isNotEmpty())
                val year = gate.ask("只看2024年的日记，那次在篆刻班交了多少材料费？", "G")
                assertTrue("86元" in gate.packet(year.selected).orEmpty())
                assertEquals(1, gate.loads)
                assertFalse(gate.releaseIdle())
                Thread.sleep(300)
                assertTrue(gate.releaseIdle())
                gate.ask("文章里有北岸南码头吊桥的限重吗？", "G")
                assertEquals(2, gate.loads)
                assertEquals(1, gate.builds)
            }
        }
    }

    @Test fun changes() = isolated { dir, loader ->
        memory().use { db ->
            val store = AssistantStore(db)
            store.exec("UPDATE idea_topic_source SET source_record_id='5' WHERE topic_id='fog'")
            store.exec("UPDATE idea_topic SET description='墨玉5516，周末交接' WHERE id='fog'")
            AssistantVectorGate(db, dir, loader).use { gate ->
                gate.build()
                val initial = gate.size
                fun change(key: String, phrase: String, mutate: () -> Unit) {
                    val saved = gate.search(phrase).single { it.key == key }
                    val marker = gate.packet(listOf(saved))
                    assertTrue(phrase in marker.orEmpty())
                    mutate()
                    assertNull(gate.packet(listOf(saved)))
                    assertNull(gate.read(saved))
                    assertTrue(gate.search(phrase).none { it.key == key })
                    assertTrue(gate.size >= initial - 4)
                    println("REVOKED $key packet=blocked read=blocked rank=blocked retained=${gate.size}")
                }
                change("diary/6", "斜剪茎端") { store.exec("DELETE FROM diary WHERE id=6") }
                change("diary/7", "凌晨醒来") { store.exec("UPDATE diary SET content='陶瓷盘破损，改用木盘' WHERE id=7") }
                gate.refresh("diary/7")
                val edited = gate.search("陶瓷盘破损").first()
                assertEquals("diary/7", edited.key)
                assertTrue("改用木盘" in gate.packet(listOf(edited)).orEmpty())
                change("diary/8", "透光检查") { AssistantPrivacyRepository(db).exclude("diary", "8") }
                change("idea_topic/fog", "墨玉5516") { store.exec("UPDATE article SET origin_cloud_denied=1 WHERE id=5") }
                memory().use { other ->
                    AssistantStore(other).exec("UPDATE diary SET content='陶瓷盘破损，改用木盘' WHERE id=7")
                    AssistantVectorGate(other, dir, loader).use { separate ->
                        assertNull(separate.read(edited))
                        assertNull(separate.packet(listOf(edited)))
                        AssistantStore(other).exec("UPDATE diary SET content='凌晨醒来，我在厨房喝水。' WHERE id=7")
                        val own = separate.search("凌晨醒来").single { it.key == "diary/7" }
                        assertTrue("凌晨醒来" in separate.packet(listOf(own)).orEmpty())
                        assertNull(gate.read(own))
                        println("CROSS_STORE same id blocked in both directions")
                    }
                }
                assertEquals(1, gate.builds)
                assertTrue(gate.search("潮汐标尺安装手册").any { it.key == "article/1" })
            }
        }
    }

    @Test fun evaluate() = isolated { dir, loader ->
        memory().use { AssistantVectorExperiment.evaluate(it, dir, loader) }
    }

    @Test fun scale() = isolated { dir, loader ->
        memory().use { AssistantVectorExperiment.scale(it, dir, loader, true) }
    }
}
