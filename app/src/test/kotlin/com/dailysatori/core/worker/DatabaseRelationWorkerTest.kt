package com.dailysatori.core.worker

import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = android.app.Application::class)
class DatabaseRelationWorkerTest {
    @Test fun repeatedRegistrationKeepsOriginalNotYetDueRequest() {
        val app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        fun scheduled() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(DatabaseRelationWorker.NAME).get().single()
        DatabaseRelationWorker.ensureScheduled(app).result.get()
        val first = scheduled()
        repeat(2) { DatabaseRelationWorker.ensureScheduled(app).result.get() }
        val same = scheduled()
        assertEquals(first.id, same.id)
        assertEquals(first.nextScheduleTimeMillis, same.nextScheduleTimeMillis)
        assertEquals(TimeUnit.DAYS.toMillis(1), same.initialDelayMillis)
        assertEquals(TimeUnit.DAYS.toMillis(1), same.periodicityInfo?.repeatIntervalMillis)
        assertTrue(same.constraints.requiresDeviceIdle())
        assertEquals(WorkInfo.State.ENQUEUED, same.state)
        assertEquals(0, same.runAttemptCount)
    }

    @Test fun inconclusiveReadsHaveBoundedRetryAndCancellationPropagates() = runBlocking {
        assertEquals(Result.success(), DatabaseRelationWorker.audit(0) { true })
        assertEquals(Result.failure(), DatabaseRelationWorker.audit(0) { false })
        assertEquals(Result.retry(), DatabaseRelationWorker.audit(0) { throw IOException() })
        assertEquals(Result.failure(), DatabaseRelationWorker.audit(2) { throw IOException() })
        assertFailsWith<CancellationException> { DatabaseRelationWorker.audit(0) { throw CancellationException() } }
        Unit
    }
}
