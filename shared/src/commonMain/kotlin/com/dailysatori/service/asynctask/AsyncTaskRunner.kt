package com.dailysatori.service.asynctask

import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.service.ai.AiRequestPriority
import com.dailysatori.service.diagnostics.*
import com.dailysatori.shared.db.Async_task
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.*

interface AsyncTaskLogger {
    fun append(taskId: Long, message: String)
}

object NoopAsyncTaskLogger : AsyncTaskLogger {
    override fun append(taskId: Long, message: String) = Unit
}

sealed interface AsyncTaskRunOutcome {
    data object Succeeded : AsyncTaskRunOutcome
    data object Failed : AsyncTaskRunOutcome
    data object RetryScheduled : AsyncTaskRunOutcome
    data object Skipped : AsyncTaskRunOutcome

    /**
     * Waiting on another owned task (dependency or serial owner) is not a failure: the worker may end
     * normally and a separate bounded wake-up carries the work forward once that owner is terminal.
     * The business retry budget is not consumed.
     */
    data class Blocked(val reason: String, val dependencyTaskId: Long?) : AsyncTaskRunOutcome
}

/** Single terminal notification point: successors and serial waiters are discovered by the owner. */
interface AsyncTaskWakeUp {
    fun onTaskTerminal(taskId: Long)
}

object NoopAsyncTaskWakeUp : AsyncTaskWakeUp {
    override fun onTaskTerminal(taskId: Long) = Unit
}

