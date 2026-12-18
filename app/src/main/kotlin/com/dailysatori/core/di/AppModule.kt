package com.dailysatori.core.di

import android.app.AlarmManager
import android.os.Build
import com.dailysatori.core.reminder.AndroidReminderNotification
import com.dailysatori.core.reminder.AndroidReminderAiParseNotification
import com.dailysatori.core.reminder.ExactAlarmReminderScheduler
import com.dailysatori.core.reminder.HybridReminderScheduler
import com.dailysatori.core.reminder.ReminderCoordinator
import com.dailysatori.core.reminder.ReminderCapabilitySnapshot
import com.dailysatori.core.reminder.ReminderDeliveryStore
import com.dailysatori.core.reminder.ReminderNotifier
import com.dailysatori.core.reminder.ReminderAiParseNotifier
import com.dailysatori.core.reminder.ReminderScheduler
import com.dailysatori.core.reminder.ReminderRecoveryController
import com.dailysatori.core.reminder.RepositoryReminderDeliveryStore
import com.dailysatori.core.reminder.WorkManagerReminderScheduler
import com.dailysatori.core.service.AppUpgradeService
import com.dailysatori.core.service.ClipboardMonitorService
import com.dailysatori.core.service.WebServerService
import com.dailysatori.core.task.AsyncTaskHttpLogWriter
import com.dailysatori.core.task.AsyncTaskLogStore
import com.dailysatori.core.task.BookViewpointGenerateTaskHandler
import com.dailysatori.core.task.ArticleMemoryExtractTaskHandler
import com.dailysatori.core.task.ArticlePostProcessingScheduler
import com.dailysatori.core.task.ExternalFavoriteSyncTaskHandler
import com.dailysatori.core.task.ExternalFavoriteOrganizeTaskHandler
import com.dailysatori.core.task.RemoteArticleReprocessTaskHandler
import com.dailysatori.core.task.SaveArticleTaskHandler
import com.dailysatori.core.task.ArticleCoverDownloadTaskHandler
import com.dailysatori.core.task.PersistentArticleCoverScheduler
import com.dailysatori.service.parser.ArticleCoverScheduler
import com.dailysatori.core.task.RemoteArticleSyncTaskHandler
import com.dailysatori.core.task.ReminderAiParseTaskHandler
import com.dailysatori.core.task.UnifiedNewsGenerateTaskHandler
import com.dailysatori.core.task.UnifiedNewsArticleQueue
import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.config.SettingKeys
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.externalfavorites.SharedPreferencesXOAuthSessionStore
import com.dailysatori.service.externalfavorites.XOAuthCoordinator
import com.dailysatori.service.asynctask.AsyncTaskHandlerRegistry
import com.dailysatori.service.diary.DiaryKnowledgeCoordinator
import com.dailysatori.service.diary.DiaryTranscriptionCoordinator
import com.dailysatori.service.externalfavorites.FavoriteSyncHttpLogger
import com.dailysatori.service.reminder.ReminderScheduleEngine
import com.dailysatori.service.reminder.ReminderAiInterpretationRemote
import com.dailysatori.service.reminder.ReminderBatchCodec
import com.dailysatori.service.lifearchive.*
import com.dailysatori.core.lifearchive.EncryptedLifeArchiveRepository
import com.dailysatori.service.backup.LifeArchiveBackup
import com.dailysatori.ui.feature.settings.reminder.AndroidReminderDeliveryAccessChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.datetime.Clock
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module
import org.koin.dsl.binds
import java.io.File

