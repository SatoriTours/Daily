package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.service.contentsource.ContentSourceKind
import com.dailysatori.service.contentsource.ContentSourceRegistry
import com.dailysatori.service.contentsource.ContentTransportMode
import com.dailysatori.service.contentsource.LogicalContentSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The add flow has one entry: the source is chosen first, the protocol is a choice inside it, and only
 * protocols the source really supports are offered.
 */
class ContentSourceAddFlowTest {
    @Test
    fun aPlatformOffersBothProtocolsAndACustomAddressOnlyRss() {
        ContentSourcePreset.entries.forEach { preset ->
            assertTrue(preset.transports.isNotEmpty(), preset.name + " must offer at least one protocol")
        }
        listOf(ContentSourcePreset.X_FAVORITES, ContentSourcePreset.GITHUB_STARS, ContentSourcePreset.NEWS_SERVICE)
            .forEach { preset ->
                assertEquals(listOf(ContentTransportMode.API, ContentTransportMode.RSS), preset.transports)
                assertEquals(ContentTransportMode.API, preset.defaultTransport)
            }
        assertEquals(listOf(ContentTransportMode.RSS), ContentSourcePreset.CUSTOM_FEED.transports)
        assertEquals(ContentTransportMode.RSS, ContentSourcePreset.CUSTOM_FEED.defaultTransport)
    }

    @Test
    fun everyProtocolHasItsOwnWording() {
        val keys = ContentTransportMode.entries.map { it.choiceTitleKey }
        assertEquals(keys.size, keys.toSet().size, "each protocol keeps its own label")
        assertTrue(keys.all { it.startsWith("content_sources.") }, "labels come from the translation files")
    }

    @Test
    fun theListShowsHotListsNewsAndFavoritesAsThreeCompactGroups() {
        val screen = screenSource()

        assertTrue(screen.contains("content_sources.group_hot"), "hot lists are their own group")
        assertTrue(screen.contains("content_sources.group_news"), "news subscriptions are their own group")
        assertTrue(screen.contains("content_sources.group_favorites"), "favorites are their own group")
        assertTrue(screen.contains("PlatformSourceGroup("), "platforms use their own compact rows")
        assertTrue(screen.contains("SourceRowGroup("), "subscriptions and favorites share one row shape")
        assertTrue(screen.contains("row.historyIncomplete"), "an unfinished history is shown on the row")
        assertTrue(screen.contains("ContentSourceAddScreen("), "the single add entry is used")
        assertTrue(screen.contains("onConfirm = { preset, transport ->"), "the picker returns source and protocol")
    }

    @Test
    fun aPlatformRowOpensItsOwnSettingsAndOtherRowsOpenTheirSubscription() {
        val platformRow = LogicalContentSource(
            key = "platform-x",
            kind = ContentSourceKind.PLATFORM_FEED,
            title = "X",
            accountLabel = "",
            externalSourceId = null,
            remoteSourceId = null,
            transports = listOf(ContentTransportMode.RSS),
            activeTransport = ContentTransportMode.RSS,
            itemCount = 12,
            statusKey = ContentSourceRegistry.STATUS_ENABLED,
            needsAttention = false,
            platformKey = "x",
        )
        val newsRow = platformRow.copy(
            key = "remote-1",
            kind = ContentSourceKind.NEWS_FEED,
            title = "远程新闻",
            remoteSourceId = 7L,
            platformKey = null,
        )
        val xRow = platformRow.copy(
            key = "external-2",
            kind = ContentSourceKind.X_FAVORITES,
            externalSourceId = 2L,
            title = "X 收藏",
            platformKey = null,
        )

        assertEquals(SourceTarget.Platform("x"), sourceTargetOf(platformRow), "a platform row manages its platform")
        assertEquals(SourceTarget.News(7L), sourceTargetOf(newsRow))
        assertEquals(SourceTarget.XSource(2L), sourceTargetOf(xRow), "an X row opens its own detail in both directions")
    }

    @Test
    fun everyPresetReachesARealCreateScreen() {
        val screen = screenSource()
        listOf(
            "SourceTarget.External(null, \"x\")",
            "SourceTarget.XSource(null)",
            "\"github-rss\"",
            "SourceTarget.News(null, if (transport == ContentTransportMode.API) \"api\" else \"rss\")",
        ).forEach { expected -> assertTrue(screen.contains(expected), "missing create target: " + expected) }
    }

    @Test
    fun theDetailScreenUsesTheSameProtocolPicker() {
        val detail = File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsScreen.kt",
        ).readText()

        assertTrue(detail.contains("ContentTransportPicker("), "the detail reuses the add picker")
        assertTrue(detail.contains("enabled = !state.busy"), "the picker follows the busy state")
        assertFalse(detail.contains("news_transport_to_rss"), "the old two-button switch is gone")
    }

    private fun screenSource(): String = File(
        "src/main/kotlin/com/dailysatori/ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt",
    ).readText()
}
