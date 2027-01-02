package com.dailysatori.core.worker

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class AsyncTaskWorkerSourceTest {
    @Test
    fun retryDelayUsesTheDatabaseDeadline() {
        assertEquals(3_000L, asyncTaskRetryDelayMs(runAfterMs = 5_000L, nowMs = 2_000L))
        assertEquals(0L, asyncTaskRetryDelayMs(runAfterMs = 1_000L, nowMs = 2_000L))
    }

    @Test
    fun articleAiAndOpportunityWaitForNetworkBeforeClaimingAnAttempt() {
        for (type in listOf("article_ai", "news_opportunity_analysis")) {
            val constraints = buildAsyncTaskWorkRequest(1L, type).workSpec.constraints
            assertEquals(androidx.work.NetworkType.CONNECTED, constraints.requiredNetworkType, type)
        }
    }

    @Test
    fun onlyExplicitCloudDiaryTranscriptionRequiresNetwork() {
        val localPayload = """{"attachmentId":1,"route":"tinyasr","model":"zh-Hans"}"""
        val cloudPayload = """{"attachmentId":2,"route":"cloud"}"""
        val legacyPayload = """{"attachmentId":3}"""
        val corruptPayload = """{"attachmentId":4,"route":"broken"}"""
        assertEquals(
            androidx.work.NetworkType.NOT_REQUIRED,
            buildAsyncTaskWorkRequest(1L, "diary_attachment_transcribe", payloadJson = localPayload)
                .workSpec.constraints.requiredNetworkType,
        )
        assertEquals(
            androidx.work.NetworkType.NOT_REQUIRED,
            buildAsyncTaskWorkRequest(
                2L, "diary_attachment_transcribe", initialDelayMs = 5_000L, payloadJson = localPayload,
            ).workSpec.constraints.requiredNetworkType,
        )
        assertEquals(
            androidx.work.NetworkType.CONNECTED,
            buildAsyncTaskWorkRequest(3L, "diary_attachment_transcribe", payloadJson = cloudPayload)
                .workSpec.constraints.requiredNetworkType,
        )
        assertEquals(
            androidx.work.NetworkType.CONNECTED,
            buildAsyncTaskWorkRequest(
                4L, "diary_attachment_transcribe", initialDelayMs = 5_000L, payloadJson = cloudPayload,
            ).workSpec.constraints.requiredNetworkType,
        )
        for ((index, payload) in listOf(legacyPayload, corruptPayload, null).withIndex()) {
            assertEquals(
                androidx.work.NetworkType.NOT_REQUIRED,
                buildAsyncTaskWorkRequest(10L + index, "diary_attachment_transcribe", payloadJson = payload)
                    .workSpec.constraints.requiredNetworkType,
                payload.orEmpty(),
            )
        }
    }

    @Test
    fun genericWorkerWritesTaskLifecycleLogs() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/AsyncTaskWorker.kt").readText()

        assertTrue(source.contains("AsyncTaskRunner"))
        assertTrue(source.contains("AsyncTaskLogStore"))
        assertTrue(source.contains("runner.run(taskId)"))
        assertTrue(source.contains("AsyncTaskRunOutcome.Succeeded"))
        assertTrue(source.contains("AsyncTaskRunOutcome.Failed"))
        assertTrue(source.contains("AsyncTaskRunOutcome.RetryScheduled"))
        assertTrue(source.contains("AsyncTaskRunOutcome.Skipped"))
        assertTrue(!source.contains("handler.execute("))
    }

    @Test
    fun diaryTaskHandlersAreRegisteredAndChainedTasksAreScheduled() {
        val appModule = File("src/main/kotlin/com/dailysatori/core/di/AppModule.kt").readText()
        val persistence = File("src/main/kotlin/com/dailysatori/core/recording/DiaryRecordingRepositoryPersistence.kt").readText()
        val worker = File("src/main/kotlin/com/dailysatori/core/worker/AsyncTaskWorker.kt").readText()

        assertTrue(appModule.contains("get<DiaryTranscriptionCoordinator>()"))
        assertTrue(appModule.contains("get<DiaryKnowledgeCoordinator>()"))
        assertTrue(persistence.contains("transcriptionCoordinator.enqueue(attachmentId)"))
        assertTrue(persistence.contains("taskScheduler.enqueue(taskId)"))
        assertTrue(worker.contains("recoverAndEnqueueRunnable()"))
    }

    @Test
    fun networkAndLongRunningTasksHaveBackgroundExecutionGuards() {
        val source = File("src/main/kotlin/com/dailysatori/core/worker/AsyncTaskWorker.kt").readText()

        assertTrue(source.contains("NetworkType.CONNECTED"))
        assertTrue(source.contains("ForegroundDiagnostics.requestStarted("))
        assertTrue(source.contains("setForeground(foreground)"))
        assertTrue(source.contains("enqueueSequential("))
        assertTrue(source.contains("KEY_CONTINUE_CHAIN_ON_FAILURE"))
        // These execution deadlines fit in an ordinary WorkManager job.
        for (type in listOf("remote_article_sync", "remote_news_fetch", "reminder_ai_parse")) {
            assertTrue(com.dailysatori.service.asynctask.asyncTaskExecutionTimeoutMs(type) < 600_000L)
            assertEquals(false, isLongRunningAsyncTask(type), type)
        }
        assertTrue(isLongRunningAsyncTask("assistant_turn"))
    }

    @Test
    fun processStartReleasesRunningLeasesAndSchedulerCanCancelExactTask() {
        val worker = File("src/main/kotlin/com/dailysatori/core/worker/AsyncTaskWorker.kt").readText()
        val application = File("src/main/kotlin/com/dailysatori/DailySatoriApplication.kt").readText()

        assertTrue(worker.contains("fun cancel(taskId: Long)"))
        assertTrue(worker.contains("cancelAllWorkByTag(asyncTaskWorkTag(taskId))"))
        assertTrue(worker.contains(".addTag(asyncTaskWorkTag(taskId))"))
        assertTrue(worker.contains("markRunningForRetryAfterProcessRestart"))
        assertTrue(application.contains("recoverAfterProcessStart()"))
    }

    @Test
    fun reminderAiRecoveryReconcilesOrphansBeforeResumingDurableQueuedWork() {
        val worker = File("src/main/kotlin/com/dailysatori/core/worker/AsyncTaskWorker.kt").readText()
        val batches = File("../shared/src/commonMain/kotlin/com/dailysatori/data/repository/ReminderAiBatchRepository.kt").readText()
        val sharedModule = File("../shared/src/commonMain/kotlin/com/dailysatori/di/SharedModule.kt").readText()

        assertTrue(sharedModule.contains("single { ReminderAiBatchRepository(get()) }"))

        val recovery = worker.substringAfter("fun recoverAfterProcessStart()")
            .substringBefore("fun recoverAndEnqueueRunnable()")
        assertTrue(recovery.contains("reconcileOrphanedActiveBatches("))
        val resume = recovery.indexOf("markRunningForRetryAfterProcessRestart(")
        assertTrue(resume > recovery.indexOf("reconcileOrphanedActiveBatches("))
        assertTrue(recovery.contains("reminderAiParseTaskPayloadJson"))
        assertTrue(recovery.contains("uniqueKeyForBatch = { \"reminder_ai_parse:${'$'}it\" }"))

        val submission = batches.substringAfter("fun submitOrReuseWithTask(")
            .substringBefore("fun reconcileOrphanedActiveBatches(")
        assertTrue(submission.contains("q.transactionWithResult"))
        assertTrue(submission.contains("attachReminderAiBatchTask(taskId"))
        assertTrue(submission.contains("ReminderAiBatchSubmission"))
    }
}
