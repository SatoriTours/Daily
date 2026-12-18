package com.dailysatori.core.task

import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.ai.AiHttpFailure
import com.dailysatori.service.opportunity.NewsOpportunityService
import com.dailysatori.service.opportunity.OpportunityAnalysisSlice
import com.dailysatori.service.opportunity.NewsOpportunityAnalysisException
import com.dailysatori.service.opportunity.OpportunityFailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class NewsOpportunityTaskHandler(private val service: NewsOpportunityService) : AsyncTaskHandler {
    override val type = TYPE

    override suspend fun execute(taskId: Long, payloadJson: String, checkpointJson: String, reporter: AsyncTaskProgressReporter): AsyncTaskExecutionResult {
        return try {
            var checkpoint = runCatching { checkpointCodec.decodeFromString<Progress>(checkpointJson) }.getOrDefault(Progress())
            val automatic = Json.parseToJsonElement(payloadJson).jsonObject["automatic"]?.jsonPrimitive?.booleanOrNull == true && checkpointJson.isBlank()
            fun encoded() = checkpointCodec.encodeToString(checkpoint)
            var completedBeforeSlice = checkpoint.completed
            suspend fun reportProgress(done: Int, size: Int, inFlight: String? = null) {
                checkpoint = checkpoint.copy(
                    candidatesReady = true,
                    completed = completedBeforeSlice + done,
                    total = maxOf(checkpoint.total, completedBeforeSlice + size),
                    inFlight = inFlight,
                )
                reporter.report(checkpoint.completed, checkpoint.total,
                    "已完成 ${checkpoint.completed}/${checkpoint.total} 篇", encoded())
            }
            reporter.report(checkpoint.completed, checkpoint.total, "正在查找适合你的文章", encoded())
            val slice = OpportunityAnalysisSlice(
                resumeCandidates = checkpoint.candidatesReady,
                inFlightFingerprint = checkpoint.inFlight,
                onReconcile = { committed ->
                    if (committed) completedBeforeSlice++
                    reportProgress(0, 0)
                },
                onArticleStart = { done, size, fingerprint -> reportProgress(done, size, fingerprint) },
                beforeSend = {
                    // This reporter verifies the current task lease before the service records the paid boundary.
                    reporter.report(checkpoint.completed, checkpoint.total, "正在发送机会分析请求", encoded())
                },
            )
            val outcome = service.analyze(automatic = automatic, slice = slice) { done, size, _ ->
                reportProgress(done, size)
            }
            if (outcome.remaining == 0 && outcome.deferred == 0) return AsyncTaskExecutionResult.Success()
            val stalls = if (outcome.completed > 0) 0 else checkpoint.stalls + 1
            if (stalls >= 3) return AsyncTaskExecutionResult.RetryableFailure(
                "opportunity_admission_busy", "AI 服务持续繁忙，稍后再试",
                retryAfterMs = Clock.System.now().toEpochMilliseconds() + QUEUE_DEFERRED_RESUME_MS,
            )
            checkpoint = checkpoint.copy(stalls = stalls)
            reporter.report(checkpoint.completed, checkpoint.total, "已保存分析进度，稍后继续", encoded())
            AsyncTaskExecutionResult.Yield(if (outcome.deferred > 0) QUEUE_DEFERRED_RESUME_MS else 2_000L)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val failure = error as? NewsOpportunityAnalysisException
            val http = failure?.cause as? AiHttpFailure
            if (http != null && failure?.reason != OpportunityFailureReason.REQUEST_UNCERTAIN) {
                return if (http.status == 429) {
                    AsyncTaskExecutionResult.RetryableFailure("rate_limited", http.message.orEmpty(), http.retryAtMs)
                } else {
                    AsyncTaskExecutionResult.PermanentFailure("opportunity_http_${http.status}", http.message.orEmpty())
                }
            }
            val code = failure?.reason?.name?.lowercase()?.let { "opportunity_$it" } ?: "opportunity_analysis_failed"
            val message = failure?.reason?.message ?: service.state.value.error ?: "新闻机会点分析未完成，请重试"
            if (failure?.reason == OpportunityFailureReason.NETWORK_ERROR) {
                AsyncTaskExecutionResult.RetryableFailure(code, message)
            } else {
                AsyncTaskExecutionResult.PermanentFailure(code, message)
            }
        }
    }

    @Serializable
    private data class Progress(
        val started: Boolean = true,
        val candidatesReady: Boolean = false,
        val stalls: Int = 0,
        val completed: Long = 0L,
        val total: Long = 0L,
        val inFlight: String? = null,
    )

    companion object {
        const val TYPE = "news_opportunity_analysis"
        const val MAX_ATTEMPTS = 3L
        private val checkpointCodec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        /** Deferred articles resume on a slow, bounded cadence: no fast loop, and no attempt is consumed. */
        private const val QUEUE_DEFERRED_RESUME_MS = 5 * 60_000L
    }
}
