package com.dailysatori.ui.feature.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.config.SettingKeys
import com.dailysatori.config.findProvider
import com.dailysatori.core.bookkeeping.hasNotificationListenerAccess
import com.dailysatori.data.repository.*
import com.dailysatori.service.diary.SpeechSettingsService
import com.dailysatori.service.diary.speechProviders
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.service.phone.PhoneAssistantService
import com.dailysatori.service.phone.PhoneOptions
import com.dailysatori.ui.feature.settings.contentsources.ContentSourcesSettingsViewModel
import com.dailysatori.ui.feature.settings.reminder.ReminderDeliveryAccess
import com.dailysatori.ui.feature.settings.reminder.ReminderSettingsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date

internal data class HomeSummary(
    val labels: Map<SettingsPage, String> = emptyMap(),
    val smsGranted: Boolean? = null,
    val notificationGranted: Boolean? = null,
    val smsEnabled: Boolean = false,
    val notificationEnabled: Boolean = false,
)

/** Retains the last loaded settings summary across entries while one background refresh runs. */
internal class HomeSummaryCache {
    private val _summary = MutableStateFlow<HomeSummary?>(null)
    val summary: StateFlow<HomeSummary?> = _summary.asStateFlow()
    private val lock = Any()
    private var loadJob: Job? = null
    private var pendingLoader: (suspend () -> HomeSummary)? = null

    fun refresh(scope: CoroutineScope, loader: suspend () -> HomeSummary): Job {
        val job = synchronized(lock) {
            val active = loadJob
            if (active?.isActive == true) {
                pendingLoader = loader
                return active
            }
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run(loader) }.also { loadJob = it }
        }
        job.start()
        return job
    }

    private suspend fun run(initial: suspend () -> HomeSummary) {
        val self = coroutineContext[Job]
        var loader = initial
        try {
            while (true) {
                val loaded = try {
                    loader()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val next = synchronized(lock) {
                    if (loaded != null) _summary.value = loaded
                    val pending = pendingLoader
                    pendingLoader = null
                    if (pending == null) loadJob = null
                    pending
                }
                if (next == null) return
                loader = next
            }
        } finally {
            synchronized(lock) {
                if (loadJob === self) {
                    loadJob = null
                    pendingLoader = null
                }
            }
        }
    }
}

internal fun ReminderDeliveryAccess.problem(): String? = when {
    !notificationsAllowed -> "notify_missing"
    !exactAlarmsAllowed -> "time_missing"
    disabledChannelIds.isNotEmpty() -> "channel_missing"
    else -> null
}

internal fun PhoneOptions.purposeKey(source: String): String? = when {
    !enabled -> null
    todos && ledger -> "${source}_both"
    todos -> "${source}_todo"
    ledger -> "${source}_ledger"
    else -> "no_uses"
}

private fun I18nService.intakeLabel(
    source: String, options: PhoneOptions, allowed: Boolean, hasSources: Boolean = true,
): String? {
    val key = options.purposeKey(source) ?: return null
    val title = t("settings_home.$source")
    return when {
        !allowed -> "$title · " + t("settings_home.access_needed")
        !hasSources -> "$title · " + t("settings_home.no_apps")
        key == "no_uses" -> "$title · " + t("settings_home.$key")
        else -> t("settings_home.$key")
    }
}

@Composable
internal fun rememberHomeSummary(
    viewModel: SettingsViewModel,
    reminders: ReminderSettingsViewModel,
    backingUp: Boolean,
    i18n: I18nService,
): HomeSummary {
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val sources = koinViewModel<ContentSourcesSettingsViewModel>()
    val summary by viewModel.homeSummary.collectAsStateWithLifecycle()
    val reader = HomeSummaryReader(
        context, i18n, sources, koinInject(), koinInject(), koinInject(),
        koinInject(), koinInject(), koinInject(), koinInject(),
    )
    LaunchedEffect(owner, viewModel) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            reminders.refreshDeliveryAccess()
            viewModel.refreshHomeSummary { reader.load() }
        }
    }
    var backupWasRunning by remember { mutableStateOf(false) }
    LaunchedEffect(backingUp) {
        if (backingUp) {
            backupWasRunning = true
        } else if (backupWasRunning) {
            backupWasRunning = false
            viewModel.refreshHomeSummary { reader.load() }
        }
    }
    return summary ?: HomeSummary()
}

private class HomeSummaryReader(
    private val context: android.content.Context,
    private val i18n: I18nService,
    private val sources: ContentSourcesSettingsViewModel,
    private val settings: SettingRepository,
    private val phone: PhoneAssistantService,
    private val tags: DiaryTagRepository,
    private val ai: AIConfigRepository,
    private val speech: SpeechSettingsService,
    private val skills: SkillConfigDataSource,
    private val mcp: McpServerRepository,
) {
    suspend fun load(): HomeSummary = with(Labels(i18n)) {
        var smsEnabled = false
        var notificationEnabled = false
        val sms = ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val notification = hasNotificationListenerAccess(context)
        label(SettingsPage.AUTHORIZATION) {
            val prefs = phone.preferences()
            smsEnabled = prefs.sms.enabled
            notificationEnabled = prefs.notification.enabled
            listOfNotNull(
                i18n.intakeLabel("notification", prefs.notification, notification, prefs.sources.isNotEmpty()),
                i18n.intakeLabel("sms", prefs.sms, sms),
            ).joinToString(" · ").ifEmpty { i18n.t("settings_home.off") }
        }
        label(SettingsPage.DIARY_TAGS) {
            val status = i18n.t(if (tags.enabled()) "settings_home.on" else "settings_home.off")
            i18n.t("settings_home.tag_count", status, tags.vocabulary().names.size)
        }
        label(SettingsPage.CONTENT_SOURCES) {
            val (news, favorites) = sources.homeCounts()
            i18n.t("settings_home.source_count", news, favorites)
        }
        label(SettingsPage.AI_CONFIG) {
            val config = ai.getDefault() ?: return@label i18n.t("settings_home.unconfigured")
            val name = findProvider(config.provider)?.name ?: "OpenAI API"
            "$name · ${config.model_name}"
        }
        label(SettingsPage.SPEECH) {
            val config = speech.load() ?: return@label i18n.t("settings_home.unconfigured")
            val name = speechProviders.find { it.id == config.provider }?.name ?: config.provider
            if (config.validationError() == null) "$name · ${config.model}" else i18n.t("settings_home.bad_config")
        }
        label(SettingsPage.SKILLS) {
            val plugins = settings.getAllKeys().count { it.startsWith("plugin_content_") }
            i18n.t("settings_home.skill_count", skills.getAll().first().size, plugins)
        }
        label(SettingsPage.MCP_SERVER) {
            i18n.t("settings_home.server_count", mcp.getAll().first().count { it.enabled == 1L })
        }
        label(SettingsPage.BACKUP_SETTINGS) {
            val time = settings.get(SettingKeys.lastBackupTime)?.toLongOrNull()
            if (time == null) i18n.t("settings_home.not_backed_up")
            else i18n.t("settings_home.last_backup", DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(time)))
        }
        HomeSummary(labels, sms, notification, smsEnabled, notificationEnabled)
    }
}

private class Labels(private val i18n: I18nService) {
    val labels = mutableMapOf<SettingsPage, String>()
    suspend fun label(page: SettingsPage, read: suspend () -> String) {
        labels[page] = try {
            read()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            i18n.t("settings_home.unavailable")
        }
    }
}
