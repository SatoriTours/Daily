package com.dailysatori.service.hotnews

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Hot/trending acquisition is RSS/Atom only. There is deliberately no platform JSON, webpage ranking,
 * official X REST or multi-endpoint fallback: callers must provide the user's explicit feed URL.
 * [fetchX] remains only as a source-compatible constructor parameter for older callers/tests; it is
 * never read and production DI supplies no X official client.
 */
class HotNewsClient(
    private val client: HttpClient,
    @Suppress("UNUSED_PARAMETER") fetchX: (suspend () -> List<HotNewsItem>)? = null,
) {
    suspend fun fetch(platform: HotNewsPlatform, feedUrl: String = platform.defaultFeedUrl): List<HotNewsItem> =
        feed(platform, feedUrl)

    private suspend fun feed(platform: HotNewsPlatform, url: String): List<HotNewsItem> {
        if (url.isBlank()) throw NewsFeedNotConfigured()
        val normalized = normalizeNewsFeedUrl(url)
        return validate(parseHotNewsFeed(readFeed(normalized), normalized, platform))
    }

    private suspend fun readFeed(url: String): String = client.prepareGet(url) {
        expectSuccess = false
        timeout { requestTimeoutMillis = 20_000; connectTimeoutMillis = 10_000 }
        header(HttpHeaders.UserAgent, "Mozilla/5.0 (compatible; DailySatori/1.0)")
        header(HttpHeaders.Accept, FEED_ACCEPT)
    }.execute { response ->
        if (response.status.value !in 200..299) {
            throw IllegalArgumentException("Hot news feed answered HTTP ${response.status.value}")
        }
        val channel = response.bodyAsChannel()
        val buffer = ByteArray(READ_CHUNK_BYTES)
        val parts = ArrayList<ByteArray>()
        var total = 0
        while (true) {
            val read = channel.readAvailable(buffer, 0, buffer.size)
            if (read < 0) break
            if (read == 0) {
                if (channel.isClosedForRead) break
                continue
            }
            total += read
            if (total > MAX_FEED_BYTES) throw IllegalArgumentException("Hot news feed is too large")
            parts += buffer.copyOf(read)
        }
        val bytes = ByteArray(total)
        var offset = 0
        for (part in parts) {
            part.copyInto(bytes, offset)
            offset += part.size
        }
        bytes.decodeToString()
    }

    private fun validate(items: List<HotNewsItem>): List<HotNewsItem> {
        require(items.isNotEmpty()) { "热榜暂不可用" }
        return items.distinctBy { it.id }.take(30)
    }

    private companion object {
        const val FEED_ACCEPT = "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8"
        const val MAX_FEED_BYTES = 2_000_000
        const val READ_CHUNK_BYTES = 16 * 1024
    }
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal expect fun parseHotNewsFeed(body: String, feedUrl: String, platform: HotNewsPlatform): List<HotNewsItem>
internal class NewsFeedNotConfigured : IllegalStateException("News feed not configured")
