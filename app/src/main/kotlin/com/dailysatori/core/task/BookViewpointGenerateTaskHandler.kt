package com.dailysatori.core.task

import com.dailysatori.data.repository.BookRepository
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.service.asynctask.AsyncTaskExecutionResult
import com.dailysatori.service.asynctask.AsyncTaskHandler
import com.dailysatori.service.asynctask.AsyncTaskProgressReporter
import com.dailysatori.service.book.BookIntelligenceService
import com.dailysatori.service.book.BookGenerationException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class BookViewpointGenerateTaskPayload(
    val bookId: Long,
)

class BookViewpointGenerateTaskHandler(
    private val bookRepo: BookRepository,
    private val viewpointRepo: BookViewpointRepository,
    private val bookIntelligenceService: BookIntelligenceService,
) : AsyncTaskHandler {
    override val type: String = TYPE

    override suspend fun execute(
        taskId: Long,
        payloadJson: String,
        checkpointJson: String,
        reporter: AsyncTaskProgressReporter,
    ): AsyncTaskExecutionResult {
        val payload = runCatching { Json.decodeFromString<BookViewpointGenerateTaskPayload>(payloadJson) }
            .getOrElse {
                return AsyncTaskExecutionResult.PermanentFailure("invalid_payload", "书籍观点生成任务参数无效")
            }
        val book = bookRepo.getById(payload.bookId)
            ?: return AsyncTaskExecutionResult.PermanentFailure("book_missing", "书籍不存在")

        return try {
            reporter.report(0, 2, "AI 正在生成《${book.title}》的观点和故事", checkpointJson = """{"stage":"generating"}""")
            val drafts = bookIntelligenceService.generateViewpoints(book.title, book.author)
            reporter.report(1, 2, "正在保存观点", checkpointJson = """{"stage":"saving"}""")
            viewpointRepo.replaceForBook(book.id, drafts)
            reporter.report(2, 2, "《${book.title}》观点已更新", checkpointJson = """{"stage":"completed"}""")
            AsyncTaskExecutionResult.Success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AsyncTaskExecutionResult.RetryableFailure(
                code = "book_viewpoint_generate_failed",
                message = (error as? BookGenerationException)?.message ?: "书籍观点更新失败，请重试",
            )
        }
    }

    companion object {
        const val TYPE = "book_viewpoint_generate"
    }
}

fun bookViewpointGenerateTaskPayloadJson(bookId: Long): String =
    Json.encodeToString(BookViewpointGenerateTaskPayload(bookId = bookId))
