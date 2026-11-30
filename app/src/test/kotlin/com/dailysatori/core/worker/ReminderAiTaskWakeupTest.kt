package com.dailysatori.core.worker

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReminderAiTaskWakeupTest {
    @Test
    fun leavingEditorAfterCommitDoesNotCancelScheduledWakeup() = runTest {
        val process = this
        val woken = mutableListOf<Long>()
        var attempts = 0
        val editor = launch(start = CoroutineStart.UNDISPATCHED) {
            process.launchCommittedReminderWakeup(42) { id ->
                delay(5)
                if (++attempts == 1) error("enqueue operation failed")
                woken += id
            }
            awaitCancellation()
        }
        editor.cancelAndJoin()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(42L), woken)
        assertEquals(2, attempts)
    }

    @Test
    fun retriesTransientWakeupWithoutBlockingSubmissionOwner() = runTest {
        var attempts = 0
        val pauses = mutableListOf<Long>()

        val success = wakeReminderAiTask(42, enqueue = {
            attempts++
            if (attempts < 3) error("WorkManager unavailable")
        }, pause = { pauses += it })

        assertTrue(success)
        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 5_000L), pauses)
    }
}
