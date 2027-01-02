package com.dailysatori.data.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.dailysatori.platform.FileManager
import com.dailysatori.service.diary.DiaryPolishedTranscript
import com.dailysatori.service.diary.SpeechTranscriptOrigin
import kotlinx.serialization.json.Json
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.shared.db.Diary_attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.Clock

enum class DiaryAttachmentKind {
    audio,
    video,
    image,
    file,
}

object DiaryAttachmentProcessingStatus {
    const val none = "none"
    const val queued = "queued"
    const val processing = "processing"
    const val completed = "completed"
    const val failed = "failed"
}

enum class DiaryAttachmentRecordingTargetError {
    NOT_FOUND,
    DIARY_MISMATCH,
    NOT_AUDIO,
}

class DiaryAttachmentRecordingTargetException(
    val error: DiaryAttachmentRecordingTargetError,
) : IllegalArgumentException("Invalid recording attachment: ${error.name.lowercase()}")

data class DiaryAttachmentDraft(
    val kind: DiaryAttachmentKind,
    val localPath: String,
    val displayName: String = "",
    val mimeType: String = "",
    val sizeBytes: Long = 0,
    val durationMs: Long = 0,
    val transcript: String = "",
    val transcriptStatus: String = DiaryAttachmentProcessingStatus.none,
    val knowledgeStatus: String = DiaryAttachmentProcessingStatus.none,
    val errorMessage: String = "",
    val remoteUrl: String? = null,
)

