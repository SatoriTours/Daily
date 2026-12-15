package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.ui.feature.settings.SettingsPage
import com.dailysatori.ui.feature.settings.searchSettings
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The old full platform RSS list must not remain as a second management page. Every old entry,
 * including external routes with or without a platform key, lands on the single content management
 * page, and each added platform row exposes configure, enable/disable, test, rename and remove.
 */
class PlatformRssUnificationTest {
    private fun source(path: String): String {
        val candidates = listOf(File("src/main/kotlin/com/dailysatori/$path"),
            File("app/src/main/kotlin/com/dailysatori/$path"))
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun oldPlatformRssListUiIsGoneAndHotNewsRouteUsesContentManagement() {
        val hotNews = source("ui/feature/settings/hotnews/HotNewsSettingsScreen.kt")
        listOf("news_sources.core", "news_sources.supplemental", "SourceSettingRow",
            "news_sources.rsshub_docs", "news_sources.intro").forEach { marker ->
            assertFalse(hotNews.contains(marker), "old platform list marker remains: $marker")
        }
        assertTrue(hotNews.contains("FeedEditor("), "the single-platform editor is reused")

        val navHost = source("core/navigation/NavHost.kt")
        val hotNewsRoute = navHost.substringAfter("measuredDestination<HotNewsSettingsRoute>")
            .substringBefore("measuredDestination<")
        assertTrue(hotNewsRoute.contains("ContentSourcesSettingsScreen("),
            "HotNewsSettingsRoute, with or without a platform key, opens content management")
        assertFalse(hotNewsRoute.contains("HotNewsSettingsScreen("),
            "the external route must not bypass content management through the old screen")
        assertTrue(hotNewsRoute.contains("route.platform"),
            "a platform key is forwarded to the shared content management page")

        val catalog = source("ui/feature/settings/SettingsCatalog.kt")
        listOf("SettingsPage.HOT_NEWS", "SettingsPage.REMOTE_NEWS", "SettingsPage.EXTERNAL_FAVORITES")
            .forEach { marker -> assertFalse(catalog.contains(marker), "old settings page remains: $marker") }
    }

    @Test
    fun settingsSearchRoutesAllOldSourceEntriesToContentManagement() {
        listOf("remote news", "hot news", "GitHub", "热榜", "外部收藏", "远程新闻").forEach { query ->
            val matches = searchSettings(query) { it }
            assertTrue(matches.isNotEmpty(), "query should still find content management: $query")
            assertTrue(matches.all { it.destination.page == SettingsPage.CONTENT_SOURCES },
                "query $query must only open content management: " + matches.map { it.destination.page })
        }
        val oldPages = setOf("HOT_NEWS", "REMOTE_NEWS", "EXTERNAL_FAVORITES")
        assertFalse(SettingsPage.entries.any { it.name in oldPages }, "old source management pages are removed")
    }

    @Test
    fun platformRowMenuOffersConfigureToggleTestRenameAndRemove() {
        val screen = source("ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt")
        listOf("content_sources.menu_configure", "content_sources.menu_enable",
            "content_sources.menu_disable", "content_sources.menu_test", "content_sources.menu_testing",
            "content_sources.menu_rename", "content_sources.menu_remove").forEach { key ->
            assertTrue(screen.contains(key), "platform row menu is missing $key")
        }
        assertTrue(screen.contains("content_sources.menu_updating"))
        assertTrue(screen.contains("Icons.Default.Block"))
        assertTrue(screen.contains("Icons.Default.Check"))
        assertTrue(screen.contains("ContentSourceBadge(ContentSourceKind.PLATFORM_FEED)"),
            "platform rows reuse the same badge as ordinary rows")
        val vm = source("ui/feature/settings/contentsources/ContentSourcesSettingsViewModel.kt")
        assertTrue(vm.contains("fun setPlatformEnabled("))
        assertTrue(vm.contains("fun testPlatform("))
        assertTrue(vm.contains("togglingPlatformKey"))
        assertTrue(vm.contains("configureIfUnchanged("))
    }

    @Test
    fun contentManagementHostsSinglePlatformEditorInternally() {
        val screen = source("ui/feature/settings/contentsources/ContentSourcesSettingsScreen.kt")
        assertTrue(screen.contains("HotNewsSettingsScreen("),
            "content management reuses the single-platform editor instead of the old list")
        assertFalse(screen.contains("onOpenHotNews ="),
            "platform editing no longer detours through the old hot-news settings page")
        assertFalse(screen.contains("onAddPlatformSource ="),
            "adding a platform stays inside content management")
        assertTrue(screen.contains("consumedInitialPlatformKey"),
            "an external platform target is consumed once instead of reopening after returning")
        assertFalse(screen.contains("LaunchedEffect(initialPlatformKey, initialPlatformAdding, initialPlatformOfficial)"))
    }
}
