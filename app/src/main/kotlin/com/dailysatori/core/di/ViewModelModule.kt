package com.dailysatori.core.di

import com.dailysatori.data.repository.AIConfigRepository
import com.dailysatori.AppUrlIntakeViewModel
import com.dailysatori.data.repository.ArticleRepository
import com.dailysatori.data.repository.BookRepository
import com.dailysatori.data.repository.BookViewpointAiRepository
import com.dailysatori.data.repository.BookViewpointRepository
import com.dailysatori.data.repository.ChatConversationRepository
import com.dailysatori.data.repository.DiaryRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.data.repository.TagRepository
import com.dailysatori.data.repository.WeeklySummaryRepository
import com.dailysatori.platform.FileManager
import com.dailysatori.core.service.AppUpgradeService
import com.dailysatori.core.service.WebServerService
import com.dailysatori.core.recording.AndroidDiaryRecorder
import com.dailysatori.core.recording.DiaryRecordingPersistence
import com.dailysatori.core.recording.DiaryRecordingRepositoryPersistence
import com.dailysatori.core.recording.DiaryRecordingRuntime
import com.dailysatori.core.recording.DiaryRecordingRuntimeManager
import com.dailysatori.core.recording.DiaryRecordingStore
import com.dailysatori.service.backup.BackupService
import com.dailysatori.service.book.BookReflectionService
import com.dailysatori.service.import.ImportService
import com.dailysatori.service.mcp.McpAgentService
import com.dailysatori.service.memory.MemoryExtractService
import com.dailysatori.service.memory.MemoryExtractor
import com.dailysatori.service.parser.WebpageParserService
import com.dailysatori.service.plugin.PluginService
import com.dailysatori.service.setting.SettingService
import com.dailysatori.service.weekly.WeeklySummaryService
import com.dailysatori.ui.feature.aichat.AiChatViewModel
import com.dailysatori.ui.feature.aichat.AiReferenceDetailViewModel
import com.dailysatori.ui.feature.aichat.MemorySearchViewModel
import com.dailysatori.ui.feature.aiconfig.AiConfigEditViewModel
import com.dailysatori.ui.feature.article.ArticleDetailViewModel
import com.dailysatori.ui.feature.article.ArticlesViewModel
import com.dailysatori.ui.feature.settings.backup.BackupRestoreViewModel
import com.dailysatori.ui.feature.settings.backup.BackupSettingsViewModel
import com.dailysatori.ui.feature.settings.importing.DataImportViewModel
import com.dailysatori.ui.feature.book.BookSearchViewModel
import com.dailysatori.ui.feature.book.BookContentSearchViewModel
import com.dailysatori.ui.feature.book.BookReflectionViewModel
import com.dailysatori.ui.feature.book.BooksViewModel
import com.dailysatori.ui.feature.diary.DiaryViewModel
import com.dailysatori.ui.feature.diary.DiaryThoughtViewModel
import com.dailysatori.ui.feature.settings.plugin.PluginCenterViewModel
import com.dailysatori.ui.feature.settings.contentsources.ContentSourcesSettingsViewModel
import com.dailysatori.ui.feature.settings.contentsources.XFavoritesRssSettingsViewModel
import com.dailysatori.ui.feature.settings.externalfavorites.ExternalFavoritesSettingsViewModel
import com.dailysatori.ui.feature.settings.remotenews.RemoteNewsSettingsViewModel
import com.dailysatori.ui.feature.settings.speech.SpeechSettingsViewModel
import com.dailysatori.ui.feature.settings.SettingsViewModel
import com.dailysatori.ui.feature.settings.mcp.McpServerViewModel
import com.dailysatori.ui.feature.settings.skills.SkillSettingsViewModel
import com.dailysatori.ui.feature.settings.taskcenter.TaskCenterViewModel
import com.dailysatori.ui.feature.share.ShareDialogViewModel
import com.dailysatori.ui.feature.remotenews.RemoteNewsViewModel
import com.dailysatori.ui.feature.reminder.ReminderViewModel
import com.dailysatori.ui.feature.reminder.ReminderAiBatchViewModel
import com.dailysatori.ui.feature.settings.reminder.ReminderSettingsViewModel
import com.dailysatori.ui.feature.settings.weekly.WeeklySummaryViewModel
import com.dailysatori.ui.feature.unifiednews.UnifiedNewsViewModel
import com.dailysatori.ui.feature.profile.ProfileViewModel
import org.koin.androidx.viewmodel.dsl.viewModel
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.Module
import org.koin.dsl.module
import android.os.SystemClock
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher

