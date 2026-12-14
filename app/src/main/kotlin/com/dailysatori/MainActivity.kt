package com.dailysatori

import android.content.Intent
import android.os.Bundle
import com.dailysatori.core.diagnostics.SafeAndroidLog as Log
import com.dailysatori.core.startup.StartupActivity
import androidx.lifecycle.Lifecycle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import com.dailysatori.core.diagnostics.DiagnosticRecoveryReader
import java.io.File
import androidx.lifecycle.lifecycleScope
import com.dailysatori.core.reminder.ReminderRecoveryController
import com.dailysatori.core.reminder.handleReminderViewIntent
import com.dailysatori.core.reminder.handleReminderAiBatchViewIntent
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.FavoriteSyncMode
import com.dailysatori.service.externalfavorites.XOAuthCoordinator
import com.dailysatori.core.recording.DiaryRecordingOpenRequest
import com.dailysatori.core.recording.DiaryRecordingService
import com.dailysatori.ui.theme.DailySatoriTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext

class MainActivity : StartupActivity() {
    /** Explicit single-owner handoff from the share receiver; consumed once after navigation is ready. */
    private val pendingArticleId = MutableStateFlow<Long?>(null)

    override val useLaunchSplash = true
    override val waitsForHeadlineDraw: Boolean get() =
        (intent.action == null || intent.action == Intent.ACTION_MAIN) && intent.data == null && intent.extras?.isEmpty != false
    private lateinit var reminderRecovery: ReminderRecoveryController

