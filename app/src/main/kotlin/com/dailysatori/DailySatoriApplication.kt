package com.dailysatori

import android.app.Application
import com.dailysatori.core.diagnostics.DiagnosticRuntime
import android.os.Build
import java.io.File
import com.dailysatori.core.di.appModule
import com.dailysatori.core.di.platformModule
import com.dailysatori.core.di.viewModelModule
import com.dailysatori.di.sharedModule
import com.dailysatori.core.service.I18nInitializer
import com.dailysatori.core.service.WebServerService
import com.dailysatori.core.worker.ArticleProcessingScheduler
import com.dailysatori.core.worker.AsyncTaskHealthScheduler
import com.dailysatori.core.worker.AsyncTaskScheduler
import com.dailysatori.core.worker.BackupScheduler
import com.dailysatori.core.worker.DiaryThoughtScheduler
import com.dailysatori.core.worker.ExternalFavoriteSyncScheduler
import com.dailysatori.core.worker.UnifiedNewsForegroundRequests
import com.dailysatori.core.worker.UnifiedNewsScheduler
import com.dailysatori.core.worker.WeeklySummaryScheduler
import com.dailysatori.data.repository.AsyncTaskRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.data.repository.UnifiedNewsSummaryRepository
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.diagnostics.DiagnosticLog
import com.dailysatori.service.diagnostics.DiagnosticSource
import com.dailysatori.service.diagnostics.DiagnosticCode
import com.dailysatori.ui.feature.settings.SettingsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import com.dailysatori.service.diary.DiaryThoughtService
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import kotlinx.coroutines.flow.first
import com.dailysatori.core.startup.StartupCoordinator
import com.dailysatori.core.startup.StartupState
import org.koin.java.KoinJavaComponent.get

open class DailySatoriApplication : Application() {
    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val firstBusinessFrame = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val unifiedNewsForegroundRequests = UnifiedNewsForegroundRequests()
    internal val isInForeground: Boolean get() = unifiedNewsForegroundRequests.isInForeground

    /** Schedulers and the debug web server must not compete with the first home frame. */
    fun onFirstBusinessFrame() {
        firstBusinessFrame.complete(Unit)
    }

