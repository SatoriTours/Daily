package com.dailysatori.service.migration

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.config.DatabaseConfig
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.DiaryAttachmentDraft
import com.dailysatori.data.repository.DiaryAttachmentKind
import com.dailysatori.data.repository.DiaryAttachmentRepository
import com.dailysatori.data.repository.DiaryRepository
import com.dailysatori.data.repository.DiaryThreadRepository
import com.dailysatori.data.repository.MemoryRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.diary.DiaryTranscriptionCoordinator
import com.dailysatori.service.diary.SpeechTranscriptOrigin
import com.dailysatori.shared.db.DailySatoriDatabase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNotNull

class TranscriptOriginMigrationTest {
    @Test
    fun version39AttachmentShapeUpgradesThroughPositionAndOriginColumnsWithoutLosingRows() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            db.dailySatoriQueries.insertDiary("v39 旧正文", "平静", 1_000, 1_000)
            val attachments = DiaryAttachmentRepository(db, driver)
            val attachmentId = attachments.create(
                1L,
                DiaryAttachmentDraft(
                    kind = DiaryAttachmentKind.audio,
                    localPath = "/audio/v39.m4a",
                    transcript = "v39 旧转写",
                    transcriptStatus = "completed",
                ),
            )
            // Reproduce the shipped v39 attachment/diary shape.
            listOf(
                "DROP INDEX idx_diary_attachment_position",
                "ALTER TABLE diary ADD COLUMN tags TEXT",
                "ALTER TABLE diary ADD COLUMN images TEXT",
                "ALTER TABLE diary_attachment DROP COLUMN transcript_origin",
                "ALTER TABLE diary_attachment DROP COLUMN position",
                "ALTER TABLE diary_attachment DROP COLUMN remote_url",
            ).forEach { driver.execute(null, it, 0) }
            settings.upsert(SettingKeys.schemaVersion, "39")

            DatabaseMigration(driver, settings).runMigrations()

