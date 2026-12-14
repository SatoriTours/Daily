package com.dailysatori.service.backup

import com.dailysatori.service.security.PreparationProgress
import com.dailysatori.service.security.PreparationReporter
import com.dailysatori.service.security.PreparationStep.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.test.*

class BackupRestoreTransactionTest {
    @Test fun failureToCreateSafetySnapshotDoesNotRetirePreviousCopyOrOverwriteLocalDatabase() = withFiles { root ->
        root.resolve("transfer-result").writeText("receive:success\n{\"diary\":999}")
        val db = root.resolve("database").apply { writeText("latest write") }
        val previous = root.resolve("transfer-safety").apply { writeText("old") }
        val txn = BackupRestoreTransaction(root.resolve("pending"), root.resolve("app"), db,
            root.resolve("life"), root.resolve("password"), prepareIncoming = { error("keystore") })
        txn.stage(prepare(root).apply { resolve("device-transfer").writeText("receive") })
        txn.applyPending()
        assertEquals("latest write", db.readText())
        assertEquals("old", previous.readText())
        assertEquals("receive:failed", root.resolve("transfer-result").readText())
    }

    @Test fun transferNeverInstallsSessionPasswordAndCommitsSafetyCopyTogether() = withFiles { root ->
        val password = root.resolve("password").apply { writeText("local") }
        val previous = root.resolve("transfer-safety").apply { writeText("previous") }
        val pending = root.resolve("pending")
        val txn = BackupRestoreTransaction(pending, root.resolve("app"), root.resolve("db"), root.resolve("life"), password)
        fun stage() = txn.stage(prepare(root).apply {
            resolve("device-transfer").writeText("receive")
            resolve("transfer-safety").writeText("fresh")
            resolve(TransferCountsName).writeText("{\"diary\":3}")
        })
        stage()
        pending.resolve("committed.tmp").mkdir()
        txn.applyPending()
        assertEquals("previous", previous.readText())
        stage()
        txn.applyPending()
        assertEquals("local", password.readText())
        assertEquals("fresh", previous.readText())
        assertEquals("receive:success\n{\"diary\":3}", root.resolve("transfer-result").readText())
    }
    @Test fun restoredFilesAreNotReportedAsCompletedWhenCommitMarkerFails() = withFiles { root ->
        val pending = File(root, "pending")
        val db = File(root, "db").apply { writeText("original") }
        val txn = BackupRestoreTransaction(pending, File(root, "app"), db, File(root, "life"), File(root, "password"))
        txn.stage(prepare(root))
        assertTrue(File(pending, "committed.tmp").mkdir())
        val events = mutableListOf<PreparationProgress>()
        val progress = PreparationReporter(events::add)
        assertEquals("恢复失败，已还原原有数据", txn.applyPending(progress))
        progress.start(OPEN_APP)
        assertEquals("original", db.readText())
        assertEquals(listOf(CHECK_BACKUP, ROLLBACK), events.last().completed)
    }

