@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package com.dailysatori.encryption

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.dailysatori.platform.DatabaseDriverFactory
import com.dailysatori.platform.FileManager
import com.dailysatori.platform.PlatformContext
import com.dailysatori.service.security.*
import com.dailysatori.shared.db.DailySatoriDatabase
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Test
import kotlin.test.*

class DatabaseRelationDeviceTest {
    private fun isolated(test: suspend (Context) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "audit-sandbox-").toFile()
        try { runBlocking { test(SandboxContext(app, root)) } } finally { root.deleteRecursively() }
    }

    @Test fun currentRestoreRollbackCannotForgetFullCheckAfterJournalRetirement() = isolated { ctx ->
        val p = PlatformContext(ctx)
        DatabaseBootstrap.prepare(p)
        val factory = DatabaseDriverFactory(p)
        factory.createDriver().use { d ->
            assertEquals("1", DeviceFixture.scalar(d, "PRAGMA foreign_keys"))
            assertFails { d.execute(null, "INSERT INTO diary(content,parent_diary_id,created_at,updated_at) VALUES('',99,0,0)", 0) }
            d.execute(null, "PRAGMA foreign_keys=OFF", 0)
            d.execute(null, "INSERT INTO diary(content,parent_diary_id,created_at,updated_at) VALUES('',99,0,0)", 0)
        }
        repeat(2) { DatabaseBootstrap.prepare(p) }
        val pending = File(ctx.noBackupFilesDir, "pending-restore").apply { mkdir() }
        File(pending, "journal.json").writeText("""{"items":[]}""")
        assertFails { DatabaseBootstrap.prepare(p) }
        assertFalse(pending.exists())
        assertFails { DatabaseBootstrap.prepare(p) } // Simulates restart after the journal was retired.
        // Supplying the missing parent fixes both the original child and its trigger-created thread revision.
        factory.createDriver().use { it.execute(null, "INSERT INTO diary(id,content,created_at,updated_at) VALUES(99,'',0,0)", 0) }
        DatabaseBootstrap.prepare(p)
        assertFalse(RelationCheckObligation(ctx.noBackupFilesDir).required)
        assertTrue(DatabaseRelationAudit.healthy(p))
    }

    @Test fun stoppingNativeScanReleasesReaderWhileWalWritesCanCommit() = isolated { ctx ->
        val p = PlatformContext(ctx)
        DatabaseBootstrap.prepare(p)
        val factory = DatabaseDriverFactory(p)
        val password = factory.readDatabaseKey().sqlCipherPassword()
        try {
            factory.createDriver().use { writer ->
                assertEquals("wal", DeviceFixture.scalar(writer, "PRAGMA journal_mode=WAL"))
                net.zetetic.database.sqlcipher.SQLiteDatabase.openDatabase(ctx.getDatabasePath("daily_satori.db").path,
                    password, null, net.zetetic.database.sqlcipher.SQLiteDatabase.OPEN_READONLY, null).use { reader ->
                    coroutineScope {
                        val entered = CompletableDeferred<Unit>()
                        val scanning = launch(Dispatchers.IO) {
                            entered.complete(Unit)
                            DatabaseRelationAudit.snapshotHealthy(reader, """WITH RECURSIVE ticks(n) AS
                                (SELECT count(*) FROM setting UNION ALL SELECT n+1 FROM ticks WHERE n<1000000000)
                                SELECT max(n) FROM ticks""")
                        }
                        try {
                            entered.await()
                            delay(100)
                            assertTrue(scanning.isActive)
                            writer.execute(null, "INSERT INTO setting(key,value,created_at,updated_at) VALUES('wal-test','1',0,0)", 0)
                            assertTrue(scanning.isActive)
                        } finally { withTimeout(2500) { scanning.cancelAndJoin() } }
                    }
                    assertTrue(DatabaseRelationAudit.snapshotHealthy(reader))
                }
            }
        } finally { password.fill(0) }
    }

    @Test fun invalidSameSchemaBackupIsRejectedBeforeReplacingHealthyDatabase() = isolated { ctx ->
        val p = PlatformContext(ctx)
        DatabaseBootstrap.prepare(p)
        val factory = DatabaseDriverFactory(p)
        val payload = File(ctx.cacheDir, "backup").apply { mkdir() }
        File(payload, "app_data").mkdir()
        val incoming = File(payload, "database.db")
        ctx.getDatabasePath("daily_satori.db").copyTo(incoming)
        File(DatabaseKeyStore(p).storagePath()).copyTo(File(payload, "database_key.sec"))
        factory.createBackupDriver(incoming.path, factory.readDatabaseKey()).use { d ->
            d.execute(null, "INSERT INTO assistant_session(id,created_at) VALUES('s',0)", 0)
            d.execute(null, "INSERT INTO async_task(id,type,status,payload_json,created_at,updated_at) VALUES(1,'t','done','',0,0)", 0)
            d.execute(null, "INSERT INTO assistant_memory_exclusion VALUES('chat','1',0)", 0)
            d.execute(null, "INSERT INTO assistant_turn(id,session_id,client_message_id,task_id,received_at,time_zone_id) VALUES(1,'s','c',1,0,'UTC')", 0)
            d.execute(null, "DELETE FROM assistant_memory_exclusion", 0)
        }
        FileManager().apply { init(ctx) }.stageRestore(payload.path)
        assertContains(DatabaseBootstrap.prepare(p).orEmpty(), "恢复失败")
        assertTrue(DatabaseRelationAudit.healthy(p))
        factory.createDriver().use { assertEquals("0", DeviceFixture.scalar(it, "SELECT count(*) FROM assistant_turn")) }
    }

    @Test fun auditReadsCommittedSnapshotWhileWriterIsActiveAndFlagsOnlyConfirmedViolations() = isolated { ctx ->
        val p = PlatformContext(ctx)
        DatabaseBootstrap.prepare(p)
        val factory = DatabaseDriverFactory(p)
        factory.createDriver().use { writer ->
            writer.execute(null, "PRAGMA foreign_keys=OFF", 0)
            coroutineScope {
                val held = CountDownLatch(1)
                val release = CountDownLatch(1)
                val write = launch(Dispatchers.IO) {
                    DailySatoriDatabase(writer).transaction {
                        writer.execute(null, "INSERT INTO diary(content,parent_diary_id,created_at,updated_at) VALUES('',99,0,0)", 0)
                        held.countDown()
                        check(release.await(8, TimeUnit.SECONDS))
                    }
                }
                try {
                    assertTrue(held.await(5, TimeUnit.SECONDS))
                    assertTrue(DatabaseRelationAudit.healthy(p))
                } finally { release.countDown() }
                write.join()
            }
        }
        assertFalse(RelationCheckObligation(ctx.noBackupFilesDir).required)
        assertFalse(DatabaseRelationAudit.healthy(p))
        assertTrue(RelationCheckObligation(ctx.noBackupFilesDir).required)
        assertFails { DatabaseBootstrap.prepare(p) }
    }
}
