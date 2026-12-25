package com.dailysatori.ui.feature.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.io.File

class HomeSummaryCacheTest {
    @Test
    fun previousSummaryStaysVisibleAndLastQueuedRefreshIsNeverDropped() = runBlocking {
        val cache = HomeSummaryCache()
        assertNull(cache.summary.value)
        val first = HomeSummary(mapOf(SettingsPage.DIARY_TAGS to "已开启"))
        cache.refresh(this) { first }.join()

        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger(0)
        val runningFresh = HomeSummary(mapOf(SettingsPage.DIARY_TAGS to "稍旧结果"))
        val latestFresh = HomeSummary(mapOf(SettingsPage.DIARY_TAGS to "已关闭"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val running = cache.refresh(scope) {
                calls.incrementAndGet()
                gate.await()
                runningFresh
            }
            assertEquals(first, cache.summary.value, "re-entry must keep the previous summary visible")
            assertEquals(running, cache.refresh(scope) { calls.incrementAndGet(); latestFresh },
                "a refresh requested while running must be queued on the same job")
            gate.complete(Unit)
            running.join()
            withTimeout(3_000) { cache.summary.first { it == latestFresh } }
            assertEquals(2, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedRefreshKeepsTheLastGoodSummary() = runBlocking {
        val cache = HomeSummaryCache()
        val first = HomeSummary(mapOf(SettingsPage.CONTENT_SOURCES to "3 个订阅"))
        cache.refresh(this) { first }.join()

        cache.refresh(this) { error("read failed") }.join()

        assertEquals(first, cache.summary.value)
    }

    @Test
    fun coldSettingsRowsUseStableDescriptionsInsteadOfLoadingLabels() {
        val row = File("src/main/kotlin/com/dailysatori/ui/feature/settings/SettingsHomeRow.kt").readText()

        assertFalse(row.contains("settings_home.loading"))
        assertTrue(row.contains("summary.labels[page] ?: i18n.t(item.description)"))
    }

    @Test
    fun backupCompletionRefreshesSummaryWhileStayingInSettings() {
        val screen = File("src/main/kotlin/com/dailysatori/ui/feature/settings/SettingsScreen.kt").readText()
        val summary = File("src/main/kotlin/com/dailysatori/ui/feature/settings/SettingsHomeSummary.kt").readText()

        assertTrue(screen.contains("rememberHomeSummary(viewModel, reminders, backup.isBackingUp, i18n)"))
        assertTrue(summary.contains("backingUp: Boolean"))
        assertTrue(summary.contains("LaunchedEffect(backingUp)"))
        assertTrue(summary.contains("if (backupWasRunning)"))
    }
}
