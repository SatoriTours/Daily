package com.dailysatori.core.worker

import androidx.work.NetworkType
import androidx.work.ListenableWorker
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.XFavoriteAuthException
import com.dailysatori.service.externalfavorites.ExternalFavoriteProvider
import com.dailysatori.service.externalfavorites.XFavoriteRateLimitException
import com.dailysatori.shared.db.External_favorite_source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Job

class ExternalFavoriteSyncWorkerTest {
    @Test
    fun runningTaskCancellationTargetsOnlyMatchingTaskJob() {
        val githubJob = Job()
        val xJob = Job()
        ExternalFavoriteTaskCancellationRegistry.register(11, githubJob)
        ExternalFavoriteTaskCancellationRegistry.register(12, xJob)

        try {
            assertTrue(ExternalFavoriteTaskCancellationRegistry.cancel(11))
            assertTrue(githubJob.isCancelled)
            assertTrue(xJob.isActive)
            assertFalse(ExternalFavoriteTaskCancellationRegistry.cancel(99))
        } finally {
            ExternalFavoriteTaskCancellationRegistry.unregister(11, githubJob)
            ExternalFavoriteTaskCancellationRegistry.unregister(12, xJob)
            xJob.cancel()
        }
    }

    @Test
    fun latestPlanUsesSuccessAndNeverReopensBlockedOrUnexpiredSources() {
        val hour = 3_600_000L
        val source = source(provider = "github", configJson = "{}").copy(sync_interval_minutes = 60)
        assertTrue(externalFavoriteLatestDue(source, hour))
        assertFalse(externalFavoriteLatestDue(source.copy(last_success_at = hour - 1), hour))
        assertFalse(externalFavoriteLatestDue(source.copy(last_sync_started_at = hour - 1), hour))
        assertFalse(externalFavoriteLatestDue(source.copy(enabled = 0), hour))
        assertFalse(externalFavoriteLatestDue(source.copy(status = "paused"), hour))
        assertFalse(externalFavoriteLatestDue(source.copy(status = "auth_required"), hour))
        assertFalse(externalFavoriteLatestDue(source.copy(status = "rate_limited", rate_limit_reset_at = hour + 1), hour))
        assertFalse(externalFavoriteLatestDue(xSource("{}"), 24 * hour))
    }

    @Test
    fun rssRecoveryRechecksLegacyFlagsButKeepsConfirmedAuthAndPauseBlocked() {
        val now = 24 * 3_600_000L
        val rss = xSource("""{"transport":"rss"}""").copy(auth_json = """{"rss_url":"https://private.example.test/feed"}""")
        assertTrue(externalFavoriteLatestDue(rss.copy(status = "auth_check_required"), now))
        assertTrue(externalFavoriteLatestDue(rss.copy(status = "auth_required", last_error_code = "auth_failed"), now))
        assertFalse(externalFavoriteLatestDue(rss.copy(status = "auth_required", last_error_code = "rss_auth_failed"), now))
        assertFalse(externalFavoriteLatestDue(rss.copy(status = "auth_required", auth_json = "{}"), now))
        assertFalse(externalFavoriteLatestDue(rss.copy(status = "paused"), now))
    }

    @Test
    fun buildsUniqueWorkNamePerSourceAndMode() {
        assertEquals("external-favorite-sync-7-recent", externalFavoriteSyncWorkName(7, "recent"))
        assertEquals("external-favorite-sync-7-history", externalFavoriteSyncWorkName(7, "history"))
    }

    @Test
    fun legacyXWithoutRssIsBlockedFromPeriodicAndLegacyIngress() {
        assertTrue(externalFavoriteSourceRequiresRss(xSource(configJson = "{}")))
        assertFalse(externalFavoriteSourceRequiresRss(xSource(configJson = """{"transport":"rss"}""")))
        assertFalse(externalFavoriteSourceRequiresRss(source(provider = "github", configJson = "")))
    }

    private fun xSource(configJson: String) = source(provider = "x", configJson = configJson)

    private fun source(provider: String, configJson: String): External_favorite_source =
        External_favorite_source(
            id = 1, provider = provider, display_name = "source", account_id = "account",
            account_name = "name", enabled = 1, sync_interval_minutes = 720,
            last_sync_started_at = null, last_sync_completed_at = null, last_success_at = null,
            last_sync_window_started_at = null, last_items_seen_count = 0, last_pages_seen_count = 0,
            last_error = "", last_error_code = "", last_error_message = "", status = "idle",
            last_sync_mode = "", rate_limit_reset_at = null, auth_json = "{}", config_json = configJson,
            capabilities_json = "{}", removed_at = 0, created_at = 0, updated_at = 0,
        )