val appModule: Module = module {
    single { com.dailysatori.service.backup.DeviceTransferStore(androidContext(), get()) }
    single { com.dailysatori.core.transfer.TransferController(androidContext(), get(), get(), get()) }
    single { com.dailysatori.core.bookkeeping.BookkeepingCaptureMonitor() }
    single { com.dailysatori.core.bookkeeping.BookkeepingNotificationRecovery(androidContext(), get(), get()) }
    single { com.dailysatori.core.bookkeeping.PhoneNotificationIdentity(get()) }
    // One factory owns both interfaces, even if R8 merges their class literals in release builds.
    single { EncryptedLifeArchiveRepository(File(androidContext().noBackupFilesDir, "life_archive"), get()) }
        .binds(arrayOf(LifeArchiveRepository::class, LifeArchiveBackup::class))
    single { LifeArchiveAiService(get(), get()) }
    single<LifeArchiveAi> { get<LifeArchiveAiService>() }
    single<LifeArchiveReminderSource> { RepositoryLifeArchiveReminderSource(get()) }
    single<LifeArchiveImporter> { LifeArchiveReminderImportService(get<LifeArchiveAiService>()) }
    single { com.dailysatori.core.diagnostics.DiagnosticRuntime.store }
    single<Clock> { Clock.System }
    single { AsyncTaskLogStore(File(androidContext().cacheDir, "async-task-logs")) }
    single { com.dailysatori.core.diagnostics.TaskDiagnosticsExportService(get(), get()) }
    single<FavoriteSyncHttpLogger> { AsyncTaskHttpLogWriter(get()) }
    single { ClipboardMonitorService(androidContext()) }
    single { AsyncTaskScheduler(androidContext()) }
    single {
        val scheduler = get<AsyncTaskScheduler>()
        val coordinator = get<ReminderCoordinator>()
        val reminders = get<com.dailysatori.data.repository.ReminderRepository>()
        val context = androidContext()
        com.dailysatori.service.assistant.RepositoryAssistantBusiness(get()) { kind, target ->
            if (kind == "article") scheduler.enqueue(target.toLong())
            else {
                coordinator.recompute(target)
                if (reminders.get(target)?.status == com.dailysatori.service.reminder.ReminderStatus.ACTIVE) {
                    check(androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                        "Notification permission unavailable"
                    }
                }
            }
        }
    }
    single<com.dailysatori.service.assistant.AssistantConversation> {
        com.dailysatori.service.assistant.PersistentAssistantConversation(
            get(), get(), get(), get<com.dailysatori.service.diary.DiaryThoughtChatContextProvider>(),
            get<com.dailysatori.service.assistant.AssistantHistoryBackfill>(),
            get<AsyncTaskScheduler>()::enqueue, get<AsyncTaskScheduler>()::cancel,
        )
    }
    single { SaveArticleTaskHandler(get(), get()) }
    single<ArticleCoverScheduler> { PersistentArticleCoverScheduler(get(), get(), get()) }
    single { ArticleCoverDownloadTaskHandler(get()) }
    single { ArticleMemoryExtractTaskHandler(get(), get()) }
    single { RemoteArticleReprocessTaskHandler(get(), get()) }
    single {
        val context = androidContext()
        com.dailysatori.service.articleai.ArticleAiQueue(
            get(), get(), get(), get(), get<AsyncTaskScheduler>()::enqueue,
            historyEnvironment = { com.dailysatori.core.worker.allowsBackgroundHistory(context) },
        )
    }
    single { ArticlePostProcessingScheduler(androidContext(), get()) }
    single { ExternalFavoriteSyncTaskHandler(get(), get(), get()) }
    single {
        ExternalFavoriteOrganizeTaskHandler(get(), get(), get(), get(), get(),
            get<com.dailysatori.data.repository.AsyncTaskRepository>()::hasRunningLease)
    }
    single { BookViewpointGenerateTaskHandler(get(), get(), get()) }
    single { com.dailysatori.core.task.RemoteArticleSyncCoordinator() }
    single {
        RemoteArticleSyncTaskHandler(
            get(), get(), get(), get(), get(),
            get<com.dailysatori.data.repository.AsyncTaskRepository>(),
            com.dailysatori.core.worker.AsyncTaskScheduler(androidContext())::enqueue,
            get<com.dailysatori.data.repository.RemoteFeedHistoryRepository>(),
            get<com.dailysatori.service.contentsource.ContentSourceLinkService>(),
            get<com.dailysatori.service.remotenews.RemoteNewsApiSyncService>(),
            xTimelineSyncService = get(),
            onRssSuccess = com.dailysatori.core.worker.RemoteContentFreshness(get())::succeeded,
        )
    }
    single { UnifiedNewsArticleQueue(get(), get(), get(), get(), get(), get<AsyncTaskScheduler>()::enqueue) }
    single {
        UnifiedNewsGenerateTaskHandler(
            get(), get(),
            leaseIsHeld = { id, owner -> get<com.dailysatori.data.repository.AsyncTaskRepository>().hasRunningLease(id, owner) },
            taskRepo = get(),
            syncContinuations = com.dailysatori.core.task.UnifiedNewsSyncContinuations(get(), get(), get(), get(), get()),
        )
    }
    single { com.dailysatori.core.task.NewsOpportunityTaskHandler(get()) }
    single {
        val reminders=get<com.dailysatori.data.repository.ReminderRepository>()
        val coordinator=get<ReminderCoordinator>()
        com.dailysatori.service.reminder.ReminderScheduleTaskHandler(get(),get()) { id ->
            val current=reminders.get(id)
            if(current!=null) {
                check(current.dataIssue==null) { "提醒配置无效" }
                coordinator.recompute(id)
            }
        }
    }
    single { ReminderAiParseTaskHandler(get(), get<ReminderAiInterpretationRemote>(), get<ReminderBatchCodec>(), get(), get()) }
    single { com.dailysatori.core.sms.SmsPendingNotifier(androidContext(), get(), get()) }
    single { com.dailysatori.core.phone.PhoneIntake(get(), get()) }
    single { com.dailysatori.core.sms.SmsIntake(get()) }
    single { com.dailysatori.core.task.PhoneAssistantTaskHandler(get(), get()) }
    single { com.dailysatori.core.task.SmsReminderTaskHandler(get(), get(), get(), get(), get()) }
    single {
        AsyncTaskHandlerRegistry(
            listOf(
                get<com.dailysatori.service.assistant.AssistantTurnTaskHandler>(),
                get<com.dailysatori.service.assistant.AssistantIndexTaskHandler>(),
                get<com.dailysatori.service.assistant.AssistantHistoryBackfillTaskHandler>(),
                get<com.dailysatori.service.assistant.AssistantSummaryTaskHandler>(),
                get<SaveArticleTaskHandler>(),
                get<ArticleCoverDownloadTaskHandler>(),
                get<ArticleMemoryExtractTaskHandler>(),
                get<RemoteArticleReprocessTaskHandler>(),
                get<com.dailysatori.service.articleai.ArticleAiQueue>(),
                get<ExternalFavoriteSyncTaskHandler>(),
                get<ExternalFavoriteOrganizeTaskHandler>(),
                get<BookViewpointGenerateTaskHandler>(),
                get<RemoteArticleSyncTaskHandler>(),
                get<UnifiedNewsGenerateTaskHandler>(),
                get<com.dailysatori.core.task.NewsOpportunityTaskHandler>(),
                get<ReminderAiParseTaskHandler>(),
                get<com.dailysatori.service.reminder.ReminderScheduleTaskHandler>(),
                get<com.dailysatori.core.task.SmsReminderTaskHandler>(),
                get<com.dailysatori.core.task.PhoneAssistantTaskHandler>(),
                get<DiaryTranscriptionCoordinator>(),
                get<DiaryKnowledgeCoordinator>(),
                get<com.dailysatori.service.diary.DiaryTagCoordinator>(),
                get<com.dailysatori.service.diary.DiaryThreadSummaryCoordinator>(),
            ),
        )
    }
    single { ArticleProcessingScheduler(androidContext(), get(), get(), get()) }
    single { ExternalFavoriteSyncScheduler(androidContext(), get(), get(), get()) }
    single { SharedPreferencesXOAuthSessionStore(androidContext()) }
    single {
        XOAuthCoordinator(
            clientId = com.dailysatori.BuildConfig.X_OAUTH_CLIENT_ID,
            redirectUri = "dailysatori://oauth/x",
            httpClient = get(),
            sourceRepo = get(),
            sessionStore = get<SharedPreferencesXOAuthSessionStore>(),
            clientIdProvider = {
                get<SettingRepository>().get(SettingKeys.xOAuthClientId)
                    ?.takeIf { it.isNotBlank() }
                    ?: com.dailysatori.BuildConfig.X_OAUTH_CLIENT_ID
            },
            timelineAuthorization = get(),
        )
    }
    single { WebServerService(androidContext()) }
    single { AppUpgradeService(lazy { get() }) }
    single { ReminderScheduleEngine() }
    single<ReminderDeliveryStore> { RepositoryReminderDeliveryStore(get()) }
    single<ReminderScheduler> {
        val context = androidContext()
        val alarms = context.getSystemService(AlarmManager::class.java)
        HybridReminderScheduler(
            exactAllowed = { Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms() },
            exact = ExactAlarmReminderScheduler(context, alarms),
            fallback = WorkManagerReminderScheduler(context, get()),
        )
    }
    single<ReminderNotifier> { AndroidReminderNotification(androidContext()) }
    single<ReminderAiParseNotifier> { AndroidReminderAiParseNotification(androidContext()) }
    single { ReminderCoordinator(get(), get(), get(), get(), get(), androidContext()) }
    single { AndroidReminderDeliveryAccessChecker(androidContext()) }
    single {
        val checker = get<AndroidReminderDeliveryAccessChecker>()
        ReminderRecoveryController(
            capabilitySnapshot = {
                checker.current().let {
                    ReminderCapabilitySnapshot(it.notificationsAllowed, it.exactAlarmsAllowed, it.disabledChannelIds)
                }
            },
            recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            recover = { get<ReminderCoordinator>().recomputeAll() },
        )
    }
}
