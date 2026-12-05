package com.dailysatori.service.hotnews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HotNewsRssOnlyTest {
    @Test
    fun unverifiedPlatformsHaveNoInventedDefaults() {
        assertTrue(HotNewsPlatform.X.defaultFeedUrl.isBlank())
        assertTrue(HotNewsPlatform.GITHUB.defaultFeedUrl.isBlank())
        assertTrue(HotNewsPlatform.XIAOHONGSHU.defaultFeedUrl.isBlank())
        assertEquals("https://linux.do/top/daily.rss", HotNewsPlatform.LINUX_DO.defaultFeedUrl)
    }

    @Test
    fun githubTrendingUsesOnlyTheConfiguredRssAndNeverTheTrendingPage() = runBlocking {
        val requests = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString()
            respond(feed())
        }).use { http ->
            val client = HotNewsClient(http)
            assertFailsWith<NewsFeedNotConfigured> { client.fetch(HotNewsPlatform.GITHUB) }
            assertTrue(requests.isEmpty())
            val items = client.fetch(HotNewsPlatform.GITHUB, "https://feed.example/github-trending.rss")
            assertEquals(listOf("repo-1", "repo-2"), items.map { it.id })
            assertEquals(listOf("https://feed.example/github-trending.rss"), requests)
            assertTrue(items.all { it.fromFeed })
        }
    }

    @Test
    fun xFeedConfigurationAndRssCacheSurviveReloadAndVersionEdit() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val store = HotNewsStore(settings)
            store.configure(HotNewsPlatform.X, true, "https://feed.example/x.rss")
            assertEquals("https://feed.example/x.rss", store.preferences.value.source(HotNewsPlatform.X).feedUrl)
            assertEquals(1L, store.preferences.value.source(HotNewsPlatform.X).version)

            store.save(HotNewsBoard(HotNewsPlatform.X, listOf(
                HotNewsItem("x-1", HotNewsPlatform.X, 1, "One", "https://x.com/daily/status/1", fromFeed = true),
            ), fetchedAt = 10))
            val reloaded = HotNewsStore(settings)
            assertEquals("https://feed.example/x.rss", reloaded.preferences.value.source(HotNewsPlatform.X).feedUrl)
            assertEquals(listOf("x-1"), reloaded.load(HotNewsPlatform.X)!!.items.map { it.id })
            assertTrue(reloaded.load(HotNewsPlatform.X)!!.items.single().fromFeed)

            reloaded.configure(HotNewsPlatform.X, true, "https://feed.example/x-v2.rss")
            assertEquals(2L, reloaded.preferences.value.source(HotNewsPlatform.X).version)
            assertEquals("https://feed.example/x-v2.rss",
                HotNewsStore(settings).preferences.value.source(HotNewsPlatform.X).feedUrl)
        }
    }

    private fun feed(): String =
        """<rss version="2.0"><channel><title>RSS</title>
            <item><guid>repo-1</guid><title>First</title><link>https://example.com/1</link><description>One</description></item>
            <item><guid>repo-2</guid><title>Second</title><link>https://example.com/2</link><description>Two</description></item>
        </channel></rss>"""
}
