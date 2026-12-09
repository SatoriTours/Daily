package com.dailysatori

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Small source-level guards for the review: manual entry uses the effective link view, detail label is public. */
class ContentSourceManualLinkAndLabelTest {

    @Test
    fun manualSyncAndBackfillUseTheEffectiveLinkView() {
        val vm = File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsViewModel.kt",
        ).takeIf { it.exists() } ?: File(
            "app/src/main/kotlin/com/dailysatori/ui/feature/settings/remotenews/RemoteNewsSettingsViewModel.kt",
        )
        val text = vm.readText()
        assertTrue(text.contains("linkRepo?.validByRemote(id)"), "manual entry uses the same effective link view")
        assertTrue(!text.contains("linkRepo?.all()?.firstOrNull { it.remote_source_id == id }"),
            "a raw legacy link no longer blocks the manual entry")
    }

    @Test
    fun theFocusedPublicStarsDetailShowsNoToken() {
        val screen = File(
            "src/main/kotlin/com/dailysatori/ui/feature/settings/externalfavorites/ExternalFavoritesSettingsScreen.kt",
        ).takeIf { it.exists() } ?: File(
            "app/src/main/kotlin/com/dailysatori/ui/feature/settings/externalfavorites/ExternalFavoritesSettingsScreen.kt",
        )
        val text = screen.readText()
        assertTrue(text.contains("当前接入：官方公开 · 无需 Token"), "the detail transport card names the public mode")
        assertTrue(text.contains("source.usesGitHubPublicTransport()"), "the card decides from the stored mode")
    }
}
