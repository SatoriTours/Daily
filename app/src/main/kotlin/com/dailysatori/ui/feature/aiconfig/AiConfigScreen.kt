package com.dailysatori.ui.feature.aiconfig

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diary.*
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.ui.component.settings.LocalSettingsGroupNavigation
import com.dailysatori.ui.component.settings.SettingsEditorMessage
import com.dailysatori.ui.component.settings.rememberSettingsEditorBack
import com.dailysatori.ui.feature.settings.speech.SPEECH_TEST_MAX_BYTES
import com.dailysatori.ui.feature.settings.speech.SpeechSettingsViewModel
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun AiConfigScreen(
    onBack: () -> Unit,
    text: AiConfigEditViewModel = koinViewModel(),
    voice: SpeechSettingsViewModel = koinViewModel(),
    i18n: I18nService = koinInject(),
) {
    val writing by text.state.collectAsStateWithLifecycle()
    val speech by voice.state.collectAsStateWithLifecycle()
    val navigation = LocalSettingsGroupNavigation.current
    var localIndex by rememberSaveable { mutableIntStateOf(0) }
    val index = navigation?.selectedIndex ?: localIndex
    val audio = index == 1
    val busy = writing.isSaving || writing.isTesting || speech.saving || speech.testing
    val back = rememberSettingsEditorBack(writing.hasChanges || speech.hasChanges, busy, {
        text.discardChanges()
        voice.discardChanges()
        onBack()
    })
    val resolver = LocalContext.current.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { voice.testConfiguration { readSpeechTestAudio(resolver, it) } }
    }
    val t: (String) -> String = { i18n.t("models.$it") }
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().performanceContent().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.xs), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = back, enabled = !busy) { Icon(Icons.AutoMirrored.Filled.ArrowBack, t("back")) }
                Text(i18n.t("settings_design.models"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge.editorial())
                TextButton(onClick = { if (audio) voice.save() else text.save() },
                    enabled = !busy && if (audio) speech.canSave else writing.canSave) { Text(t("save")) }
            }
            ModelTabs(index, listOf(i18n.t("settings_design.ai"), i18n.t("settings_design.speech")), !busy) {
                if (navigation == null) localIndex = it else navigation.onSelect(it)
            }
            key(index) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(Spacing.m),
                    verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    Hint(t(if (audio) "speech_intro" else "text_intro"))
                    if (audio && !speech.loaded || !audio && writing.isLoading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else if (audio) {
                        SpeechFields(voice, t, i18n) { picker.launch("audio/*") }
                    } else {
                        TextFields(text, t)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelTabs(index: Int, labels: List<String>, enabled: Boolean, select: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(horizontal = Spacing.m, vertical = Spacing.xs),
        shape = RoundedCornerShape(Radius.m), color = colors.surfaceVariant) {
        Row(Modifier.padding(Spacing.xs).selectableGroup()) {
            labels.forEachIndexed { i, label ->
                val active = i == index
                Surface(Modifier.weight(1f).selectable(active, enabled, Role.Tab) { select(i) },
                    shape = RoundedCornerShape(Radius.inset), color = if (active) colors.surface else colors.surfaceVariant) {
                    Box(Modifier.heightIn(min = Height.touchTarget), contentAlignment = Alignment.Center) {
                        Text(label, color = if (active) colors.primary else colors.onSurfaceVariant,
                            style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun TextFields(vm: AiConfigEditViewModel, t: (String) -> String) {
    val state by vm.state.collectAsStateWithLifecycle()
    val provider = state.selectedProvider
    if (provider == null) {
        SettingsEditorMessage(state.message ?: t("load_error"), true)
        return
    }
    val models = provider.models
    val providerName = if (provider.id == "compatible") t("text_custom") else provider.name
    val custom = provider.id == "compatible"
    FormCard {
        Selector(t("provider"), providerName, textProviders.map { if (it.id == "compatible") t("text_custom") else it.name },
            state.editable, note = customHost(state.apiAddress, provider.apiHost)) {
            vm.selectProvider(textProviders[it])
        }
        if (custom) AddressField(state.apiAddress, state.editable, t, vm::updateAddress, required = true)
        Rule()
        val name = if (state.customModelName.isNotBlank()) t("custom") else state.selectedModel?.name ?: t("custom")
        Selector(t("model"), name, models.map { it.name }, state.editable,
            state.modelId, t(if (state.online) "online" else "offline"), state.online) { vm.selectModel(models[it]) }
        Rule()
        KeyField(state.apiToken, state.savedDraft?.apiToken, state.editable, t, vm::updateApiToken)
    }
    Advanced(state.apiAddress, state.customModelName, state.selectedModel?.id, state.editable, t,
        vm::updateAddress, vm::updateCustomModelName, inlineAddress = custom)
    val warning = state.problem?.takeIf { state.hasChanges || it != "key_error" }?.let(t)
    TestAction(t(if (state.isTesting) "testing" else "test"), t("manual"), state.canTest, vm::testConnection,
        state.message ?: warning, state.isError || warning != null)
}

@Composable
private fun SpeechFields(vm: SpeechSettingsViewModel, t: (String) -> String, i18n: I18nService, pick: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val config = state.config
    val provider = speechProviders.first { it.id == config.provider }
    val custom = provider.id == "compatible"
    val local = provider.local
    val models = state.modelOptions
    val display: (String) -> String = { model ->
        if (local) when (model) {
            "zh-Hans" -> t("tinyasr_zh")
            "en" -> t("tinyasr_en")
            else -> speechModelDisplayName(model)
        } else speechModelDisplayName(model)
    }
    FormCard {
        Selector(t("provider"),
            when {
                custom -> t("speech_custom")
                local -> t("speech_local_provider")
                else -> provider.name
            },
            speechProviders.map {
                when {
                    it.id == "compatible" -> t("speech_custom")
                    it.local -> t("speech_local_provider")
                    else -> it.name
                }
            }, state.editable,
            note = if (local) t("speech_local_note") else customHost(config.apiAddress, provider.apiAddress)) {
            vm.selectProvider(speechProviders[it].id)
        }
        if (custom) AddressField(config.apiAddress, state.editable, t, vm::setAddress, required = true)
        Rule()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Selector(t("asr"), display(config.model), models.map(display),
                    state.editable, config.model,
                    if (local) t("speech_local_model_note") else provider.modelHint(config.model)) { vm.setModel(models[it]) }
            }
            if (!local && provider.id == "dashscope") {
                TextButton(
                    onClick = vm::refreshModels,
                    enabled = state.editable && !state.refreshingModels,
                ) {
                    Text(t(if (state.refreshingModels) "refreshing_models" else "refresh_models"))
                }
            }
        }
        if (!local && provider.id == "dashscope") {
            state.refreshMessage?.let { Hint(it, active = !state.refreshError, error = state.refreshError) }
        }
        if (local) {
            Rule()
            LocalModelStatus(state, vm, t, i18n)
            Rule()
            LocalPrivacySwitch(state, vm, t)
        } else {
            Rule()
            KeyField(config.apiKey, state.savedConfig?.apiKey, state.editable, t, vm::setApiKey)
        }
    }
    if (!local) {
        Advanced(config.apiAddress, config.model.takeIf { it !in models }.orEmpty(),
            config.model.takeIf { it in models } ?: models.firstOrNull().orEmpty(),
            state.editable, t, vm::setAddress, vm::setCustomModel, restricted = !provider.customModels, inlineAddress = custom)
    }
    val warning = if (state.hasChanges) config.validationError() else null
    TestAction(i18n.t(if (state.testing) "speech_test.testing" else "speech_test.button"),
        i18n.t(if (local) "speech_test.local_hint" else "speech_test.hint"), state.canTest, pick,
        state.message ?: warning, state.isError || warning != null)
}

@Composable
private fun LocalModelStatus(
    state: com.dailysatori.ui.feature.settings.speech.SpeechSettingsState,
    vm: SpeechSettingsViewModel,
    t: (String) -> String,
    i18n: I18nService,
) {
    val model = com.dailysatori.service.diary.TinyAsrCatalog.model(state.config.model)
    val totalBytes = model?.let { info ->
        info.file.compressedSize +
            com.dailysatori.service.diary.TinyAsrCatalog.vadFile.compressedSize +
            com.dailysatori.service.diary.TinyAsrCatalog.paraFile.compressedSize
    }
    Column(Modifier.fillMaxWidth().padding(vertical = Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Hint(t("speech_local_model_status"))
        if (!state.localSupported) {
            Text(t("speech_local_unsupported"), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error)
        } else {
            val status = state.localModelState
            when {
                state.localModelChecking -> Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    CircularProgressIndicator(Modifier.size(IconSize.s), strokeWidth = BorderWidth.l)
                    Text(t("speech_local_checking"), style = MaterialTheme.typography.bodyMedium)
                }
                state.localDownloading -> {
                    val progress = state.localDownloadProgress
                    val percent = progress?.let { " " + ((it.coerceIn(0f, 1f) * 100).toInt()) + "%" }.orEmpty()
                    Text(t("speech_local_downloading") + percent, style = MaterialTheme.typography.titleSmall)
                    if (progress != null) {
                        LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                status is com.dailysatori.service.diary.TinyAsrModelState.Ready ->
                    Text(t("speech_local_ready"), style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary)
                status is com.dailysatori.service.diary.TinyAsrModelState.Failed ->
                    Text(localModelErrorText(status.errorCode, t), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error)
                else -> Text(t("speech_local_not_downloaded"), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (totalBytes != null) {
                val mb = ((totalBytes + 512 * 1024) / (1024 * 1024)).toString()
                Hint(i18n.t("models.speech_local_size", mb))
            }
            if (!state.localModelChecking && !state.localDownloading && status !is com.dailysatori.service.diary.TinyAsrModelState.Ready) {
                OutlinedButton(
                    onClick = vm::downloadLocalModel,
                    enabled = state.editable,
                    modifier = Modifier.fillMaxWidth().heightIn(min = Height.touchTarget),
                    shape = RoundedCornerShape(Radius.m),
                ) {
                    Text(t(if (status is com.dailysatori.service.diary.TinyAsrModelState.Failed) "speech_local_retry" else "speech_local_download"))
                }
            }
        }
    }
}

@Composable
private fun LocalPrivacySwitch(
    state: com.dailysatori.ui.feature.settings.speech.SpeechSettingsState,
    vm: SpeechSettingsViewModel,
    t: (String) -> String,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
            Text(t("speech_local_ai_sharing"), style = MaterialTheme.typography.titleSmall)
            Hint(t("speech_local_ai_sharing_note"), active = state.localAiSharing)
        }
        Switch(
            checked = state.localAiSharing,
            onCheckedChange = vm::setLocalAiSharing,
            enabled = state.loaded && !state.saving && !state.testing && !state.localAiSharingBusy,
        )
    }
}

private fun localModelErrorText(code: String, t: (String) -> String): String = when (code) {
    com.dailysatori.service.diary.TranscriptionErrorCode.LOCAL_MODEL_DOWNLOAD_FAILED -> t("speech_local_error_download")
    com.dailysatori.service.diary.TranscriptionErrorCode.LOCAL_MODEL_CORRUPT -> t("speech_local_error_corrupt")
    com.dailysatori.service.diary.TranscriptionErrorCode.LOCAL_ENGINE_FAILED -> t("speech_local_error_engine")
    com.dailysatori.service.diary.TranscriptionErrorCode.MODEL_UNSUPPORTED -> t("speech_local_error_model")
    com.dailysatori.service.diary.TranscriptionErrorCode.LOCAL_ROUTE_UNAVAILABLE -> t("speech_local_error_route")
    else -> t("speech_local_error_generic")
}

@Composable
private fun FormCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(Radius.card),
        border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(horizontal = Spacing.m), content = content)
    }
}

@Composable
private fun Rule() = HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun Hint(value: String, active: Boolean = false, error: Boolean = false) {
    Text(value, style = MaterialTheme.typography.bodySmall,
        color = when {
            error -> MaterialTheme.colorScheme.error
            active -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        })
}

@Composable
private fun Selector(
    label: String, value: String, options: List<String>, enabled: Boolean, id: String = "",
    note: String = "", active: Boolean = false, choose: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().heightIn(min = Height.touchTarget)
            .clickable(enabled && options.isNotEmpty()) { expanded = true }.padding(vertical = Spacing.s + Spacing.xs),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                Hint(label)
                Text(value, style = MaterialTheme.typography.titleMedium)
                if (id.isNotBlank() && id != value) Hint(id)
                if (note.isNotBlank()) Hint(note, active)
            }
            if (options.isNotEmpty()) Icon(Icons.Default.KeyboardArrowDown, null)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            options.forEachIndexed { i, option ->
                DropdownMenuItem(text = { Text(option) }, onClick = { expanded = false; choose(i) })
            }
        }
    }
}

@Composable
private fun KeyField(value: String, saved: String?, enabled: Boolean, t: (String) -> String, change: (String) -> Unit) {
    Column(Modifier.padding(vertical = Spacing.s)) {
        if (value.isNotEmpty() && value == saved) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Hint(t("configured"))
                    Text("••••••••")
                }
                TextButton(enabled = enabled, onClick = { change("") }) { Text(t("replace")) }
            }
        } else {
            OutlinedTextField(value, change, Modifier.fillMaxWidth(), singleLine = true, enabled = enabled,
                label = { Text(t("key")) }, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        }
        Hint(t("key_note"))
    }
}

