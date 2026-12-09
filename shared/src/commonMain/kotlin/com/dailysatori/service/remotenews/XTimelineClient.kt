package com.dailysatori.service.remotenews

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One page of the authorized user's home (following) timeline, newest first. */
data class XTimelinePage(val items: List<RemoteArticle>, val nextToken: String?)

class XTimelineHttpException(val status: Int, message: String) : IllegalStateException(message)

/**
 * Reads GET /2/users/{id}/timelines/reverse_chronological with the user's own OAuth2 token. This is the
 * authorized account's following feed, never another account's posts, the bookmark list or a hot list.
 * Only `meta.next_token` is used as the cursor; it is opaque and belongs to this source alone.
 */
class XTimelineClient(
    private val client: HttpClient,
    private val apiBaseUrl: String = "https://api.x.com",
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun fetchPage(
        userId: String,
        accessToken: String,
        paginationToken: String?,
        maxResults: Int = 100,
        /** Only posts newer than the confirmed high-water mark of the last complete run. */
        sinceId: Long? = null,
    ): XTimelinePage {
        require(userId.isNotBlank()) { "时间轴账号 id 缺失" }
        require(accessToken.isNotBlank()) { "时间轴授权已失效，请重新授权" }
        val response = client.get("$apiBaseUrl/2/users/" + userId.trim() + "/timelines/reverse_chronological") {
            expectSuccess = false
            timeout { requestTimeoutMillis = 20_000; connectTimeoutMillis = 10_000 }
            bearerAuth(accessToken)
            parameter("max_results", maxResults.coerceIn(5, 100))
            parameter("tweet.fields", "created_at,lang,public_metrics")
            paginationToken?.takeIf { it.isNotBlank() }?.let { parameter("pagination_token", it) }
            sinceId?.takeIf { it > 0L }?.let { parameter("since_id", it.toString()) }
        }
        val body = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw XTimelineHttpException(response.status.value, xTimelineFailureMessage(response.status.value, body))
        }
        val root = json.parseToJsonElement(body).jsonObject
        val items = root["data"]?.jsonArray.orEmpty().mapNotNull { element ->
            val tweet = element.jsonObject
            val id = tweet.string("id") ?: return@mapNotNull null
            RemoteArticle(
                id = id.toLongOrNull() ?: return@mapNotNull null,
                title = tweet.string("text").orEmpty().lineSequence().firstOrNull().orEmpty().take(120),
                url = "https://x.com/i/status/" + id,
                summary = "",
                content = tweet.string("text").orEmpty(),
                publishedAt = null,
            )
        }
        return XTimelinePage(items = items, nextToken = root["meta"]?.jsonObject?.string("next_token"))
    }

    companion object {
        /** A clear boundary instead of a retry storm: 401/403 need a new authorization, 429 is transient. */
        fun xTimelineFailureMessage(status: Int, body: String): String = when (status) {
            401 -> "X 时间轴授权已失效，请重新授权"
            403 -> "该 X 账号无权读取关注时间轴，请确认授权范围"
            429 -> "X 时间轴请求达到限流，稍后重试"
            in 500..599 -> "X 时间轴暂时不可用，稍后重试"
            else -> "X 时间轴请求失败（HTTP " + status + "）" + body.take(0)
        }
    }
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
