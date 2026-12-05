package com.dailysatori.service.hotnews

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XHotNewsClientTest {
    @Test
    fun unconfiguredXNeverRequestsTheLegacyFeedOrOfficialApi() = runBlocking {
        var requests = 0
        HttpClient(MockEngine { requests++; respond(feed()) }).use { http ->
            assertFailsWith<NewsFeedNotConfigured> { HotNewsClient(http).fetch(HotNewsPlatform.X) }
            assertEquals(0, requests)
        }
    }

    @Test
    fun configuredXRssUsesOnlyTheExplicitFeedAndSubscriptionOrder() = runBlocking {
        val requests = mutableListOf<String>()
        val authorizations = mutableListOf<String?>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString()
            authorizations += request.headers[HttpHeaders.Authorization]
            respond(feed())
        }).use { http ->
            val items = HotNewsClient(http).fetch(HotNewsPlatform.X, "https://feed.example/x-favorites.rss")
            assertEquals(listOf("post-1", "post-2"), items.map { it.id })
            assertEquals(listOf(1, 2), items.map { it.rank })
            assertTrue(items.all { it.fromFeed })
            assertEquals(listOf("https://feed.example/x-favorites.rss"), requests)
            assertEquals(listOf<String?>(null), authorizations)
        }
    }

    @Test
    fun legacyFetchXSeamIsIgnoredEvenWhenProvided() = runBlocking {
        HttpClient(MockEngine { respond(feed()) }).use { http ->
            var officialCalls = 0
            val client = HotNewsClient(http) {
                officialCalls++
                error("official X must not be used")
            }
            val items = client.fetch(HotNewsPlatform.X, "https://feed.example/x-favorites.rss")
            assertEquals(2, items.size)
            assertEquals(0, officialCalls)
        }
    }

    @Test
    fun xFeedFailuresNeverFallBackToAnotherProvider() = runBlocking {
        var requests = 0
        HttpClient(MockEngine {
            requests++
            respond("<html>not a feed</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
        }).use { http ->
            assertFailsWith<IllegalArgumentException> {
                HotNewsClient(http).fetch(HotNewsPlatform.X, "https://feed.example/x-favorites.rss")
            }
            assertEquals(1, requests)
        }
        HttpClient(MockEngine {
            requests++
            respond("unavailable", HttpStatusCode.ServiceUnavailable)
        }).use { http ->
            assertFailsWith<IllegalArgumentException> {
                HotNewsClient(http).fetch(HotNewsPlatform.X, "https://feed.example/x-favorites.rss")
            }
            assertEquals(2, requests)
            assertFalse(false)
        }
    }

    private fun feed(): String =
        """<rss version="2.0"><channel><title>X</title>
            <item><guid>post-1</guid><title>First</title><link>https://x.com/daily/status/1</link><description>One</description></item>
            <item><guid>post-2</guid><title>Second</title><link>https://x.com/daily/status/2</link><description>Two</description></item>
        </channel></rss>"""
}