@Composable
private fun AddressField(
    address: String, enabled: Boolean, t: (String) -> String, change: (String) -> Unit, required: Boolean = false,
) {
    OutlinedTextField(address, change, Modifier.fillMaxWidth(), enabled = enabled, maxLines = 3,
        label = { Text(t("address") + if (required) " *" else "") },
        placeholder = { Text("https://…") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
    Hint(t(if (required && address.isBlank()) "address_error" else "reset_key"))
    if (required) Spacer(Modifier.height(Spacing.s))
}

@Composable
private fun Advanced(
    address: String, custom: String, preset: String?, enabled: Boolean, t: (String) -> String,
    changeAddress: (String) -> Unit, changeModel: (String) -> Unit, restricted: Boolean = false,
    inlineAddress: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    FormCard {
        Row(Modifier.fillMaxWidth().heightIn(min = Height.touchTarget).clickable { expanded = !expanded }
            .padding(vertical = Spacing.s), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t("advanced"), style = MaterialTheme.typography.titleSmall)
                Hint(t(if (inlineAddress) "custom" else "advanced_note"))
            }
            Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
        }
        if (expanded) {
            if (!inlineAddress) AddressField(address, enabled, t, changeAddress)
            OutlinedTextField(custom, changeModel, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
                label = { Text(t("custom")) }, placeholder = { Text(preset.orEmpty()) })
            if (restricted) Hint(t("compatible"))
            Spacer(Modifier.height(Spacing.s))
        }
    }
}