    @Test
    fun automaticAndManualTasksUseSeparateDeduplicationFamilies() {
        assertEquals("external_favorite_sync:7:sync", externalFavoriteSyncUniqueKey(7, "sync"))
        assertEquals("external_favorite_auto_sync:7:sync", externalFavoriteSyncUniqueKey(7, "sync", automatic = true))
        assertEquals("external_favorite_sync:7:", externalFavoriteSyncUniqueKeyPrefix(7))
        assertEquals("external_favorite_auto_sync:7:", externalFavoriteSyncUniqueKeyPrefix(7, automatic = true))
    }

    @Test
    fun oneTimeRequestCarriesSourceIdAndMode() {
        val request = buildExternalFavoriteSyncWorkRequest(42, "history")

        assertEquals(42L, request.workSpec.input.getLong(ExternalFavoriteSyncWorker.KEY_SOURCE_ID, -1L))
        assertEquals("history", request.workSpec.input.getString(ExternalFavoriteSyncWorker.KEY_MODE))
    }

    @Test
    fun progressDataCarriesPageItemAndPhaseFields() {
        val data = externalFavoriteSyncProgressData(
            phase = "backfill",
            pagesSeen = 2,
            maxPages = 3,
            itemsSeen = 168,
            historyComplete = false,
        )

        assertEquals("backfill", data.getString(ExternalFavoriteSyncWorker.PROGRESS_PHASE))
        assertEquals(2, data.getInt(ExternalFavoriteSyncWorker.PROGRESS_PAGES_SEEN, -1))
        assertEquals(3, data.getInt(ExternalFavoriteSyncWorker.PROGRESS_MAX_PAGES, -1))
        assertEquals(168, data.getInt(ExternalFavoriteSyncWorker.PROGRESS_ITEMS_SEEN, -1))
        assertFalse(data.getBoolean(ExternalFavoriteSyncWorker.PROGRESS_HISTORY_COMPLETE, true))
    }

    @Test
    fun periodicRequestCarriesUnifiedSyncModeAndNetworkConstraint() {
        val request = buildExternalFavoritePeriodicSyncWorkRequest(42, 30)

        assertEquals(42L, request.workSpec.input.getLong(ExternalFavoriteSyncWorker.KEY_SOURCE_ID, -1L))
        assertEquals("sync", request.workSpec.input.getString(ExternalFavoriteSyncWorker.KEY_MODE))
        assertTrue(request.workSpec.input.getBoolean(ExternalFavoriteSyncWorker.KEY_AUTOMATIC, false))
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
        assertEquals(30 * 60 * 1_000L, request.workSpec.initialDelay)
    }

    @Test
    fun queueWorkUsesNetworkConstraintAndDelayedWakeUsesSeparateWorker() {
        val queue = buildExternalFavoriteQueueWorkRequest()
        val delayed = buildExternalFavoriteQueueDelayWorkRequest(5_000)

        assertEquals(NetworkType.CONNECTED, queue.workSpec.constraints.requiredNetworkType)
        assertTrue(queue.workSpec.workerClassName.endsWith("ExternalFavoriteQueueWorker"))
        assertTrue(delayed.workSpec.workerClassName.endsWith("ExternalFavoriteQueueDelayWorker"))
        assertEquals(5_000L, delayed.workSpec.initialDelay)
    }

    @Test
    fun periodicSchedulingOnlyRunsForEnabledSourcesWithPositiveInterval() {
        assertTrue(externalFavoriteShouldSchedulePeriodic(enabled = 1, intervalMinutes = 720))
        assertFalse(externalFavoriteShouldSchedulePeriodic(enabled = 0, intervalMinutes = 720))
        assertFalse(externalFavoriteShouldSchedulePeriodic(enabled = 1, intervalMinutes = 0))
    }

    @Test
    fun xAutomaticSyncUsesAtLeastDailyIntervalWithoutChangingGithub() {
        assertEquals(1_440L, externalFavoriteAutomaticIntervalMinutes("x", 720))
        assertEquals(2_880L, externalFavoriteAutomaticIntervalMinutes("x", 2_880))
        assertEquals(720L, externalFavoriteAutomaticIntervalMinutes("github", 720))
    }

    @Test
    fun workerModeParsesKnownModes() {
        assertEquals(FavoriteSyncMode.sync, externalFavoriteSyncMode("sync"))
        assertEquals(FavoriteSyncMode.recent, externalFavoriteSyncMode("recent"))
        assertEquals(FavoriteSyncMode.history, externalFavoriteSyncMode("history"))
        assertEquals(FavoriteSyncMode.full_rescan, externalFavoriteSyncMode("full_rescan"))
        assertEquals(FavoriteSyncMode.retry_failed, externalFavoriteSyncMode("retry_failed"))
        assertEquals(null, externalFavoriteSyncMode("unknown"))
        assertEquals(null, externalFavoriteSyncMode(null))
    }

