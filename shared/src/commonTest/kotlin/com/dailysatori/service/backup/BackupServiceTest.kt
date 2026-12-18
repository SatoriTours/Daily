package com.dailysatori.service.backup

import com.dailysatori.service.diagnostics.*
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.Json

class BackupServiceTest {
    @Test fun scheduledBackupHasDistinctSkippedCompletedAndFailedDiagnosticEnds() = runBlocking {
        val previous = DiagnosticLog.diagnostics
        val events = mutableListOf<SafeDiagnosticEvent>()
        DiagnosticLog.diagnostics = Diagnostics(DiagnosticSink { events.add(it) })
        try {
            val missing = backupFixture(password = null)
            assertEquals(BackupOutcome.NOT_CONFIGURED, missing.service.backupIfConfigured())
            assertEquals(DiagnosticCode.OPERATION_SKIPPED, events.last().eventCode)
            assertNull(missing.settings[SettingKeys.lastBackupTime])
            val ready = backupFixture()
            ready.files.seedFile(ready.files.databasePathValue, "database")
            assertEquals(BackupOutcome.COMPLETED, ready.service.backupIfConfigured())
            assertEquals(DiagnosticCode.OPERATION_END, events.last().eventCode)
            ready.files.checkpoint = { if (it == "zip") error("write failed") }
            assertEquals(BackupOutcome.FAILED, ready.service.backupIfConfigured())
            assertEquals(DiagnosticCode.OPERATION_FAILED, events.last().eventCode)
        } finally { DiagnosticLog.diagnostics = previous }
    }

