package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.hotnews.HotNewsBoard
import com.dailysatori.service.hotnews.HotNewsItem
import com.dailysatori.service.hotnews.HotNewsPlatform
import com.dailysatori.service.hotnews.HotNewsSourcePreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformSourceRowsTest {
    @Test
    fun everyPlatformGetsARowEvenWhenItWasNeverConfigured() {
        val rows = platformSourceRows(HotNewsPlatform.entries, HotNewsSourcePreferences(), emptyList())

        assertEquals(HotNewsPlatform.entries.map { it.key }, rows.map { it.platformKey },
            "an unused or disabled board must stay findable in the menu without + or search")
        val github = rows.single { it.platformKey == HotNewsPlatform.GITHUB.key }
        assertFalse(github.hasFeed, "GitHub has no default feed address")
        assertTrue(github.needsAttention)
        assertEquals(ContentSourceRegistry.STATUS_NEEDS_FEED, github.statusKey)
    }

    @Test
    fun defaultFeedsAndPausesReportTheirRealState() {
        val rows = platformSourceRows(HotNewsPlatform.entries, HotNewsSourcePreferences(), emptyList())

        val hackerNews = rows.single { it.platformKey == HotNewsPlatform.HACKER_NEWS.key }
        assertTrue(hackerNews.hasFeed)
        assertTrue(hackerNews.enabled)
        assertEquals(ContentSourceRegistry.STATUS_ENABLED, hackerNews.statusKey)

        val supplemental = rows.single { it.platformKey == HotNewsPlatform.CHINA_NEWS.key }
        assertTrue(supplemental.hasFeed)
        assertFalse(supplemental.enabled)
        assertEquals(ContentSourceRegistry.STATUS_DISABLED, supplemental.statusKey)
    }

    @Test
    fun aBoardCountComesFromTheRealFetchedItems() {
        val board = HotNewsBoard(
            HotNewsPlatform.GITHUB,
            items = listOf(HotNewsItem("gh-1", HotNewsPlatform.GITHUB, 1, "Repo", "https://gh/1")),
        )
        val rows = platformSourceRows(listOf(HotNewsPlatform.GITHUB), HotNewsSourcePreferences(), listOf(board))
        assertEquals(1L, rows.single().itemCount)
    }
}