    @Test fun failedKeyPreparationDoesNotInstallOrReplayAnOldRestore() = withFiles { root ->
        val pending = File(root, "pending")
        val db = File(root, "db").apply { writeText("original") }
        val prepared = prepare(root)
        val transaction = BackupRestoreTransaction(pending, File(root, "app"), db, File(root, "life"), File(root, "password"),
            prepareIncoming = { error("unable to validate database key") },
            move = { from, to ->
                if (from == pending) error("cleanup unavailable")
                to.parentFile?.mkdirs()
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
            })
        transaction.stage(prepared)
        assertEquals("恢复失败，原有数据已保留", transaction.applyPending())
        assertEquals("original", db.readText())
        db.writeText("user wrote new data")
        BackupRestoreTransaction(pending, File(root, "app"), db, File(root, "life"), File(root, "password")).applyPending()
        assertEquals("user wrote new data", db.readText())
    }
    @Test fun databaseAndItsPasswordAlwaysInstallOrRollbackTogether() = withFiles { root ->
        val pending = File(root, "pending")
        val db = File(root, "db").apply { writeText("old-db") }
        val key = File(root, "key").apply { writeText("old-key") }
        val prepared = prepare(root)
        prepared.resolve("database_key.sec").writeText("new-key")
        val txn = BackupRestoreTransaction(pending, File(root, "app"), db, File(root, "life"), File(root, "password"),
            databaseKey = key, move = { source, target ->
                if (source.path.endsWith("incoming/database_key.sec")) throw SimulatedProcessDeath()
                target.parentFile?.mkdirs()
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            })
        txn.stage(prepared)
        assertFailsWith<SimulatedProcessDeath> { txn.applyPending() }
        BackupRestoreTransaction(pending, File(root, "app"), db, File(root, "life"), File(root, "password"), databaseKey = key).applyPending()
        assertEquals("old-db", db.readText())
        assertEquals("old-key", key.readText())
        val again = prepare(root).apply { resolve("database_key.sec").writeText("new-key") }
        val restarted = BackupRestoreTransaction(pending, File(root, "app"), db, File(root, "life"), File(root, "password"), databaseKey = key)
        restarted.stage(again)
        restarted.applyPending()
        assertEquals("new db", db.readText())
        assertEquals("new-key", key.readText())
    }

