package com.dailysatori.ui.feature.diary

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.imeNestedScroll
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.MicNone
import androidx.compose.ui.res.stringResource
import com.dailysatori.R
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.dailysatori.core.recording.DiaryRecordingState
import com.dailysatori.service.diary.DiaryAssistantFallbackRequiredException
import com.dailysatori.service.diary.DiaryAssistantService
import com.dailysatori.service.diary.DiaryPolishedTranscript
import com.dailysatori.service.diary.adoptDiaryPolishVersion
import com.dailysatori.service.diary.DiaryTagDraft
import com.dailysatori.service.diary.DiaryTagHistory
import com.dailysatori.service.diary.DiaryTagResult
import com.dailysatori.service.diary.DiaryTagState
import com.dailysatori.service.diary.DiaryTagVocabulary
import com.dailysatori.service.diary.diaryTagFingerprint
import com.dailysatori.service.diary.parseDiaryTags
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.Diary_record as Diary
import com.dailysatori.shared.db.Diary_attachment
import com.dailysatori.ui.theme.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private data class DiaryEditorColors(
    val sheet: androidx.compose.ui.graphics.Color,
    val text: androidx.compose.ui.graphics.Color,
    val muted: androidx.compose.ui.graphics.Color,
    val line: androidx.compose.ui.graphics.Color,
    val chip: androidx.compose.ui.graphics.Color,
    val primary: androidx.compose.ui.graphics.Color,
    val primarySoft: androidx.compose.ui.graphics.Color,
)

@Composable
private fun diaryEditorColors(): DiaryEditorColors = DiaryEditorColors(
    sheet = MaterialTheme.colorScheme.surface,
    text = MaterialTheme.colorScheme.onSurface,
    muted = MaterialTheme.colorScheme.onSurfaceVariant,
    line = MaterialTheme.colorScheme.outline,
    chip = MaterialTheme.colorScheme.surfaceContainer,
    primary = MaterialTheme.colorScheme.primary,
    primarySoft = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
)