    @Test fun catchUpAndPeriodicCannotWriteTwoArchivesWithinTheSameSuccessWindow() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "database")
        assertTrue(fixture.service.isScheduledBackupDue())
        assertEquals(BackupOutcome.COMPLETED, fixture.service.backupIfConfigured(onlyWhenDue = true))
        assertFalse(fixture.service.isScheduledBackupDue())
        assertEquals(BackupOutcome.NOT_DUE, fixture.service.backupIfConfigured(onlyWhenDue = true))
    }

    @Test fun scheduledBackupWithoutConfigurationSkipsWithoutRecordingSuccess() = runBlocking {
        val fixtures = listOf(backupFixture(password = null), backupFixture().also { it.settings.remove(SettingKeys.backupDir) })
        for (fixture in fixtures) {
            assertEquals(BackupOutcome.NOT_CONFIGURED, fixture.service.backupIfConfigured())
            assertNull(fixture.settings[SettingKeys.lastBackupTime])
            assertFalse(fixture.service.backupNow())
        }
    }

    @Test fun portableRestoreUsesTheProvidedKeyAndRejectsMissingDescriptorsBeforeStaging() = runBlocking {
        val key = com.dailysatori.service.security.DatabaseKey.fromHex("12".repeat(32))
        val content = mapOf("daily_satori.db" to "restored-db", "life_archive.json" to "{\"records\":[]}",
            "database_key.json" to key.portableJson())
        val manifest = BackupManifest(formatVersion = 2, schemaVersion = DatabaseConfig.currentSchemaVersion,
            sourceAppDataDir = "/old", files = content.map { BackupManifestFile(it.key, it.value.encodeToByteArray().size.toLong(), it.value) })
        val extra = content.filterKeys { it != "daily_satori.db" } + ("manifest.json" to Json.encodeToString(manifest))
        val fixture = backupFixture()
        fixture.files.seedRestorableBackup("portable.enc", "password", extraFiles = extra)
        assertTrue(fixture.service.restore("portable.enc", "password"))
        assertContentEquals(key.sqlCipherPassword(), fixture.secrets.restoredKeys.single()!!.sqlCipherPassword())
        assertTrue(fixture.files.exists("/pending/database_key.sec"))
        assertFalse(fixture.files.exists("/cache/restore_temp/database_key.json"))
        assertFalse(fixture.files.exists("/pending/database_key.json"))
        val missing = backupFixture()
        missing.files.seedRestorableBackup("missing.enc", "password", extraFiles = extra - "database_key.json")
        assertFalse(missing.service.restore("missing.enc", "password"))
        assertTrue(missing.secrets.preparedRestoredDatabases.isEmpty())
        assertFalse(missing.files.exists("/pending/database.db"))
    }

    @Test fun backupCarriesPortableDatabaseKeyButNeverDeviceKeyEnvelopes() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.getDatabasePath(), "database")
        fixture.files.seedFile("/app/database_key.sec", "must not export")
        fixture.files.seedFile("/app/backup_password.sec", "must not export")
        assertTrue(fixture.service.backupNow())
        val entries = fixture.files.zipEntries.single()
        assertTrue("database_key.json" in entries)
        assertFalse("database_key.sec" in entries)
        assertFalse("backup_password.sec" in entries)
    }
    @Test fun portableKeyIsRemovedBeforePreparingTheRestoredDatabase() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedPortableBackup("portable.enc", "password")
        fixture.secrets.onPrepare = {
            assertFalse(fixture.files.exists("/cache/restore_temp/database_key.json"))
        }
        assertTrue(fixture.service.restore("portable.enc", "password"))
    }

    @Test fun portableKeyDeletionFailureStopsRestoreBeforeStagingAndAllowsRetry() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedPortableBackup("portable.enc", "password")
        fixture.files.refusePortableKeyDeletion = true
        assertFalse(fixture.service.restore("portable.enc", "password"))
        assertTrue(fixture.secrets.preparedRestoredDatabases.isEmpty())
        assertFalse(fixture.files.restartCalled)
        assertFalse(fixture.files.exists("/pending/database.db"))
        assertFalse(fixture.service.isBackingUp.value)
        fixture.files.refusePortableKeyDeletion = false
        assertTrue(fixture.service.restore("portable.enc", "password"))
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test fun backupDoesNotReportSuccessWhenPlaintextKeyCleanupFailsAndAllowsRetry() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.getDatabasePath(), "database")
        fixture.files.refusePortableKeyDeletion = true
        assertFalse(fixture.service.backupNow())
        assertTrue(fixture.files.listFilesRecursively("/cache").any { it.endsWith("/database_key.json") })
        assertFalse(fixture.service.isBackingUp.value)
        fixture.files.refusePortableKeyDeletion = false
        assertTrue(fixture.service.backupNow())
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test fun portableVerificationRemovesKeyBeforeDatabasePreparation() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedPortableBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc", "password")
        fixture.secrets.onPrepare = {
            assertFalse(fixture.files.exists("/cache/verify_temp/content/database_key.json"))
        }
        assertEquals(BackupVerificationStatus.PASSED, fixture.service.verifyLatestBackup("password").status)
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test fun backupStageFailuresPreserveLiveDataAndHistoryAndCanBeRetried() = runBlocking {
        for (stage in listOf("snapshot", "zip", "encrypt", "publish")) {
            val fixture = backupFixture()
            fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
            fixture.files.seedFile("/app/diary/audio/voice.m4a", "original voice")
            fixture.files.seedBackup("daily_satori_backup_2026-05-20-12-00-00.zip.enc")
            fixture.files.checkpoint = { if (it == stage) error("simulated disk failure") }
            assertFalse(fixture.service.backupNow(), stage)
            assertEquals("original database", fixture.files.readText(fixture.files.getDatabasePath()), stage)
            assertEquals("original voice", fixture.files.readText("/app/diary/audio/voice.m4a"), stage)
            assertTrue(fixture.service.listBackups().any { it.name == "daily_satori_backup_2026-05-20-12-00-00.zip.enc" }, stage)
            assertTrue(fixture.files.deletedBackups.isEmpty(), stage)
            assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty(), stage)
            assertFalse(fixture.service.isBackingUp.value, stage)
            fixture.files.checkpoint = null
            assertTrue(fixture.service.backupNow(), stage)
        }
    }

    @Test fun restoreStageFailuresLeaveAllLiveFilesUntouchedAndCanBeRetried() = runBlocking {
        for (stage in listOf("decrypt", "extract", "stage")) {
            val fixture = backupFixture()
            fixture.files.seedPortableBackup("portable.enc", "password")
            fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
            fixture.files.seedFile("/app/diary/audio/voice.m4a", "original voice")
            fixture.files.seedFile("/app/database_key.sec", "original wrapped key")
            fixture.files.checkpoint = { if (it == stage) error("simulated disk failure") }
            assertFalse(fixture.service.restore("portable.enc", "password"), stage)
            assertEquals("original database", fixture.files.readText(fixture.files.getDatabasePath()), stage)
            assertEquals("original voice", fixture.files.readText("/app/diary/audio/voice.m4a"), stage)
            assertEquals("original wrapped key", fixture.files.readText("/app/database_key.sec"), stage)
            assertFalse(fixture.files.exists("/pending/database.db"), stage)
            assertFalse(fixture.files.restartCalled, stage)
            assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty(), stage)
            assertFalse(fixture.service.isBackingUp.value, stage)
            fixture.files.checkpoint = null
            assertTrue(fixture.service.restore("portable.enc", "password"), stage)
        }
    }

    @Test fun backupAndRestoreCancellationCleanPartialFilesAndReleaseTheLock() = runBlocking {
        for (stage in listOf("snapshot", "zip", "encrypt", "decrypt", "extract", "stage")) {
            val fixture = backupFixture()
            fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
            fixture.files.seedPortableBackup("portable.enc", "password")
            fixture.files.checkpoint = { if (it == stage) throw kotlinx.coroutines.CancellationException("cancel") }
            val backingUp = stage in listOf("snapshot", "zip", "encrypt")
            kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> {
                if (backingUp) fixture.service.backupNow() else fixture.service.restore("portable.enc", "password")
            }
            assertEquals("original database", fixture.files.readText(fixture.files.getDatabasePath()), stage)
            assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty(), stage)
            assertFalse(fixture.files.exists("/pending/database.db"), stage)
            assertFalse(fixture.service.isBackingUp.value, stage)
            fixture.files.checkpoint = null
            assertTrue(if (backingUp) fixture.service.backupNow() else fixture.service.restore("portable.enc", "password"), stage)
        }
    }

    @Test fun plaintextZipCleanupFailureCannotReportBackupSuccess() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
        fixture.files.refuseZipDeletion = true
        assertFalse(fixture.service.backupNow())
        assertTrue(fixture.service.lastMessage.value.contains("清理失败"))
        assertFalse(fixture.service.isBackingUp.value)
        fixture.files.refuseZipDeletion = false
        assertTrue(fixture.service.backupNow())
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test fun malformedPortableKeysNeverStageRestoreAndLeaveNoPlaintext() = runBlocking {
        for (invalid in listOf("", "not-json", "{}",
                """{"version":1,"encoding":"raw-256-hex","keyHex":"bad","cipherCompatibility":4}""",
                "x".repeat(1025))) {
            val fixture = backupFixture()
            fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
            fixture.files.seedPortableBackup("portable.enc", "password", portableKey = invalid)
            assertFalse(fixture.service.restore("portable.enc", "password"))
            assertEquals("original database", fixture.files.readText(fixture.files.getDatabasePath()))
            assertFalse(fixture.files.exists("/pending/database.db"))
            assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
            fixture.files.seedPortableBackup("portable.enc", "password")
            assertTrue(fixture.service.restore("portable.enc", "password"))
        }
    }

    @Test fun publishedBackupMustBeReadBackIntactBeforeAdvancingSuccessOrPruningHistory() = runBlocking {
        for (fault in listOf("missing", "truncated", "corrupt", "renamed", "unreadable")) {
            val fixture = backupFixture()
            fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
            fixture.settings[SettingKeys.lastBackupTime] = "123"
            fixture.files.seedBackup(nameAt(fixture.clock.time - 1.days))
            fixture.files.seedBackup(nameAt(fixture.clock.time - 20.days))
            fixture.files.publicationFault = fault
            assertFalse(fixture.service.backupNow(), fault)
            assertEquals("123", fixture.settings[SettingKeys.lastBackupTime], fault)
            assertTrue(fixture.files.deletedBackups.isEmpty(), fault)
            assertEquals("original database", fixture.files.readText(fixture.files.getDatabasePath()), fault)
            assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty(), fault)
            assertFalse(fixture.service.isBackingUp.value, fault)
            fixture.files.publicationFault = null
            fixture.clock.time += 1.seconds
            assertTrue(fixture.service.backupNow(), fault)
        }
    }

    @Test fun cancellationDuringPublishedReadbackNeverCommitsBackupSuccess() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
        fixture.settings[SettingKeys.lastBackupTime] = "123"
        fixture.files.checkpoint = { if (it == "readback") throw kotlinx.coroutines.CancellationException("cancel readback") }
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.service.backupNow() }
        assertEquals("123", fixture.settings[SettingKeys.lastBackupTime])
        assertTrue(fixture.files.deletedBackups.isEmpty())
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
        assertFalse(fixture.service.isBackingUp.value)
        fixture.files.checkpoint = null
        fixture.clock.time += 1.seconds
        assertTrue(fixture.service.backupNow())
    }

    @Test fun cleanupFailureCannotCommitBackupTimeOrPrunePreviousSnapshots() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
        fixture.settings[SettingKeys.lastBackupTime] = "123"
        fixture.files.seedBackup(nameAt(fixture.clock.time - 1.days))
        fixture.files.seedBackup(nameAt(fixture.clock.time - 20.days))
        fixture.files.refusePortableKeyDeletion = true
        assertFalse(fixture.service.backupNow())
        assertEquals("123", fixture.settings[SettingKeys.lastBackupTime])
        assertTrue(fixture.files.deletedBackups.isEmpty())
        assertFalse(fixture.service.isBackingUp.value)
        fixture.files.refusePortableKeyDeletion = false
        fixture.clock.time += 1.seconds
        assertTrue(fixture.service.backupNow())
    }

    @Test fun restoreDeletesSourcePlaintextBeforePublishingThePendingSnapshot() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedPortableBackup("portable.enc", "password")
        fixture.files.checkpoint = {
            if (it == "stage") {
                assertTrue(fixture.files.listFilesRecursively("/cache/restore_temp").all {
                    path -> path.startsWith("/cache/restore_temp/_restore/")
                })
            }
        }
        assertTrue(fixture.service.restore("portable.enc", "password"))
    }

    @Test fun stagedRestoreCannotBeReportedAsFailedBecauseItsEmptySourceDirectoryCannotBeDeleted() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.getDatabasePath(), "original database")
        fixture.files.seedPortableBackup("portable.enc", "password")
        fixture.files.checkpoint = { if (it == "stage") fixture.files.refuseRestoreDirectoryDeletion = true }
        assertTrue(fixture.service.restore("portable.enc", "password"))
        assertTrue(fixture.files.exists("/pending/database.db"))
        assertEquals("original database", fixture.files.readText(fixture.files.getDatabasePath()))
        assertTrue(fixture.service.lastMessage.value.contains("恢复已准备"))
        assertTrue(fixture.service.lastMessage.value.contains("restart manually"))
        assertTrue(fixture.service.lastMessage.value.contains("重启"))
        assertTrue(fixture.files.listFilesRecursively("/cache/restore_temp").isEmpty())
        assertFalse(fixture.service.isBackingUp.value)
    }

    @Test fun stagedLegacyRestoreRetainsManualRestartAndMissingLifeArchiveWarnings() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedRestorableBackup("legacy.enc", "password")
        fixture.files.checkpoint = { if (it == "stage") fixture.files.refuseRestoreDirectoryDeletion = true }
        assertTrue(fixture.service.restore("legacy.enc", "password"))
        assertTrue(fixture.service.lastMessage.value.contains("restart manually"))
        assertTrue(fixture.service.lastMessage.value.contains("legacy backup"))
        assertTrue(fixture.files.exists("/pending/preserve-life-archive"))
    }

    @Test
    fun verificationNeverFallsBackToSavedPassword() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        val result = fixture.service.verifyLatestBackup()
        assertEquals(BackupVerificationIssue.NO_PASSWORD, result.issue)
        assertEquals(BackupVerificationStatus.INCOMPLETE, result.status)
        assertTrue(fixture.secrets.preparedRestoredDatabases.isEmpty())
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
        fixture.files.seedFile(fixture.files.databasePathValue, "live database")
        assertTrue(fixture.service.backupNow()) // Saved password still works for normal backup.
        assertEquals("correct horse battery", fixture.files.encryptPasswords.single())
    }

    @Test
    fun missingImagesAreLoggedWithoutBlockingBackupAndExistingDiaryFilesAreIncluded() = runBlocking {
        val fixture = backupFixture()
        val diaryImage = BackupAttachmentReference(BackupAttachmentSource.DIARY_IMAGE, 7, null,
            "/app/diary_images/photo.jpg", "diary_images/photo.jpg")
        val diaryAudio = BackupAttachmentReference(BackupAttachmentSource.DIARY_ATTACHMENT, 23, 7,
            "/app/diary/audio/7/voice.m4a", "diary/audio/7/voice.m4a")
        val cover = BackupAttachmentReference(BackupAttachmentSource.ARTICLE_COVER, 71, 71,
            "images/20241025_140752-2408", "images/20241025_140752-2408")
        fixture.secrets.references = listOf(diaryImage, diaryAudio, cover)
        fixture.files.seedFile(fixture.files.databasePathValue, "live database")
        fixture.files.seedFile("/app/${diaryAudio.relativePath}", "diary audio")

        assertTrue(fixture.service.backupNow())
        assertEquals(1, fixture.files.writtenBackups.size)
        val logPath = "/app/$BackupAttachmentLogDirectory/missing-attachments.log"
        val report = fixture.files.readText(logPath)
        assertTrue(report.contains("source=article.cover_image recordId=71 rowId=71"))
        assertTrue(report.contains("originalPath=images/20241025_140752-2408"))
        assertTrue(report.contains("expectedPath=diary_images/photo.jpg"))
        assertTrue(diaryAudio.relativePath in fixture.files.zipEntries.single())
        assertFalse(diaryImage.relativePath in fixture.files.zipEntries.single())
        assertFalse(report.contains("correct horse battery"))
        assertEquals("live database", fixture.files.readText(fixture.files.databasePathValue))

        fixture.files.seedFile("/app/${diaryImage.relativePath}", "diary image")
        fixture.files.seedFile("/app/${cover.relativePath}", "cover")
        assertTrue(fixture.service.backupNow())
        val entries = fixture.files.zipEntries.last()
        assertTrue(diaryImage.relativePath in entries)
        assertTrue(diaryAudio.relativePath in entries)
        assertFalse(entries.any { it.startsWith("$BackupAttachmentLogDirectory/") })
    }

    @Test
    fun failedAttachmentLogWriteDoesNotBlockBackupWithMissingImages() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "live database")
        fixture.secrets.references = listOf(BackupAttachmentReference(BackupAttachmentSource.DIARY_IMAGE,
            7, null, "diary_images/missing.jpg", "diary_images/missing.jpg"))
        fixture.files.failAttachmentLogWrite = true

        assertTrue(fixture.service.backupNow())
        assertEquals(1, fixture.files.writtenBackups.size)
        assertEquals(fixture.secrets.references, fixture.service.missingAttachments.value)
        assertTrue(fixture.service.lastMessage.value.startsWith("Backup completed:"))
    }

    @Test
    fun verificationFailureRetainsStepsCauseAndCleanupWithoutPrivateExceptionText() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        fixture.secrets.onPrepare = {
            throw IllegalStateException("private diary token password", IllegalArgumentException("private SQL value"))
        }
        val result = fixture.service.verifyLatestBackup("correct horse battery")
        assertEquals(BackupVerificationStage.PREPARING, result.stage)
        val report = result.toString()
        assertTrue(report.contains("FAIL migrate_and_prepare_secrets"))
        assertTrue(report.contains("IllegalStateException"))
        assertTrue(report.contains("IllegalArgumentException"))
        assertTrue(report.contains("OK cleanup"))
        assertFalse(report.contains("private diary"))
        assertFalse(report.contains("private SQL"))
        assertFalse(report.contains("correct horse battery"))
    }

    @Test
    fun cleanupFailureRetainsTheOriginalFailureAsWellAsCleanupDiagnostics() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        fixture.secrets.onPrepare = {
            fixture.files.failCleanup = true
            error("备份缺少附件，已取消恢复")
        }
        val result = fixture.service.verifyLatestBackup("correct horse battery")
        assertEquals(BackupVerificationStage.CLEANUP, result.stage)
        assertTrue(result.diagnosticLog.contains("FAIL migrate_and_prepare_secrets"))
        assertTrue(result.diagnosticLog.contains("备份缺少附件，已取消恢复"))
        assertTrue(result.diagnosticLog.contains("FAIL cleanup"))
        assertFalse(fixture.service.isBackingUp.value)
    }

    @Test
    fun verificationChecksLatestBackupWithoutStagingRestartingOrChangingLiveData() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "live database")
        fixture.files.seedFile("/app/images/live.jpg", "live photo")
        fixture.files.seedRestorableBackup("daily_satori_backup_2026-05-20-12-00-00.zip.enc", "old password")
        val name = "daily_satori_backup_2026-05-21-12-00-00.zip.enc"
        fixture.files.seedCurrentBackup(name)

        val result = fixture.service.verifyLatestBackup("correct horse battery")

        assertEquals(BackupVerificationStatus.PASSED, result.status)
        assertEquals(name, result.fileName)
        assertEquals(BackupVerificationStage.COMPLETE, result.stage)
        assertEquals("live database", fixture.files.readText(fixture.files.databasePathValue))
        assertEquals("live photo", fixture.files.readText("/app/images/live.jpg"))
        assertFalse(fixture.files.exists("/pending"))
        assertFalse(fixture.files.restartCalled)
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
        assertNull(fixture.settings[SettingKeys.lastBackupTime])
        assertTrue(fixture.files.deletedBackups.isEmpty())
        assertFalse(fixture.service.isBackingUp.value)
    }

    @Test
    fun brokenLatestBackupNeverFallsBackToAnOlderGoodBackup() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-20-12-00-00.zip.enc")
        val latest = "daily_satori_backup_2026-05-21-12-00-00.zip.enc"
        fixture.files.seedCurrentBackup(latest, damaged = true)

        val result = fixture.service.verifyLatestBackup("correct horse battery")

        assertEquals(BackupVerificationStatus.FAILED, result.status)
        assertEquals(latest, result.fileName)
        assertEquals(BackupVerificationStage.FILES, result.stage)
        assertTrue(fixture.secrets.preparedRestoredDatabases.isEmpty())
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test
    fun wrongPasswordCanBeRetriedWithoutSavingIt() = runBlocking {
        val fixture = backupFixture()
        val name = "daily_satori_backup_2026-05-21-12-00-00.zip.enc"
        fixture.files.seedCurrentBackup(name, password = "previous password")
        val failed = fixture.service.verifyLatestBackup("wrong password")
        assertEquals(BackupVerificationStage.DECRYPTING, failed.stage)
        assertEquals(BackupVerificationStatus.FAILED, failed.status)
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())

        assertEquals(BackupVerificationStatus.PASSED,
            fixture.service.verifyLatestBackup("previous password", name).status)
        assertEquals(BackupVerificationIssue.NO_PASSWORD, fixture.service.verifyLatestBackup().issue)
        fixture.files.seedFile(fixture.files.databasePathValue, "live database")
        assertTrue(fixture.service.backupNow())
        assertEquals("correct horse battery", fixture.files.encryptPasswords.single())
    }

    @Test
    fun retryDoesNotSilentlyTestADifferentNewerFile() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        val result = fixture.service.verifyLatestBackup("previous password", "daily_satori_backup_2026-05-20-12-00-00.zip.enc")
        assertEquals(BackupVerificationStatus.INCOMPLETE, result.status)
        assertEquals(BackupVerificationIssue.BACKUP_CHANGED, result.issue)
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test
    fun legacyBackupOnlyReceivesLimitedValidation() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedRestorableBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc", "correct horse battery")
        val result = fixture.service.verifyLatestBackup("correct horse battery")
        assertEquals(BackupVerificationStatus.LIMITED, result.status)
        assertFalse(fixture.files.exists("/pending"))
        assertFalse(fixture.files.restartCalled)
    }

    @Test
    fun missingDirectoryOrBackupCannotBeReportedAsPassed() = runBlocking {
        val fixture = backupFixture()
        assertEquals(BackupVerificationIssue.NO_BACKUP, fixture.service.verifyLatestBackup().issue)
        fixture.settings.remove(SettingKeys.backupDir)
        assertEquals(BackupVerificationIssue.NO_DIRECTORY, fixture.service.verifyLatestBackup().issue)
        assertFalse(fixture.service.isBackingUp.value)
    }

    @Test
    fun missingPasswordIsIncompleteInsteadOfCorruption() = runBlocking {
        val fixture = backupFixture(password = null)
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        val result = fixture.service.verifyLatestBackup()
        assertEquals(BackupVerificationStatus.INCOMPLETE, result.status)
        assertEquals(BackupVerificationIssue.NO_PASSWORD, result.issue)
    }

    @Test
    fun cancellationCleansPlaintextAndReleasesOperationLock() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        fixture.secrets.onPrepare = { throw kotlinx.coroutines.CancellationException("cancel") }
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.service.verifyLatestBackup("correct horse battery") }
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
        assertFalse(fixture.service.isBackingUp.value)
        fixture.secrets.onPrepare = null
        assertEquals(BackupVerificationStatus.PASSED, fixture.service.verifyLatestBackup("correct horse battery").status)
    }

    @Test
    fun concurrentBackupRestoreAndVerificationCannotInterruptAnActiveCheck() = runBlocking {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val fixture = backupFixture(life = object : LifeArchiveBackup {
            override suspend fun exportSnapshot() = "{\"records\":[]}"
            override suspend fun prepareRestore(snapshot: String): ByteArray {
                entered.complete(Unit)
                release.await()
                return "secured".encodeToByteArray()
            }
        })
        val name = "daily_satori_backup_2026-05-21-12-00-00.zip.enc"
        fixture.files.seedCurrentBackup(name)
        val first = async { fixture.service.verifyLatestBackup("correct horse battery") }
        entered.await()
        assertTrue(fixture.service.isBackingUp.value)
        assertEquals(BackupVerificationIssue.BUSY, fixture.service.verifyLatestBackup().issue)
        assertFalse(fixture.service.backupNow())
        assertFalse(fixture.service.restore(name, "correct horse battery"))
        assertTrue(fixture.service.isBackingUp.value)
        release.complete(Unit)
        assertEquals(BackupVerificationStatus.PASSED, first.await().status)
        assertFalse(fixture.service.isBackingUp.value)
        assertFalse(fixture.files.exists("/pending"))
    }

    @Test
    fun directoryAccessFailureIsNotMisreportedAsAnEmptyBackupList() = runBlocking {
        val fixture = backupFixture()
        fixture.files.failList = true
        val result = fixture.service.verifyLatestBackup("correct horse battery")
        assertEquals(BackupVerificationStatus.FAILED, result.status)
        assertEquals(BackupVerificationStage.SELECTING, result.stage)
        assertFalse(fixture.service.isBackingUp.value)
    }

    @Test
    fun unreadableLatestFileFailsWithoutTryingOlderFiles() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        fixture.files.failRead = true
        assertEquals(BackupVerificationStage.READING, fixture.service.verifyLatestBackup("correct horse battery").stage)
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test
    fun cleanupFailurePreventsReportingAPassAndCanBeRetried() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup("daily_satori_backup_2026-05-21-12-00-00.zip.enc")
        fixture.secrets.onPrepare = { fixture.files.failCleanup = true }
        val result = fixture.service.verifyLatestBackup("correct horse battery")
        assertEquals(BackupVerificationStatus.FAILED, result.status)
        assertEquals(BackupVerificationStage.CLEANUP, result.stage)
        fixture.secrets.onPrepare = null
        fixture.files.failCleanup = false
        assertEquals(BackupVerificationStatus.PASSED, fixture.service.verifyLatestBackup("correct horse battery").status)
        assertTrue(fixture.files.listFilesRecursively("/cache").isEmpty())
    }

    @Test
    fun invalidCalendarDatesAndUnrelatedFilenamesAreNotConsideredLatest() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedBackup("daily_satori_backup_2026-99-99-00-00-00.zip.enc")
        fixture.files.seedBackup("zzz.zip.enc")
        val name = "daily_satori_backup_2026-05-21-12-00-00_hint_abc.zip.enc"
        fixture.files.seedCurrentBackup(name)
        assertEquals(name, fixture.service.verifyLatestBackup("correct horse battery").fileName)
    }

    @Test
    fun latestBackupAndListOrderLocalNamesIncludingLegacyHints() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedCurrentBackup(nameAt(Instant.parse("2026-05-21T12:00:00Z")))
        fixture.files.seedCurrentBackup(nameAt(Instant.parse("2026-05-21T12:15:00Z")).replace(".zip.enc", "_hint_abc.zip.enc"))
        val latest = nameAt(Instant.parse("2026-05-21T12:30:00Z"))
        fixture.files.seedCurrentBackup(latest)

        assertEquals(latest, fixture.service.listBackups().first().name)
        val result = fixture.service.verifyLatestBackup("correct horse battery")
        assertEquals(latest, result.fileName)
        assertEquals("2026-05-21T12:30:00Z", result.backupTime)
    }

    @Test
    fun legacyBackupStagesAndReportsThatLifeArchiveWasNotIncluded() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedRestorableBackup("legacy.enc", "file password")

        assertTrue(fixture.service.restore("legacy.enc", "file password"))
        assertTrue(fixture.files.exists("/pending/preserve-life-archive"))
        assertTrue(fixture.service.lastMessage.value.contains("legacy backup"))
        assertFalse(fixture.files.exists("/pending/life_archive/archive.json.enc"))
    }

    @Test
    fun selectedFileRestoreNeedsNeitherBackupDirectoryNorSavedPassword() = runBlocking {
        val fixture = backupFixture(password = null)
        fixture.settings.remove(SettingKeys.backupDir)
        fixture.files.seedRestorableBackup("chosen.enc", "file password", images = mapOf("photo.jpg" to "photo"))

        assertTrue(fixture.service.restoreFile("chosen.enc", "file password"))
        assertEquals("photo", fixture.files.readText("/app/images/photo.jpg"))
        assertTrue(fixture.files.exists("/pending/needs-backup-directory"))
        assertEquals("secured:file password", fixture.files.readText("/pending/backup_password.sec"))
    }

    @Test
    fun restartFailureKeepsPreparedRestoreAndRequestsManualRestart() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "original database")
        fixture.files.seedRestorableBackup("chosen.enc", "file password", database = "new database")
        fixture.files.failRestart = true

        assertTrue(fixture.service.restore("chosen.enc", "file password"))
        assertEquals("Restore ready: legacy backup; restart manually", fixture.service.lastMessage.value)
        assertEquals("original database", fixture.files.readText(fixture.files.databasePathValue))
        assertEquals("new database", fixture.files.readText("/pending/database.db"))
    }

    @Test
    fun restoreDoesNotCopyAlreadyExtractedAttachmentsAgain() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedRestorableBackup("test.zip.enc", "file password", images = mapOf("photo.jpg" to "photo"))

        assertTrue(fixture.service.restore("test.zip.enc", "file password"))
        assertEquals("photo", fixture.files.readText("/app/images/photo.jpg"))
        assertFalse(fixture.files.copiedFiles.any { (source, destination) ->
            source == "/cache/restore_temp/images/photo.jpg" && destination.contains("_restore/app_data")
        })
    }
    @Test
    fun backupFileNameDoesNotIncludePasswordHint() {
        val name = backupFileName("2026-05-04-10-30-00", "correct horse battery")

        assertEquals("daily_satori_backup_2026-05-04-10-30-00.zip.enc", name)
    }

    @Test
    fun legacyPasswordHintIsParsedFromBackupFileName() {
        val hint = backupPasswordHint("daily_satori_backup_2026-05-04-10-30-00_hint_abc.zip.enc")

        assertEquals("abc", hint)
    }

    @Test
    fun passwordHintReturnsNullForOldNames() {
        val hint = backupPasswordHint("daily_satori_backup_2026-05-04-10-30-00.zip.enc")

        assertNull(hint)
    }

    @Test
    fun backupRequiresSelectedDirectory() = runBlocking {
        val fixture = backupFixture()
        fixture.settings.remove(SettingKeys.backupDir)

        val result = fixture.service.backupNow()

        assertFalse(result)
        assertEquals("请先选择备份目录", fixture.service.lastMessage.value)
        assertFalse(fixture.service.isBackingUp.value)
        assertTrue(fixture.files.writtenBackups.isEmpty())
    }

    @Test
    fun backupRequiresSavedPasswordWithMinimumLength() = runBlocking {
        val fixture = backupFixture(password = "too-short")

        val result = fixture.service.backupNow()

        assertFalse(result)
        assertEquals("请先设置备份密码", fixture.service.lastMessage.value)
        assertTrue(fixture.files.writtenBackups.isEmpty())
    }

    @Test
    fun backupWritesEncryptedDatabaseAndImageArchiveToSelectedDirectory() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        fixture.files.seedFile("${fixture.files.imagesDirPath}/cover.jpg", "cover")
        fixture.files.seedFile("${fixture.files.diaryImagesDirPath}/mood.png", "mood")

        val result = fixture.service.backupNow()

        assertTrue(result)
        val backup = fixture.files.writtenBackups.single()
        assertEquals("content://selected-backup-dir", backup.directory)
        assertTrue(backup.name.startsWith("daily_satori_backup_"))
        assertTrue(backup.name.endsWith(".zip.enc"))
        assertFalse(backup.name.contains("_hint_"))
        assertEquals("correct horse battery", fixture.files.encryptPasswords.single())
        assertEquals(
            setOf(
                DatabaseConfig.name,
                "images/cover.jpg",
                "diary_images/mood.png",
                "life_archive.json",
                "database_key.json",
                "manifest.json",
            ),
            fixture.files.zipEntries.single().toSet(),
        )
        val decryptedDatabase = fixture.secrets.decryptedBackupDatabases.single()
        assertTrue(decryptedDatabase.startsWith("/cache/temp_"))
        assertTrue(decryptedDatabase.endsWith("/${DatabaseConfig.name}"))
        assertNotNull(fixture.settings[SettingKeys.lastBackupTime])
        assertEquals(1.0, fixture.service.progress.value)
        assertFalse(fixture.service.isBackingUp.value)
        assertFalse(fixture.files.exists("/cache/temp"))
    }

    @Test
    fun backupIncludesNestedDiaryAudioAndOtherOwnedUserFiles() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        fixture.files.seedFile("/app/diary/audio/23/recording.m4a", "voice")
        fixture.files.seedFile("/app/documents/policy.pdf", "policy")
        fixture.files.seedFile("/app/backups/previous.zip.enc", "old backup")

        assertTrue(fixture.service.backupNow())

        val entries = fixture.files.zipEntries.single()
        assertTrue("diary/audio/23/recording.m4a" in entries)
        assertTrue("documents/policy.pdf" in entries)
        assertFalse(entries.any { it.startsWith("backups/") })
    }

    @Test
    fun restorePreparesDatabaseAwayFromTheLiveDatabase() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "current-db")
        fixture.files.seedRestorableBackup("test.zip.enc", "file password")

        assertTrue(fixture.service.restore("test.zip.enc", "file password"))

        assertTrue(fixture.secrets.preparedRestoredDatabases.single().startsWith("/cache/"))
    }

    @Test
    fun failedRestoreAlwaysRemovesDecryptedTemporaryData() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedRestorableBackup("test.zip.enc", "file password")

        assertFalse(fixture.service.restore("test.zip.enc", "wrong password"))

        assertFalse(fixture.files.exists("/cache/restore_temp"))
    }

    @Test
    fun damagedManifestPayloadNeverStagesRestoreOrOverwritesCurrentData() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "current-db")
        val manifest = BackupManifest(schemaVersion = 31, sourceAppDataDir = "/old/DailySatori", files = listOf(
            BackupManifestFile("daily_satori.db", 11, "restored-db"),
            BackupManifestFile("life_archive.json", 8, "original"),
        ))
        fixture.files.seedRestorableBackup("broken.zip.enc", "file password", extraFiles = mapOf(
            "life_archive.json" to "modified", "manifest.json" to Json.encodeToString(manifest),
        ))

        assertFalse(fixture.service.restore("broken.zip.enc", "file password"))
        assertEquals("current-db", fixture.files.readText(fixture.files.databasePathValue))
        assertFalse(fixture.files.restartCalled)
        assertFalse(fixture.files.exists("/pending/database.db"))
        assertFalse(fixture.files.exists("/cache/restore_temp"))
    }

    @Test
    fun currentBackupRestoresLifeArchiveAlongsideDatabaseAndNestedAttachments() = runBlocking {
        val fixture = backupFixture()
        val life = "{\"records\":[]}"
        val voice = "voice"
        val manifest = BackupManifest(schemaVersion = 31, sourceAppDataDir = "/old/DailySatori", files = listOf(
            BackupManifestFile("daily_satori.db", 11, "restored-db"),
            BackupManifestFile("life_archive.json", life.length.toLong(), life),
            BackupManifestFile("diary/audio/23/voice.m4a", 5, voice),
        ))
        fixture.files.seedRestorableBackup("complete.zip.enc", "file password", extraFiles = mapOf(
            "life_archive.json" to life, "diary/audio/23/voice.m4a" to voice,
            "manifest.json" to Json.encodeToString(manifest),
        ))

        assertTrue(fixture.service.restore("complete.zip.enc", "file password"))
        assertEquals("voice", fixture.files.readText("/app/diary/audio/23/voice.m4a"))
        assertEquals("encrypted:$life", fixture.files.readText("/pending/life_archive/archive.json.enc"))
        assertEquals("secured:file password", fixture.files.readText("/pending/backup_password.sec"))
    }

    @Test
    fun backupKeepsEveryBackupWithinTenDaysAndDeletesOnlyOlderOnes() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..24).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - (it * 12).hours)) }

        val result = fixture.service.backupNow()

        assertTrue(result)
        assertEquals(
            (21..24).map { nameAt(fixture.clock.time - (it * 12).hours) }.toSet(),
            fixture.files.deletedBackups.toSet(),
        )
        assertEquals(21, fixture.service.listBackups().size)
    }

    @Test
    fun backupRetentionIncludesExactTenDayBoundary() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..10).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.hours)) }
        val boundary = fixture.clock.time - 10.days
        fixture.files.seedBackup(nameAt(boundary))
        val expired = nameAt(boundary - 1.seconds)
        fixture.files.seedBackup(expired)

        assertTrue(fixture.service.backupNow())

        assertEquals(listOf(expired), fixture.files.deletedBackups)
    }

    @Test
    fun infrequentBackupsAlwaysKeepAtLeastTenFiles() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..12).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - (it * 5).days)) }

        assertTrue(fixture.service.backupNow())

        assertEquals(10, fixture.service.listBackups().size)
        assertEquals(
            (10..12).map { nameAt(fixture.clock.time - (it * 5).days) }.toSet(),
            fixture.files.deletedBackups.toSet(),
        )
    }

    @Test
    fun clockMovingFarForwardSkipsCleanup() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..20).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.days)) }
        fixture.clock.time += 365.days

        assertTrue(fixture.service.backupNow())

        assertTrue(fixture.files.deletedBackups.isEmpty())
        assertEquals(21, fixture.service.listBackups().size)
    }

    @Test
    fun clockMovingBackwardSkipsCleanupAndKeepsNewBackup() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..20).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.days)) }
        fixture.clock.time -= 365.days

        assertTrue(fixture.service.backupNow())

        assertTrue(fixture.files.deletedBackups.isEmpty())
        assertEquals(21, fixture.service.listBackups().size)
    }

    @Test
    fun repeatedBackupsAfterForwardClockJumpStillKeepSafetyFloor() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..20).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.days)) }
        fixture.clock.time += 365.days
        assertTrue(fixture.service.backupNow())
        fixture.clock.time += 1.hours

        assertTrue(fixture.service.backupNow())

        assertEquals(10, fixture.service.listBackups().size)
        assertEquals(8, fixture.service.listBackups().count { it.name !in fixture.files.writtenBackups.map { it.name } })
    }

    @Test
    fun cleanupRecognizesLegacyNamesAndPreservesUnknownOrInvalidDates() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..10).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.hours)) }
        val legacy = nameAt(fixture.clock.time - 11.days).replace(".zip.enc", "_hint_abc.zip.enc")
        val unknown = listOf(
            "other_backup_2020-01-01-00-00-00.zip.enc",
            "daily_satori_backup_2020-02-30-00-00-00.zip.enc",
            "daily_satori_backup_unknown.zip.enc",
            "unrelated.enc",
        )
        (unknown + legacy).forEach { fixture.files.seedBackup(it) }

        assertTrue(fixture.service.backupNow())

        assertEquals(listOf(legacy), fixture.files.deletedBackups)
        assertTrue(fixture.service.listBackups().map { it.name }.containsAll(unknown))
    }

    @Test
    fun failedBackupWriteNeverDeletesExistingBackups() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..20).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.days)) }
        fixture.files.failWrite = true

        assertFalse(fixture.service.backupNow())

        assertTrue(fixture.files.deletedBackups.isEmpty())
        assertEquals(20, fixture.service.listBackups().size)
    }

    @Test
    fun cleanupFailureDoesNotFailSuccessfullySavedBackup() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..20).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.days)) }
        fixture.files.failDelete = true

        assertTrue(fixture.service.backupNow())

        assertEquals(21, fixture.service.listBackups().size)
        assertEquals(1.0, fixture.service.progress.value)
    }

    @Test
    fun missingNewBackupInDirectoryListingSkipsCleanup() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "db-content")
        (1..20).forEach { fixture.files.seedBackup(nameAt(fixture.clock.time - it.days)) }
        fixture.files.hideWrittenBackups = true

        assertTrue(fixture.service.backupNow())

        assertTrue(fixture.files.deletedBackups.isEmpty())
    }

    @Test
    fun restoreRejectsWrongPasswordWithoutOverwritingCurrentDatabase() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "current-db")
        fixture.files.seedRestorableBackup("daily_satori_backup_2026-05-04-10-30-00.zip.enc", password = "file password")

        val result = fixture.service.restore("daily_satori_backup_2026-05-04-10-30-00.zip.enc", "wrong password")

        assertFalse(result)
        assertEquals("current-db", fixture.files.readText(fixture.files.databasePathValue))
        assertTrue(fixture.service.lastMessage.value.startsWith("Restore failed:"))
        assertFalse(fixture.files.restartCalled)
        assertTrue(fixture.secrets.preparedRestoredDatabases.isEmpty())
    }

    @Test
    fun restoreCopiesDatabaseAndImagesThenPreparesSecretsAndRestarts() = runBlocking {
        val fixture = backupFixture()
        fixture.files.seedFile(fixture.files.databasePathValue, "current-db")
        fixture.files.seedRestorableBackup(
            "daily_satori_backup_2026-05-04-10-30-00.zip.enc",
            password = "file password",
            database = "restored-db",
            images = mapOf("cover.jpg" to "restored-cover"),
            diaryImages = mapOf("mood.png" to "restored-mood"),
        )

        val result = fixture.service.restore("daily_satori_backup_2026-05-04-10-30-00.zip.enc", "file password")

        assertTrue(result)
        assertEquals("restored-db", fixture.files.readText(fixture.files.databasePathValue))
        assertEquals("restored-cover", fixture.files.readText("${fixture.files.imagesDirPath}/cover.jpg"))
        assertEquals("restored-mood", fixture.files.readText("${fixture.files.diaryImagesDirPath}/mood.png"))
        assertEquals(listOf("/cache/restore_temp/${DatabaseConfig.name}"), fixture.secrets.preparedRestoredDatabases)
        assertTrue(fixture.files.restartCalled)
        assertEquals(0.95, fixture.service.progress.value)
        assertEquals("Restore ready: legacy backup", fixture.service.lastMessage.value)
        assertFalse(fixture.service.isBackingUp.value)
    }
}