    @Test
    fun authAndRateLimitFailuresDoNotRequestImmediateWorkRetry() {
        assertEquals(
            ListenableWorker.Result.failure(),
            externalFavoriteSyncFailureResult(XFavoriteAuthException(statusCode = 401)),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            externalFavoriteSyncFailureResult(XFavoriteRateLimitException(statusCode = 429, rateLimitResetAt = 1L)),
        )
    }

    @Test
    fun transientFailuresRequestWorkRetry() {
        assertEquals(
            ListenableWorker.Result.retry(),
            externalFavoriteSyncFailureResult(RuntimeException("temporary network failure")),
        )
    }

    @Test
    fun workerDoesNotTriggerArticleProcessingResumeAfterExternalFavoriteSync() {
        val source = java.io.File("src/main/kotlin/com/dailysatori/core/worker/ExternalFavoriteSyncWorker.kt").readText()

        assertEquals(false, source.contains("ArticleProcessingScheduler(applicationContext).enqueueResume()"))
    }

    @Test
    fun enqueueOnlySyncWorkerDoesNotPromoteForeground() {
        val source = java.io.File("src/main/kotlin/com/dailysatori/core/worker/ExternalFavoriteSyncWorker.kt").readText()
        val syncWorker = source.substringAfter("class ExternalFavoriteSyncWorker(")
            .substringBefore("class ExternalFavoriteQueueWorker(")
        val queueWorker = source.substringAfter("class ExternalFavoriteQueueWorker(")
            .substringBefore("class ExternalFavoriteQueueDelayWorker(")

        // This worker only hands the work to the queue task and returns; a dataSync foreground
        // promotion here consumes the OS foreground budget without any long-running work.
        assertEquals(false, syncWorker.contains("setForeground("))
        assertTrue(queueWorker.contains("setForeground(foreground)"))
    }

    @Test
    fun schedulerCancelsEveryModeAndReschedulesDelayedPeriodicWork() {
        val source = java.io.File("src/main/kotlin/com/dailysatori/core/worker/ExternalFavoriteSyncWorker.kt").readText()

        assertTrue(source.contains("fun cancelSync(source: External_favorite_source)"))
        assertTrue(source.contains("FavoriteSyncMode.entries.forEach"))
        assertTrue(source.contains("cancelUniqueWork(externalFavoriteSyncWorkName(sourceId, mode.name))"))
        assertTrue(source.contains("cancelPeriodic(sourceId)"))
        assertTrue(source.contains("enqueuePeriodic(source)"))
    }

    @Test
    fun githubConnectionStartsWithBoundedRecentSync() {
        val source = java.io.File("src/main/kotlin/com/dailysatori/ui/feature/settings/externalfavorites/ExternalFavoritesSettingsViewModel.kt").readText()
        val connect = source.substringAfter("fun connectGitHub").substringBefore("fun syncNow")

        assertTrue(connect.contains("scheduler.enqueue(sourceId, FavoriteSyncMode.sync.name)"))
        assertEquals(false, connect.contains("FavoriteSyncMode.history.name"))
        assertTrue(
            connect.indexOf("scheduler.enqueue(sourceId, FavoriteSyncMode.sync.name)") <
                connect.indexOf("scheduler.enqueuePeriodic(savedSource)"),
        )
        assertTrue(connect.contains("if (savedSource.enabled == 1L)"))
    }

    @Test
    fun schedulerRegistersWorkInfoLiveDataObserverOnMainThread() {
        val source = java.io.File("src/main/kotlin/com/dailysatori/core/worker/ExternalFavoriteSyncWorker.kt").readText()

        assertTrue(source.contains("val mainLooper = Looper.getMainLooper()"))
        assertTrue(source.contains("Handler(mainLooper).post(block)"))
        assertTrue(source.contains("runOnMainThread {\n            liveData.observeForever(observer)\n        }"))
        assertTrue(source.contains("runOnMainThread {\n                liveData.removeObserver(observer)\n            }"))
    }

    @Test
    fun applicationSchedulesPeriodicSyncOnProcessStartupAndOAuthReschedulesSource() {
        val application = java.io.File("src/main/kotlin/com/dailysatori/DailySatoriApplication.kt").readText()
        val activity = java.io.File("src/main/kotlin/com/dailysatori/MainActivity.kt").readText()

        assertTrue(application.contains("get<ExternalFavoriteSourceRepository>"))
        assertTrue(application.contains(".getEnabled()"))
        assertTrue(activity.contains("if (source.enabled == 1L)"))
        assertTrue(activity.contains("scheduler.enqueuePeriodic(source)"))
    }
}