    suspend fun awaitForegroundContent() {
        kotlinx.coroutines.withTimeoutOrNull(BACKGROUND_SERVICE_GRACE_MS) { firstBusinessFrame.await() }
    }
    val startup = StartupCoordinator(applicationScope, onFailure = {
        com.dailysatori.core.diagnostics.SafeAndroidLog.e("DailySatoriStartup", "Database preparation failed", it)
    }) {
        initializeRuntime()
        DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.APP,
            fields = mapOf("startupStage" to "runtime_ready"))
    }
    var startupNotice: String? = null
        private set
    var startupLanguage: String? = null
        private set

    @Synchronized
    fun consumeStartupNotice(): String? = startupNotice.also { startupNotice = null }

    override fun onCreate() {
        super.onCreate()
        // The launcher/export process must remain usable even when DI, SQLite or workers crash.
        if (isDiagnosticProcess()) return
        DiagnosticRuntime.initialize(this)
        registerActivityLifecycleCallbacks(unifiedNewsForegroundRequests)
        startup.start()
        applicationScope.launch {
            startup.state.first { it == StartupState.Ready }
            // Worker-only processes have no first frame: never wait longer than the grace period.
            awaitForegroundContent()
            DiagnosticLog.diagnostics.emit(DiagnosticCode.OPERATION_PROGRESS, DiagnosticSource.APP,
                fields = mapOf("startupStage" to "background_services_started"))
            initializeBackgroundServices()
        }
    }

    protected open suspend fun initializeRuntime() {
        startupNotice = startupStep("database_prepare") {
            com.dailysatori.service.security.DatabaseBootstrap.prepare(
                com.dailysatori.platform.PlatformContext(this),
                onProgress = startup::reportPreparation,
            )
        }
        var driver: app.cash.sqldelight.db.SqlDriver? = null
        try {
            startupStep("dependency_graph") {
                startKoin {
                    androidLogger()
                    androidContext(this@DailySatoriApplication)
                    modules(sharedModule, platformModule, appModule, viewModelModule)
                }
            }
            driver = startupStep("database_open") {
                get<app.cash.sqldelight.db.SqlDriver>(app.cash.sqldelight.db.SqlDriver::class.java)
            }
            // Bootstrap already migrates/repairs and validates the installed schema, before DI.
            // Running DatabaseMigration again scans the same columns, identities and foreign keys.
            startupStep("task_recovery") {
                val notice = noBackupFilesDir.resolve("transfer-notice")
                if (notice.isFile && notice.readText().endsWith(":success")) {
                    // Workers await Ready. Cancel old row identities before a new DB can reuse them.
                    androidx.work.WorkManager.getInstance(this).cancelAllWork().result.get(30, java.util.concurrent.TimeUnit.SECONDS)
                    com.dailysatori.core.reminder.ExactAlarmReminderScheduler(this,
                        getSystemService(android.app.AlarmManager::class.java)).cancelBeforeTransfer()
                    getSystemService(android.app.NotificationManager::class.java).cancelAll()
                    getSharedPreferences("article_processing_pending", MODE_PRIVATE).edit().clear().commit()
                    get<com.dailysatori.core.reminder.ReminderCoordinator>(
                        com.dailysatori.core.reminder.ReminderCoordinator::class.java).recomputeAll()
                }
                if (!backgroundHeld()) get<AsyncTaskScheduler>(AsyncTaskScheduler::class.java).recoverAfterProcessStart()
            }
            startupStep("translations_language") {
                val i18n = get<I18nService>(I18nService::class.java)
                I18nInitializer.initLanguage(i18n)
                startupLanguage = i18n.getCurrentLanguage()
            }
            startupStep("translations_assets") {
                I18nInitializer.loadTranslations(this, get<I18nService>(I18nService::class.java))
                val notice = noBackupFilesDir.resolve("transfer-notice")
                if (notice.isFile) {
                    val outcome = notice.readText()
                    startupNotice = get<I18nService>(I18nService::class.java).t("transfer." + when (outcome) {
                        "receive:success" -> "success"
                        "undo:success" -> "restored"
                        else -> "failed"
                    })
                    check(notice.delete())
                }
            }
        } catch (failure: Exception) {
            try { driver?.close() } finally { stopKoin() }
            throw failure
        }
    }

    private suspend fun <T> startupStep(stage: String, block: suspend () -> T): T =
        DiagnosticLog.diagnostics.operation(DiagnosticSource.APP, fields = mapOf("startupStage" to stage), block = block)

    protected open fun initializeBackgroundServices() {
        initializeSchedulers()
        if (com.dailysatori.BuildConfig.DEBUG) {
            applicationScope.launch {
                try {
                    val settingRepo = get<SettingRepository>(SettingRepository::class.java)
                    if (settingRepo.get("web_server_token") == null) {
                        settingRepo.upsert("web_server_token", SettingsViewModel.generateWebServerToken())
                    }
                    get<WebServerService>(WebServerService::class.java).start()
                } catch (_: Exception) {}
            }
        }
    }

    private fun backgroundHeld() = get<SettingRepository>(SettingRepository::class.java)
        .get("transfer.background_hold") == "true"

    private fun initializeSchedulers() {
        com.dailysatori.core.worker.DatabaseRelationWorker.ensureScheduled(this)
        BackupScheduler(this).ensureScheduled()
        if (backgroundHeld()) return
        runCatching { com.dailysatori.core.sms.recoverPendingSms(this) }.onFailure {
            com.dailysatori.core.diagnostics.SafeAndroidLog.w("DailySatoriStartup", "Pending SMS recovery deferred", it)
        }
        // Capture stays off until the user arms it; binding only makes armed sessions writable.
        runCatching {
            com.dailysatori.service.diagnostics.TaskHttpCapture.session.bind(
                com.dailysatori.core.task.TaskHttpRecordSink(
                    get<com.dailysatori.core.task.AsyncTaskLogStore>(com.dailysatori.core.task.AsyncTaskLogStore::class.java),
                ),
            )
        }
        AsyncTaskHealthScheduler(this).ensurePeriodic()
        com.dailysatori.service.assistant.data.AssistantFeatureIndex(
            get<app.cash.sqldelight.db.SqlDriver>(app.cash.sqldelight.db.SqlDriver::class.java)
        ).start(applicationScope)
        get<DiaryThoughtService>(DiaryThoughtService::class.java).start(applicationScope) {
            DiaryThoughtScheduler(this).enqueue()
        }
        get<com.dailysatori.service.diary.DiaryTagCoordinator>(com.dailysatori.service.diary.DiaryTagCoordinator::class.java)
            .start(applicationScope) { get<AsyncTaskScheduler>(AsyncTaskScheduler::class.java).enqueue(it) }
        get<com.dailysatori.service.diary.DiaryThreadSummaryCoordinator>(
            com.dailysatori.service.diary.DiaryThreadSummaryCoordinator::class.java,
        ).start(applicationScope) { get<AsyncTaskScheduler>(AsyncTaskScheduler::class.java).enqueue(it) }
        get<ArticleProcessingScheduler>(ArticleProcessingScheduler::class.java).enqueueResume()
        applicationScope.launch { checkUnifiedNewsOnForeground() }
        get<ExternalFavoriteSyncScheduler>(ExternalFavoriteSyncScheduler::class.java).enqueuePeriodic(
            get<ExternalFavoriteSourceRepository>(ExternalFavoriteSourceRepository::class.java).getEnabled(),
        )
        WeeklySummaryScheduler(this).ensureScheduled()
    }

    private suspend fun checkUnifiedNewsOnForeground() {
        val scheduler = UnifiedNewsScheduler(this)
        val summaries = get<UnifiedNewsSummaryRepository>(UnifiedNewsSummaryRepository::class.java)
        val tasks = get<AsyncTaskRepository>(AsyncTaskRepository::class.java)
        unifiedNewsForegroundRequests.collect { foreground ->
            try {
                if (!backgroundHeld()) {
                    AsyncTaskHealthScheduler(this).request(foreground = foreground)
                    scheduler.ensureScheduled(latestSuccessful = summaries::getLatestSuccessful, tasks = tasks)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                com.dailysatori.core.diagnostics.SafeAndroidLog.w("DailySatoriStartup", "News scheduling deferred", error)
            }
        }
    }

    private companion object {
        const val BACKGROUND_SERVICE_GRACE_MS = 2_000L
    }

    private fun isDiagnosticProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= 28) getProcessName() else
            File("/proc/self/cmdline").inputStream().use { stream ->
                String(stream.readBytes(), Charsets.UTF_8).trimEnd('\u0000')
            }
        return processName == "$packageName:diagnostics"
    }

}