private fun backupFixture(password: String? = "correct horse battery", life: LifeArchiveBackup = object : LifeArchiveBackup {
    override suspend fun exportSnapshot() = "{\"categories\":[],\"records\":[]}"
    override suspend fun prepareRestore(snapshot: String) = "encrypted:$snapshot".encodeToByteArray()
}): BackupFixture {
    val files = FakeBackupFiles()
    val settings = mutableMapOf(SettingKeys.backupDir to "content://selected-backup-dir")
    val passwords = FakeBackupPasswords(password)
    val secrets = FakeBackupSecrets(files)
    val clock = FakeBackupClock(Instant.parse("2026-05-21T12:00:00Z"))
    return BackupFixture(
        files = files,
        settings = settings,
        secrets = secrets,
        clock = clock,
        service = BackupService(files, FakeBackupSettings(settings), passwords, secrets, clock, life),
    )
}

private fun nameAt(time: Instant): String {
    val local = time.toLocalDateTime(TimeZone.currentSystemDefault())
    val clock = listOf(local.hour, local.minute, local.second).joinToString("-") { it.toString().padStart(2, '0') }
    return "daily_satori_backup_${local.date}-$clock.zip.enc"
}

private class FakeBackupClock(var time: Instant) : Clock {
    override fun now(): Instant = time
}

