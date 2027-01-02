package com.dailysatori.service.diary

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.DiaryAttachmentDraft
import com.dailysatori.data.repository.DiaryAttachmentKind
import com.dailysatori.data.repository.DiaryAttachmentProcessingStatus
import com.dailysatori.data.repository.DiaryAttachmentRepository
import com.dailysatori.data.repository.DiaryRepository
import com.dailysatori.data.repository.DiaryThreadRepository
import com.dailysatori.data.repository.DiaryThoughtRepository
import com.dailysatori.data.repository.MemoryRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.platform.FileManager
import com.dailysatori.service.ai.AiConfigService
import com.dailysatori.service.ai.AiService
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskRunOutcome
import com.dailysatori.service.asynctask.AsyncTaskRunner
import com.dailysatori.service.memory.MemoryExtractService
import com.dailysatori.service.memory.MemoryExtractor
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TinyAsrRetryPrivacyTest {
    private class Fixture : AutoCloseable {
        private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        init {
            driver.execute(null, "PRAGMA foreign_keys=ON", 0)
            DailySatoriDatabase.Schema.create(driver)
        }
        val db = DailySatoriDatabase(driver)
        val settings = SettingRepository(db)
        val speech = SpeechSettingsService(settings, AiConfigService(AIConfigRepository(db)))
        val diaries = DiaryRepository(db, driver)
        val attachments = DiaryAttachmentRepository(db, driver)
        val threads = DiaryThreadRepository(db, driver)
        val tasks = AsyncTaskRepository(db)
        override fun close() = driver.close()
    }

    private class FakeRuntime(var version: Int = 10) : TinyAsrRuntime {
        var fail = false
        var onTranscribe: (suspend () -> Unit)? = null
        val languages = mutableListOf<String>()
        var result = "本地结果"
        override fun libraryVersion(): Int = version
        override suspend fun modelState(language: String): TinyAsrModelState = TinyAsrModelState.Ready
        override suspend fun ensureModel(language: String, onProgress: ((Float) -> Unit)?) {
            if (fail) throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, retryable = true, message = "offline",
            )
            onProgress?.invoke(1f)
        }
        override suspend fun deleteModel(language: String) = Unit
        override suspend fun transcribeFile(localPath: String, language: String, onProgress: ((Float) -> Unit)?): String {
            if (fail) throw SpeechTranscriptionException(
                TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED, retryable = true, message = "offline",
            )
            onTranscribe?.invoke()
            languages += language
            onProgress?.invoke(1f)
            return result
        }
        override suspend fun transcribeBytes(bytes: ByteArray, fileName: String, language: String, onProgress: ((Float) -> Unit)?): String =
            result
    }

    private object NoopReporter : AsyncTaskProgressReporter {
        override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) = Unit
    }

    private fun tempAudio(): File = File.createTempFile("tinyasr-task", ".wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    @Test
    fun localTaskKeepsRouteAndModelAcrossCloudSwitchAndAutomaticRetry() = runBlocking {
        Fixture().use { fixture ->
            fixture.speech.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "en", "", ""))
            val runtime = FakeRuntime()
            var remoteCalls = 0
            val local = TinyAsrSpeechTranscriptionClient(fixture.speech, runtime, FileManager())
            val remote = SpeechTranscriptionClient { remoteCalls++; "cloud result" }
            val router = ConfiguredSpeechTranscriptionClient(fixture.speech, remote, local)
            val diaryId = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val file = tempAudio()
            try {
                val attachmentId = fixture.attachments.create(
                    diaryId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, file.path),
                )
                val coordinator = DiaryTranscriptionCoordinator(
                    fixture.attachments, fixture.diaries, fixture.tasks, router,
                )
                val taskId = coordinator.enqueue(attachmentId)
                val payload = fixture.tasks.getById(taskId)!!.payload_json
                assertTrue(payload.contains("\"route\":\"tinyasr\""), payload)
                assertTrue(payload.contains("\"model\":\"en\""), payload)

                runtime.fail = true
                val first = coordinator.execute(taskId, payload, "", NoopReporter)
                assertIs<AsyncTaskExecutionResult.RetryableFailure>(first)

                // User switches the active provider to cloud before the same task is retried.
                fixture.speech.save(
                    SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "cloud-key"),
                )
                runtime.fail = false
                val retried = coordinator.execute(taskId, payload, "", NoopReporter)
                assertIs<AsyncTaskExecutionResult.Success>(retried)
                assertEquals(listOf("en"), runtime.languages)
                assertEquals(0, remoteCalls)
                assertEquals(SpeechTranscriptOrigin.LOCAL, fixture.attachments.getById(attachmentId)?.transcript_origin)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun legacyRouteLessTaskFailsClosedAndExplicitRetryUsesNewBinding() = runBlocking {
        Fixture().use { fixture ->
            val runtime = FakeRuntime()
            var remoteCalls = 0
            val local = TinyAsrSpeechTranscriptionClient(fixture.speech, runtime, FileManager())
            val remote = SpeechTranscriptionClient { remoteCalls++; "cloud result" }
            val router = ConfiguredSpeechTranscriptionClient(fixture.speech, remote, local)
            val file = tempAudio()
            try {
                fixture.speech.save(SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "cloud-key"))
                val cloudDiary = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
                val cloudAttach = fixture.attachments.create(
                    cloudDiary, DiaryAttachmentDraft(DiaryAttachmentKind.audio, file.path),
                )
                val coordinator = DiaryTranscriptionCoordinator(
                    fixture.attachments, fixture.diaries, fixture.tasks, router,
                )
                val legacyPayload = "{\"attachmentId\":" + cloudAttach + "}"
                val legacyTask = fixture.tasks.enqueue(coordinator.type, legacyPayload)
                val legacyResult = coordinator.execute(legacyTask, legacyPayload, "", NoopReporter)
                assertIs<AsyncTaskExecutionResult.PermanentFailure>(legacyResult)
                assertEquals(TranscriptionErrorCode.MANUAL_RETRY_REQUIRED, legacyResult.code)
                assertEquals(0, remoteCalls)
                assertEquals(file.path, fixture.attachments.getById(cloudAttach)?.local_path)
                assertTrue(file.exists())

                val retried = coordinator.retry(cloudAttach)
                assertIs<TranscriptionRetryResult.Enqueued>(retried)
                val newPayload = fixture.tasks.getById(retried.taskId)!!.payload_json
                assertTrue(newPayload.contains("\"route\":\"cloud\""), newPayload)
                assertIs<AsyncTaskExecutionResult.Success>(
                    coordinator.execute(retried.taskId, newPayload, "", NoopReporter),
                )
                assertEquals(1, remoteCalls)

                fixture.speech.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
                val localDiary = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
                val localAttach = fixture.attachments.create(
                    localDiary, DiaryAttachmentDraft(DiaryAttachmentKind.audio, file.path),
                )
                val localLegacyPayload = "{\"attachmentId\":" + localAttach + "}"
                val localLegacyTask = fixture.tasks.enqueue(coordinator.type, localLegacyPayload)
                assertIs<AsyncTaskExecutionResult.PermanentFailure>(
                    coordinator.execute(localLegacyTask, localLegacyPayload, "", NoopReporter),
                )
                val localRetried = coordinator.retry(localAttach)
                assertIs<TranscriptionRetryResult.Enqueued>(localRetried)
                val localNewPayload = fixture.tasks.getById(localRetried.taskId)!!.payload_json
                assertTrue(localNewPayload.contains("\"route\":\"tinyasr\""), localNewPayload)
                assertTrue(localNewPayload.contains("\"model\":\"zh-Hans\""), localNewPayload)
                assertIs<AsyncTaskExecutionResult.Success>(
                    coordinator.execute(localRetried.taskId, localNewPayload, "", NoopReporter),
                )
                assertEquals(listOf("zh-Hans"), runtime.languages)
                assertEquals(1, remoteCalls)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun knowledgeExtractionBlocksLocalThreadIncludingOldQueueAndConsentUnlocksCloudOnly() = runBlocking {
        Fixture().use { fixture ->
            val rootId = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val localAttachment = fixture.attachments.create(
                rootId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/local.m4a"),
            )
            fixture.attachments.persistTranscriptAndDiary(
                localAttachment, "本地私密转写正文",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            val replyId = fixture.threads.createReply(rootId, "同串文字续写")
            val cloudAttachment = fixture.attachments.create(
                replyId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/cloud.m4a"),
            )
            fixture.attachments.persistTranscriptAndDiary(
                cloudAttachment, "云端转写",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.CLOUD,
            )
            val contents = mutableListOf<String>()
            val knowledge = DiaryKnowledgeCoordinator(
                fixture.attachments, fixture.tasks,
                object : MemoryExtractor {
                    override suspend fun extractAndSave(sourceType: String, sourceId: Long, title: String, content: String) {
                        contents += content
                    }
                },
                fixture.threads,
            )
            // Queued work is closed safely at execution, including rows enqueued before the privacy gate.
            val queued = knowledge.enqueue(replyId, fixture.diaries.getById(replyId)!!.updated_at)
            assertTrue(queued > 0)
            fixture.attachments.updateKnowledgeStatus(localAttachment, DiaryAttachmentProcessingStatus.queued)
            val closed = knowledge.execute(
                queued, fixture.tasks.getById(queued)!!.payload_json, "", NoopReporter,
            )
            assertIs<AsyncTaskExecutionResult.Success>(closed)
            assertTrue(contents.isEmpty())
            assertEquals(
                DiaryAttachmentProcessingStatus.none,
                fixture.attachments.getById(localAttachment)?.knowledge_status,
            )
            val oldTask = fixture.tasks.enqueue(knowledge.type, "{\"diaryId\":" + rootId + "}")
            assertIs<AsyncTaskExecutionResult.Success>(
                knowledge.execute(oldTask, fixture.tasks.getById(oldTask)!!.payload_json, "", NoopReporter),
            )
            assertTrue(contents.isEmpty())

            // Cloud-only diaries keep automatic extraction.
            val cloudDiary = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val cloudOnlyAttachment = fixture.attachments.create(
                cloudDiary, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/only-cloud.m4a"),
            )
            fixture.attachments.persistTranscriptAndDiary(
                cloudOnlyAttachment, "纯云端转写",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.CLOUD,
            )
            val cloudTask = knowledge.enqueue(cloudDiary, fixture.diaries.getById(cloudDiary)!!.updated_at)
            assertTrue(cloudTask > 0)
            assertIs<AsyncTaskExecutionResult.Success>(
                knowledge.execute(cloudTask, fixture.tasks.getById(cloudTask)!!.payload_json, "", NoopReporter),
            )
            assertEquals(1, contents.size)
            assertTrue(contents.single().contains("纯云端转写"))

            fixture.speech.setLocalAiSharingEnabled(true)
            val consented = knowledge.enqueue(rootId, fixture.diaries.getById(rootId)!!.updated_at)
            assertTrue(consented > 0)
            assertIs<AsyncTaskExecutionResult.Success>(
                knowledge.execute(consented, fixture.tasks.getById(consented)!!.payload_json, "", NoopReporter),
            )
            assertEquals(2, contents.size)
            assertTrue(contents.last().contains("本地私密转写正文"))
        }
    }

    @Test
    fun unsupportedRuntimeBlocksLocalUseButKeepsCloudAvailable() = runBlocking {
        Fixture().use { fixture ->
            fixture.speech.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            val runtime = FakeRuntime(version = 0)
            var remoteCalls = 0
            val local = TinyAsrSpeechTranscriptionClient(fixture.speech, runtime, FileManager())
            val remote = SpeechTranscriptionClient { remoteCalls++; "cloud result" }
            val router = ConfiguredSpeechTranscriptionClient(fixture.speech, remote, local)
            assertEquals(
                SpeechTranscriptionAvailability.Unavailable(TranscriptionErrorCode.LOCAL_ENGINE_FAILED),
                router.availability(),
            )
            val file = tempAudio()
            try {
                val failure = assertFailsWith<SpeechTranscriptionException> { router.transcribe(file.path) }
                assertEquals(TranscriptionErrorCode.LOCAL_ENGINE_FAILED, failure.code)
                assertFalse(failure.retryable)
                val bindingFailure = assertFailsWith<SpeechTranscriptionException> {
                    router.transcribeWithBinding(file.path, SpeechTaskBinding(TinyAsrCatalog.PROVIDER_ID, "zh-Hans"))
                }
                assertEquals(TranscriptionErrorCode.LOCAL_ENGINE_FAILED, bindingFailure.code)
                assertTrue(runtime.languages.isEmpty())
                assertEquals(0, remoteCalls)

                fixture.speech.save(
                    SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "cloud-key"),
                )
                assertEquals(SpeechTranscriptionAvailability.Available, router.availability())
                val cloud = router.transcribeWithPolicy(file.path)
                assertEquals("cloud result", cloud.text)
                assertEquals(1, remoteCalls)
                assertTrue(runtime.languages.isEmpty())
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun automaticRunnerRetryNeverBecomesCloudUploadAfterProviderSwitch() = runBlocking {
        Fixture().use { fixture ->
            fixture.speech.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            val runtime = FakeRuntime()
            var remoteCalls = 0
            val local = TinyAsrSpeechTranscriptionClient(fixture.speech, runtime, FileManager())
            val remote = SpeechTranscriptionClient { remoteCalls++; "cloud result" }
            val router = ConfiguredSpeechTranscriptionClient(fixture.speech, remote, local)
            val diaryId = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val file = tempAudio()
            try {
                val attachmentId = fixture.attachments.create(
                    diaryId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, file.path),
                )
                val coordinator = DiaryTranscriptionCoordinator(
                    fixture.attachments, fixture.diaries, fixture.tasks, router,
                )
                var now = 1_000L
                val runner = AsyncTaskRunner(
                    repository = fixture.tasks,
                    registry = AsyncTaskHandlerRegistry(listOf(coordinator)),
                    nowMs = { now },
                )
                val taskId = coordinator.enqueue(attachmentId)
                runtime.fail = true
                assertIs<AsyncTaskRunOutcome.RetryScheduled>(runner.run(taskId))
                val retrying = fixture.tasks.getById(taskId)!!
                assertTrue(retrying.payload_json.contains("\"route\":\"tinyasr\""))

                fixture.speech.save(
                    SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "cloud-key"),
                )
                runtime.fail = false
                now = (retrying.run_after_ms ?: now) + 1_000L
                assertIs<AsyncTaskRunOutcome.Succeeded>(runner.run(taskId))
                assertEquals(listOf("zh-Hans"), runtime.languages)
                assertEquals(0, remoteCalls)
                assertEquals(SpeechTranscriptOrigin.LOCAL, fixture.attachments.getById(attachmentId)?.transcript_origin)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun memoryExtractorBlocksUnconsentedLocalDiaryThreadAndSendsOnceConsented() = runBlocking {
        Fixture().use { fixture ->
            val rootId = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val attachmentId = fixture.attachments.create(
                rootId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/local.m4a"),
            )
            fixture.attachments.persistTranscriptAndDiary(
                attachmentId, "本地私密转写正文",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            AIConfigRepository(fixture.db).insert(
                "openai", "https://fixture.invalid/v1", "fixture", "gpt-4o-mini", 1,
            )
            var requests = 0
            val http = HttpClient(MockEngine {
                requests++
                respond(
                    """{"choices":[{"message":{"content":"memory summary"}}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            })
            try {
                val extractor = MemoryExtractService(
                    AiService(http), AiConfigService(AIConfigRepository(fixture.db)), MemoryRepository(fixture.db),
                )
                val source = fixture.threads.getSource(rootId)!!.content
                extractor.extractAndSave("diary", rootId, "日记", source)
                assertEquals(0, requests)
                fixture.speech.setLocalAiSharingEnabled(true)
                extractor.extractAndSave("diary", rootId, "日记", source)
                assertEquals(1, requests)
            } finally {
                http.close()
            }
        }
    }

    @Test
    fun localProtectionMarkerSurvivesAttachmentDeletionAndBlocksMemoryExtraction() = runBlocking {
        Fixture().use { fixture ->
            val rootId = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val attachmentId = fixture.attachments.create(
                rootId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/local.m4a"),
            )
            fixture.attachments.persistTranscriptAndDiary(
                attachmentId, "本地转写持久正文",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            fixture.attachments.delete(attachmentId)
            assertTrue(fixture.diaries.getById(rootId)!!.content.contains("本地转写持久正文"))
            assertFalse(fixture.threads.canRunAutomaticAi(rootId))
            AIConfigRepository(fixture.db).insert(
                "openai", "https://fixture.invalid/v1", "fixture", "gpt-4o-mini", 1,
            )
            var requests = 0
            val http = HttpClient(MockEngine {
                requests++
                respond(
                    """{"choices":[{"message":{"content":"memory summary"}}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            })
            try {
                val extractor = MemoryExtractService(
                    AiService(http), AiConfigService(AIConfigRepository(fixture.db)), MemoryRepository(fixture.db),
                )
                extractor.extractAndSave("diary", rootId, "日记", "本地转写持久正文")
                assertEquals(0, requests)
                fixture.speech.setLocalAiSharingEnabled(true)
                extractor.extractAndSave("diary", rootId, "日记", "本地转写持久正文")
                assertEquals(1, requests)
            } finally {
                http.close()
            }
        }
    }

    @Test
    fun titleGenerationChecksCurrentConsentAfterLocalDecodeRevocation() = runBlocking {
        Fixture().use { fixture ->
            fixture.speech.save(SpeechConfig(TinyAsrCatalog.PROVIDER_ID, "zh-Hans", "", ""))
            fixture.speech.setLocalAiSharingEnabled(true)
            val runtime = FakeRuntime().apply {
                result = "本地转写正文"
                onTranscribe = { fixture.speech.setLocalAiSharingEnabled(false) }
            }
            var remoteCalls = 0
            var titleCalls = 0
            val local = TinyAsrSpeechTranscriptionClient(fixture.speech, runtime, FileManager())
            val remote = SpeechTranscriptionClient { remoteCalls++; "cloud" }
            val router = ConfiguredSpeechTranscriptionClient(fixture.speech, remote, local)
            val coordinator = DiaryTranscriptionCoordinator(
                fixture.attachments, fixture.diaries, fixture.tasks, router,
                titleGenerator = DiaryTitleGenerator { _, _ ->
                    titleCalls++
                    """{"title":"不应生成"}"""
                },
            )
            val diaryId = fixture.diaries.create(DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY)
            val file = tempAudio()
            try {
                val attachmentId = fixture.attachments.create(
                    diaryId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, file.path),
                )
                val taskId = coordinator.enqueue(attachmentId)
                val payload = fixture.tasks.getById(taskId)!!.payload_json
                assertIs<AsyncTaskExecutionResult.Success>(
                    coordinator.execute(taskId, payload, "", NoopReporter),
                )
                assertFalse(fixture.speech.isLocalAiSharingEnabled())
                assertEquals(0, titleCalls)
                assertEquals(0, remoteCalls)
                assertTrue(fixture.diaries.getById(diaryId)!!.content.contains("本地转写正文"))
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun thoughtGenerationChecksCurrentConsentAfterQueueRevocation() = runBlocking {
        Fixture().use { fixture ->
            fixture.speech.setLocalAiSharingEnabled(true)
            val rootId = fixture.diaries.create("本地思想来源")
            val attachmentId = fixture.attachments.create(
                rootId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/local.m4a"),
            )
            fixture.attachments.persistTranscriptAndDiary(
                attachmentId, "待整理本地转写",
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            var calls = 0
            val service = DiaryThoughtService(
                fixture.threads,
                DiaryThoughtRepository(fixture.settings),
                DiaryThoughtGenerator { _, _ ->
                    calls++
                    """{"thoughts":[]}"""
                },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val scheduled = CompletableDeferred<Unit>()
            try {
                service.start(scope) { scheduled.complete(Unit) }
                withTimeout(3_000) { scheduled.await() }
                fixture.speech.setLocalAiSharingEnabled(false)
                assertFalse(fixture.threads.canRunAutomaticAi(rootId))
                withTimeout(3_000) { service.runPendingRefresh() }
                assertEquals(0, calls)
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    @Test
    fun thoughtGenerationRevokesBetweenChunksStopsFurtherProviderCalls() = runBlocking {
        Fixture().use { fixture ->
            fixture.speech.setLocalAiSharingEnabled(true)
            val rootId = fixture.diaries.create("本地长文本来源")
            val attachmentId = fixture.attachments.create(
                rootId, DiaryAttachmentDraft(DiaryAttachmentKind.audio, "/local.m4a"),
            )
            val first = "synthetic-first-fragment"
            val second = "synthetic-second-private-fragment"
            val transcript = first.padEnd(4_000, 'a') + second
            fixture.attachments.persistTranscriptAndDiary(
                attachmentId, transcript,
                DiaryTranscriptionCoordinator.AUTO_TRANSCRIBING_BODY, "## 语音转写",
                SpeechTranscriptOrigin.LOCAL,
            )
            val prompts = mutableListOf<String>()
            val generator = DiaryThoughtGenerator { prompt, _ ->
                prompts += prompt
                if (prompts.size == 1) {
                    assertTrue(first in prompt && second !in prompt)
                    fixture.speech.setLocalAiSharingEnabled(false)
                    assertFalse(fixture.threads.canRunAutomaticAi(rootId))
                }
                """{"thoughts":[]}"""
            }
            val service = DiaryThoughtService(
                fixture.threads, DiaryThoughtRepository(fixture.settings), generator,
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val scheduled = CompletableDeferred<Unit>()
            try {
                service.start(scope) { scheduled.complete(Unit) }
                withTimeout(3_000) { scheduled.await() }
                withTimeout(8_000) { service.runPendingRefresh() }
                assertEquals(1, prompts.size)
                assertTrue(prompts.none { second in it })
                assertFalse(fixture.speech.isLocalAiSharingEnabled())
            } finally {
                scope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }
}
