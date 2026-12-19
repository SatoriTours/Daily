package com.dailysatori.service.backup

import com.dailysatori.config.DatabaseConfig
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.service.assistant.AssistantStore
import com.dailysatori.service.assistant.data.AssistantLocalVectorIndex
import com.dailysatori.service.assistant.data.LocalVectorModel
import com.dailysatori.service.assistant.data.OfflineVectorEncoder
import com.dailysatori.service.migration.DatabaseSchemaInventory
import com.dailysatori.service.security.*
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.platform.isPlaintextDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class VectorBackupTest {
    private val binary = System.getenv("SQLCIPHER_BIN")
    private val key = DatabaseKey.generate()
    private val marker = "VECTOR-DERIVED-9031"
    private val model = LocalVectorModel("weights", "tokenizer", 2)
    private var calls = 0
    private val encoder = OfflineVectorEncoder { text, _ ->
        calls++
        if ("玫瑰" in text) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
    }

    private fun open(path: String, secret: DatabaseKey): HostSqlCipherDriver =
        HostSqlCipherDriver(binary!!, File(path)).also { driver ->
            val password = secret.sqlCipherPassword()
            try {
                driver.run("PRAGMA key = \"${password.decodeToString()}\"; PRAGMA foreign_keys=ON;")
            } finally { password.fill(0) }
        }

    private fun fixture(test: suspend (File) -> Unit) = runBlocking<Unit> {
        assumeTrue(binary != null && File(binary).canExecute())
        val dir = createTempDirectory("vector-export-").toFile()
        try { test(dir) } finally { dir.deleteRecursively() }
    }

    private suspend fun AssistantLocalVectorIndex.drain() {
        repeat(80) { if (maintain(8) == 0) return }
        fail("index did not converge")
    }

    private fun populate(driver: SqlDriver) {
        DailySatoriDatabase.Schema.create(driver)
        val db = AssistantStore(driver)
        db.exec("INSERT INTO setting(key,value,created_at,updated_at) VALUES('schema_version','${DatabaseConfig.currentSchemaVersion}',1,1)")
        db.exec("INSERT INTO diary(id,content,created_at,updated_at) VALUES(6,'玫瑰需要换水',1,1),(7,'本机排除记录',1,1)")
        db.exec("INSERT INTO assistant_memory_exclusion VALUES('diary','7',1)")
        db.exec("INSERT INTO article(id,title,original_markdown_content,created_at,updated_at) VALUES(6,'声学','吸音板',1,1)")
        db.exec("INSERT INTO book(id,title,author,category,cover_image,introduction,created_at,updated_at) VALUES(1,'书名','作者','分类','','简介',1,1)")
        db.exec("INSERT INTO book_viewpoint(id,book_id,title,content,example,created_at,updated_at) VALUES(1,1,'章节','方法','实例',1,1)")
        db.exec("INSERT INTO idea_topic(id,title,description,status,created_at,updated_at) VALUES('a','实验','新想法','open',1,1)")
        db.exec("INSERT INTO assistant_feature_cursor(source,last_key) VALUES('diary',7)")
        db.exec("""INSERT INTO assistant_feature_posting(version,field_no,position,dimension,weight)
            SELECT version,0,0,3,17 FROM assistant_feature_work WHERE source='diary' AND record_id='6'""")
    }

    private fun dirty(driver: SqlDriver) {
        val db = AssistantStore(driver)
        db.exec("""INSERT INTO assistant_vector_record(source,record_id,version,signature,position,ready)
            VALUES('diary','missing',0,'$marker',9,0)""")
        db.exec("""INSERT INTO assistant_vector_segment VALUES(913,'content',0,'$marker',
            CAST(replace(hex(zeroblob(1024)),'00','$marker') AS BLOB))""")
    }

    private fun pages(driver: HostSqlCipherDriver): Int =
        driver.run("SELECT count(*) FROM sqlite_dbpage WHERE instr(data,CAST('$marker' AS BLOB))>0").single().single().toInt()

    private fun assertClean(driver: HostSqlCipherDriver) {
        checkIntegrity(driver)
        DatabaseSchemaInventory.validate(driver)
        val db = AssistantStore(driver)
        for (name in listOf("owner", "record", "segment"))
            assertEquals("0", db.text("SELECT count(*) FROM assistant_vector_$name"))
        assertEquals("0", db.text("SELECT count(*) FROM sqlite_sequence WHERE name='assistant_vector_record'"))
        assertEquals("7", db.text("SELECT last_key FROM assistant_feature_cursor WHERE source='diary'"))
        assertEquals("1", db.text("SELECT count(*) FROM assistant_feature_posting WHERE dimension=3 AND weight=17"))
        assertEquals("玫瑰需要换水", db.text("SELECT content FROM diary WHERE id=6"))
        assertEquals(0, pages(driver))
    }

    @Test fun keyedArchiveIsPhysicallyCleanAndCanRebuildAllFiveSources() = fixture { dir ->
        val original = dir.resolve("source.db")
        val archive = dir.resolve("archive.db")
        val historic = dir.resolve("historic.db")
        open(original.path, key).use { driver ->
            driver.run("PRAGMA journal_mode=WAL")
            populate(driver)
            val live = AssistantLocalVectorIndex.open(driver, model, encoder)
            live.drain()
            val hit = live.search("玫瑰", setOf("diary")).single()
            dirty(driver)
            val before = pages(driver)
            assertTrue(before > 1)
            val sourceCount = calls
            exportEncryptedDatabase(driver, historic.path, key) // migration path must not strip data
            prepareVectorFreeSnapshot(archive.path, key, driver, ::open)
            assertFalse(isPlaintextDatabase(archive))
            assertEquals(before, pages(driver))
            assertEquals("玫瑰需要换水", live.read(hit))
            open(historic.path, key).use { assertTrue(pages(it) > 1) }
            prepareVectorFreeSnapshot(historic.path, key, null, ::open)
            open(historic.path, key).use { assertClean(it) }
            open(archive.path, key).use { clean ->
                assertClean(clean)
                assertEquals(sourceCount, calls)
                val next = AssistantLocalVectorIndex.open(clean, model.copy(weights = "new"), encoder)
                assertNull(next.read(hit))
                assertTrue(next.search("玫瑰").isEmpty())
                next.drain()
                val hits = next.search("玫瑰", topK = 10)
                assertEquals(setOf("diary", "article", "book", "book_viewpoint", "idea_topic"), hits.map { it.source }.toSet())
                assertEquals(listOf("6"), hits.filter { it.source == "diary" }.map { it.id })
                assertEquals("玫瑰需要换水", next.read(hits.first()))
                println("VECTOR-BACKUP encrypted=true sourceSentinelPages=$before archive=0 restored=0 rebuilt=${hits.size}")
            }
            assertEquals("玫瑰需要换水", live.read(hit))
        }
    }

    @Test fun emptySourceWithRecoverableFreePagesNeedsOnlyOneCleanExport() = fixture { dir ->
        val original = dir.resolve("deleted.db")
        val archive = dir.resolve("archive.db")
        open(original.path, key).use { driver ->
            populate(driver)
            driver.run("PRAGMA secure_delete=OFF")
            driver.run("""INSERT INTO assistant_vector_segment VALUES(998,'content',0,'hash',
                CAST(replace(hex(zeroblob(1024)),'00','$marker') AS BLOB))""")
            driver.run("DELETE FROM assistant_vector_segment")
            assertFalse(BackupDatabaseData(driver).hasVectorState())
            val before = pages(driver)
            assertTrue(before > 0)
            var opens = 0
            prepareVectorFreeSnapshot(archive.path, key, driver) { name, password ->
                opens++
                open(name, password)
            }
            assertEquals(1, opens)
            assertEquals(before, pages(driver))
            open(archive.path, key).use { assertClean(it) }
            println("VECTOR-BACKUP empty-source recoverablePages=$before archive=0 opens=$opens")
        }
        // An older archive may already have deleted the index without physically clearing pages.
        prepareVectorFreeSnapshot(original.path, key, null, ::open)
        open(original.path, key).use { assertClean(it) }
    }

    @Test fun onlyVerifiedFinalFilesCanBePublished() = fixture { dir ->
        val target = dir.resolve("published.db")
        open(dir.resolve("source.db").path, key).use { driver ->
            populate(driver)
            dirty(driver)
            var opens = 0
            assertFails {
                prepareVectorFreeSnapshot(target.path, key, driver) { name, password ->
                    if (++opens == 2) error("injected reopen failure")
                    open(name, password)
                }
            }
            assertEquals(2, opens)
            assertFalse(target.exists())
            assertTrue(dir.listFiles()!!.none { it.name.startsWith(".snapshot-") })
            assertTrue(pages(driver) > 1)
        }
    }

    @Test fun normalPurgeTriggerIsAllowed() = auditTrigger(null)
    @Test fun additionalLowercaseDeleteTriggerIsBlocked() = auditTrigger("assistant_vector_segment")
    @Test fun additionalUppercaseDeleteTriggerIsBlocked() = auditTrigger("ASSISTANT_VECTOR_SEGMENT")
    @Test fun additionalMixedCaseDeleteTriggerIsBlocked() = auditTrigger("Assistant_Vector_SegMent")

    private fun auditTrigger(table: String?) = fixture { dir ->
        val archive = dir.resolve("archive.db")
        val incoming = dir.resolve("incoming.db")
        fun counter(file: File) = if (!file.exists()) null else open(file.path, key).use {
            it.run("SELECT n FROM purge_audit").single().single()
        }
        open(dir.resolve("source.db").path, key).use { driver ->
            populate(driver)
            dirty(driver)
            driver.run("CREATE TABLE purge_audit(n INTEGER NOT NULL); INSERT INTO purge_audit VALUES(0)")
            if (table != null) driver.run("""CREATE TRIGGER extra_write AFTER DELETE ON $table
                BEGIN UPDATE purge_audit SET n=n+1; END""")
            exportEncryptedDatabase(driver, incoming.path, key)
            val exported = runCatching { prepareVectorFreeSnapshot(archive.path, key, driver, ::open) }
            val restored = runCatching { prepareVectorFreeSnapshot(incoming.path, key, null, ::open) }
            val source = driver.run("SELECT n FROM purge_audit").single().single()
            val out = counter(archive)
            val staged = counter(incoming)
            println("VECTOR-BACKUP trigger=$table export=${exported.isSuccess} restore=${restored.isSuccess}" +
                " source=$source archive=$out staged=$staged")
            assertEquals("0", source)
            assertEquals("0", staged)
            if (table == null) {
                exported.getOrThrow()
                restored.getOrThrow()
                assertEquals("0", out)
            } else {
                assertTrue(exported.isFailure && restored.isFailure)
                assertNull(out)
                open(incoming.path, key).use { assertTrue(pages(it) > 1) }
            }
        }
    }

    @Test fun failureDoesNotReturnAnUnfilteredTarget() = fixture { dir ->
        val target = dir.resolve("out.db")
        open(dir.resolve("source.db").path, key).use { driver ->
            populate(driver)
            dirty(driver)
            driver.run("CREATE TRIGGER block_cleanup BEFORE DELETE ON assistant_vector_segment BEGIN SELECT RAISE(ABORT,'blocked'); END")
            assertFails { prepareVectorFreeSnapshot(target.path, key, driver, ::open) }
            assertFalse(target.exists())
            assertTrue(pages(driver) > 1)
        }
    }
}