private class BackupFixture(
    val files: FakeBackupFiles,
    val settings: MutableMap<String, String>,
    val secrets: FakeBackupSecrets,
    val clock: FakeBackupClock,
    val service: BackupService,
)

private class FakeBackupSettings(private val values: MutableMap<String, String>) : BackupSettings {
    override fun get(key: String): String? = values[key]
    override fun upsert(key: String, value: String) {
        values[key] = value
    }
}

private class FakeBackupPasswords(private val value: String?) : BackupPasswords {
    override fun get(): String? = value
    override fun encryptedPassword(password: String) = "secured:$password".encodeToByteArray()
}

private class FakeBackupSecrets(private val files: FakeBackupFiles) : BackupDatabaseAccess {
    val decryptedBackupDatabases = mutableListOf<String>() // Export tracking, not field decryption.
    val preparedRestoredDatabases = mutableListOf<String>()
    val restoredKeys = mutableListOf<com.dailysatori.service.security.DatabaseKey?>()
    var onPrepare: (() -> Unit)? = null
    var references = emptyList<BackupAttachmentReference>()
    private val fixtureKey = com.dailysatori.service.security.DatabaseKey.fromHex("ab".repeat(32))

    override fun exportSnapshot(databasePath: String): com.dailysatori.service.security.DatabaseKey {
        files.createDatabaseSnapshot(databasePath)
        decryptedBackupDatabases += databasePath
        return fixtureKey
    }

