package com.dailysatori.service.hotnews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class XHotNewsServiceTest {
    @Test fun rssFailureRetainsCachedPostsAndFetchTime() = withStore(failing = true) { http, store ->
        val item = HotNewsItem("12", HotNewsPlatform.X, 1, "已缓存的帖子", "https://x.com/i/status/12")
        store.save(HotNewsBoard(HotNewsPlatform.X, listOf(item), fetchedAt = 123))
        store.configure(HotNewsPlatform.X, true, "https://feed.example/x.rss")
        val service = HotNewsService(HotNewsClient(http), store, { error("Failed fetching must not translate") })
        service.refresh(HotNewsPlatform.X, force = true)
        val board = service.boards.value.first { it.platform == HotNewsPlatform.X }
        assertEquals(listOf(item), board.items)
        assertEquals(123L, board.fetchedAt)
        assertEquals(HotNewsError.FETCH_FAILED, board.error)
        assertFalse(board.refreshing)
    }

    @Test fun cachedRssIsReusedWithoutASecondRequest() = withStore { _, store ->
        store.save(HotNewsBoard(HotNewsPlatform.X, listOf(HotNewsItem("12", HotNewsPlatform.X, 1,
            "缓存内容", "https://x.com/i/status/12", fromFeed = true)),
            fetchedAt = Clock.System.now().toEpochMilliseconds()))
        store.configure(HotNewsPlatform.X, true, "https://feed.example/x.rss")
        var requests = 0
        val http = HttpClient(MockEngine { requests++; respond(feed()) })
        val service = HotNewsService(HotNewsClient(http), store, { it })
        service.refresh(HotNewsPlatform.X)
        assertEquals(0, requests)
        assertNotNull(service.boards.value.first { it.platform == HotNewsPlatform.X }.items)
        http.close()
    }

    @Test fun legacyNonRssCacheRemainsReadableAndIsNotRelabelled() = withStore { _, store ->
        store.save(HotNewsBoard(HotNewsPlatform.X, listOf(HotNewsItem("old-topic", HotNewsPlatform.X, 1,
            "旧的官方话题", "https://x.com/explore", fromFeed = false)),
            fetchedAt = Clock.System.now().toEpochMilliseconds()))
        val board = assertNotNull(store.load(HotNewsPlatform.X))
        assertFalse(board.items.single().fromFeed)
    }

    @Test fun nonXPlatformXStatusAndArticleLinksNeverCallTheGenericLoader() = withStore { http, store ->
        var loads = 0
        val service = HotNewsService(HotNewsClient(http), store, { it }) {
            loads++
            "should not load"
        }
        for (url in listOf(
            "https://x.com/daily/status/123",
            "https://x.com/i/article/456",
            "https://twitter.com/daily/status/789",
        )) {
            val item = HotNewsItem(
                "other-$url", HotNewsPlatform.HACKER_NEWS, 1, "short", url, originalContent = "short",
            )
            assertFailsWith<IllegalStateException> { service.ensureContent(item) }
        }
        assertEquals(0, loads)
    }

    @Test fun emptyFeedIsReportedBeforeAFlagshipFreshLegacyCache() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            val fetchedAt = Clock.System.now().toEpochMilliseconds()
            val cached = HotNewsItem(
                "legacy-x", HotNewsPlatform.X, 1, "旧官方话题", "https://x.com/explore",
                chineseTitle = "旧官方话题", chineseSummary = "旧摘要", fromFeed = false,
            )
            store.save(HotNewsBoard(HotNewsPlatform.X, listOf(cached), fetchedAt = fetchedAt))
            store.configure(HotNewsPlatform.X, true, "")
            var requests = 0
            HttpClient(MockEngine { requests++; respond(feed()) }).use { http ->
                val service = HotNewsService(HotNewsClient(http), store, { it })
                service.refresh(HotNewsPlatform.X)
                val board = service.boards.value.first { it.platform == HotNewsPlatform.X }
                assertEquals(HotNewsError.FEED_NOT_CONFIGURED, board.error)
                assertEquals(listOf(cached), board.items)
                assertEquals(fetchedAt, board.fetchedAt)
                assertEquals(0, requests)
            }
        }
    }

    @Test fun truncatedXmlDoesNotAdvanceTheCache() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            val cached = HotNewsItem("old", HotNewsPlatform.X, 1, "旧内容", "https://example.com/old")
            store.save(HotNewsBoard(HotNewsPlatform.X, listOf(cached), fetchedAt = 123))
            store.configure(HotNewsPlatform.X, true, "https://feed.example/x.rss")
            HttpClient(MockEngine {
                respond("<rss><channel><item><title>Truncated</title><link>https://example.com/new</link></item>")
            }).use { http ->
                val service = HotNewsService(HotNewsClient(http), store, { it })
                service.refresh(HotNewsPlatform.X, force = true)
                val board = service.boards.value.first { it.platform == HotNewsPlatform.X }
                assertEquals(listOf(cached), board.items)
                assertEquals(123L, board.fetchedAt)
                assertEquals(HotNewsError.FETCH_FAILED, board.error)
            }
        }
    }

    @Test fun shortXHotNewsContentNeverCallsTheGenericOfficialLoader() = withStore { http, store ->
        var loads = 0
        val service = HotNewsService(HotNewsClient(http), store, { it }) {
            loads++
            "should not load"
        }
        val item = HotNewsItem(
            "x-short", HotNewsPlatform.X, 1, "short", "https://x.com/daily/status/1",
            originalContent = "short",
        )
        assertFailsWith<IllegalStateException> { service.ensureContent(item) }
        assertEquals(0, loads)
    }

    @Test fun rssPayloadDoesNotReuseLegacyOfficialOriginalContent() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            val legacy = HotNewsItem(
                "same-id", HotNewsPlatform.X, 1, "Same title", "https://x.com/daily/status/1",
                description = "Same summary", originalContent = "official old body", fromFeed = false,
            )
            store.save(HotNewsBoard(HotNewsPlatform.X, listOf(legacy), fetchedAt = 1))
            store.configure(HotNewsPlatform.X, true, "https://feed.example/x.rss")
            HttpClient(MockEngine {
                respond("""<rss version="2.0"><channel><item><guid>same-id</guid>
                    <title>Same title</title><link>https://x.com/daily/status/1</link>
                    <description>Same summary</description></item></channel></rss>""")
            }).use { http ->
                val service = HotNewsService(HotNewsClient(http), store, { it })
                service.refresh(HotNewsPlatform.X, force = true)
                val item = service.boards.value.first { it.platform == HotNewsPlatform.X }.items.single()
                assertTrue(item.fromFeed)
                assertFalse(item.originalContent.contains("official old body"))
                assertEquals("Same summary", item.originalContent)
            }
        }
    }

    @Test fun rssRefreshStoresSubscriptionOrderAndFromFeedMarker() = withStore { http, store ->
        store.configure(HotNewsPlatform.X, true, "https://feed.example/x.rss")
        val service = HotNewsService(HotNewsClient(http), store, { it })
        service.refresh(HotNewsPlatform.X, force = true)
        val board = service.boards.value.first { it.platform == HotNewsPlatform.X }
        assertEquals(listOf("x-1", "x-2"), board.items.map { it.id })
        assertTrue(board.items.all { it.fromFeed })
        assertTrue(board.fetchedAt > 0)
    }

    private fun feed(): String =
        """<rss version="2.0"><channel><title>X</title>
            <item><guid>x-1</guid><title>First</title><link>https://x.com/daily/status/1</link><description>One</description></item>
            <item><guid>x-2</guid><title>Second</title><link>https://x.com/daily/status/2</link><description>Two</description></item>
        </channel></rss>"""

    private fun withStore(failing: Boolean = false, block: suspend (HttpClient, HotNewsStore) -> Unit) = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            HttpClient(MockEngine {
                if (failing) respond("unavailable", HttpStatusCode.ServiceUnavailable) else respond(feed())
            }).use { http ->
                block(http, HotNewsStore(SettingRepository(DailySatoriDatabase(driver))))
            }
        }
    }
}