@Composable
private fun TestAction(
    label: String, note: String, enabled: Boolean, test: () -> Unit, message: String?, error: Boolean,
) {
    message?.let { SettingsEditorMessage(it, error) }
    OutlinedButton(test, Modifier.fillMaxWidth().heightIn(min = Height.touchTarget), enabled = enabled,
        shape = RoundedCornerShape(Radius.m)) { Text(label) }
    Hint(note)
}

private fun readSpeechTestAudio(resolver: ContentResolver, uri: Uri): Pair<ByteArray, String> {
    val extension = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0)?.substringAfterLast('.', "")?.lowercase() else null
    }
    require(extension in setOf("wav", "mp3", "m4a", "mp4", "aac", "ogg", "flac", "webm"))
    val bytes = resolver.openInputStream(uri)?.use { input ->
        val buffer = ByteArray(SPEECH_TEST_MAX_BYTES + 1)
        var size = 0
        while (size < buffer.size) {
            val count = input.read(buffer, size, buffer.size - size)
            if (count < 0) break
            if (count == 0) continue
            size += count
        }
        require(size in 1..SPEECH_TEST_MAX_BYTES)
        buffer.copyOf(size)
    } ?: throw java.io.IOException("Audio unavailable")
    return bytes to "test.$extension"
}
