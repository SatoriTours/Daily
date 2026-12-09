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
 * Hot/trending acquisition is either the user's explicit RSS/Atom feed or the platform's own public
 * ranking page, read as published through [fetchOfficial]. There is still no platform JSON, no official
 * X REST and no multi-endpoint fallback: a failing source reports the failure instead of switching
 * itself to another address.
 * [fetchX] remains only as a source-compatible constructor parameter for older callers/tests; it is
 * never read and production DI supplies no X official client.
 */
class HotNewsClient(
    private val client: HttpClient,
    @Suppress("UNUSED_PARAMETER") fetchX: (suspend () -> List<HotNewsItem>)? = null,
) {
    suspend fun fetch(platform: HotNewsPlatform, feedUrl: String = platform.defaultFeedUrl): List<HotNewsItem> =
        feed(platform, feedUrl)

    /**
     * Reads the platform's official public ranking. Only a platform whose page this app really parses is
     * accepted, and the caller never silently falls back to a feed or to another endpoint.
     */
    suspend fun fetchOfficial(platform: HotNewsPlatform): List<HotNewsItem> {
        require(platform.supportsOfficialRanking) { "该平台没有可读取的官方公开排名" }
        val body = read(GitHubTrendingPage.URL, HTML_ACCEPT, ::isTrustedOfficialPage)
        val items = GitHubTrendingPage.parse(body, platform)
        require(items.isNotEmpty()) { "官方排名页面暂不可用" }
        return items.take(MAX_ITEMS)
    }

    private suspend fun feed(platform: HotNewsPlatform, url: String): List<HotNewsItem> {
        if (url.isBlank()) throw NewsFeedNotConfigured()
        val normalized = normalizeNewsFeedUrl(url)
        return validate(parseHotNewsFeed(readFeed(normalized), normalized, platform))
    }

    private suspend fun readFeed(url: String): String = read(url, FEED_ACCEPT)

    /**
     * The official entry is read from its own https origin only. A redirect that leaves github.com,
     * downgrades to http or lands on another path is refused, and the check is on the final URL of the
     * response, never on the address the request started with.
     */
    private fun isTrustedOfficialPage(finalUrl: io.ktor.http.Url): Boolean =
        finalUrl.protocol.name == "https" &&
            finalUrl.host.equals("github.com", ignoreCase = true) &&
            (finalUrl.encodedPath == "/trending" || finalUrl.encodedPath.startsWith("/trending/"))

    private suspend fun read(url: String, accept: String, trusted: ((io.ktor.http.Url) -> Boolean)? = null): String =
        client.prepareGet(url) {
        expectSuccess = false
        timeout { requestTimeoutMillis = 20_000; connectTimeoutMillis = 10_000 }
        header(HttpHeaders.UserAgent, "Mozilla/5.0 (compatible; DailySatori/1.0)")
        header(HttpHeaders.Accept, accept)
    }.execute { response ->
        if (trusted != null) require(trusted(response.call.request.url)) { "官方公开地址发生了不可信的重定向" }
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
        return items.distinctBy { it.id }.take(MAX_ITEMS)
    }

    private companion object {
        const val MAX_ITEMS = 30
        const val FEED_ACCEPT = "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8"
        const val HTML_ACCEPT = "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8"
        const val MAX_FEED_BYTES = 2_000_000
        const val READ_CHUNK_BYTES = 16 * 1024
    }
}

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
internal expect fun parseHotNewsFeed(body: String, feedUrl: String, platform: HotNewsPlatform): List<HotNewsItem>
internal class NewsFeedNotConfigured : IllegalStateException("News feed not configured")