class AsyncTaskRunner(
    private val repository: AsyncTaskRepository,
    private val registry: AsyncTaskHandlerRegistry,
    private val logger: AsyncTaskLogger = NoopAsyncTaskLogger,
    private val leaseOwnerProvider: () -> String = {
        "async-task-runner-${Clock.System.now().toEpochMilliseconds()}-${kotlin.random.Random.nextLong()}"
    },
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val leaseMs: Long = DEFAULT_LEASE_MS,
    private val executionTimeoutMs: (String) -> Long = ::asyncTaskExecutionTimeoutMs,
    private val wakeUp: AsyncTaskWakeUp = NoopAsyncTaskWakeUp,
    private val beforeExecute: suspend () -> Unit = {},
) {
    suspend fun run(taskId: Long): AsyncTaskRunOutcome = DiagnosticLog.diagnostics.operation(
        DiagnosticSource.TASK, taskId = taskId, isFailure = { it == AsyncTaskRunOutcome.Failed },
    ) {
        val taskType = repository.getById(taskId)?.type
        val outcome = runRecorded(taskId)
        // Final real outcome of this attempt, distinct from handler success: a skipped or blocked run
        // never reached the handler, so reporting "success" for it would be misleading.
        if (taskType != null) taskStage(taskType, outcome.diagnosticStage())
        outcome
    }

    private fun taskStage(taskType: String, stage: String, predecessorTaskId: Long? = null, blockingTaskId: Long? = null) {
        DiagnosticLog.diagnostics.emit(
            DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
            fields = buildMap {
                put("taskType", taskType)
                put("taskStage", stage)
                predecessorTaskId?.let { put("predecessorTaskId", it.toString()) }
                blockingTaskId?.let { put("blockingTaskId", it.toString()) }
            },
        )
    }

    private suspend fun runRecorded(taskId: Long): AsyncTaskRunOutcome {
        if (taskId <= 0L) return AsyncTaskRunOutcome.Failed
        repository.markExpiredRunningForRetry(nowMs())
        val pending = repository.getById(taskId) ?: return AsyncTaskRunOutcome.Skipped
        if (pending.status == AsyncTaskStatus.running.name || pending.status !in repository.activeStatusNames()) {
            return AsyncTaskRunOutcome.Skipped
        }
        if (repository.waitingForPredecessor(taskId, nowMs())) {
            val dependency = repository.predecessorIdOf(taskId)
            taskStage(pending.type, "blocked_predecessor", predecessorTaskId = dependency)
            return AsyncTaskRunOutcome.Blocked("predecessor", dependency)
        }
        val leaseOwner = leaseOwnerProvider()
        val claimAt = nowMs()
        val claimed = if (pending.type in SERIAL_TASK_TYPES) {
            repository.claimForSerialRun(taskId, pending.type, leaseOwner, claimAt + leaseMs, claimAt, respectPredecessor = true)
        } else {
            repository.claimForRun(taskId, leaseOwner, claimAt + leaseMs, claimAt, respectPredecessor = true)
        }
        if (!claimed) return rejectedClaim(pending)
        val task = repository.withRunningLease(taskId, leaseOwner) { requireNotNull(repository.getById(taskId)) }
            ?: return AsyncTaskRunOutcome.Skipped
        val executionPayload = runCatching {
            JsonObject(Json.parseToJsonElement(task.payload_json).jsonObject - "_afterTaskId").toString()
        }.getOrDefault(task.payload_json)
        log(taskId, "TASK started type=${task.type}")

        val exhausted = task.attempt_count >= asyncTaskMaxAttempts(task.type, task.max_attempts)
        if (exhausted) return finishWithLease(task, leaseOwner, AsyncTaskExecutionResult.PermanentFailure(
            "retry_budget_exhausted", "任务已达到尝试上限，已停止自动执行；已完成的结果和历史记录仍保留",
        ))

        val handler = registry.get(task.type)
        if (handler == null) {
            return finishWithLease(task, leaseOwner, AsyncTaskExecutionResult.PermanentFailure(
                "handler_missing", "没有注册 ${task.type} 任务处理器",
            ))
        }

        val reporter = object : AsyncTaskProgressReporter {
            override val executionLease = AsyncTaskExecutionLease(taskId, leaseOwner)

            override suspend fun report(current: Long, total: Long, message: String, checkpointJson: String) {
                repository.withRunningLease(taskId, leaseOwner) {
                    repository.updateProgress(taskId, current, total, message, checkpointJson)
                    repository.renewLease(taskId, leaseOwner, nowMs() + leaseMs)
                } ?: throw AsyncTaskCancelledException()
                DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.TASK,
                    fields = mapOf("count" to current.toString()))
                val safeCheckpoint = if (task.type.startsWith("assistant_")) "[助手执行状态]" else checkpointJson
                log(taskId, "TASK progress current=$current total=$total message=$message checkpoint=$safeCheckpoint")
            }
        }

        return try {
            beforeExecute()
            if (!repository.hasRunningLease(taskId, leaseOwner)) return AsyncTaskRunOutcome.Skipped
            val result = try {
                withTimeout(executionTimeoutMs(task.type).coerceAtLeast(1L)) {
                    executeWithLeaseHeartbeat(taskId, leaseOwner) {
                        withContext(task.aiPriority()) {
                            handler.execute(taskId, executionPayload, task.checkpoint_json, reporter)
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                if (!repository.hasRunningLease(taskId, leaseOwner)) return AsyncTaskRunOutcome.Skipped
                timeoutResult(handler, task, executionPayload, reporter)
            }
            finishWithLease(task, leaseOwner, result)
        } catch (_: AsyncTaskCancelledException) {
            log(taskId, "TASK cancelled")
            AsyncTaskRunOutcome.Skipped
        } catch (error: CancellationException) {
            repository.withRunningLease(taskId, leaseOwner) {
                repository.markRetry(
                    taskId, "interrupted", "任务被系统中断，将自动重试",
                    nowMs() + asyncTaskNextRetryDelayMs(task.attempt_count), consumeAttempt = false,
                )
                log(taskId, "TASK interrupted; retry scheduled")
            }
            throw error
        } catch (error: Throwable) {
            finishWithLease(task, leaseOwner, AsyncTaskExecutionResult.RetryableFailure(
                "exception", error.message.orEmpty().ifBlank { "任务执行失败" },
            ))
        }
    }

    private suspend fun timeoutResult(
        handler: AsyncTaskHandler,
        task: Async_task,
        executionPayload: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val result = try {
            handler.onExecutionTimeout(task.id, executionPayload, task.checkpoint_json, reporter)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            log(task.id, "TASK timeout cleanup failed")
            null
        }
        return result ?: AsyncTaskExecutionResult.RetryableFailure("timeout", "任务执行超时，已停止并等待重试")
    }

    private fun rejectedClaim(task: Async_task): AsyncTaskRunOutcome {
        val current = repository.getById(task.id) ?: return AsyncTaskRunOutcome.Skipped
        if (current.status == AsyncTaskStatus.running.name || current.status !in repository.activeStatusNames()) {
            return AsyncTaskRunOutcome.Skipped
        }
        val now = Clock.System.now().toEpochMilliseconds()
        if ((current.run_after_ms ?: Long.MIN_VALUE) > now) return AsyncTaskRunOutcome.RetryScheduled
        if (repository.waitingForPredecessor(task.id, now)) {
            return AsyncTaskRunOutcome.Blocked("predecessor", repository.predecessorIdOf(task.id))
        }
        val blocker = if (isSerialAsyncTaskType(task.type)) repository.serialClaimBlocker(task.id, now) else null
        if (blocker != null) {
            taskStage(task.type, "blocked_serial_owner", blockingTaskId = blocker)
            return AsyncTaskRunOutcome.Blocked("serial_owner", blocker)
        }
        // The blocking attempt may have released its lease between the failed claim and this read.
        // Its release schedules a separate wake; this attempt doesn't need to retry.
        return AsyncTaskRunOutcome.Skipped
    }

    private suspend fun <T> executeWithLeaseHeartbeat(
        taskId: Long,
        leaseOwner: String,
        block: suspend () -> T,
    ): T = coroutineScope {
        val heartbeat = launch {
            while (true) {
                delay((leaseMs / 3).coerceAtLeast(MIN_HEARTBEAT_MS))
                if (!repository.hasRunningLease(taskId, leaseOwner)) return@launch
                repository.renewLease(taskId, leaseOwner, nowMs() + leaseMs)
            }
        }
        try {
            block()
        } finally {
            heartbeat.cancelAndJoin()
        }
    }

    private fun finishWithLease(
        task: Async_task,
        owner: String,
        result: AsyncTaskExecutionResult,
    ): AsyncTaskRunOutcome = repository.withRunningLease(task.id, owner) {
        when (result) {
            is AsyncTaskExecutionResult.Yield -> {
                repository.markRetry(task.id, "", "", nowMs() + result.delayMs.coerceAtLeast(0), consumeAttempt = false)
                log(task.id, "TASK yielded after productive work")
                AsyncTaskRunOutcome.RetryScheduled
            }
            is AsyncTaskExecutionResult.Success -> {
                repository.finishSuccess(task.id, result.resultJson)
                log(task.id, "TASK succeeded")
                AsyncTaskRunOutcome.Succeeded
            }
            is AsyncTaskExecutionResult.PermanentFailure -> {
                repository.finishFailure(task.id, result.code, result.message)
                log(task.id, "TASK failed code=${result.code} message=${result.message}")
                AsyncTaskRunOutcome.Failed
            }
            is AsyncTaskExecutionResult.RetryableFailure ->
                handleRetryableFailure(task.id, task, result.code, result.message, result.retryAfterMs)
        }
    }.let { outcome ->
        when (outcome) {
            AsyncTaskRunOutcome.Succeeded, AsyncTaskRunOutcome.Failed -> wakeUp.onTaskTerminal(task.id)
            null -> log(task.id, if (repository.getById(task.id)?.status == "cancelled") "TASK cancelled" else "TASK lease lost")
            else -> Unit
        }
        outcome ?: AsyncTaskRunOutcome.Skipped
    }

    private fun handleRetryableFailure(
        taskId: Long,
        task: Async_task,
        code: String,
        message: String,
        retryAfterMs: Long?,
    ): AsyncTaskRunOutcome {
        val latest = repository.getById(taskId)
        val attempts = latest?.attempt_count ?: task.attempt_count
        if (attempts + 1 >= asyncTaskMaxAttempts(task.type, task.max_attempts)) {
            repository.finishFailure(taskId, code, message)
            log(taskId, "TASK failed code=$code message=$message")
            return AsyncTaskRunOutcome.Failed
        }

        val runAfter = retryAfterMs ?: nowMs() + asyncTaskNextRetryDelayMs(attempts)
        repository.markRetry(taskId, code, message, runAfter)
        log(taskId, "TASK retry code=$code message=$message runAfterMs=$runAfter")
        return AsyncTaskRunOutcome.RetryScheduled
    }

    private fun log(taskId: Long, message: String) {
        runCatching { logger.append(taskId, message) }
    }

    private companion object {
        const val DEFAULT_LEASE_MS = 30 * 60 * 1000L
        const val MIN_HEARTBEAT_MS = 30_000L

    }
}

private fun Async_task.aiPriority(): AiRequestPriority = when (type) {
    "assistant_turn", "reminder_ai_parse" -> AiRequestPriority.INTERACTIVE
    "book_viewpoint_generate" -> AiRequestPriority.USER_ACTION
    "news_opportunity_analysis" -> if (priority > 0) AiRequestPriority.USER_ACTION else AiRequestPriority.MAINTENANCE
    "remote_news_fetch" -> if (priority >= 10L) AiRequestPriority.USER_ACTION else AiRequestPriority.FRESH_CONTENT
    "external_favorite_organize" -> AiRequestPriority.FRESH_CONTENT
    "save_article" -> if (priority > 0) AiRequestPriority.USER_ACTION else AiRequestPriority.NORMAL
    "assistant_index", "assistant_summary", "assistant_history_backfill", "article_memory_extract",
    "diary_knowledge_extract", "diary_tag_generate" -> AiRequestPriority.MAINTENANCE
    else -> AiRequestPriority.NORMAL
}

private fun AsyncTaskRunOutcome.diagnosticStage(): String = when (this) {
    AsyncTaskRunOutcome.Succeeded -> "succeeded"
    AsyncTaskRunOutcome.Failed -> "failed"
    AsyncTaskRunOutcome.RetryScheduled -> "retry_scheduled"
    AsyncTaskRunOutcome.Skipped -> "skipped"
    is AsyncTaskRunOutcome.Blocked -> "blocked_" + this.reason
}

/** Serial task types own one execution at a time; their waiters are woken by the owner's terminal state. */
internal val SERIAL_TASK_TYPES = setOf(AsyncTaskType.external_favorite_sync.name, AsyncTaskType.remote_news_fetch.name, AsyncTaskType.assistant_turn.name, AsyncTaskType.article_ai.name, "assistant_history_backfill", "assistant_summary")

fun isSerialAsyncTaskType(type: String): Boolean = type in SERIAL_TASK_TYPES

fun asyncTaskExecutionTimeoutMs(type: String): Long = when (type) {
    "remote_article_sync" -> 5 * 60_000L
    "remote_news_fetch" -> 4 * 60_000L
    "external_favorite_sync" -> 15 * 60_000L
    "diary_attachment_transcribe" -> 20 * 60_000L
    "reminder_ai_parse" -> 3 * 60_000L
    else -> 10 * 60_000L
}

internal class AsyncTaskCancelledException : CancellationException("任务已取消")