private fun sanitizeNull(value: String?): String {
    if (value == null || value == "null") return ""
    return value
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiaryEditorSheet(
    onDismiss: () -> Unit,
    restoredDraft: DiaryEditorDraft? = null,
    onDraftChanged: (DiaryEditorDraft) -> Unit = {},
    onSave: (content: String, tags: String?, mood: String?, images: String?, tagDraft: DiaryTagDraft,
        polishedTranscripts: Map<Long, DiaryPolishedTranscript>?) -> Unit,
    existingDiary: Diary? = null,
    recordingState: DiaryRecordingState? = null,
    onPauseResumeRecording: () -> Unit = {},
    onStopRecording: () -> Unit = {},
    attachments: List<Diary_attachment> = emptyList(),
    onDeleteAttachment: (Long) -> Unit = {},
    onRetryTranscription: (Long) -> Unit = {},
    onOpenTranscriptionSettings: () -> Unit = {},
    onLoadPolishedTranscripts: suspend (Long) -> Map<Long, DiaryPolishedTranscript> = { emptyMap() },
    assistantService: DiaryAssistantService = koinInject(),
    tagVocabulary: DiaryTagVocabulary = DiaryTagVocabulary(),
    initialTagState: DiaryTagState? = null,
    onGenerateTags: suspend (String) -> DiaryTagResult = { error("AI 未配置") },
    tagStatus: String? = null,
    initialTagToEdit: String? = null,
    latestTags: List<String>? = null,
    onCaptureIdea: ((content: String, tags: String?, mood: String?, images: String?, tagDraft: DiaryTagDraft,
        polishedTranscripts: Map<Long, DiaryPolishedTranscript>?) -> Unit)? = null,
    continuationRootId: Long? = null,
    onSaveContinuation: ((content: String, mood: String?, images: String?,
        polishedTranscripts: Map<Long, DiaryPolishedTranscript>?) -> Unit)? = null,
    onStartRecording: ((DiaryContinuationDraftSnapshot) -> Unit)? = null,
    isSaving: Boolean = false,
) {
    val context = LocalContext.current
    val editorColors = diaryEditorColors()
    val isContinuation = continuationRootId != null
    val showRecording = isContinuation && onStartRecording != null

    var content by remember(existingDiary?.id ?: continuationRootId) {
        val rawText = existingDiary?.content.orEmpty()
        mutableStateOf(TextFieldValue(restoredDraft?.body ?: filterDisplayableDiaryContent(rawText)))
    }
    val editorScrollState = rememberScrollState()
    var showMediaPicker by remember { mutableStateOf(false) }
    var showTagEditor by remember { mutableStateOf(initialTagToEdit != null) }
    var tagToEdit by remember { mutableStateOf(initialTagToEdit) }
    var showTagEntry by remember { mutableStateOf(true) }
    var showMoodEditor by remember { mutableStateOf(false) }
    var showMoreFormats by remember { mutableStateOf(false) }
    var attachmentToDelete by remember { mutableStateOf<Diary_attachment?>(null) }
    var tagsText by remember(existingDiary?.id) {
        mutableStateOf(restoredDraft?.tags?.tags?.joinToString(",") ?: parseDiaryTags(existingDiary?.tags).map(tagVocabulary::canonical).distinct().joinToString(","))
    }
    var tagHistory by remember(existingDiary?.id) {
        mutableStateOf(DiaryTagHistory(restoredDraft?.tags ?: DiaryTagDraft.from(existingDiary?.tags, initialTagState, existingDiary?.content.orEmpty(), tagVocabulary)))
    }
    val tagDraft = tagHistory.current
    LaunchedEffect(initialTagState, tagVocabulary.aliases, latestTags) {
        if (!tagHistory.current.edited && !tagHistory.canUndo && initialTagState != null) {
            val value = latestTags?.joinToString(",") ?: existingDiary?.tags
            tagHistory = DiaryTagHistory(DiaryTagDraft.from(value, initialTagState, existingDiary?.content.orEmpty(), tagVocabulary))
            tagsText = tagHistory.current.tags.joinToString(",")
        }
    }
    fun changeTags(next: DiaryTagDraft) {
        tagHistory = tagHistory.change(next)
        tagsText = next.tags.joinToString(",")
    }
    fun undoTags() {
        tagHistory = tagHistory.undo()
        tagsText = tagHistory.current.tags.joinToString(",")
    }
    var moodText by remember(existingDiary) { mutableStateOf(restoredDraft?.mood ?: sanitizeNull(existingDiary?.mood)) }
    val undoStack = remember { mutableStateListOf<TextFieldValue>() }
    val redoStack = remember { mutableStateListOf<TextFieldValue>() }
    var polishedTranscripts by remember(existingDiary?.id) { mutableStateOf(emptyMap<Long, DiaryPolishedTranscript>()) }
    var savedPolish by remember(existingDiary?.id) { mutableStateOf(emptyMap<Long, DiaryPolishedTranscript>()) }
    var polishVersionsLoaded by remember(existingDiary?.id) { mutableStateOf(existingDiary == null) }
    var polishVersionsFailed by remember(existingDiary?.id) { mutableStateOf(false) }
    val polishUndoStack = remember { mutableStateListOf<Map<Long, DiaryPolishedTranscript>>() }
    val polishRedoStack = remember { mutableStateListOf<Map<Long, DiaryPolishedTranscript>>() }
    var polishRequest by remember { mutableStateOf<DiaryTranscriptPolishRequest?>(null) }
    LaunchedEffect(existingDiary?.id) {
        existingDiary?.id?.let { id ->
            try {
                savedPolish = onLoadPolishedTranscripts(id)
                polishedTranscripts = restoredDraft?.polish ?: savedPolish
                polishVersionsLoaded = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                polishVersionsFailed = true
            }
        }
    }
    val assistantCache = remember { DiaryAssistantSessionCache() }
    val assistantRequestGate = remember { DiaryAssistantRequestGate() }
    val assistantScope = rememberCoroutineScope()
    var assistantJob by remember { mutableStateOf<Job?>(null) }
    var pendingPastedUrl by remember { mutableStateOf<String?>(null) }
    var assistantPreview by remember { mutableStateOf<DiaryAssistantPreviewState?>(null) }
    val images = remember(existingDiary) {
        val existingImages = com.dailysatori.service.diary.parseDiaryImagePaths(existingDiary?.images)
        mutableStateListOf<String>().apply { addAll(restoredDraft?.images ?: existingImages) }
    }

    val originalImages = remember(existingDiary?.images) { com.dailysatori.service.diary.parseDiaryImagePaths(existingDiary?.images) }
    val originalBody = remember(existingDiary?.id) { filterDisplayableDiaryContent(existingDiary?.content.orEmpty()) }
    val draft = DiaryEditorDraft(
        content.text.takeIf { it != originalBody },
        moodText.takeIf { it != sanitizeNull(existingDiary?.mood) },
        images.toList().takeIf { it != originalImages },
        tagDraft.takeIf { it.edited },
        if (polishVersionsLoaded) polishedTranscripts.takeIf { it != savedPolish } else restoredDraft?.polish,
    )
    var checkpointed by remember { mutableStateOf(restoredDraft) }
    LaunchedEffect(draft) {
        if ((draft.dirty || checkpointed != null) && draft != checkpointed) {
            onDraftChanged(draft)
            checkpointed = draft
        }
    }
    var confirmExit by remember { mutableStateOf(false) }
    val requestExit: () -> Unit = {
        if (!isSaving) {
            if (draft.dirty) confirmExit = true else onDismiss()
        }
    }

    LaunchedEffect(content.text, content.selection) {
        if (content.selection.collapsed && content.selection.end == content.text.length) {
            withFrameNanos { }
            editorScrollState.scrollTo(editorScrollState.maxValue)
        }
    }

    val assistantTaskActive = assistantJob?.isActive == true
    val canUseAssistant = !assistantTaskActive && !content.selection.collapsed &&
        content.text.substring(content.selection.min, content.selection.max).isNotBlank()

    fun pushUndo() {
        if (undoStack.size >= 50) {
            undoStack.removeAt(0)
            polishUndoStack.removeAt(0)
        }
        undoStack.add(content)
        polishUndoStack.add(polishedTranscripts)
        redoStack.clear()
        polishRedoStack.clear()
    }

    fun assistantSnapshot(): DiaryAssistantSelectionSnapshot {
        val selection = TextRange(content.selection.min, content.selection.max)
        return DiaryAssistantSelectionSnapshot(
            text = content.text,
            selection = selection,
            selectedText = content.text.substring(selection.start, selection.end),
        )
    }

    fun cancelAssistantPreview() {
        assistantRequestGate.invalidate()
        assistantJob?.cancel()
        assistantJob = null
        assistantPreview = null
    }

    fun startAssistant(
        snapshot: DiaryAssistantSelectionSnapshot,
        url: String? = null,
        allowModelKnowledgeFallback: Boolean = false,
        forceRefresh: Boolean = false,
    ) {
        polishRequest = null
        assistantRequestGate.invalidate()
        assistantJob?.cancel()
        assistantJob = null
        val requestGeneration = assistantRequestGate.begin()
        assistantPreview = DiaryAssistantPreviewState.Loading(snapshot, url, allowModelKnowledgeFallback)
        val nextJob = assistantScope.launch(start = CoroutineStart.LAZY) {
            val runningJob = coroutineContext[Job]
            try {
                val cached = assistantCache.resultFor(url, forceRefresh)
                val result = cached ?: assistantService.run(
                    snapshot.toDiaryAssistantRequest(url, allowModelKnowledgeFallback),
                )
                if (!assistantRequestGate.isCurrent(requestGeneration) || assistantJob !== runningJob) return@launch
                if (url != null && cached == null) assistantCache[url] = result
                assistantPreview = DiaryAssistantPreviewState.Ready(
                    snapshot, url, allowModelKnowledgeFallback, result, result.content,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: DiaryAssistantFallbackRequiredException) {
                if (assistantRequestGate.isCurrent(requestGeneration) && assistantJob === runningJob) {
                    assistantPreview = DiaryAssistantPreviewState.FallbackConsent(snapshot, url)
                }
            } catch (error: Exception) {
                if (assistantRequestGate.isCurrent(requestGeneration) && assistantJob === runningJob) {
                    assistantPreview = diaryAssistantFailurePreview(
                        snapshot,
                        url,
                        allowModelKnowledgeFallback,
                        error,
                    )
                }
            } finally {
                if (assistantJob === runningJob) assistantJob = null
            }
        }
        assistantJob = nextJob
        nextJob.start()
    }

    fun insertAssistantPreview() {
        val ready = assistantPreview as? DiaryAssistantPreviewState.Ready ?: return
        val updated = insertDiaryAssistantResult(content, ready.snapshot, ready.draft)
        pushUndo()
        content = updated
        cancelAssistantPreview()
    }

    fun replaceAssistantPreview() {
        val ready = assistantPreview as? DiaryAssistantPreviewState.Ready ?: return
        if (!canReplaceDiaryAssistantSelection(content, ready.snapshot)) return
        val updated = replaceDiaryAssistantSelection(content, ready.snapshot, ready.draft)
        pushUndo()
        content = updated
        cancelAssistantPreview()
    }

    DisposableEffect(Unit) {
        onDispose {
            assistantRequestGate.invalidate()
            assistantJob?.cancel()
            assistantJob = null
            assistantCache.clear()
        }
    }

    fun performUndo() {
        if (undoStack.isNotEmpty()) {
            redoStack.add(content)
            polishRedoStack.add(polishedTranscripts)
            content = undoStack.removeAt(undoStack.lastIndex)
            polishedTranscripts = restoreDiaryPolishHistory(polishedTranscripts,
                polishUndoStack.removeAt(polishUndoStack.lastIndex))
        }
    }

    fun performRedo() {
        if (redoStack.isNotEmpty()) {
            undoStack.add(content)
            polishUndoStack.add(polishedTranscripts)
            content = redoStack.removeAt(redoStack.lastIndex)
            polishedTranscripts = restoreDiaryPolishHistory(polishedTranscripts,
                polishRedoStack.removeAt(polishRedoStack.lastIndex))
        }
    }

    fun insertFormat(prefix: String, suffix: String = "") {
        pushUndo()
        val text = content.text
        val sel = content.selection
        val selected = text.substring(sel.start, sel.end)
        val replacement = prefix + selected + suffix
        val newText = text.substring(0, sel.start) + replacement + text.substring(sel.end)
        val cursorPos = sel.start + replacement.length
        content = content.copy(text = newText, selection = TextRange(cursorPos))
    }

    fun insertLineStart(prefix: String) {
        pushUndo()
        val text = content.text
        val cursorPos = content.selection.start
        val lineStart = text.lastIndexOf('\n', cursorPos - 1) + 1
        val newText = text.substring(0, lineStart) + prefix + text.substring(lineStart)
        val newCursor = cursorPos + prefix.length
        content = content.copy(text = newText, selection = TextRange(newCursor))
    }

    fun insertBlock(block: String) {
        pushUndo()
        val text = content.text
        val prefix = when {
            text.isBlank() -> ""
            text.endsWith("\n\n") -> ""
            text.endsWith("\n") -> "\n"
            else -> "\n\n"
        }
        val inserted = "$prefix$block\n"
        content = content.copy(
            text = text + inserted,
            selection = TextRange(text.length + inserted.length),
        )
    }

    val mediaImportFailedMsg = koinInject<I18nService>().t("diary.media_import_failed")

    fun saveMedia(uri: Uri, ext: String) {
        try {
            val mimeType = context.contentResolver.getType(uri)
            val actualExt = when {
                mimeType?.startsWith("video/") == true -> ".mp4"
                mimeType?.startsWith("image/") == true -> ".${ext.ifBlank { "jpg" }}"
                ext.isNotBlank() -> ext
                else -> ".jpg"
            }
            val fileName = "diary_${UUID.randomUUID()}$actualExt"
            val diaryImagesDir = File(context.filesDir, "DailySatori/diary_images").apply { mkdirs() }
            val destFile = File(diaryImagesDir, fileName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output -> input.copyTo(output) }
            }
            images.add("diary_images/$fileName")
        } catch (e: Exception) {
            com.dailysatori.core.diagnostics.SafeAndroidLog.w("DiaryEditorSheet", "Failed to save picked media", e)
            android.widget.Toast.makeText(context, mediaImportFailedMsg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    val tempPhotoUri = remember {
        val dir = File(context.filesDir, "DailySatori/diary_images").apply { mkdirs() }
        val file = File(dir, "temp_photo_${UUID.randomUUID()}.jpg")
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success -> if (success) saveMedia(tempPhotoUri, ".jpg") }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents(),
    ) { uris: List<Uri> -> uris.forEach { uri -> saveMedia(uri, "") } }

    if (showMediaPicker) {
        AlertDialog(
            onDismissRequest = { showMediaPicker = false },
            shape = RoundedCornerShape(Radius.xl),
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 0.dp,
            iconContentColor = MaterialTheme.colorScheme.primary,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("添加媒体") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                    MediaPickerButton("拍照") {
                        showMediaPicker = false; cameraLauncher.launch(tempPhotoUri)
                    }
                    MediaPickerButton("从相册选择") {
                        showMediaPicker = false; galleryLauncher.launch("image/*")
                    }
                    if (showRecording && (recordingState == null || recordingState is DiaryRecordingState.Idle)) {
                        MediaPickerButton(stringResource(R.string.diary_feed_record_voice)) {
                            showMediaPicker = false
                            onStartRecording?.invoke(
                                DiaryContinuationDraftSnapshot(
                                    content = content.text,
                                    mood = moodText.ifBlank { null },
                                    images = com.dailysatori.service.diary.encodeDiaryImagePaths(images),
                                    polishedTranscripts = polishedTranscripts.takeIf { polishVersionsLoaded },
                                ),
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showMediaPicker = false }) { Text("取消") }
            },
        )
    }

    if (showTagEditor) {
        DiaryTagEditorDialog(
            draft = tagDraft,
            content = content.text,
            vocabulary = tagVocabulary,
            onChange = ::changeTags,
            onGenerate = onGenerateTags,
            initialSelection = tagToEdit,
            canUndo = tagHistory.canUndo,
            onUndo = ::undoTags,
            onDismiss = { showTagEditor = false },
        )
    }

    if (showMoodEditor) {
        DiaryTextEditDialog(
            title = "编辑心情",
            value = moodText,
            placeholder = "例如：平静",
            onValueChange = { moodText = it },
            onDismiss = { showMoodEditor = false },
        )
    }

    attachmentToDelete?.let { attachment ->
        AlertDialog(
            onDismissRequest = { attachmentToDelete = null },
            title = { Text(if (attachment.kind == "audio") "删除录音" else "删除附件") },
            text = { Text("删除后无法恢复，确定继续吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteAttachment(attachment.id)
                        attachmentToDelete = null
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { attachmentToDelete = null }) { Text("取消") }
            },
        )
    }

    Dialog(
        onDismissRequest = requestExit,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        if (confirmExit) AlertDialog(
            onDismissRequest = { confirmExit = false },
            title = { Text("放弃未保存的改动？") },
            text = { Text("已保存的日记不会改变。") },
            confirmButton = { TextButton(onClick = onDismiss) { Text("放弃改动") } },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("继续写") } },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.36f))
                .padding(horizontal = Spacing.s),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .padding(bottom = Spacing.s),
                shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
                color = editorColors.sheet,
                border = androidx.compose.foundation.BorderStroke(BorderWidth.xs, editorColors.line),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.m, vertical = Spacing.s),
                ) {
                    val canSave = canSaveDiaryEntry(
                        isContinuation = isContinuation,
                        content = content.text,
                        hasImages = images.isNotEmpty(),
                        isSaving = isSaving,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = requestExit) {
                            Text("取消", color = editorColors.primary, maxLines = 1, softWrap = false)
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            enabled = canSave,
                            onClick = {
                                if (isContinuation && onSaveContinuation != null) {
                                    onSaveContinuation(
                                        content.text,
                                        moodText.ifBlank { null },
                                        com.dailysatori.service.diary.encodeDiaryImagePaths(images),
                                        polishedTranscripts.takeIf { polishVersionsLoaded },
                                    )
                                } else {
                                    onSave(
                                        content.text,
                                        tagsText.ifBlank { null },
                                        moodText.ifBlank { null },
                                        com.dailysatori.service.diary.encodeDiaryImagePaths(images),
                                        tagDraft,
                                        polishedTranscripts.takeIf { polishVersionsLoaded },
                                    )
                                }
                            },
                        ) {
                            Text("保存", maxLines = 1, softWrap = false,
                                color = if (canSave) editorColors.primary else editorColors.muted.copy(alpha = 0.44f))
                        }
                        com.dailysatori.ui.component.appbar.AssistantTopBarAction()
                    }
                    DiaryEditorMetaRow(
                        dateText = diaryEditorDateText(existingDiary, continuationRootId),
                        mood = moodText,
                        colors = editorColors,
                        onMood = { showMoodEditor = true },
                        captureIdea = {
                        if (onCaptureIdea != null && !isContinuation) {
                            TextButton(
                                enabled = canSave,
                                onClick = {
                                    onCaptureIdea(
                                        content.text,
                                        tagsText.ifBlank { null },
                                        moodText.ifBlank { null },
                                        com.dailysatori.service.diary.encodeDiaryImagePaths(images),
                                        tagDraft,
                                        polishedTranscripts.takeIf { polishVersionsLoaded },
                                    )
                                },
                            ) {
                                Text("收为点子", maxLines = 1, softWrap = false,
                                    color = if (canSave) editorColors.primary else editorColors.muted.copy(alpha = 0.44f))
                            }
                        }
                        },
                        onStartRecording = if (showRecording && (recordingState == null || recordingState is DiaryRecordingState.Idle)) {
                            {
                                onStartRecording?.invoke(
                                    DiaryContinuationDraftSnapshot(
                                        content = content.text,
                                        mood = moodText.ifBlank { null },
                                        images = com.dailysatori.service.diary.encodeDiaryImagePaths(images),
                                        polishedTranscripts = polishedTranscripts.takeIf { polishVersionsLoaded },
                                    ),
                                )
                            }
                        } else null,
                    )
                    recordingState?.let {
                        DiaryRecordingControls(
                            state = it,
                            onPauseResume = onPauseResumeRecording,
                            onStop = onStopRecording,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    DiaryAttachmentList(
                        attachments = attachments,
                        onDelete = { attachmentToDelete = it },
                        onRetryTranscription = onRetryTranscription,
                        onOpenTranscript = if (polishVersionsLoaded) { attachment, generate ->
                            cancelAssistantPreview()
                            polishRequest = DiaryTranscriptPolishRequest(attachment.id, attachment.transcript,
                                diaryTranscriptPolishSnapshot(content, attachment.transcript, polishedTranscripts[attachment.id]), generate)
                        } else null,
                    )
                    if (polishVersionsFailed) {
                        val i18n: I18nService = koinInject()
                        Text(i18n.t("diary_polish.load_failed"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error)
                    }
                    Spacer(modifier = Modifier.height(Spacing.s))
                    DiaryAssistantEditorViewport {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .padding(vertical = Spacing.s),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(editorScrollState)
                                    .imeNestedScroll(),
                                verticalArrangement = Arrangement.spacedBy(Spacing.s),
                            ) {
                                DiaryImageRow(images = images, onRemove = { images.remove(it) })
                                pendingPastedUrl?.let { url ->
                                    DiaryPastedUrlPrompt(
                                        url = url,
                                        enabled = !assistantTaskActive,
                                        onExtractConfirmed = {
                                            pendingPastedUrl = null
                                            startAssistant(assistantSnapshot(), url)
                                        },
                                        onDismiss = { pendingPastedUrl = null },
                                    )
                                }
                                BasicTextField(
                                    value = content,
                                    onValueChange = { updated ->
                                        val pastedUrl = detectNewlyPastedDiaryUrl(content.text, updated.text)
                                        pushUndo()
                                        content = updated
                                        if (pastedUrl != null) pendingPastedUrl = pastedUrl
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 260.dp),
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = editorColors.text),
                                    cursorBrush = SolidColor(editorColors.primary),
                                    decorationBox = { innerTextField ->
                                        if (content.text.isEmpty()) {
                                            Text("写点东西...", style = MaterialTheme.typography.bodyMedium, color = editorColors.muted.copy(alpha = 0.62f))
                                        }
                                        innerTextField()
                                    },
                                )
                                if (!isContinuation) {
                                    DiaryEditorTagRow(
                                        tagsText = tagsText,
                                        showAddEntry = showTagEntry,
                                        colors = editorColors,
                                        onAddTag = { tagToEdit = null; showTagEditor = true },
                                        onEditTag = { tagToEdit = it; showTagEditor = true },
                                        onRemoveTag = { changeTags(tagDraft.remove(it)) },
                                    )
                                    val tagStatusKey = when (tagStatus) {
                                        "queued", "running", "retrying" -> "diary_tags.$tagStatus"
                                        "failed" -> "diary_tags.failed_status"
                                        else -> null
                                    }
                                    if (tagStatusKey != null) {
                                        val i18n: I18nService = koinInject()
                                        Text(i18n.t(tagStatusKey), style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }

                        polishRequest?.let { request ->
                            val currentSource = attachments.firstOrNull { it.id == request.attachmentId }
                            val canApply = currentSource?.transcript == request.original &&
                                canReplaceDiaryAssistantSelection(content, request.snapshot)
                            key(request) {
                                DiaryTranscriptPolishPreview(
                                    request = request,
                                    applied = polishedTranscripts[request.attachmentId]?.takeIf { it.original == request.original },
                                    onFeedbackChange = { versionId, feedback ->
                                        polishedTranscripts[request.attachmentId]?.let { version ->
                                            if (version.original == request.original) polishedTranscripts = polishedTranscripts +
                                                (request.attachmentId to version.withFeedback(versionId, feedback))
                                        }
                                    },
                                    canApply = canApply,
                                    onClose = { polishRequest = null },
                                    onOpenSettings = { polishRequest = null; onOpenTranscriptionSettings() },
                                    onApply = { draft ->
                                        if (canApply) {
                                            pushUndo()
                                            content = replaceDiaryAssistantSelection(content, request.snapshot, draft)
                                            polishedTranscripts = polishedTranscripts +
                                                (request.attachmentId to adoptDiaryPolishVersion(request.original, draft,
                                                    polishedTranscripts[request.attachmentId]))
                                            polishRequest = null
                                        }
                                    },
                                )
                            }
                        }
                        assistantPreview?.let { preview ->
                            DiaryAssistantPreviewSheet(
                                state = preview,
                                canReplaceSelection = canReplaceDiaryAssistantSelection(content, preview.snapshot),
                                onDraftChange = { draft ->
                                    val ready = assistantPreview as? DiaryAssistantPreviewState.Ready
                                    if (ready != null) assistantPreview = ready.copy(draft = draft)
                                },
                                onRetry = {
                                    startAssistant(
                                        preview.snapshot,
                                        preview.url,
                                        preview.allowFallbackForRetry(),
                                        forceRefresh = true,
                                    )
                                },
                                onAllowFallback = { startAssistant(preview.snapshot, preview.url, true) },
                                onOpenAiSettings = {
                                    cancelAssistantPreview()
                                    onOpenTranscriptionSettings()
                                },
                                onCancel = { cancelAssistantPreview() },
                                onInsert = { insertAssistantPreview() },
                                onReplace = { replaceAssistantPreview() },
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(Spacing.xs))

                    Box(modifier = Modifier.navigationBarsPadding().imePadding()) {
                        DiaryEditorToolbar(
                            onTitle = { insertLineStart("# ") },
                            onOrderedList = { insertLineStart("1. ") },
                            onUnorderedList = { insertLineStart("- ") },
                            onMedia = { showMediaPicker = true },
                            onTags = { showTagEntry = true },
                            onMood = { showMoodEditor = true },
                            onAssistant = { startAssistant(assistantSnapshot()) },
                            onUndo = { performUndo() },
                            onRedo = { performRedo() },
                            onMore = { showMoreFormats = !showMoreFormats },
                            canUndo = undoStack.isNotEmpty(),
                            canRedo = redoStack.isNotEmpty(),
                            canUseAssistant = canUseAssistant,
                        )
                        DiaryMoreFormatMenu(
                            expanded = showMoreFormats,
                            onDismiss = { showMoreFormats = false },
                            onBold = { insertFormat("**", "**"); showMoreFormats = false },
                            onItalic = { insertFormat("*", "*"); showMoreFormats = false },
                            onQuote = { insertLineStart("> "); showMoreFormats = false },
                            onTaskList = { insertLineStart("- [ ] "); showMoreFormats = false },
                            onDivider = { insertBlock("---"); showMoreFormats = false },
                            onLink = { insertFormat("[", "](url)"); showMoreFormats = false },
                        )
                    }

                    Spacer(modifier = Modifier.height(Spacing.s))
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.DiaryAssistantEditorViewport(
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().weight(1f),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        content = content,
    )
}

private fun DiaryAssistantPreviewState.allowFallbackForRetry(): Boolean = when (this) {
    is DiaryAssistantPreviewState.Loading -> allowModelKnowledgeFallback
    is DiaryAssistantPreviewState.Failure -> allowModelKnowledgeFallback
    is DiaryAssistantPreviewState.Ready -> allowModelKnowledgeFallback
    is DiaryAssistantPreviewState.FallbackConsent -> false
    is DiaryAssistantPreviewState.MissingConfiguration -> false
}

@Composable
private fun DiaryPastedUrlPrompt(
    url: String,
    enabled: Boolean,
    onExtractConfirmed: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radius.m),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = url,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onDismiss) { Text("忽略") }
            TextButton(onClick = onExtractConfirmed, enabled = enabled) { Text("提取核心内容") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiaryEditorMetaRow(
    dateText: String,
    mood: String,
    colors: DiaryEditorColors,
    onMood: () -> Unit,
    onStartRecording: (() -> Unit)? = null,
    captureIdea: (@Composable () -> Unit)? = null,
) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.xs, vertical = Spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.CalendarToday,
                contentDescription = null,
                modifier = Modifier.size(IconSize.xs),
                tint = colors.muted,
            )
            Text(
                text = dateText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium,
                color = colors.muted,
            )
        }
        Surface(
            onClick = onMood,
            shape = RoundedCornerShape(Radius.circular),
            color = if (mood.isBlank()) {
                colors.chip
            } else {
                colors.primarySoft
            },
        ) {
            Text(
                text = mood.ifBlank { "心情" },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xxs),
                style = MaterialTheme.typography.labelMedium,
                color = if (mood.isBlank()) {
                    colors.muted
                } else {
                    colors.primary
                },
            )
        }
        captureIdea?.invoke()
        if (onStartRecording != null) {
            Surface(
                onClick = onStartRecording,
                shape = RoundedCornerShape(Radius.circular),
                color = colors.chip,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = Spacing.s, vertical = Spacing.xxs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
                ) {
                    Icon(
                        Icons.Default.MicNone,
                        contentDescription = stringResource(R.string.diary_feed_record_voice),
                        modifier = Modifier.size(IconSize.xs),
                        tint = colors.primary,
                    )
                    Text(
                        text = stringResource(R.string.diary_feed_record_voice),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun MediaPickerButton(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(label, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun DiaryEditorTagRow(
    tagsText: String,
    showAddEntry: Boolean,
    colors: DiaryEditorColors,
    onAddTag: () -> Unit,
    onRemoveTag: (String) -> Unit,
    onEditTag: (String) -> Unit,
) {
    val tags = parseDiaryTags(tagsText)
    if (tags.isNotEmpty() || showAddEntry) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        ) {
            if (showAddEntry) item { DiaryEditorAddTagChip(colors, onAddTag) }
            items(tags, key = { it }) { tag ->
                DiaryEditorTagChip((if (tags.firstOrNull() == tag) "★ " else "") + "#$tag", colors,
                    { onEditTag(tag) }, { onRemoveTag(tag) })
            }
        }
    }
}

@Composable
private fun DiaryEditorAddTagChip(colors: DiaryEditorColors, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.height(30.dp),
        shape = RoundedCornerShape(Radius.circular),
        color = colors.chip,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.s),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = colors.primary,
            )
            Text(
                text = "标签",
                style = MaterialTheme.typography.labelMedium,
                color = colors.primary,
            )
        }
    }
}

@Composable
private fun DiaryEditorTagChip(text: String, colors: DiaryEditorColors, onClick: () -> Unit, onRemove: () -> Unit) {
    val i18n: I18nService = koinInject()
    Surface(
        onClick = onClick,
        modifier = Modifier.height(Height.chip),
        shape = RoundedCornerShape(Radius.circular),
        color = colors.chip,
    ) {
        Row(
            modifier = Modifier.padding(start = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = colors.muted,
            )
            IconButton(onClick = onRemove, modifier = Modifier.size(IconSize.l)) {
                Icon(Icons.Default.Close, i18n.t("diary_tags.remove"), Modifier.size(IconSize.xs), tint = colors.muted)
            }
        }
    }
}

@Composable
private fun DiaryMoreFormatMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onBold: () -> Unit,
    onItalic: () -> Unit,
    onQuote: () -> Unit,
    onTaskList: () -> Unit,
    onDivider: () -> Unit,
    onLink: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(text = { Text("加粗") }, onClick = onBold)
        DropdownMenuItem(text = { Text("斜体") }, onClick = onItalic)
        DropdownMenuItem(text = { Text("引用") }, onClick = onQuote)
        DropdownMenuItem(text = { Text("任务") }, onClick = onTaskList)
        DropdownMenuItem(text = { Text("分割线") }, onClick = onDivider)
        DropdownMenuItem(text = { Text("链接") }, onClick = onLink)
    }
}

@Composable
private fun DiaryTextEditDialog(
    title: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title) },
        text = {
            OutlinedTextField(value = value, onValueChange = onValueChange, placeholder = { Text(placeholder) }, singleLine = true)
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("确定") } },
    )
}

private fun diaryEditorDateText(existingDiary: Diary?, continuationRootId: Long? = null): String {
    if (continuationRootId != null) {
        return diaryEditorHeaderTitle(existingDiary, continuationRootId)
    }
    val time = existingDiary?.created_at ?: System.currentTimeMillis()
    return SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(time))
}