class DiaryAttachmentRepository(
    private val db: DailySatoriDatabase,
    private val driver: SqlDriver,
    private val fileManager: FileManager? = null,
) {
    private val q get() = db.dailySatoriQueries

    fun create(diaryId: Long, draft: DiaryAttachmentDraft): Long {
        require(diaryId > 0) { "diaryId must be positive" }
        require(draft.kind == DiaryAttachmentKind.audio || draft.localPath.isNotBlank() || !draft.remoteUrl.isNullOrBlank()) { "Attachment requires a local path or remote URL" }
        val now = Clock.System.now().toEpochMilliseconds()
        return q.transactionWithResult {
            q.insertDiaryAttachment(
                diary_id = diaryId,
                kind = draft.kind.name,
                local_path = draft.localPath,
                display_name = draft.displayName,
                mime_type = draft.mimeType,
                size_bytes = draft.sizeBytes,
                duration_ms = draft.durationMs,
                transcript = draft.transcript,
                transcript_status = draft.transcriptStatus,
                knowledge_status = draft.knowledgeStatus,
                error_message = draft.errorMessage,
                created_at = now,
                updated_at = now,
            )
            lastInsertRowId().also { id ->
                q.setDiaryAttachmentRemoteUrl(draft.remoteUrl,id)
                if(draft.kind==DiaryAttachmentKind.image) DiaryImages(db).changed(diaryId,now)
            }
        }
    }

    fun observeForDiary(diaryId: Long): Flow<List<Diary_attachment>> {
        require(diaryId > 0) { "diaryId must be positive" }
        return q.selectAttachmentsForDiary(diaryId).asFlow().mapToList(Dispatchers.IO)
    }

    fun observeForRoots(ids: Flow<List<Long>>): Flow<List<Diary_attachment>> =
        db.diaryPages(ids.map { it.chunked(DIARY_TIMELINE_PAGE_SIZE) }, q.selectTimelineAttachments(emptyList()).asFlow()) {
            q.selectTimelineAttachments(it).executeAsList()
        }.map { it.flatten() }

    fun observeAll(): Flow<List<Diary_attachment>> =
        q.selectAllDiaryAttachments().asFlow().mapToList(Dispatchers.IO)

    fun getById(id: Long): Diary_attachment? = q.selectDiaryAttachmentById(id).executeAsOneOrNull()

    fun getForDiary(diaryId: Long): List<Diary_attachment> =
        q.selectAttachmentsForDiary(diaryId).executeAsList()

    /** True when this diary/thread has a durable local transcript protection marker. */
    fun hasLocalTranscriptInThread(rootId: Long): Boolean =
        DiaryTranscriptPrivacy(db).hasProtectedLocalTranscript(rootId)

    /** Automatic AI processing is allowed for the whole thread only if local transcripts are consented. */
    fun canRunAutomaticAi(rootId: Long): Boolean =
        DiaryTranscriptPrivacy(db).canRunAutomaticAi(rootId)

    fun polishedTranscripts(diaryId: Long): Map<Long, DiaryPolishedTranscript> =
        getForDiary(diaryId).mapNotNull { attachment ->
            val raw = SettingRepository(db).get("diary_polished_transcript_v1:${attachment.id}")
            val version = raw?.let { runCatching { Json.decodeFromString<DiaryPolishedTranscript>(it) }.getOrNull() }
            version?.takeIf { it.original == attachment.transcript }?.let { attachment.id to it }
        }.toMap()

    /** Called only after saving the editor body, never when generating a preview. */
    fun savePolishedTranscripts(diaryId: Long, versions: Map<Long, DiaryPolishedTranscript>) = q.transaction {
        val body = q.selectDiaryById(diaryId).executeAsOneOrNull()?.content ?: return@transaction
        val settings = SettingRepository(db)
        getForDiary(diaryId).forEach { attachment ->
            val key = "diary_polished_transcript_v1:${attachment.id}"
            val version = versions[attachment.id]?.takeIf {
                attachment.kind == "audio" && it.original == attachment.transcript &&
                    it.content.isNotBlank() && (body.contains(it.content) || it.history.isNotEmpty())
            }
            if (version == null) settings.delete(key)
            else settings.upsert(key, Json.encodeToString(version))
        }
    }

    fun persistTranscriptAndDiary(
        id: Long,
        transcript: String,
        autoBody: String,
        transcriptHeading: String,
        transcriptOrigin: String = "",
    ) {
        q.transaction {
            val attachment = requireNotNull(q.selectDiaryAttachmentById(id).executeAsOneOrNull())
            val diary = requireNotNull(q.selectDiaryById(attachment.diary_id).executeAsOneOrNull())
            val now = Clock.System.now().toEpochMilliseconds()
            if (transcriptOrigin == SpeechTranscriptOrigin.LOCAL) {
                // Durable root-level protection is committed in the same transaction as transcript text.
                q.insertDiaryLocalTranscriptMarker(
                    root_diary_id = diary.parent_diary_id ?: diary.id,
                    created_at = now,
                    updated_at = now,
                )
            }
            if (
                attachment.transcript_status == DiaryAttachmentProcessingStatus.completed &&
                attachment.transcript == transcript
            ) return@transaction
            val content = if (diary.content == autoBody) transcript else {
                listOf(diary.content.trim(), transcriptHeading, transcript.trim())
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
            }
            q.updateDiary(content, diary.mood, now, diary.id)
            q.updateDiaryAttachmentTranscriptCompleted(
                transcript = transcript,
                transcript_origin = transcriptOrigin,
                updated_at = now,
                id = id,
            )
        }
    }

    fun updateTranscriptStatus(id: Long, transcript: String, status: String, errorMessage: String = "") {
        q.updateDiaryAttachmentTranscriptStatus(
            transcript = transcript,
            transcript_status = status,
            error_message = errorMessage,
            updated_at = Clock.System.now().toEpochMilliseconds(),
            id = id,
        )
    }

    fun updateKnowledgeStatus(id: Long, status: String, errorMessage: String = "") {
        q.updateDiaryAttachmentKnowledgeStatus(
            knowledge_status = status,
            error_message = errorMessage,
            updated_at = Clock.System.now().toEpochMilliseconds(),
            id = id,
        )
    }

    fun updateStatuses(id: Long, transcriptStatus: String, knowledgeStatus: String, errorMessage: String = "") {
        q.updateDiaryAttachmentStatuses(
            transcript_status = transcriptStatus,
            knowledge_status = knowledgeStatus,
            error_message = errorMessage,
            updated_at = Clock.System.now().toEpochMilliseconds(),
            id = id,
        )
    }

    fun beginRecording(diaryId: Long, id: Long) {
        require(diaryId > 0) { "diaryId must be positive" }
        require(id > 0) { "attachment id must be positive" }
        q.transaction {
            requireRecordingTarget(diaryId, id)
            q.markDiaryAttachmentRecordingStarted(
                updated_at = Clock.System.now().toEpochMilliseconds(),
                id = id,
            )
        }
    }

    fun recoverInterruptedRecordings(startedBefore: Long) {
        q.recoverInterruptedDiaryAttachmentRecordings(
            updated_at = Clock.System.now().toEpochMilliseconds(),
            startedBefore = startedBefore,
        )
    }

    fun completeRecording(diaryId: Long, id: Long, localPath: String, sizeBytes: Long, durationMs: Long) {
        finishRecording(
            diaryId = diaryId,
            id = id,
            localPath = localPath,
            sizeBytes = sizeBytes,
            durationMs = durationMs,
            transcriptStatus = DiaryAttachmentProcessingStatus.queued,
            errorMessage = "",
        )
    }

    fun failRecording(
        diaryId: Long,
        id: Long,
        localPath: String?,
        sizeBytes: Long,
        durationMs: Long,
        errorCode: String,
    ) {
        finishRecording(
            diaryId = diaryId,
            id = id,
            localPath = localPath,
            sizeBytes = sizeBytes,
            durationMs = durationMs,
            transcriptStatus = DiaryAttachmentProcessingStatus.failed,
            errorMessage = errorCode,
        )
    }

    private fun finishRecording(
        diaryId: Long,
        id: Long,
        localPath: String?,
        sizeBytes: Long,
        durationMs: Long,
        transcriptStatus: String,
        errorMessage: String,
    ) {
        require(diaryId > 0) { "diaryId must be positive" }
        require(id > 0) { "attachment id must be positive" }
        q.transaction {
            requireRecordingTarget(diaryId, id)
            val updatedAt = Clock.System.now().toEpochMilliseconds()
            if (localPath == null) {
                q.failDiaryAttachmentRecordingWithoutOutput(
                    transcript_status = transcriptStatus,
                    error_message = errorMessage,
                    updated_at = updatedAt,
                    id = id,
                )
            } else {
                q.finishDiaryAttachmentRecording(
                    local_path = localPath,
                    size_bytes = sizeBytes.coerceAtLeast(0),
                    duration_ms = durationMs.coerceAtLeast(0),
                    transcript_status = transcriptStatus,
                    error_message = errorMessage,
                    updated_at = updatedAt,
                    id = id,
                )
            }
        }
    }

    private fun requireRecordingTarget(diaryId: Long, id: Long) {
        val attachment = q.selectDiaryAttachmentById(id).executeAsOneOrNull()
            ?: throw DiaryAttachmentRecordingTargetException(DiaryAttachmentRecordingTargetError.NOT_FOUND)
        if (attachment.diary_id != diaryId) {
            throw DiaryAttachmentRecordingTargetException(DiaryAttachmentRecordingTargetError.DIARY_MISMATCH)
        }
        if (attachment.kind != DiaryAttachmentKind.audio.name) {
            throw DiaryAttachmentRecordingTargetException(DiaryAttachmentRecordingTargetError.NOT_AUDIO)
        }
    }

    fun delete(id: Long) {
        val localPath = q.transactionWithResult {
            val attachment = q.selectDiaryAttachmentById(id).executeAsOneOrNull()
            q.deleteDiaryAttachmentById(id)
            if(attachment?.kind=="image") DiaryImages(db).changed(attachment.diary_id)
            SettingRepository(db).delete("diary_polished_transcript_v1:$id")
            attachment?.local_path
        }
        deleteUnreferencedMedia(db,fileManager,listOfNotNull(localPath))
    }

    private fun lastInsertRowId(): Long =
        driver.executeQuery(0, "SELECT last_insert_rowid()", { cursor ->
            check(cursor.next().value) { "last_insert_rowid() returned no row" }
            QueryResult.Value(checkNotNull(cursor.getLong(0)) { "last_insert_rowid() was null" })
        }, 0).value
}
