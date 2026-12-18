package com.dailysatori.service.opportunity

import kotlinx.serialization.Serializable

@Serializable
data class ReadNewsArticle(
    val key: String,
    val title: String,
    val content: String,
    val url: String? = null,
    val source: String,
    val publishedAt: String? = null,
    val readAt: Long,
    val localArticleId: Long? = null,
)

@Serializable
data class NewsOpportunity(
    val id: String,
    val article: ReadNewsArticle,
    val title: String,
    val category: String,
    val fact: String,
    val relevance: String,
    val action: String,
    val caveat: String,
    val quote: String,
    val createdAt: Long,
    val saved: Boolean = false,
    val ignored: Boolean = false,
    val reminderId: String? = null,
    val savedAt: Long? = null,
    val relevanceScore: Int = 50,
    val actionabilityScore: Int = 50,
    val preview: OpportunityPreview? = null,
)

@Serializable
data class OpportunityPreview(val title: String, val reason: String, val opportunity: String) {
    internal fun validated(): OpportunityPreview = copy(
        title = title.trim(), reason = reason.trim(), opportunity = opportunity.trim(),
    ).also {
        require(it.title.length in 1..32 && it.reason.length in 1..64 && it.opportunity.length in 1..64)
        require(listOf(it.title, it.reason, it.opportunity).none { text -> '\n' in text || '\r' in text })
    }
}

@Serializable
data class OpportunityState(
    val items: List<NewsOpportunity> = emptyList(),
    val focus: String = "",
    val readCount: Int = 0,
    val candidateCount: Int = 0,
    val pendingCount: Int = 0,
    val isUpdating: Boolean = false,
    val progress: String = "",
    val error: String? = null,
    val hasAnalysisContext: Boolean = false,
    val dismissedErrorTaskId: Long? = null,
    val readArticleKeys: Set<String> = emptySet(),
)

fun isOpportunityCancellationMessage(message: String?): Boolean = message?.let {
    it.contains("job was cancel", ignoreCase = true) ||
        it.startsWith("Parent job is cancelling", ignoreCase = true) ||
        it == "任务已取消"
} == true

@Serializable
data class OpportunityDraft(
    val title: String,
    val category: String,
    val fact: String,
    val relevance: String,
    val action: String,
    val caveat: String,
    val quote: String,
    val relevanceScore: Int = 50,
    val actionabilityScore: Int = 50,
    val preview: OpportunityPreview? = null,
)

data class OpportunityAnalysisInput(
    val article: ReadNewsArticle,
    val focus: String,
    val thoughtContext: String?,
)

/**
 * Result of one analysis batch. [deferred] counts articles congestion kept from being sent at all: nothing
 * was attempted for them, so they neither count as failures nor consume the task's retry budget.
 */
data class OpportunityAnalysisOutcome(
    val completed: Int = 0,
    val deferred: Int = 0,
    val remaining: Int = 0,
)

class OpportunityAnalysisSlice(
    val resumeCandidates: Boolean,
    val inFlightFingerprint: String? = null,
    val onReconcile: suspend (committed: Boolean) -> Unit = {},
    val onArticleStart: (suspend (done: Int, size: Int, fingerprint: String) -> Unit)? = null,
    val beforeSend: suspend () -> Unit = {},
)

fun interface OpportunityCandidateSource {
    suspend fun load(): List<ReadNewsArticle>
}

fun interface OpportunityAnalyzer {
    suspend fun analyze(input: OpportunityAnalysisInput): OpportunityDraft?
}

/** Synchronous, uncached reads; database-backed implementations share the archive store's SQL driver. */
interface NewsOpportunityContext {
    val enabled: Boolean
    fun verifiedContext(): String?
}

enum class OpportunityFailureReason(val message: String) {
    UNKNOWN("分析失败，请稍后重试"),
    NETWORK_ERROR("AI 连接中断或超时，已完成的分析已保留，请重试"),
    REQUEST_UNCERTAIN("AI 请求可能已发送，结果未确认；已保留文章和已完成结果，未自动重发"),
    INVALID_RESPONSE("AI 返回的分析格式不完整，请重试"),
    INVALID_QUOTE("AI 引用与新闻原文不一致，请重试"),
    CONTEXT_CHANGED("关注点或思想已更新，请重新分析"),
}

class NewsOpportunityAnalysisException(
    val reason: OpportunityFailureReason = OpportunityFailureReason.UNKNOWN,
    cause: Throwable? = null,
) : IllegalStateException(reason.message, cause)