    override fun prepareRestoredDatabase(databasePath: String, key: com.dailysatori.service.security.DatabaseKey?): com.dailysatori.service.security.DatabaseKey {
        onPrepare?.invoke()
        preparedRestoredDatabases += databasePath
        restoredKeys += key
        return key ?: fixtureKey
    }
    override fun wrapRestoredKey(key: com.dailysatori.service.security.DatabaseKey) = "device-wrapped-key".encodeToByteArray()
    override fun checkBackupDatabase(databasePath: String, key: com.dailysatori.service.security.DatabaseKey?) = Unit
    override fun backupDatabaseSummary(databasePath: String, key: com.dailysatori.service.security.DatabaseKey) = emptyMap<String, Long>()
    override fun attachmentReferences(databasePath: String, appDataDir: String, key: com.dailysatori.service.security.DatabaseKey,
        forTransfer: Boolean) = references
    override fun relocateRestoredData(databasePath: String, appDataDir: String, backupDirectory: String, key: com.dailysatori.service.security.DatabaseKey) = Unit
}

private class FakeBackupFiles : BackupFiles {
    val appDataDirPath = "/app"
    val databasePathValue = "/db/${DatabaseConfig.name}"
    val imagesDirPath = "$appDataDirPath/images"
    val diaryImagesDirPath = "$appDataDirPath/diary_images"
    val writtenBackups = mutableListOf<WrittenBackup>()
    val deletedBackups = mutableListOf<String>()
    val encryptPasswords = mutableListOf<String>()
    val zipEntries = mutableListOf<List<String>>()
    val copiedFiles = mutableListOf<Pair<String, String>>()
    var restartCalled = false
    var failRestart = false
    var failWrite = false
    var failAttachmentLogWrite = false
    var failDelete = false
    var hideWrittenBackups = false
    var failList = false
    var failRead = false
    var failCleanup = false
    var refusePortableKeyDeletion = false
    var refuseZipDeletion = false
    var checkpoint: ((String) -> Unit)? = null
    var publicationFault: String? = null
    var refuseRestoreDirectoryDeletion = false

