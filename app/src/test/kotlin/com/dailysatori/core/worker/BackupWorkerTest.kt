package com.dailysatori.core.worker

import androidx.work.ListenableWorker
import com.dailysatori.service.backup.BackupOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class BackupWorkerTest {
    @Test
    fun failedBackupIsRetriedInsteadOfReportingSuccess() = runBlocking {
        assertEquals(ListenableWorker.Result.retry(), runBackupWork { BackupOutcome.FAILED })
    }

    @Test
    fun completedBackupReportsSuccess() = runBlocking {
        val result = runBackupWork { BackupOutcome.COMPLETED }
        assertIs<ListenableWorker.Result.Success>(result)
        assertEquals("completed", result.outputData.getString("backupOutcome"))
    }

    @Test
    fun missingConfigurationEndsThisCycleWithSkippedOutput() = runBlocking {
        val result = runBackupWork { BackupOutcome.NOT_CONFIGURED }
        assertIs<ListenableWorker.Result.Success>(result)
        assertEquals("skipped", result.outputData.getString("backupOutcome"))
    }

    @Test
    fun writeExceptionIsRetried() = runBlocking {
        assertEquals(ListenableWorker.Result.retry(), runBackupWork { error("disk full") })
    }

    @Test
    fun workerCancellationIsPropagated() = runBlocking {
        assertFailsWith<CancellationException> { runBackupWork { throw CancellationException("cancelled") } }
        Unit
    }
}