val viewModelModule: Module = module {
    viewModel { com.dailysatori.ui.feature.phone.PhoneAssistantViewModel(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel { com.dailysatori.ui.feature.settings.sms.SmsSettingsViewModel(androidContext(), get(), get(), get(), get(), get(), get()) }
    viewModel { com.dailysatori.ui.feature.settings.sms.SmsCreationNoticeViewModel(get()) }
    viewModel { com.dailysatori.ui.feature.reminder.SmsReminderSourceViewModel(get()) }
    viewModel { com.dailysatori.ui.feature.phone.PhoneSourceViewModel(get(), get(), androidContext()) }
    viewModel { com.dailysatori.ui.feature.lifearchive.LifeArchiveViewModel(get(), get(), get(), get()) }
    viewModel { com.dailysatori.ui.feature.myspace.MySpaceViewModel(get(), get(), get(), get(), get(), get()) }
    viewModel { com.dailysatori.ui.feature.myspace.PersonalChatViewModel(get(), get(), lazy { get() }, get()) }
    viewModel { com.dailysatori.ui.feature.settings.diagnostics.DiagnosticSettingsViewModel(get(), androidContext()) }
    single { DiaryRecordingStore() }
    single<DiaryRecordingPersistence> { DiaryRecordingRepositoryPersistence(get(), get(), get()) }
    single {
        val store = get<DiaryRecordingStore>()
        val persistence = get<DiaryRecordingPersistence>()
        val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val audioRoot = File(androidContext().filesDir, "DailySatori/diary/audio")
        DiaryRecordingRuntimeManager(
            rejectionScope = runtimeScope,
            rejectStart = { start, errorCode ->
                persistence.fail(
                    diaryId = start.diaryId,
                    attachmentId = start.attachmentId,
                    output = null,
                    errorCode = errorCode,
                )
            },
        ) { onClosed ->
            val recorderDispatcher = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "diary-recorder")
            }.asCoroutineDispatcher()
            DiaryRecordingRuntime(
                store = store,
                recorder = AndroidDiaryRecorder(androidContext()),
                persistence = persistence,
                outputFile = { diaryId, attachmentId, sessionToken ->
                    File(audioRoot, "$diaryId/$attachmentId-$sessionToken.m4a")
                },
                scope = runtimeScope,
                actorDispatcher = Dispatchers.Default,
                recorderDispatcher = recorderDispatcher,
                ioDispatcher = Dispatchers.IO,
                monotonicNowMs = SystemClock::elapsedRealtime,
                nextSessionToken = { UUID.randomUUID().toString() },
                onClosed = onClosed,
            )
        }
    }
    viewModel {
        AppUrlIntakeViewModel(
            articleRepo = get<ArticleRepository>(),
            clipboardMonitorService = get(),
            articleProcessingScheduler = get(),
        )
    }
    viewModel {
        ArticlesViewModel(
            articleRepo = get<ArticleRepository>(),
            tagRepo = get<TagRepository>(),
            enqueueArticle = get<com.dailysatori.core.worker.ArticleProcessingScheduler>()::enqueueConfirmed,
            postProcessingScheduler = get(),
        )
    }
    viewModel { params ->
        ArticleDetailViewModel(
            articleId = params.get<Long>(),
            articleRepo = get<ArticleRepository>(),
            tagRepo = get<TagRepository>(),
            postProcessingScheduler = get(),
            webpageParserService = get<WebpageParserService>(),
            articleAi = get(),
            articleAiQueue = get(),
            externalFavoriteOrganizer = get(),
            initialTrace = params.getOrNull(),
        )
    }
    viewModel { params -> com.dailysatori.ui.feature.article.ArticleAiReaderViewModel(params.get(), get(), get(), get()) }
    viewModel { DiaryThoughtViewModel(get()) }
    viewModel { com.dailysatori.ui.feature.settings.remotenews.ArticleAiHistoryViewModel(get()) }
    viewModel { com.dailysatori.ui.feature.diary.DiaryTagViewModel(get(), get(), get(), get(), get()) }
    viewModel {
        DiaryViewModel(
            diaryRepo = get<DiaryRepository>(),
            memoryExtractor = get<MemoryExtractor>(),
            monthSummaryRepo = get(),
            monthSummaryService = get(),
            attachmentRepo = get(),
            recordingStore = get(),
            transcriptionCoordinator = get(),
            taskScheduler = get(),
            tagRepo = get(),
            tagCoordinator = get(),
            threadRepo = get(),
            threadSummaryCoordinator = get(),
        )
    }
    viewModel {
        val resources = androidContext().resources
        BooksViewModel(
            bookRepo = get<BookRepository>(),
            viewpointRepo = get<BookViewpointRepository>(),
            bookIntelligenceService = get(),
            asyncTaskRepo = get(),
            asyncTaskScheduler = get(),
            readingPreferences = androidContext().getSharedPreferences("book_reading", android.content.Context.MODE_PRIVATE),
            wisdomLoader = { com.dailysatori.ui.feature.book.loadDailyWisdom(resources) },
        )
    }
    viewModel {
        BookSearchViewModel(
            searchEngine = get(),
            bookIntelligenceService = get(),
            bookRepo = get<BookRepository>(),
            viewpointRepo = get<BookViewpointRepository>(),
        )
    }
    viewModel {
        BookContentSearchViewModel(
            viewpointRepo = get<BookViewpointRepository>(),
        )
    }
    viewModel {
        BookReflectionViewModel(
            reflectionRepo = get<BookViewpointAiRepository>(),
            reflectionService = get<BookReflectionService>(),
        )
    }
    viewModel {
        AiChatViewModel(
            conversation = get<com.dailysatori.service.assistant.AssistantConversation>(),
            savedStateHandle = get(),
            localNews = get<com.dailysatori.service.localnews.LocalNewsBriefingReader>(),
        )
    }
    viewModel {
        ReminderViewModel(
            savedStateHandle = get(), repository = get(), coordinator = get(), settingRepository = get(),
            batchRepository = get(), asyncTaskRepository = get(), taskScheduler = get(), context = androidContext(),
        )
    }
    viewModel { params ->
        ReminderAiBatchViewModel(
            batchId = params.get(), batchRepository = get(), asyncTaskRepository = get(), taskScheduler = get(),
            reminderRepository = get(), draftCodec = get(),
        )
    }
    viewModel {
        ProfileViewModel(
            articles = get(),
            externalSources = get(),
            remoteNewsSources = get(),
            remoteArticleSync = get(),
            tasks = get(),
            articleAiQueue = get(),
        )
    }
    viewModel {
        val context = androidContext()
        ReminderSettingsViewModel(
            repository = get(),
            settingRepository = get(),
            context = context,
            deliveryAccessController = com.dailysatori.ui.feature.settings.reminder.ReminderDeliveryAccessController(
                com.dailysatori.ui.feature.settings.reminder.AndroidReminderDeliveryAccessChecker(context),
            ),
        )
    }
    viewModel {
        AiReferenceDetailViewModel(
            articleRepo = get<ArticleRepository>(),
            diaryRepo = get<DiaryRepository>(),
            bookRepo = get<BookRepository>(),
            viewpointRepo = get<BookViewpointRepository>(),
        )
    }
    viewModel {
        MemorySearchViewModel(
            memoryRepo = get(),
            extractService = get<MemoryExtractService>(),
            articleRepo = get<ArticleRepository>(),
            diaryRepo = get<DiaryRepository>(),
            bookRepo = get<BookRepository>(),
            viewpointRepo = get<BookViewpointRepository>(),
        )
    }
    viewModel {
        AiConfigEditViewModel(
            repo = get<AIConfigRepository>(),
            aiService = get(),
            i18n = get(),
            articleAi = get(),
        )
    }
    viewModel {
        ShareDialogViewModel(
            articleRepo = get<ArticleRepository>(),
            tagRepo = get(),
            scheduler = get(),
            parserService = get(),
        )
    }
    viewModel {
        WeeklySummaryViewModel(
            weeklySummaryService = get<WeeklySummaryService>(),
            repo = get<WeeklySummaryRepository>(),
        )
    }
    viewModel {
        BackupSettingsViewModel(
            settingService = get<SettingService>(),
            backupService = get<BackupService>(),
            fileManager = get<FileManager>(),
            passwordStore = get(),
        )
    }
    viewModel {
        BackupRestoreViewModel(
            backupService = get<BackupService>(),
            fileManager = get(),
            i18n = get(),
        )
    }
    viewModel {
        DataImportViewModel(
            importService = get<ImportService>(),
        )
    }
    viewModel {
        PluginCenterViewModel(
            pluginService = get<PluginService>(),
            settingRepo = get<SettingRepository>(),
        )
    }
    viewModel {
        UnifiedNewsViewModel(
            summaryRepo = get(),
            settingRepo = get<SettingRepository>(),
            asyncTaskRepo = get(),
            asyncTaskScheduler = get(),
            remoteNewsService = lazy { get() },
            remoteNewsSourceRepo = get(),
            externalFavoriteSourceRepo = get(),
            articleRepo = get<ArticleRepository>(),
            remoteArticleSyncRepo = get(),
            remoteArticleSyncService = lazy { get() },
            remoteArticleFavoriteService = get(),
            postProcessingScheduler = get(),
            isDebugBuild = com.dailysatori.BuildConfig.DEBUG,
            hotNews = lazy { get() },
            webpageParser = lazy { get() },
            newsArticleQueue = lazy { get() },
            articleAiRepo = get(),
        )
    }
    viewModel {
        RemoteNewsViewModel(
            settingRepo = get<SettingRepository>(),
            remoteNewsService = get(),
            remoteNewsSourceRepo = get(),
            articleRepo = get<ArticleRepository>(),
            remoteArticleSyncRepo = get(),
            remoteArticleSyncService = get(),
            remoteArticleFavoriteService = get(),
            postProcessingScheduler = get(),
        )
    }
    viewModel { SpeechSettingsViewModel(get(), get(), get()) }
    viewModel { com.dailysatori.ui.feature.settings.hotnews.HotNewsSettingsViewModel(get(), get(), get()) }
    viewModel {
        RemoteNewsSettingsViewModel(
            sourceRepo = get(),
            syncRepo = get(),
            asyncTaskRepo = get(),
            asyncTaskScheduler = get(),
            remoteNewsService = get(),
            historyRepo = get(),
            syncStateRepo = get(),
            linkRepo = get(),
            removalService = get(),
            xOAuthCoordinator = get(),
            timelineCredentials = get(),
            settings = get(),
        )
    }
    viewModel {
        ContentSourcesSettingsViewModel(
            favoriteSourceRepo = get(),
            favoriteItemRepo = get(),
            remoteNewsSourceRepo = get(),
            remoteArticleRepo = get(),
            linkRepo = get(),
            linkService = get(),
            removalService = get(),
            historyRepo = get(),
            hotNewsService = get(),
            hotNewsClient = get(),
        )
    }
    viewModel { params ->
        XFavoritesRssSettingsViewModel(
            sourceId = params.getOrNull<Long>(),
            sourceRepo = get(),
            rssService = get(),
            onSchedulePeriodicSync = get<com.dailysatori.core.worker.ExternalFavoriteSyncScheduler>()::enqueuePeriodic,
            xOAuthCoordinator = get(),
            manualSync = com.dailysatori.core.worker.SchedulerExternalFavoriteManualSync(
                get<com.dailysatori.core.worker.ExternalFavoriteSyncScheduler>(),
                get(),
            ),
            syncStatuses = com.dailysatori.ui.feature.settings.contentsources.AsyncTaskXFavoritesSyncStatuses(
                get(),
            ),
        )
    }
    viewModel {
        ExternalFavoritesSettingsViewModel(
            sourceRepo = get(),
            itemRepo = get(),
            scheduler = get(),
            asyncTaskRepo = get(),
            xOAuthCoordinator = get(),
            settingRepo = get<SettingRepository>(),
            gitHubConnector = get(),
            gitHubRssSwitchService = get(),
            removalService = get(),
        )
    }
    viewModel {
        SettingsViewModel(
            webServerService = get<WebServerService>(),
            appUpgradeService = get<AppUpgradeService>(),
            settingRepo = get<SettingRepository>(),
        )
    }
    viewModel {
        TaskCenterViewModel(
            repository = get(),
            logStore = get(),
            scheduler = get(),
            remoteSourceRepository = get(),
            favoriteSourceRepository = get(),
            articleAiQueue = get(),
        )
    }
    viewModel {
        McpServerViewModel(
            repo = get(),
            remoteMcpClient = get(),
        )
    }
    viewModel {
        SkillSettingsViewModel(
            repository = get(),
            connectionTester = get(),
        )
    }
    viewModel { com.dailysatori.ui.feature.ideatopic.IdeaTopicListViewModel(get()) }
    viewModel { params ->
        com.dailysatori.ui.feature.ideatopic.IdeaTopicDetailViewModel(
            requestedTopicId = params.get<String>(),
            service = get(),
            workflow = get(),
        )
    }
    viewModel { params ->
        com.dailysatori.ui.feature.ideatopic.IdeaTopicSessionViewModel(
            sessionId = params.get<String>(),
            service = get(),
            workflow = get(),
        )
    }
    viewModel { com.dailysatori.ui.feature.ledger.LedgerViewModel(get(), get(), get()) }
    viewModel { com.dailysatori.ui.feature.ideatopic.IdeaTopicCaptureViewModel(get()) }
}
