package com.dailysatori.core.worker

import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** The transaction is committed already. Navigation may cancel the UI, not this bounded handoff. */
internal fun CoroutineScope.launchCommittedReminderWakeup(taskId: Long, enqueue: suspend (Long) -> Unit) =
    launch { wakeReminderAiTask(taskId, enqueue) }

/** Best-effort WorkManager wake-up; the database task remains authoritative and startup recovery is the fallback. */
internal suspend fun wakeReminderAiTask(
    taskId: Long,
    enqueue: suspend (Long) -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
): Boolean {
    for (delayMs in listOf(0L, 1_000L, 5_000L, 30_000L)) {
        if (delayMs > 0) pause(delayMs)
        try {
            if (withTimeoutOrNull(10_000L) { enqueue(taskId); true } == true) return true
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
        }
    }
    return false
}