    private val files = mutableMapOf<String, String>()
    private val directories = mutableSetOf("/cache", appDataDirPath, imagesDirPath, diaryImagesDirPath)
    private val directoryBackups = mutableMapOf<String, MutableMap<String, String>>("content://selected-backup-dir" to mutableMapOf())
    private val restorableBackups = mutableMapOf<String, RestorableBackup>()
    private val encryptedPayloadPasswords = mutableMapOf<String, String>()

    fun seedFile(path: String, content: String) {
        directories += path.substringBeforeLast("/")
        files[path] = content
    }

    fun readText(path: String): String = files.getValue(path)

    fun seedCurrentBackup(name: String, password: String = "correct horse battery", damaged: Boolean = false) {
        val life = "{\"categories\":[],\"records\":[]}"
        val manifest = BackupManifest(schemaVersion = DatabaseConfig.currentSchemaVersion, sourceAppDataDir = "/app", files = listOf(
            BackupManifestFile("daily_satori.db", 11, "restored-db"),
            BackupManifestFile("life_archive.json", life.length.toLong(), life),
        ))
        seedRestorableBackup(name, password, extraFiles = mapOf(
            "life_archive.json" to if (damaged) "broken" else life,
            "manifest.json" to Json.encodeToString(manifest),
        ))
    }

