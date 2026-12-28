package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.hotnews.HotNewsBoard
import com.dailysatori.service.hotnews.HotNewsError
import com.dailysatori.service.hotnews.HotNewsItem
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsSourceConfig
import com.dailysatori.service.hotnews.HotNewsSourcePreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The list carries only the platforms the user added. The row function receives exactly those, so an
 * unadded platform can never become a placeholder, and nothing is fetched by default.
 */
class PlatformSourceRowsTest {
    @Test
    fun aPlatformTheUserNeverAddedIsNotARow() {
        val added = HotNewsSourcePreferences()
        val rows = platformSourceRows(
            platforms = added.addedPlatforms(HotNewsPlatform.entries),
            preferences = added,
            boards = emptyList(),
        )

        assertTrue(rows.isEmpty(), "no configured platform means an empty list, not ten placeholders")
        assertFalse(added.source(HotNewsPlatform.GITHUB).enabled, "an unadded platform is never enabled")
        assertTrue(added.source(HotNewsPlatform.HACKER_NEWS).feedUrl.isBlank(), "no address is implied")
    }

    @Test
    fun anAddedPlatformKeepsItsOwnNameAndRealState() {
        val preferences = HotNewsSourcePreferences(
            sources = mapOf(
                HotNewsPlatform.GITHUB.key to HotNewsSourceConfig(
                    enabled = true,
                    feedUrl = "https://feed.example/github-trending.rss",
                    version = 1,
                    name = "GitHub 热点",
                ),
                HotNewsPlatform.X.key to HotNewsSourceConfig(
                    enabled = false,
                    feedUrl = "",
                    version = 1,
                    name = "X 热点",
                ),
            ),
        )

        val rows = platformSourceRows(
            platforms = preferences.addedPlatforms(HotNewsPlatform.entries),
            preferences = preferences,
            boards = emptyList(),
        )

        assertEquals(listOf(HotNewsPlatform.GITHUB.key, HotNewsPlatform.X.key), rows.map { it.platformKey })
        val github = rows.single { it.platformKey == HotNewsPlatform.GITHUB.key }
        assertEquals("GitHub 热点", github.title, "the row shows the user's own name")
        assertTrue(github.hasFeed)
        assertEquals(ContentSourceRegistry.STATUS_ENABLED, github.statusKey)

        val x = rows.single { it.platformKey == HotNewsPlatform.X.key }
        assertEquals("X 热点", x.title, "an added but unfinished row is still a real row")
        assertFalse(x.hasFeed)
        assertEquals(ContentSourceRegistry.STATUS_NEEDS_FEED, x.statusKey)
    }

    @Test
    fun anOfficialRankingRowIsConfiguredWithoutAnyAddress() {
        val preferences = HotNewsSourcePreferences(
            sources = mapOf(
                HotNewsPlatform.GITHUB.key to HotNewsSourceConfig(
                    enabled = true,
                    feedUrl = "",
                    version = 1,
                    name = "我的 GitHub 热点",
                    mode = "official",
                ),
            ),
        )

        val row = platformSourceRows(
            platforms = preferences.addedPlatforms(HotNewsPlatform.entries),
            preferences = preferences,
            boards = emptyList(),
        ).single()

        assertEquals("我的 GitHub 热点", row.title)
        assertTrue(row.hasFeed, "a readable official entry counts as configured")
        assertEquals("content_sources.type_official", row.modeKey)
        assertEquals(ContentSourceRegistry.STATUS_ENABLED, row.statusKey)
        assertFalse(row.needsAttention)
    }

    @Test
    fun aBoardCountComesFromTheRealFetchedItems() {
        val board = HotNewsBoard(
            HotNewsPlatform.GITHUB,
            items = listOf(HotNewsItem("gh-1", HotNewsPlatform.GITHUB, 1, "Repo", "https://gh/1")),
        )
        val preferences = HotNewsSourcePreferences(
            sources = mapOf(
                HotNewsPlatform.GITHUB.key to HotNewsSourceConfig(
                    enabled = true,
                    feedUrl = "https://feed.example/gh.rss",
                    version = 1,
                    name = "GitHub 热点",
                ),
            ),
        )
        val rows = platformSourceRows(
            platforms = preferences.addedPlatforms(HotNewsPlatform.entries),
            preferences = preferences,
            boards = listOf(board),
        )
        assertEquals(1L, rows.single().itemCount)
    }

    @Test
    fun onlySourceErrorsMarkAConfiguredPlatformAsFailing() {
        val platform = HotNewsPlatform.HACKER_NEWS
        val preferences = HotNewsSourcePreferences(
            sources = mapOf(platform.key to HotNewsSourceConfig(feedUrl = platform.defaultFeedUrl)),
        )
        val items = List(30) { index ->
            HotNewsItem("hn-$index", platform, index + 1, "Hacker News", platform.boardUrl)
        }
        val translationErrors = setOf(
            HotNewsError.AI_NOT_CONFIGURED, HotNewsError.TRANSLATION_FAILED, HotNewsError.TRANSLATION_NETWORK_FAILED,
        )
        for (error in HotNewsError.entries) {
            val row = platformSourceRows(listOf(platform), preferences, listOf(HotNewsBoard(platform, items, error = error))).single()
            assertEquals(30L, row.itemCount)
            assertEquals(ContentSourceRegistry.STATUS_ENABLED, row.statusKey)
            assertEquals(error !in translationErrors, row.needsAttention, error.name)
        }
    }
}
