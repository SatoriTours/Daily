package com.dailysatori.ui.feature.settings.contentsources

import com.dailysatori.ui.feature.settings.SettingsPage
import com.dailysatori.ui.feature.settings.SettingsPageState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Platform editing lives inside content management, so the old platform/remote/favorites settings
 * pages no longer exist and leaving content management returns to settings normally.
 */
class SettingsPlatformBackOwnerTest {
    @Test
    fun oldPlatformManagementPagesAreRemovedFromSettings() {
        val oldPages = setOf("HOT_NEWS", "REMOTE_NEWS", "EXTERNAL_FAVORITES")
        assertTrue(SettingsPage.entries.none { it.name in oldPages })
    }

    @Test
    fun contentSourcesBackReturnsToSettingsMain() {
        val back = SettingsPageState(SettingsPage.CONTENT_SOURCES).back()

        assertEquals(SettingsPage.MAIN, back.page)
        assertNull(back.section)
    }
}
