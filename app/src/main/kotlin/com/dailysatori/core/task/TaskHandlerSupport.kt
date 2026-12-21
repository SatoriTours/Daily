package com.dailysatori.core.task

import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json

private val taskPayloadJson = Json

internal inline fun <reified P> decodeTaskPayload(
    payloadJson: String,
    json: Json = taskPayloadJson,
): P? = runCatching { json.decodeFromString<P>(payloadJson) }.getOrNull()

internal abstract class JsonAsyncTaskHandler<P>(
    private val decode: (String) -> P?,
) : AsyncTaskHandler {
    final override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult = decode(payloadJson)?.let {
        executeDecoded(taskId, it, checkpointJson, reporter)
    } ?: invalidPayload()

    protected abstract fun invalidPayload(): AsyncTaskExecutionResult

    protected abstract suspend fun executeDecoded(
        taskId: Long,
        payload: P,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult
}

internal suspend inline fun executeTaskCatching(
    crossinline action: suspend () -> AsyncTaskExecutionResult,
    crossinline onFailure: (Exception) -> AsyncTaskExecutionResult,
): AsyncTaskExecutionResult = try {
    action()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    onFailure(error)
}