    override fun onStartupReady(savedInstanceState: Bundle?) {
        reminderRecovery = GlobalContext.get().get()
        reminderRecovery.startup()
        handleOAuthIntent(intent)
        handleRecordingIntent(intent)
        handleReminderViewIntent(intent)
        handleReminderAiBatchViewIntent(intent)
        consumeOpenArticleIntent(intent)
        com.dailysatori.core.sms.SmsOpenRequest.handle(intent)
        pruneOldAsyncTasks()
        enableEdgeToEdge()
        setContent {
            DailySatoriTheme {
                DailySatoriApp(
                    openArticleState = pendingArticleId,
                    onOpenArticleConsumed = { id -> pendingArticleId.compareAndSet(id, null) },
                )
                com.dailysatori.ui.feature.settings.backup.TransferResultDialog()
                LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        DiagnosticRecoveryReader.startupCompleted(File(noBackupFilesDir, "diagnostics"))
                    }
                }
            }
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) resumeBusiness()
    }

    override fun onResume() {
        super.onResume()
        if (businessReady) resumeBusiness()
    }

    private fun resumeBusiness() {
        reminderRecovery.resume()
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            (application as DailySatoriApplication).awaitForegroundContent()
            runCatching {
                GlobalContext.get().get<com.dailysatori.core.worker.AsyncTaskScheduler>().recoverAndEnqueueRunnable()
                GlobalContext.get().get<ExternalFavoriteSyncScheduler>().recover()
            }.onFailure { Log.w(TAG, "Async task resume recovery failed", it) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!businessReady) return
        handleOAuthIntent(intent)
        handleRecordingIntent(intent)
        handleReminderViewIntent(intent)
        handleReminderAiBatchViewIntent(intent)
        consumeOpenArticleIntent(intent)
        com.dailysatori.core.sms.SmsOpenRequest.handle(intent)
        lifecycleScope.launch(Dispatchers.IO) {
            DiagnosticRecoveryReader.startupCompleted(File(noBackupFilesDir, "diagnostics"))
        }
    }

    private fun consumeOpenArticleIntent(intent: Intent?) {
        val id = intent?.getLongExtra(EXTRA_OPEN_ARTICLE, 0L)?.takeIf { it > 0 } ?: return
        // Clear the extra first so a later recreation cannot replay the same navigation.
        intent.removeExtra(EXTRA_OPEN_ARTICLE)
        pendingArticleId.value = id
    }

    private fun handleOAuthIntent(intent: Intent?) {
        val uri = intent?.data?.toString()?.takeIf { it.startsWith("dailysatori://oauth/x") } ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val koin = GlobalContext.get()
                val outcome = koin.get<XOAuthCoordinator>().handleCallback(uri)
                val sourceId = outcome.sourceId
                // Only a bookmark authorization belongs to the branch below. A timeline callback has its
                // own purpose and its own task; an unknown purpose ends here instead of being scheduled.
                if (outcome.purpose != com.dailysatori.service.externalfavorites.XOAuthPURPOSE_FAVORITES) {
                    if (outcome.purpose == com.dailysatori.service.externalfavorites.XOAuthPURPOSE_TIMELINE) {
                        finishTimelineCallback(koin, outcome)
                    }
                    return@launch
                }
                com.dailysatori.core.auth.ExternalAuthEvents.publish(
                    com.dailysatori.core.auth.ExternalAuthCompleted(
                        requestId = outcome.requestId,
                        sourceId = outcome.sourceId,
                        intent = outcome.intent,
                        transportChanged = outcome.transportChanged,
                        created = outcome.created,
                    ),
                )
                val scheduler = koin.get<ExternalFavoriteSyncScheduler>()
                koin.get<ExternalFavoriteSourceRepository>().getById(sourceId)?.let { source ->
                    if (source.enabled == 1L) {
                        scheduler.enqueue(sourceId, FavoriteSyncMode.sync.name)
                        scheduler.enqueuePeriodic(source)
                    } else {
                        scheduler.cancelPeriodic(sourceId)
                    }
                }
            }.onFailure { error ->
                Log.e(TAG, "X OAuth callback handling failed", error)
            }
        }
    }

    /**
     * One timeline authorization result: report it to the editor that started it and, only when the
     * credential was really stored, queue one remote sync. No bookmark repository is touched.
     */
    private fun finishTimelineCallback(
        koin: org.koin.core.Koin,
        outcome: com.dailysatori.service.externalfavorites.XOAuthCallbackResult,
    ) {
        com.dailysatori.core.auth.ExternalAuthEvents.publish(
            com.dailysatori.core.auth.ExternalAuthCompleted(
                requestId = outcome.requestId,
                sourceId = outcome.sourceId,
                intent = outcome.intent,
                transportChanged = outcome.transportChanged,
                created = outcome.created,
                purpose = com.dailysatori.service.externalfavorites.XOAuthPURPOSE_TIMELINE,
                applied = outcome.applied,
            ),
        )
        if (!outcome.applied) return
        val taskId = koin.get<com.dailysatori.data.repository.AsyncTaskRepository>().enqueue(
            type = com.dailysatori.service.asynctask.AsyncTaskType.remote_article_sync.name,
            payloadJson = com.dailysatori.core.task.remoteArticleSyncTaskPayloadJson(
                mode = com.dailysatori.core.task.RemoteArticleSyncTaskHandler.MODE_MANUAL_SOURCE,
                sourceId = outcome.sourceId,
            ),
            uniqueKey = "remote_article_sync:source:" + outcome.sourceId,
        )
        koin.get<com.dailysatori.core.worker.AsyncTaskScheduler>().enqueue(taskId)
    }

    private fun handleRecordingIntent(intent: Intent?) {
        if (intent?.action != DiaryRecordingService.ACTION_OPEN) return
        val diaryId = intent.getLongExtra(DiaryRecordingService.EXTRA_DIARY_ID, 0)
        DiaryRecordingOpenRequest.open(diaryId)
    }

    private fun pruneOldAsyncTasks() {
        lifecycleScope.launch(Dispatchers.IO) {
            (application as DailySatoriApplication).awaitForegroundContent()
            runCatching {
                val koin = GlobalContext.get()
                val deletedTaskIds = koin.get<AsyncTaskRepository>().pruneOldTasks()
                koin.get<AsyncTaskLogStore>().delete(deletedTaskIds)
            }.onFailure { error ->
                Log.w(TAG, "Async task pruning failed", error)
            }
        }
    }

    companion object {
        const val TAG = "DailySatoriMain"
        /** Explicit handoff used by the share receiver; private to the app's own activities. */
        const val EXTRA_OPEN_ARTICLE = "com.dailysatori.extra.OPEN_ARTICLE_ID"
    }
}
