package com.dailysatori.ui.feature.reminder

import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.activity.compose.BackHandler
import androidx.compose.ui.res.stringResource
import com.dailysatori.R
import com.dailysatori.service.reminder.ReminderRecurrence
import com.dailysatori.ui.component.scaffold.AppScaffold
import com.dailysatori.ui.theme.*
import org.koin.androidx.compose.koinViewModel
import kotlinx.datetime.toInstant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Main-thread clicks claim the slot before launching; recomposition is not a lock. */
internal class ReminderEditorSubmissions(private val isCurrentEntry: () -> Boolean) {
    var busy by mutableStateOf(false)
        private set

    fun launch(scope: CoroutineScope, action: suspend () -> Unit) {
        if (busy || !scope.isActive || !isCurrentEntry()) return
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { action() } finally { busy = false }
        }
    }

    fun ifCurrent(action: () -> Unit) {
        if (isCurrentEntry()) action()
    }
}

@Composable
fun ReminderEditScreen(
    reminderId: String?,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
    onBatchSubmitted: (String) -> Unit,
    viewModel: ReminderViewModel = koinViewModel(),
    isCurrentEntry: () -> Boolean = { true },
) {
    val scope = rememberCoroutineScope()
    val submissions = remember(isCurrentEntry) { ReminderEditorSubmissions(isCurrentEntry) }
    val profiles by viewModel.profiles.collectAsState()
    val ui by viewModel.state.collectAsState()
    val existing = if (reminderId == null) null else viewModel.reminders.collectAsState().value.firstOrNull { it.id == reminderId }
    val isSms = existing?.id?.startsWith("sms:") == true
    var editor by remember(existing?.id) { mutableStateOf(existing?.let(ReminderEditorState::from) ?: ReminderEditorState.createDefault()) }
    var deadlineText by remember(existing?.id) { mutableStateOf(existing?.deadlineAt?.let { com.dailysatori.ui.feature.settings.sms.formatSmsTime(it) }.orEmpty()) }
    val parsedDeadline = if (!isSms || deadlineText.isBlank()) null else runCatching {
        kotlinx.datetime.LocalDateTime.parse(deadlineText.trim().replace(' ', 'T')).toInstant(kotlinx.datetime.TimeZone.currentSystemDefault())
    }.getOrNull()
    val deadlineValid = !isSms || deadlineText.isBlank() && existing?.deadlineAt == null || parsedDeadline?.let { it > kotlinx.datetime.Clock.System.now() } == true
    var showDiscardDialog by remember { mutableStateOf(false) }
    val batch = ui.aiParse.batch
    val hasUnsavedBatch = batch?.items?.values?.any { it.saveStatus != BatchSaveStatus.SAVED } == true
    val leave = { submissions.ifCurrent(onBack) }
    val requestBack = { if (hasUnsavedBatch) showDiscardDialog = true else leave() }
    BackHandler(enabled = hasUnsavedBatch, onBack = requestBack)
    val canSave = (reminderId == null || existing != null) && editor.canSave && deadlineValid
    val save = {
        submissions.launch(scope) {
            if (!canSave) return@launch
            val submitted = editor.copy(deadlineAt = parsedDeadline)
            editor = submitted.copy(saving = true)
            viewModel.saveEditor(existing, submitted) { id, next ->
                editor = next
                if (id != null) submissions.ifCurrent { onSaved(id) }
            }?.join()
        }
    }
    AppScaffold(
        title = if (existing == null) "新建提醒" else "编辑提醒",
        onBack = requestBack,
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column(Modifier.fillMaxWidth()) {
                    HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
                    if (batch == null || isSms) {
                        Button(onClick = save, enabled = canSave && !submissions.busy, modifier = Modifier.fillMaxWidth().padding(Spacing.m)) {
                            Text(if (editor.saving) "保存中…" else "保存提醒")
                        }
                    } else {
                        val savingBatch = batch.items.values.any { it.saveStatus == BatchSaveStatus.SAVING }
                        Button(
                            onClick = { submissions.launch(scope) { viewModel.saveSelectedBatch(leave)?.join() } },
                            enabled = batch.saveableCount > 0 && !savingBatch && !submissions.busy,
                            modifier = Modifier.fillMaxWidth().padding(Spacing.m),
                        ) {
                            Text(stringResource(R.string.reminder_batch_save_selected, batch.saveableCount))
                        }
                    }
                }
            }
        },
    ) { modifier ->
        LazyColumn(
            modifier = modifier.fillMaxSize().performanceContent(PerformanceResult.OK.takeIf { reminderId == null || existing != null }),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(Spacing.m),
            verticalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            if (!isSms) item {
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(Radius.card),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(BorderWidth.xs, MaterialTheme.colorScheme.outline),
                ) {
                    Column(Modifier.padding(Spacing.m), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                        Text("提醒我什么", style = MaterialTheme.typography.titleMedium.editorial())
                        OutlinedTextField(
                            value = ui.aiParse.prompt,
                            onValueChange = viewModel::onAiPromptChanged,
                            placeholder = { Text("例如：每年 9 月 2 日晚上 8 点提醒我充值") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                onClick = {
                                    submissions.launch(scope) {
                                        viewModel.submitReminderAiBatch(ui.aiParse.prompt)?.let { id ->
                                            submissions.ifCurrent { onBatchSubmitted(id) }
                                        }
                                    }
                                },
                                enabled = ui.aiParse.prompt.isNotBlank() && !ui.aiParse.isInterpreting && !submissions.busy,
                            ) {
                                Text(if (ui.aiParse.isInterpreting) "提交中…" else "AI 解析")
                            }
                        }
                        ui.aiParse.error?.let { Text(stringResource(R.string.reminder_batch_parse_incomplete, batchErrorText(it)), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
            batch?.let { preview ->
                item {
                    ReminderBatchPreview(
                        batch = preview,
                        profiles = profiles,
                        onToggleItem = viewModel::toggleBatchItem,
                        onRemoveItem = viewModel::removeBatchItem,
                        onConfirmItem = viewModel::confirmBatchItem,
                        onUpdateItem = viewModel::updateBatchItem,
                    )
                }
            }
            item {
                if (isSms) {
                    val i18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                        OutlinedTextField(editor.content, onValueChange = { editor = editor.copy(content = it) }, label = { Text(i18n.t("sms.task_title")) }, modifier = Modifier.fillMaxWidth())
                        ReminderNotesField(editor.notes) { editor = editor.copy(notes = it) }
                        OutlinedTextField(deadlineText, onValueChange = { deadlineText = it }, label = { Text(i18n.t("sms.deadline")) }, modifier = Modifier.fillMaxWidth())
                        Text(i18n.t("sms.time_hint"), style = MaterialTheme.typography.bodySmall)
                        Text(i18n.t("sms.behavior"), style = MaterialTheme.typography.bodyMedium)
                        existing?.id?.let { SmsReminderSourcePanel(it) }
                    }
                } else {
                ReminderEditorForm(
                    state = editor.toFormState(existing?.id ?: "new-reminder"),
                    profiles = profiles,
                    onChange = { updated -> editor = editor.applyFormState(updated) },
                    leapDayFallbackChosen = editor.leapDayFallbackChosen,
                    onLeapDayPolicySelected = { policy ->
                        val yearly = editor.recurrence as? ReminderRecurrence.Yearly
                        if (yearly != null) editor = editor.copy(recurrence = yearly.copy(leapDayPolicy = policy), leapDayFallbackChosen = true)
                    },
                )
                }
            }
            editor.validationMessage?.let { message -> item { Text(message, color = MaterialTheme.colorScheme.error) } }
            editor.notice?.let { notice -> item { Text(notice, color = MaterialTheme.colorScheme.error) } }
        }
    }
    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(stringResource(R.string.reminder_batch_discard_title)) },
            text = { Text(stringResource(R.string.reminder_batch_discard_message)) },
            confirmButton = {
                TextButton(onClick = leave) { Text(stringResource(R.string.reminder_batch_discard_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardDialog = false }) { Text(stringResource(R.string.reminder_batch_discard_cancel)) }
            },
        )
    }
}
