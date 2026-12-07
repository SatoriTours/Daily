package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.ui.feature.settings.SettingsPage
import com.dailysatori.ui.feature.settings.SettingsPageState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A platform opened from content sources belongs to that host page: saving, cancelling or the system
 * back gesture returns to the unified list, while the hot-news shortcut keeps its own caller.
 */
class SettingsPlatformBackOwnerTest {
    @Test
    fun aPlatformOpenedFromContentSourcesReturnsToContentSources() {
        val platform = SettingsPageState(SettingsPage.CONTENT_SOURCES).open(SettingsPage.HOT_NEWS, "x")

        assertEquals(SettingsPage.HOT_NEWS, platform.page)
        assertEquals("x", platform.section)

        val back = platform.back()

        assertEquals(SettingsPage.CONTENT_SOURCES, back.page, "the platform belongs to the list that opened it")
        assertNull(back.section)
    }

    @Test
    fun theHotNewsShortcutKeepsItsOwnCaller() {
        val shortcut = SettingsPageState(SettingsPage.MAIN).open(SettingsPage.HOT_NEWS)

        assertEquals(SettingsPage.MAIN, shortcut.back().page, "a shortcut entry never borrows another page's stack")
    }
}
