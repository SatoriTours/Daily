package com.dailysatori.service.diary

import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.DiaryAttachmentProcessingStatus
import com.dailysatori.data.repository.DiaryAttachmentRepository
import com.dailysatori.data.repository.DiaryRepository
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskType
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class DiaryTranscriptionCoordinator(
    private val attachmentRepository: DiaryAttachmentRepository,
    private val diaryRepository: DiaryRepository,
    private val taskRepository: AsyncTaskRepository,
    private val transcriptionClient: SpeechTranscriptionClient,
    private val knowledgeCoordinator: DiaryKnowledgeCoordinator? = null,
    private val titleGenerator: DiaryTitleGenerator? = null,
) : AsyncTaskHandler {
    override val type: String = AsyncTaskType.diary_attachment_transcribe.name

    fun enqueue(attachmentId: Long): Long {
        require(attachmentId > 0)
        val attachment = requireNotNull(attachmentRepository.getById(attachmentId))
        attachmentRepository.updateTranscriptStatus(
            attachmentId,
            attachment.transcript,
            DiaryAttachmentProcessingStatus.queued,
        )
        val binding = transcriptionClient.bindingForNewTask()
        val route = binding?.provider ?: SpeechTaskRoute.CLOUD
        return taskRepository.enqueue(
            type = type,
            payloadJson = Json.encodeToString(
                TranscriptionPayload(attachmentId, route, binding?.model),
            ),
            uniqueKey = "diary-transcribe:$attachmentId",
        )
    }

    fun retry(attachmentId: Long): TranscriptionRetryResult {
        require(attachmentId > 0)
        val attachment = requireNotNull(attachmentRepository.getById(attachmentId))
        return when (val availability = transcriptionClient.availability()) {
            SpeechTranscriptionAvailability.Available ->
                TranscriptionRetryResult.Enqueued(enqueue(attachmentId))
            is SpeechTranscriptionAvailability.Unavailable -> {
                attachmentRepository.updateTranscriptStatus(
                    attachmentId,
                    attachment.transcript,
                    DiaryAttachmentProcessingStatus.failed,
                    availability.errorCode,
                )
                TranscriptionRetryResult.Unavailable(availability.errorCode)
            }
        }
    }

    override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val payload = runCatching { Json.decodeFromString<TranscriptionPayload>(payloadJson) }
            .getOrElse { return AsyncTaskExecutionResult.PermanentFailure("invalid_payload", it.message.orEmpty()) }
        val attachmentId = payload.attachmentId
        val attachment = attachmentRepository.getById(attachmentId)
            ?: return AsyncTaskExecutionResult.PermanentFailure("attachment_missing", "Attachment $attachmentId not found")
        if (
            attachment.transcript_status == DiaryAttachmentProcessingStatus.completed &&
            attachment.transcript.isNotBlank()
        ) {
            if (attachmentRepository.canRunAutomaticAi(attachment.diary_id)) {
                generateTitleIfUnedited(attachment.diary_id, attachment.transcript)
                diaryRepository.getById(attachment.diary_id)?.let { diary ->
                    knowledgeCoordinator?.enqueue(diary.id, diary.updated_at)
                }
            }
            return AsyncTaskExecutionResult.Success()
        }
        val binding = when {
            payload.route == SpeechTaskRoute.CLOUD -> SpeechTaskBinding(SpeechTaskRoute.CLOUD, payload.model.orEmpty())
            payload.route == SpeechTaskRoute.LOCAL && !payload.model.isNullOrBlank() ->
                SpeechTaskBinding(SpeechTaskRoute.LOCAL, payload.model)
            else -> return requireManualRetry(attachmentId, attachment)
        }
        return try {
            attachmentRepository.updateTranscriptStatus(
                attachmentId,
                attachment.transcript,
                DiaryAttachmentProcessingStatus.processing,
            )
            reporter.report(0, 1, "正在转写")
            val outcome = transcriptionClient.transcribeWithBinding(attachment.local_path, binding)
            val transcript = outcome.text
            attachmentRepository.persistTranscriptAndDiary(
                id = attachmentId,
                transcript = transcript,
                autoBody = AUTO_TRANSCRIBING_BODY,
                transcriptHeading = TRANSCRIPT_HEADING,
                transcriptOrigin = outcome.origin,
            )
            if (attachmentRepository.canRunAutomaticAi(attachment.diary_id)) {
                generateTitleIfUnedited(attachment.diary_id, transcript)
                diaryRepository.getById(attachment.diary_id)?.let { diary ->
                    knowledgeCoordinator?.enqueue(diary.id, diary.updated_at)
                }
            }
            reporter.report(1, 1, "转写完成")
            AsyncTaskExecutionResult.Success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val failure = error as? SpeechTranscriptionException ?: SpeechTranscriptionException(
                code = TranscriptionErrorCode.SERVICE_UNAVAILABLE,
                retryable = true,
                message = error.message.orEmpty(),
                cause = error,
            )
            attachmentRepository.updateTranscriptStatus(
                attachmentId,
                attachment.transcript,
                DiaryAttachmentProcessingStatus.failed,
                failure.code,
            )
            if (failure.retryable) {
                AsyncTaskExecutionResult.RetryableFailure(failure.code, failure.message.orEmpty())
            } else {
                AsyncTaskExecutionResult.PermanentFailure(failure.code, failure.message.orEmpty())
            }
        }
    }

    private fun requireManualRetry(
        attachmentId: Long,
        attachment: com.dailysatori.shared.db.Diary_attachment,
    ): AsyncTaskExecutionResult.PermanentFailure {
        // Route-less/corrupt historical payloads cannot be attributed to local or cloud safely.
        attachmentRepository.updateTranscriptStatus(
            attachmentId, attachment.transcript, DiaryAttachmentProcessingStatus.failed,
            TranscriptionErrorCode.MANUAL_RETRY_REQUIRED,
        )
        return AsyncTaskExecutionResult.PermanentFailure(
            TranscriptionErrorCode.MANUAL_RETRY_REQUIRED,
            "历史转写任务缺少明确路由，已保留音频，请按当前语音设置手动重试",
        )
    }

    private suspend fun generateTitleIfUnedited(diaryId: Long, transcript: String) {
        val generator = titleGenerator ?: return
        val diary = diaryRepository.getById(diaryId) ?: return
        // Only untouched, automatically populated bodies belong to this task; never retitle user content.
        if (transcript.isBlank() || diary.content != transcript ||
            Regex("^#{1,6}\\s+\\S").containsMatchIn(diary.content.trimStart())) return
        // Consent is checked immediately before the external AI call, not from an earlier snapshot.
        if (!attachmentRepository.canRunAutomaticAi(diaryId)) return
        try {
            val title = generator.generate(transcript)
            diaryRepository.prependGeneratedTitleIfUnchanged(diary, title)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A title is optional enrichment. The transcript and audio have already been saved.
            Logger.withTag("DiaryTranscription").w { "Diary title generation skipped; transcription remains saved" }
        }
    }

    companion object {
        const val AUTO_TRANSCRIBING_BODY = "这篇日记正在转写…"
        private const val TRANSCRIPT_HEADING = "## 语音转写"
    }
}

sealed interface TranscriptionRetryResult {
    data class Enqueued(val taskId: Long) : TranscriptionRetryResult
    data class Unavailable(val errorCode: String) : TranscriptionRetryResult
}

@Serializable
private data class TranscriptionPayload(
    val attachmentId: Long,
    val route: String? = null,
    val model: String? = null,
)