    fun seedPortableBackup(name: String, password: String,
        portableKey: String = com.dailysatori.service.security.DatabaseKey.fromHex("12".repeat(32)).portableJson()) {
        val content = mapOf("daily_satori.db" to "restored-db", "life_archive.json" to "{\"records\":[]}",
            "database_key.json" to portableKey)
        val manifest = BackupManifest(formatVersion = 2, schemaVersion = DatabaseConfig.currentSchemaVersion,
            sourceAppDataDir = "/old", files = content.map {
                BackupManifestFile(it.key, it.value.encodeToByteArray().size.toLong(), it.value)
            })
        seedRestorableBackup(name, password, extraFiles = content.filterKeys { it != "daily_satori.db" } +
            ("manifest.json" to Json.encodeToString(manifest)))
    }

    fun seedBackup(name: String) {
        directoryBackups.getValue("content://selected-backup-dir")[name] = "old-backup"
    }

    fun seedRestorableBackup(
        name: String,
        password: String,
        database: String = "restored-db",
        images: Map<String, String> = emptyMap(),
        diaryImages: Map<String, String> = emptyMap(),
        extraFiles: Map<String, String> = emptyMap(),
    ) {
        directoryBackups.getValue("content://selected-backup-dir")[name] = "encrypted:$name"
        restorableBackups[name] = RestorableBackup(password, database, images, diaryImages, extraFiles)
    }