            assertEquals("72", DatabaseConfig.currentSchemaVersion.toString())
            assertEquals("72", settings.get(SettingKeys.schemaVersion))
            val migrated = assertNotNull(attachments.getById(attachmentId))
            assertEquals("/audio/v39.m4a", migrated.local_path)
            assertEquals("v39 旧转写", migrated.transcript)
            assertEquals(0L, migrated.position)
            assertEquals(null, migrated.remote_url)
            assertEquals("", migrated.transcript_origin)
            assertEquals("v39 旧正文", DiaryRepository(db, driver).getById(1)?.content)
        } finally {
            driver.close()
        }
    }

    @Test
    fun version70DatabaseAddsOriginColumnKeepsAttachmentRowsAndAcceptsNewWrites() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(driver)
            // Remove only the new column to reproduce the shipped v70 attachment shape.
            driver.execute(null, "ALTER TABLE diary_attachment DROP COLUMN transcript_origin", 0)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            db.dailySatoriQueries.insertDiary("旧日记正文", "平静", 1_000, 1_000)
            val diaryId = 1L
            val attachments = DiaryAttachmentRepository(db, driver)
            val attachmentId = attachments.create(
                diaryId,
                DiaryAttachmentDraft(
                    kind = DiaryAttachmentKind.audio,
                    localPath = "/audio/old.m4a",
                    transcript = "旧版转写",
                    transcriptStatus = "completed",
                ),
            )
            settings.upsert(SettingKeys.schemaVersion, "70")

            DatabaseMigration(driver, settings).runMigrations()

            assertEquals(DatabaseConfig.currentSchemaVersion.toString(), settings.get(SettingKeys.schemaVersion))
            assertEquals("72", DatabaseConfig.currentSchemaVersion.toString())
            val count = driver.executeQuery(null,
                "SELECT count(*) FROM pragma_table_info('diary_attachment') WHERE name='transcript_origin'",
                { cursor -> cursor.next(); app.cash.sqldelight.db.QueryResult.Value(cursor.getLong(0) ?: 0L) }, 0).value
            assertEquals(1L, count)
            val migrated = attachments.getById(attachmentId)!!
            assertEquals("旧版转写", migrated.transcript)
            assertEquals("/audio/old.m4a", migrated.local_path)
            assertEquals("", migrated.transcript_origin)
            assertEquals("旧日记正文", DiaryRepository(db, driver).getById(diaryId)?.content)

            attachments.persistTranscriptAndDiary(
                attachmentId, "升级后转写",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            val updated = attachments.getById(attachmentId)!!
            assertEquals("升级后转写", updated.transcript)
            assertEquals(SpeechTranscriptOrigin.LOCAL, updated.transcript_origin)
        } finally {
            driver.close()
        }
    }

    @Test
    fun version71DeletedAttachmentWithoutDeterministicTraceIsNotGuessed() = kotlinx.coroutines.runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val diaries = DiaryRepository(db, driver)
            val attachments = DiaryAttachmentRepository(db, driver)
            val threads = DiaryThreadRepository(db, driver)
            val rootId = diaries.create("普通历史日记")
            val attachmentId = attachments.create(
                rootId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/audio/deleted-v71.m4a"),
            )
            attachments.persistTranscriptAndDiary(
                attachmentId, "升级前已删除附件且无可追溯来源的正文",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            attachments.delete(attachmentId)
            driver.execute(null, "DROP TABLE diary_local_transcript", 0)
            settings.upsert(SettingKeys.schemaVersion, "71")
            settings.upsert(SettingKeys.speechLocalSelection, "zh-Hans")

            DatabaseMigration(driver, settings).runMigrations()

            assertEquals("72", settings.get(SettingKeys.schemaVersion))
            assertTrue(diaries.getById(rootId)!!.content.contains("升级前已删除附件且无可追溯来源的正文"))
            // No deterministic per-diary trace survived deletion: do not guess or mark ordinary text.
            assertTrue(threads.canRunAutomaticAi(rootId))
            assertTrue(attachments.canRunAutomaticAi(rootId))
        } finally {
            driver.close()
        }
    }

    @Test
    fun version71LocalTranscriptBackfillsDiaryMarkerAndSurvivesAttachmentDeletion() = kotlinx.coroutines.runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val diaries = DiaryRepository(db, driver)
            val attachments = DiaryAttachmentRepository(db, driver)
            val threads = DiaryThreadRepository(db, driver)
            val rootId = diaries.create("旧日记")
            val replyId = threads.createReply(rootId, "同串续写")
            val attachmentId = attachments.create(
                replyId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/audio/v71-local.m4a"),
            )
            attachments.persistTranscriptAndDiary(
                attachmentId, "v71 本地转写正文",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            // Simulate a v71 database that has no durable marker table yet.
            driver.execute(null, "DROP TABLE diary_local_transcript", 0)
            settings.upsert(SettingKeys.schemaVersion, "71")

            DatabaseMigration(driver, settings).runMigrations()

            assertEquals("72", settings.get(SettingKeys.schemaVersion))
            assertEquals(false, attachments.canRunAutomaticAi(rootId))
            assertEquals(true, attachments.hasLocalTranscriptInThread(rootId))
            attachments.delete(attachmentId)
            val threadText = threads.getSource(rootId)!!.content
            assertTrue(threadText.contains("v71 本地转写正文"))
            assertTrue(diaries.getById(replyId)!!.content.contains("v71 本地转写正文"))
            assertEquals(false, threads.canRunAutomaticAi(rootId))
            assertEquals(false, MemoryRepository(db).canRunAutomaticAiForDiary(rootId))
            settings.upsert(SettingKeys.speechLocalAiSharing, "true")
            assertEquals(true, threads.canRunAutomaticAi(rootId))
        } finally {
            driver.close()
        }
    }
}
