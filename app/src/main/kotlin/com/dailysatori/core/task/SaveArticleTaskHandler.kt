package com.dailysatori.core.task

import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.asynctask.AsyncTaskType
import com.dailysatori.service.parser.WebpageParserService
import com.dailysatori.data.repository.AsyncTaskRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class SaveArticleTaskPayload(
    val url: String,
)

internal class SaveArticleTaskHandler(
    private val parser: WebpageParserService,
    private val taskRepo: AsyncTaskRepository? = null,
) : JsonAsyncTaskHandler<SaveArticleTaskPayload>({ decodeTaskPayload(it) }) {
    override val type: String = AsyncTaskType.save_article.name

    override fun invalidPayload() = AsyncTaskExecutionResult.PermanentFailure("invalid_payload", "保存文章任务参数无效")

    override suspend fun executeDecoded(
        taskId: Long,
        payload: SaveArticleTaskPayload,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        if (payload.url.isBlank()) {
            return AsyncTaskExecutionResult.PermanentFailure("invalid_url", "文章链接为空")
        }

        reporter.report(1, 3, "正在处理文章", checkpointJson = """{"stage":"started"}""")
        val task = taskRepo?.getById(taskId)
        val willRetry = task != null && task.attempt_count + 1 < task.max_attempts
        parser.saveWebpage(url = payload.url, comment = null, title = null, tags = null,
            retryOnFailure = willRetry)
        reporter.report(3, 3, "文章已保存", checkpointJson = """{"stage":"completed"}""")
        return AsyncTaskExecutionResult.Success()
    }
}

fun saveArticleTaskPayloadJson(url: String): String =
    Json.encodeToString(SaveArticleTaskPayload(url = url))