    override fun getAppDataDir(): String = appDataDirPath
    override fun getDatabasePath(): String = databasePathValue
    override fun getImagesDir(): String = imagesDirPath
    override fun getDiaryImagesDir(): String = diaryImagesDirPath
    override fun getCacheDir(): String = "/cache"
    override fun createDatabaseSnapshot(destination: String) {
        copyFile(databasePathValue, destination)
        checkpoint?.invoke("snapshot")
    }
    override fun listFilesRecursively(path: String) = files.keys.filter { it.startsWith("$path/") }.sorted()
    override fun readFile(path: String) = files.getValue(path).encodeToByteArray()
    override fun writeFile(path: String, bytes: ByteArray) {
        check(!failAttachmentLogWrite || !path.contains("/$BackupAttachmentLogDirectory/")) { "Disk full" }
        seedFile(path, bytes.decodeToString())
    }
    override fun fileSize(path: String) = readFile(path).size.toLong()
    override fun sha256(path: String) = files.getValue(path) // Stable fingerprint for this in-memory filesystem.
    override fun stageRestore(directory: String) {
        checkpoint?.invoke("stage")
        listFilesRecursively(directory).forEach { path -> moveFile(path, "/pending/${path.removePrefix("$directory/")}") }
    }

    override fun deleteFile(path: String): Boolean {
        if (refuseRestoreDirectoryDeletion && path == "/cache/restore_temp") return false
        if (refuseZipDeletion && files.keys.any { (it == path || it.startsWith("$path/")) && it.endsWith(".zip") }) return false
        if (refusePortableKeyDeletion && files.keys.any {
                (it == path || it.startsWith("$path/")) && it.endsWith("/database_key.json")
            }) return false
        check(!failCleanup || path != "/cache/verify_temp") { "Cannot remove private temporary directory" }
        val existed = files.remove(path) != null || directories.remove(path)
        files.keys.filter { it.startsWith("$path/") }.toList().forEach { files.remove(it) }
        directories.filter { it.startsWith("$path/") }.toList().forEach { directories.remove(it) }
        return existed
    }

    override fun exists(path: String): Boolean = path in files || path in directories
    override fun listFiles(path: String): List<String> = files.keys.filter { it.substringBeforeLast("/") == path }.sorted()

    override fun copyFile(src: String, dest: String) {
        copiedFiles += src to dest
        directories += dest.substringBeforeLast("/")
        files[dest] = files.getValue(src)
    }

    override fun moveFile(src: String, dest: String) {
        directories += dest.substringBeforeLast("/")
        files[dest] = files.remove(src) ?: error("Missing source")
    }

    override fun readFileFromUri(uri: String, destPath: String): Boolean = readFileFromDirectory("content://selected-backup-dir", uri, destPath)

    override fun createDirectory(path: String): Boolean {
        directories += path
        return true
    }

    override fun extractZip(zipPath: String, destDir: String) {
        val name = files.getValue(zipPath).removePrefix("zip:")
        val backup = restorableBackups.getValue(name)
        seedFile("$destDir/${DatabaseConfig.name}", backup.database)
        backup.images.forEach { (name, content) -> seedFile("$destDir/images/$name", content) }
        backup.diaryImages.forEach { (name, content) -> seedFile("$destDir/diary_images/$name", content) }
        backup.extraFiles.forEach { (name, content) -> seedFile("$destDir/$name", content) }
        checkpoint?.invoke("extract")
    }

    override fun createZip(sourceDir: String, zipPath: String, files: List<String>) {
        val entries = files.map { path ->
            if (path.startsWith(sourceDir)) path.removePrefix(sourceDir).removePrefix("/") else path.substringAfterLast("/")
        }
        zipEntries += entries
        seedFile(zipPath, entries.joinToString("\n"))
        checkpoint?.invoke("zip")
    }

    override fun encryptFile(inputPath: String, outputPath: String, password: String) {
        encryptPasswords += password
        encryptedPayloadPasswords[outputPath] = password
        seedFile(outputPath, files.getValue(inputPath))
        checkpoint?.invoke("encrypt")
    }

    override fun decryptFile(inputPath: String, outputPath: String, password: String) {
        val backupName = files.getValue(inputPath).removePrefix("encrypted:")
        val expected = restorableBackups.getValue(backupName).password
        check(password == expected) { "Invalid backup password or corrupted backup" }
        seedFile(outputPath, "zip:$backupName")
        checkpoint?.invoke("decrypt")
    }

    override fun listBackupFilesInDirectory(uri: String): List<String> {
        check(!failList) { "Directory permission denied" }
        return directoryBackups[uri]?.keys?.sortedDescending().orEmpty()
            .filterNot { hideWrittenBackups && it in writtenBackups.map { backup -> backup.name } }
    }

    override fun writeFileToDirectory(uri: String, name: String, sourcePath: String): String {
        checkpoint?.invoke("publish")
        check(!failWrite) { "Could not write backup" }
        val actualName = if (publicationFault == "renamed") "provider_$name" else name
        writtenBackups += WrittenBackup(uri, actualName)
        val content = files.getValue(sourcePath)
        val stored = when (publicationFault) {
            "truncated" -> content.dropLast(1)
            "corrupt" -> "!" + content.drop(1)
            else -> content
        }
        if (publicationFault != "missing") directoryBackups.getOrPut(uri) { mutableMapOf() }[actualName] = stored
        return actualName
    }

    override fun readFileFromDirectory(uri: String, name: String, destPath: String): Boolean {
        if (failRead || publicationFault == "unreadable" && writtenBackups.any { it.name == name }) return false
        val content = directoryBackups[uri]?.get(name) ?: return false
        seedFile(destPath, content)
        if (writtenBackups.any { it.name == name }) checkpoint?.invoke("readback")
        return true
    }

    override fun deleteFileFromDirectory(uri: String, name: String): Boolean {
        check(!failDelete) { "Could not delete backup" }
        deletedBackups += name
        return directoryBackups[uri]?.remove(name) != null
    }

    override fun restartApp() {
        check(!failRestart) { "Restart denied" }
        restartCalled = true
        files["/pending/database.db"]?.let { seedFile(databasePathValue, it) }
        listFilesRecursively("/pending/app_data").forEach { path ->
            copyFile(path, "$appDataDirPath/${path.removePrefix("/pending/app_data/")}")
        }
    }
}

private data class WrittenBackup(val directory: String, val name: String)

private data class RestorableBackup(
    val password: String,
    val database: String,
    val images: Map<String, String>,
    val diaryImages: Map<String, String>,
    val extraFiles: Map<String, String>,
)
