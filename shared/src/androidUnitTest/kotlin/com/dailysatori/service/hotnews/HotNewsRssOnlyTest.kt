package com.dailysatori.service.hotnews

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.shared.db.DailySatoriDatabase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test
    fun firstUseEnablesPublicSourcesAndKeepsDisableAndRemovalAcrossRestarts() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val store = HotNewsStore(settings)
            val initial = store.preferences.value
            assertEquals(setOf("github", "ithome", "chinanews", "hackernews"), initial.sources.keys)
            assertTrue(initial.sources.values.all { it.enabled })
            assertTrue(initial.source(HotNewsPlatform.GITHUB).usesOfficialRanking(HotNewsPlatform.GITHUB))
            assertTrue(initial.sources.filterKeys { it != "github" }.values.all { it.feedUrl.startsWith("https://") })
            assertFalse(initial.source(HotNewsPlatform.X).enabled)

            store.configure(HotNewsPlatform.GITHUB, false, "", mode = HOT_NEWS_MODE_OFFICIAL)
            store.remove(HotNewsPlatform.IT_HOME)
            val restarted = HotNewsStore(settings)
            assertFalse(restarted.preferences.value.source(HotNewsPlatform.GITHUB).enabled)
            assertFalse(restarted.preferences.value.isAdded(HotNewsPlatform.IT_HOME))
            assertTrue("ithome" in restarted.preferences.value.retiredGenerations)
            restarted.configure(HotNewsPlatform.GITHUB, true, "", mode = HOT_NEWS_MODE_OFFICIAL)
            assertTrue(HotNewsStore(settings).preferences.value.source(HotNewsPlatform.GITHUB).enabled)
        }
    }

    @Test
    fun existingConfigIsNeverSeededOverEvenWhenEmpty() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val settings = SettingRepository(DailySatoriDatabase(driver))
            val configured = """{"sources":{"github":{"enabled":false,"feedUrl":"https://feed.example/gh","name":"Mine"}},"retiredGenerations":{"ithome":7}}"""
            settings.upsert(HotNewsStore.SOURCES_KEY, configured)
            val restored = HotNewsStore(settings).preferences.value
            assertEquals(setOf("github"), restored.sources.keys)
            assertEquals(HotNewsSourceConfig(false, "https://feed.example/gh", name = "Mine"),
                restored.source(HotNewsPlatform.GITHUB))
            assertEquals(7L, restored.retiredGenerations["ithome"])
            assertEquals(configured, settings.getLargeValue(HotNewsStore.SOURCES_KEY))

            settings.upsert(HotNewsStore.SOURCES_KEY, """{"sources":{}}""")
            assertTrue(HotNewsStore(settings).preferences.value.sources.isEmpty())
        }
    }

    @Test
    fun removingAPlatformForgetsOnlyItsConfiguration() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            val store = HotNewsStore(settings)
            store.configure(HotNewsPlatform.GITHUB, true, "https://feed.example/gh.rss", "GitHub 热点")
            store.save(HotNewsBoard(HotNewsPlatform.GITHUB, listOf(
                HotNewsItem("gh-1", HotNewsPlatform.GITHUB, 1, "Repo", "https://github.com/a/b", fromFeed = true),
            ), fetchedAt = 10))

            store.remove(HotNewsPlatform.GITHUB)

            val reloaded = HotNewsStore(settings)
            assertFalse(reloaded.preferences.value.isAdded(HotNewsPlatform.GITHUB), "the platform is no longer added")
            assertEquals("", reloaded.preferences.value.source(HotNewsPlatform.GITHUB).feedUrl)
            assertEquals("", reloaded.preferences.value.source(HotNewsPlatform.GITHUB).name)
            assertEquals(listOf("gh-1"), reloaded.load(HotNewsPlatform.GITHUB)!!.items.map { it.id },
                "the already fetched board stays stored")
        }
    }

    @Test
    fun anAddedPlatformKeepsTheNameTheUserGaveIt() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val db = DailySatoriDatabase(driver)
            val settings = SettingRepository(db)
            HotNewsStore(settings).configure(HotNewsPlatform.GITHUB, true, "https://feed.example/gh.rss", "GitHub 热点")

            assertEquals("GitHub 热点", HotNewsStore(settings).preferences.value.source(HotNewsPlatform.GITHUB).name)
        }
    }

    @Test
    fun officialRankingIsStoredWithoutAnAddressAndOnlyWhereSupported() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val settings = SettingRepository(DailySatoriDatabase(driver))
            val store = HotNewsStore(settings)

            store.configure(HotNewsPlatform.GITHUB, true, "", "我的热点", HOT_NEWS_MODE_OFFICIAL)
            val github = store.preferences.value.source(HotNewsPlatform.GITHUB)
            assertEquals(HOT_NEWS_MODE_OFFICIAL, github.mode)
            assertTrue(github.feedUrl.isBlank(), "the official entry needs no address of its own")
            assertEquals("我的热点", github.name)
            assertTrue(github.usesOfficialRanking(HotNewsPlatform.GITHUB))

            // A platform without a readable official page never keeps the official flag by accident.
            store.configure(HotNewsPlatform.ZHIHU, true, "", "知乎热点", HOT_NEWS_MODE_OFFICIAL)
            val zhihu = store.preferences.value.source(HotNewsPlatform.ZHIHU)
            assertEquals(HOT_NEWS_MODE_RSS, zhihu.mode)
            assertFalse(zhihu.usesOfficialRanking(HotNewsPlatform.ZHIHU))
            assertTrue(zhihu.feedUrl.isBlank())
        }
    }

    @Test
    fun refreshReadsTheOfficialPageInItsOwnOrder() = runBlocking {
        val requests = mutableListOf<Pair<String, String?>>()
        HttpClient(MockEngine { request ->
            requests += request.url.toString() to request.headers[HttpHeaders.Accept]
            respond(trendingPage())
        }).use { http ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
                store.configure(HotNewsPlatform.GITHUB, true, "", "GitHub 热点", HOT_NEWS_MODE_OFFICIAL)
                val service = HotNewsService(HotNewsClient(http), store, { items ->
                    items.map { it.copy(chineseTitle = "中文 " + it.id, chineseSummary = "中文简介") }
                })

                service.refresh(HotNewsPlatform.GITHUB, force = true)

                val board = service.boards.value.first { it.platform == HotNewsPlatform.GITHUB }
                assertEquals(listOf("acme/rocket", "beta/orbit"), board.items.map { it.id })
                assertEquals(listOf(1, 2), board.items.map { it.rank })
                assertEquals(listOf("https://github.com/trending?since=daily"), requests.map { it.first })
                assertEquals(null, board.error)
            }
        }
    }

    @Test
    fun aRemovalDuringAnInFlightRefreshDropsTheLateAnswer() = runBlocking {
        val scope = this
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        HttpClient(MockEngine {
            started.complete(Unit)
            release.await()
            respond(trendingPage())
        }).use { http ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
                store.configure(HotNewsPlatform.GITHUB, true, "", "GitHub 热点", HOT_NEWS_MODE_OFFICIAL)
                val service = HotNewsService(HotNewsClient(http), store, { items ->
                    items.map { it.copy(chineseTitle = "中文标题", chineseSummary = "中文简介") }
                })
                val job = scope.launch { service.refresh(HotNewsPlatform.GITHUB, force = true) }
                started.await()
                service.remove(HotNewsPlatform.GITHUB)
                release.complete(Unit)
                job.join()

                val board = service.boards.value.first { it.platform == HotNewsPlatform.GITHUB }
                assertTrue(board.items.isEmpty(), "a late answer for a removed source is not stored")
                assertFalse(store.preferences.value.isAdded(HotNewsPlatform.GITHUB))
            }
        }
    }

    @Test
    fun removingAndReAddingTheSamePlatformUsesANewGeneration() = runBlocking {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            DailySatoriDatabase.Schema.create(driver)
            val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
            store.configure(HotNewsPlatform.GITHUB, true, "", "热点", HOT_NEWS_MODE_OFFICIAL)
            val first = store.preferences.value.source(HotNewsPlatform.GITHUB).version
            store.remove(HotNewsPlatform.GITHUB)
            store.configure(HotNewsPlatform.GITHUB, true, "", "热点", HOT_NEWS_MODE_OFFICIAL)
            val second = store.preferences.value.source(HotNewsPlatform.GITHUB).version
            assertTrue(second > first, "a re-add must not reuse the generation that was running")
        }
    }

    @Test
    fun anAnswerThatArrivesAfterRemovalAndReAddIsNotStored() = runBlocking {
        val scope = this
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        HttpClient(MockEngine {
            started.complete(Unit)
            release.await()
            respond(trendingPage())
        }).use { http ->
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
                DailySatoriDatabase.Schema.create(driver)
                val store = HotNewsStore(SettingRepository(DailySatoriDatabase(driver)))
                store.configure(HotNewsPlatform.GITHUB, true, "", "热点", HOT_NEWS_MODE_OFFICIAL)
                val service = HotNewsService(HotNewsClient(http), store, { items ->
                    items.map { it.copy(chineseTitle = "中文标题", chineseSummary = "中文简介") }
                })
                val job = scope.launch { service.refresh(HotNewsPlatform.GITHUB, force = true) }
                started.await()
                service.remove(HotNewsPlatform.GITHUB)
                service.configure(HotNewsPlatform.GITHUB, true, "", "热点", HOT_NEWS_MODE_OFFICIAL)
                release.complete(Unit)
                job.join()

                val board = service.boards.value.first { it.platform == HotNewsPlatform.GITHUB }
                assertTrue(board.items.isEmpty(), "the previous generation's answer is dropped")
            }
        }
    }

    private fun trendingPage(): String =
        """<html><body>
            <article class="Box-row"><h2 class="h3 lh-condensed"><a href="/acme/rocket">acme / rocket</a></h2>
              <p class="col-9 color-fg-muted my-1 pr-4">A tiny tool</p>
              <span itemprop="programmingLanguage">Kotlin</span>
              <span class="d-inline-block float-sm-right">1,234 stars today</span></article>
            <article class="Box-row"><h2 class="h3 lh-condensed"><a href="/beta/orbit">orbit</a></h2>
              <span itemprop="programmingLanguage">Rust</span>
              <span class="d-inline-block float-sm-right">56 stars today</span></article>
        </body></html>"""

    private fun feed(): String =
        """<rss version="2.0"><channel><title>RSS</title>
            <item><guid>repo-1</guid><title>First</title><link>https://example.com/1</link><description>One</description></item>
            <item><guid>repo-2</guid><title>Second</title><link>https://example.com/2</link><description>Two</description></item>
        </channel></rss>"""
}