    @Test fun missingDatabaseKeyCannotBeStagedForEncryptedInstallation() = withFiles { root ->
        val key = File(root, "key").apply { writeText("old-key") }
        val transaction = BackupRestoreTransaction(File(root, "pending"), File(root, "app"), File(root, "db"),
            File(root, "life"), File(root, "password"), databaseKey = key)
        assertFails { transaction.stage(prepare(root)) }
        assertEquals("old-key", key.readText())
    }
    @Test
    fun cleanupFailureAfterRollbackNeverReplaysRollbackAgainstNewUserData() = withFiles { root ->
        val pending = File(root, "pending")
        val app = File(root, "app").apply { mkdirs() }
        val database = File(root, "db").apply { writeText("original") }
        val life = File(root, "life")
        val password = File(root, "password")
        val transaction = BackupRestoreTransaction(pending, app, database, life, password) { source, target ->
            if (source.path.endsWith("incoming/backup_password.sec")) error("installation failed")
            if (source == pending) error("cleanup failed")
            target.parentFile?.mkdirs()
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        transaction.stage(prepare(root))
        assertEquals("恢复失败，已还原原有数据", transaction.applyPending())
        assertEquals("original", database.readText())
        val newVoice = File(app, "diary/new-recording.m4a").apply { parentFile?.mkdirs(); writeText("recorded after rollback") }

        val restarted = BackupRestoreTransaction(pending, app, database, life, password)
        assertEquals("恢复失败，已还原原有数据", restarted.applyPending())
        assertEquals("recorded after rollback", newVoice.readText())
        assertEquals("original", database.readText())
    }

    @Test
    fun legacyRestoreReportsMissingLifeArchiveAndPreservesCurrentArchive() = withFiles { root ->
        val prepared = prepare(root)
        prepared.resolve("life_archive").deleteRecursively()
        prepared.resolve("preserve-life-archive").writeText("")
        val life = File(root, "life").apply { mkdirs() }
        life.resolve("archive.json.enc").writeText("original life archive")
        val transaction = BackupRestoreTransaction(File(root, "pending"), File(root, "app"), File(root, "db"), life, File(root, "password"))

        transaction.stage(prepared)
        assertTrue(transaction.applyPending()!!.contains("旧备份不含生活资料"))
        assertEquals("original life archive", life.resolve("archive.json.enc").readText())
    }

    @Test
    fun stagingMovesPreparedMediaWithoutMakingAnotherCopy() = withFiles { root ->
        val prepared = prepare(root)
        val voice = File(prepared, "app_data/diary/audio/23/voice.m4a")
        val originalFileKey = Files.readAttributes(voice.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        val pending = File(root, "pending")
        val transaction = BackupRestoreTransaction(pending, File(root, "app"), File(root, "db"), File(root, "life"), File(root, "password"))

        transaction.stage(prepared)

        assertFalse(prepared.exists())
        val staged = File(pending, "incoming/app_data/diary/audio/23/voice.m4a")
        assertEquals("voice", staged.readText())
        assertEquals(originalFileKey, Files.readAttributes(staged.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
    }
    @Test
    fun processDeathAfterCommitNeverRollsBackTheCompletedRestore() = withFiles { root ->
        val app = File(root, "app").apply { mkdirs() }
        val db = File(root, "db.sqlite").apply { writeText("old db") }
        val pending = File(root, "pending")
        val life = File(root, "life")
        val password = File(root, "password")
        val interrupted = BackupRestoreTransaction(pending, app, db, life, password) { src, dest ->
            if (src == pending) throw SimulatedProcessDeath()
            dest.parentFile?.mkdirs()
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        interrupted.stage(prepare(root))
        assertFailsWith<SimulatedProcessDeath> { interrupted.applyPending() }
        assertEquals("new db", db.readText())

        assertEquals("恢复完成", BackupRestoreTransaction(pending, app, db, life, password).applyPending())
        assertEquals("new db", db.readText())
        assertEquals("new encrypted life", File(life, "archive.json.enc").readText())
        assertFalse(pending.exists())
    }
    @Test
    fun installsWholeSnapshotAndReplacesStaleFilesWhileKeepingBackupHistory() = withFiles { root ->
        val app = File(root, "app").apply { mkdirs() }
        val db = File(root, "db.sqlite").apply { writeText("old db") }
        File("${db.path}-wal").writeText("old WAL")
        File(app, "images/stale.jpg").apply { parentFile?.mkdirs(); writeText("stale") }
        File(app, "backups/history.enc").apply { parentFile?.mkdirs(); writeText("history") }
        val life = File(root, "life").apply { mkdirs() }
        File(life, "archive.json.enc").writeText("old life")
        val password = File(root, "password").apply { writeText("old password") }
        val prepared = prepare(root)
        val transaction = BackupRestoreTransaction(File(root, "pending"), app, db, life, password)

        transaction.stage(prepared)
        assertEquals("old db", db.readText())
        assertEquals("恢复完成", transaction.applyPending())
        assertEquals("new db", db.readText())
        assertFalse(File("${db.path}-wal").exists())
        assertEquals("voice", File(app, "diary/audio/23/voice.m4a").readText())
        assertFalse(File(app, "images/stale.jpg").exists())
        assertEquals("history", File(app, "backups/history.enc").readText())
        assertEquals("new encrypted life", File(life, "archive.json.enc").readText())
        assertEquals("new encrypted password", password.readText())
        assertNull(transaction.applyPending())
    }

    @Test
    fun installationFailureRestoresDatabaseMediaLifeArchiveAndPassword() = withFiles { root ->
        val app = File(root, "app").apply { mkdirs() }
        val db = File(root, "db.sqlite").apply { writeText("old db") }
        File(app, "images/old.jpg").apply { parentFile?.mkdirs(); writeText("old photo") }
        val life = File(root, "life").apply { mkdirs() }
        File(life, "archive.json.enc").writeText("old life")
        val password = File(root, "password").apply { writeText("old password") }
        val transaction = BackupRestoreTransaction(File(root, "pending"), app, db, life, password) { src, dest ->
            if (src.path.endsWith("incoming/backup_password.sec")) error("disk failed")
            dest.parentFile?.mkdirs()
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }

        transaction.stage(prepare(root))
        val events = mutableListOf<PreparationProgress>()
        assertEquals("恢复失败，已还原原有数据", transaction.applyPending(PreparationReporter(events::add)))
        assertEquals(listOf(CHECK_BACKUP, RESTORE_FILES, ROLLBACK, null), events.map { it.current })
        assertEquals(listOf(CHECK_BACKUP, ROLLBACK), events.last().completed, "Failed file replacement must not count as completed")
        assertEquals("old db", db.readText())
        assertEquals("old photo", File(app, "images/old.jpg").readText())
        assertFalse(File(app, "diary").exists())
        assertEquals("old life", File(life, "archive.json.enc").readText())
        assertEquals("old password", password.readText())
    }

    @Test
    fun processDeathDuringReplacementRollsBackOnNextStartup() = withFiles { root ->
        val app = File(root, "app").apply { mkdirs() }
        val db = File(root, "db.sqlite").apply { writeText("old db") }
        val pending = File(root, "pending")
        val life = File(root, "life")
        val password = File(root, "password")
        val interrupted = BackupRestoreTransaction(pending, app, db, life, password) { src, dest ->
            if (src.path.endsWith("incoming/life_archive")) throw SimulatedProcessDeath()
            dest.parentFile?.mkdirs()
            Files.move(src.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        interrupted.stage(prepare(root))
        assertFailsWith<SimulatedProcessDeath> { interrupted.applyPending() }
        assertEquals("new db", db.readText())

        val restarted = BackupRestoreTransaction(pending, app, db, life, password)
        assertEquals("恢复中断，已还原原有数据", restarted.applyPending())
        assertEquals("old db", db.readText())
        assertFalse(File(app, "diary").exists())
        assertFalse(pending.exists())
    }

    @Test
    fun everyReplacementBoundaryRollsBackDatabaseKeysMediaAndSidecarsAfterProcessDeath() {
        for (boundary in 1..14) for (afterMove in listOf(false, true)) withFiles { root ->
            val originals = mapOf("db" to "old database", "db-wal" to "old WAL", "db-shm" to "old SHM",
                "db-journal" to "old journal", "key" to "old key", "password" to "old password",
                "app/diary/old.m4a" to "old recording", "app/images/old.jpg" to "old image",
                "life/archive.json.enc" to "old life")
            originals.forEach { (path, content) ->
                File(root, path).apply { parentFile?.mkdirs(); writeText(content) }
            }
            val pending = File(root, "pending")
            val incoming = File(pending, "incoming").toPath()
            val rollback = File(pending, "rollback").toPath()
            var replacementMoves = 0
            val interrupted = BackupRestoreTransaction(pending, File(root, "app"), File(root, "db"),
                File(root, "life"), File(root, "password"), databaseKey = File(root, "key"),
                move = { from, to ->
                    val replacing = from.toPath().startsWith(incoming) || to.toPath().startsWith(rollback)
                    if (replacing) replacementMoves++
                    if (replacing && replacementMoves == boundary && !afterMove) throw SimulatedProcessDeath()
                    to.parentFile?.mkdirs()
                    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    if (replacing && replacementMoves == boundary && afterMove) throw SimulatedProcessDeath()
                })
            interrupted.stage(prepare(root).apply { resolve("database_key.sec").writeText("new key") })
            assertFailsWith<SimulatedProcessDeath>("boundary=$boundary afterMove=$afterMove") { interrupted.applyPending() }
            val restarted = BackupRestoreTransaction(pending, File(root, "app"), File(root, "db"),
                File(root, "life"), File(root, "password"), databaseKey = File(root, "key"))
            assertEquals("恢复中断，已还原原有数据", restarted.applyPending())
            originals.forEach { (path, content) -> assertEquals(content, File(root, path).readText(), path) }
            assertEquals(originals.keys, root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.toSet())
            assertNull(restarted.applyPending())
            // A later normal launch must never replay the old rollback over new user edits.
            File(root, "db").writeText("new user data")
            assertNull(restarted.applyPending())
            assertEquals("new user data", File(root, "db").readText())
        }
    }

    private fun prepare(root: File): File = File(root, "prepared").apply {
        mkdirs()
        resolve("database.db").writeText("new db")
        resolve("app_data/diary/audio/23/voice.m4a").apply { parentFile?.mkdirs(); writeText("voice") }
        resolve("life_archive/archive.json.enc").apply { parentFile?.mkdirs(); writeText("new encrypted life") }
        resolve("backup_password.sec").writeText("new encrypted password")
    }

    private fun withFiles(block: (File) -> Unit) {
        val root = Files.createTempDirectory("restore-test").toFile()
        try { block(root) } finally { root.deleteRecursively() }
    }

    private class SimulatedProcessDeath : Error()
}
