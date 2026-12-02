package com.dailysatori.ui.feature.diary

import com.dailysatori.core.diagnostics.performanceContent
import com.dailysatori.service.diagnostics.PerformanceResult
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.runtime.saveable.rememberSaveable
import com.dailysatori.ui.component.appbar.PageAction
import com.dailysatori.ui.component.appbar.PageSearch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.MicNone
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.dailysatori.R
import com.dailysatori.ui.feature.profile.localDayTicker
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.todayIn
import com.dailysatori.shared.db.Diary_record as Diary
import com.dailysatori.ui.component.card.DiaryCard
import com.dailysatori.service.ideatopic.IdeaCaptureInput
import com.dailysatori.service.ideatopic.diaryIdeaCaptureInput
import com.dailysatori.ui.feature.ideatopic.IdeaTopicCaptureSheet
import com.dailysatori.ui.component.dialog.ConfirmDialog
import com.dailysatori.ui.component.indicator.EmptyState
import com.dailysatori.ui.component.indicator.LoadingIndicator
import com.dailysatori.ui.component.input.SearchBar
import com.dailysatori.ui.theme.*
import androidx.core.content.ContextCompat
import com.dailysatori.ui.component.scaffold.AppScaffold
import org.koin.androidx.compose.koinViewModel
import com.dailysatori.core.recording.DiaryRecordingState
import com.dailysatori.core.recording.DiaryRecordingNotification
import com.dailysatori.core.recording.DiaryRecordingOpenRequest
import java.util.TimeZone

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DiaryScreen(onMyClick: () -> Unit = {}, onTopic: (String) -> Unit = {}) {
    val tagViewModel: DiaryTagViewModel = koinViewModel()
    val tagState by tagViewModel.state.collectAsState()
    val i18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
    var showTagSettings by remember { mutableStateOf(false) }
    var capturingInput by remember { mutableStateOf<IdeaCaptureInput?>(null) }
    val viewModel: DiaryViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val today by remember { localDayTicker() }.collectAsState(initial = Clock.System.todayIn(kotlinx.datetime.TimeZone.currentSystemDefault()))
    val nowMillis = remember(today, TimeZone.getDefault().id) { System.currentTimeMillis() }
    val requestedDiaryId by DiaryRecordingOpenRequest.diaryId.collectAsState()
    var showEditor by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var editingDiary by remember(editingId) { mutableStateOf<Diary?>(null) }
    LaunchedEffect(editingId) {
        editingId?.let { id ->
            editingDiary = viewModel.getDiaryById(id)
            if (editingDiary == null) { showEditor = false; viewModel.setError("找不到这篇日记") }
        }
    }
    var editingTag by remember { mutableStateOf<String?>(null) }
    var continuationRootId by rememberSaveable { mutableStateOf<Long?>(null) }
    var continuationReplyId by rememberSaveable { mutableStateOf<Long?>(null) }
    val prepareIdeaCapture: (Diary) -> Unit = { diary ->
        viewModel.viewModelScope.launch {
            val rootId = diary.parent_diary_id ?: diary.id
            val thread = viewModel.getThreadSnapshot(rootId)
            capturingInput = thread?.let { diaryIdeaCaptureInput(it) } ?: diaryIdeaCaptureInput(diary)
        }
    }
    var pendingVoiceAction by remember { mutableStateOf<PendingVoiceRecordingAction?>(null) }
    LaunchedEffect(showEditor, editingDiary?.id) {
        tagViewModel.observeEditor(editingDiary?.id.takeIf { showEditor })
    }
    var showDeleteDialog by remember { mutableStateOf<Diary?>(null) }
    var showTagFilter by remember { mutableStateOf(false) }
    var dockExpanded by rememberSaveable { mutableStateOf(false) }
    var dockBounds by remember { mutableStateOf(Rect.Zero) }
    val dockEvent: (DiaryDockEvent) -> Unit = { event ->
        dockExpanded = DiaryDockState(dockExpanded).reduce(event, state.recordingState).expanded
    }
    LaunchedEffect(state.recordingState::class) { dockEvent(DiaryDockEvent.RecordingChanged) }
    BackHandler(enabled = state.isSearchVisible) { viewModel.toggleSearch() }
    BackHandler(enabled = dockExpanded) { dockEvent(DiaryDockEvent.Dismiss) }
    val context = LocalContext.current
    val recordingController = remember(context) { DiaryRecordingController(context) }
    var showNotificationSettingsAction by remember { mutableStateOf(false) }
    val startVoiceDiary: () -> Unit = {
        viewModel.setError(null)
        viewModel.createVoiceDiary { diaryId, attachmentId ->
            recordingController.start(diaryId, attachmentId)
        }
    }
    val startVoiceDiaryIfNotificationsVisible: () -> Unit = {
        if (DiaryRecordingNotification.canShow(context)) {
            showNotificationSettingsAction = false
            startVoiceDiary()
        } else {
            showNotificationSettingsAction = true
            viewModel.setError("录音通知已关闭，无法在后台或锁屏时提示录音状态")
        }
    }
    val startContinuationVoiceIfNotificationsVisible: (Long, Long?, DiaryContinuationDraftSnapshot?) -> Unit = { rootId, existingReplyId, draft ->
        if (DiaryRecordingNotification.canShow(context)) {
            showNotificationSettingsAction = false
            viewModel.viewModelScope.launch {
                // 若已有手写正文或图片，先持久化到该 reply，再关联录音（F4）
                val targetReplyId = if (draft != null && draft.hasContentOrMedia) {
                    val savedId = viewModel.saveReplyAndGetId(
                        rootId = rootId,
                        content = draft.content,
                        mood = draft.mood,
                        images = draft.images,
                        existingReplyId = existingReplyId,
                        polishedTranscripts = draft.polishedTranscripts,
                    )
                    if (savedId == null) {
                        return@launch
                    }
                    savedId
                } else {
                    existingReplyId
                }

                val pair = viewModel.prepareReplyRecording(rootId, targetReplyId)
                if (pair != null) {
                    continuationRootId = rootId
                    continuationReplyId = pair.first
                    showEditor = true
                    recordingController.start(pair.first, pair.second)
                }
            }
        } else {
            showNotificationSettingsAction = true
            viewModel.setError("录音通知已关闭，无法在后台或锁屏时提示录音状态")
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val microphoneGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notificationGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            grants[Manifest.permission.POST_NOTIFICATIONS] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (microphoneGranted && notificationGranted) {
            val action = pendingVoiceAction ?: PendingVoiceRecordingAction.NewDiary
            pendingVoiceAction = null
            val resolution = resolveVoiceRecordingAction(action)
            if (resolution.isContinuation) {
                startContinuationVoiceIfNotificationsVisible(
                    checkNotNull(resolution.targetRootId),
                    resolution.existingReplyId,
                    resolution.draft,
                )
            } else {
                startVoiceDiaryIfNotificationsVisible()
            }
        } else {
            pendingVoiceAction = null
            viewModel.setError("需要麦克风和通知权限才能开始语音日记")
        }
    }
    val requestVoicePermissions: () -> Unit = {
        pendingVoiceAction = PendingVoiceRecordingAction.NewDiary
        val missingPermissions = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missingPermissions.isEmpty()) startVoiceDiaryIfNotificationsVisible()
        else permissionLauncher.launch(missingPermissions.toTypedArray())
    }
    val requestContinuationVoicePermissions: (Long, Long?, DiaryContinuationDraftSnapshot?) -> Unit = { rootId, existingReplyId, draft ->
        pendingVoiceAction = PendingVoiceRecordingAction.Continuation(rootId, existingReplyId, draft)
        val missingPermissions = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missingPermissions.isEmpty()) {
            startContinuationVoiceIfNotificationsVisible(rootId, existingReplyId, draft)
        } else {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }
    }
    val diaryListState = rememberLazyListState()
    LaunchedEffect(diaryListState, state.diaries.size, state.hasMore) {
        if (state.hasMore) androidx.compose.runtime.snapshotFlow {
            val layout = diaryListState.layoutInfo
            layout.totalItemsCount > 0 && (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) >= layout.totalItemsCount - 4
        }.first { it }.also { viewModel.loadMoreDiaries() }
    }
    val newestDiaryId = state.diaries.firstOrNull()?.id
    val timeZoneId = TimeZone.getDefault().id
    val feedEntries = remember(state.diaries, timeZoneId) { buildDiaryFeedEntries(state.diaries) }
    val showMonthHeaders = state.searchQuery.isBlank() && state.selectedTag == null
    val visibleMonthKeys = remember(feedEntries, showMonthHeaders) {
        buildList {
            feedEntries.forEach { entry ->
                if (entry.showMonthHeader && showMonthHeaders) add(entry.monthKey)
                add(entry.monthKey)
            }
        }
    }
    val monthCounts = if (showMonthHeaders) state.monthCounts else remember(feedEntries) { feedEntries.groupingBy { it.monthKey }.eachCount() }
    val activeMonthKey by remember(visibleMonthKeys) {
        derivedStateOf {
            visibleMonthKeys.getOrNull(diaryListState.firstVisibleItemIndex) ?: visibleMonthKeys.firstOrNull()
        }
    }
    val isScrolled by remember {
        derivedStateOf {
            diaryListState.firstVisibleItemIndex > 0 || diaryListState.firstVisibleItemScrollOffset > 0
        }
    }
    val locale = LocalConfiguration.current.locales[0]
    val fallbackMonthKey = remember(today) { "%04d-%02d".format(today.year, today.monthNumber) }
    val headerTitle = diaryReviewMonthLabel(activeMonthKey ?: fallbackMonthKey, locale)
    val headerMeta = activeMonthKey?.let { key ->
        monthCounts[key]?.let { count -> if (locale.language == "zh") "$count 篇" else "$count" }
    }
    var recordingWasActive by remember { mutableStateOf(false) }
    LaunchedEffect(newestDiaryId) {
        if (newestDiaryId != null) diaryListState.animateScrollToItem(0)
    }
    LaunchedEffect(state.recordingState) {
        val recordingIsActive = state.recordingState !is DiaryRecordingState.Idle
        if (recordingWasActive && state.recordingState is DiaryRecordingState.Idle && newestDiaryId != null) {
            diaryListState.animateScrollToItem(0)
        }
        recordingWasActive = recordingIsActive
    }
    LaunchedEffect(requestedDiaryId, state.diaries) {
        val diaryId = requestedDiaryId ?: return@LaunchedEffect
        val requestedDiary = state.diaries.firstOrNull { it.id == diaryId }
            ?: viewModel.getDiaryById(diaryId)
        if (requestedDiary == null) {
            DiaryRecordingOpenRequest.consume(diaryId)
            return@LaunchedEffect
        }
        val target = resolveDiaryEditorRouteTarget(requestedDiary)
        continuationRootId = target.continuationRootId
        continuationReplyId = target.continuationReplyId
        editingId = target.editingDiary?.id
        editingTag = null
        showEditor = true
        DiaryRecordingOpenRequest.consume(diaryId)
    }

    AppScaffold(
        title = headerTitle,
        titleMeta = headerMeta,
        showBack = false,
        isMainPage = true,
        showHeaderDivider = isScrolled,
        search = if (state.isSearchVisible) PageSearch(state.searchQuery,
            stringResource(R.string.diary_action_search), viewModel::search, viewModel::toggleSearch) else null,
        pageActions = listOf(
            PageAction(stringResource(R.string.diary_action_search), Icons.Default.Search) { viewModel.toggleSearch() },
            PageAction(stringResource(R.string.diary_action_filter), Icons.Default.FilterList) { showTagFilter = true },
            PageAction(stringResource(R.string.diary_action_tags), Icons.Default.Edit) { showTagSettings = true },
        ),
    ) { scaffoldModifier ->
        LaunchedEffect(diaryListState.isScrollInProgress) {
            if (diaryListState.isScrollInProgress) dockEvent(DiaryDockEvent.Scroll)
        }
        Box(scaffoldModifier.fillMaxSize().pointerInput(dockExpanded) {
            if (dockExpanded) awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!dockBounds.contains(down.position)) dockEvent(DiaryDockEvent.Dismiss)
                // Observe only: the same first tap must still reach the card underneath.
            }
        }) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = Spacing.m),
        ) {
            state.error?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).padding(vertical = Spacing.xs),
                    )
                    if (showNotificationSettingsAction) {
                        TextButton(onClick = { DiaryRecordingNotification.openSettings(context) }) {
                            Text("打开通知设置")
                        }
                    }
                }
            }

            state.selectedTag?.let { selectedTag ->
                ActiveDiaryTagFilterChip(
                    tag = selectedTag,
                    onClear = { viewModel.filterByTag(null) },
                )
            }

            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().performanceContent(
                    when {
                        state.diaries.isNotEmpty() -> PerformanceResult.OK
                        state.entriesLoaded -> PerformanceResult.EMPTY
                        else -> null
                    }),
                state = diaryListState,
                contentPadding = PaddingValues(top = Spacing.xs, bottom = FloatingControl.scrollClearance),
                verticalArrangement = Arrangement.spacedBy(Spacing.s + Spacing.xs),
            ) {
                if (state.isLoading && state.diaries.isEmpty()) {
                    item(key = "loading") { LoadingIndicator() }
                } else if (state.diaries.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(
                            icon = Icons.Default.Edit,
                            title = stringResource(R.string.diary_feed_empty_title),
                            subtitle = stringResource(R.string.diary_feed_empty_hint),
                        )
                    }
                }
                val firstMonthKey = feedEntries.firstOrNull()?.monthKey
                feedEntries.forEach { entry ->
                    if (entry.showMonthHeader && showMonthHeaders) {
                        item(key = "month-${entry.monthKey}") {
                            DiaryMonthHeader(
                                diaries = checkNotNull(entry.monthDiaries),
                                summary = state.monthSummaries[entry.monthKey],
                                monthCount = state.monthCounts[entry.monthKey]?.toInt() ?: checkNotNull(entry.monthDiaries).size,
                                showMonthTitle = entry.monthKey != firstMonthKey,
                            )
                        }
                    }
                    item(key = entry.diary.id) {
                        val diary = entry.diary
                        DiaryCard(
                            diary = diary.copy(tags = com.dailysatori.service.diary.parseDiaryTags(diary.tags)
                                .map(tagState.vocabulary::canonical).distinct().joinToString(",")),
                            nowMillis = nowMillis,
                            attachments = state.attachmentsByDiary[diary.id].orEmpty(),
                            onEdit = {
                                continuationRootId = null
                                continuationReplyId = null
                                editingTag = null
                                editingId = diary.id
                                showEditor = true
                            },
                            onDelete = { showDeleteDialog = diary },
                            onRetryTranscription = viewModel::retryTranscription,
                            onTagClick = { tag ->
                                continuationRootId = null
                                continuationReplyId = null
                                editingId = diary.id
                                editingTag = tag
                                showEditor = true
                            },
                            onCaptureIdea = { prepareIdeaCapture(diary) },
                            threadOverview = state.threadOverviews[diary.id],
                            onContinue = {
                                continuationRootId = diary.id
                                continuationReplyId = null
                                editingId = null
                                editingTag = null
                                showEditor = true
                            },
                            onOpenThread = { viewModel.openThread(diary.id) },
                        )
                    }
                }
            }
        }
            if (DiaryDockState(dockExpanded).presentation(state.recordingState) == DiaryDockPresentation.Recording) {
                DiaryRecordingControls(
                    state = state.recordingState,
                    onPauseResume = { recordingController.pauseResume(state.recordingState is DiaryRecordingState.Paused) },
                    onStop = recordingController::stop,
                    onOpenDiary = {
                        state.recordingState.diaryId?.let { id ->
                            val diary = state.diaries.firstOrNull { it.id == id }
                            if (diary != null) {
                                val target = resolveDiaryEditorRouteTarget(diary)
                                continuationRootId = target.continuationRootId
                                continuationReplyId = target.continuationReplyId
                                editingId = target.editingDiary?.id
                                editingTag = null
                                showEditor = true
                            } else {
                                viewModel.viewModelScope.launch {
                                    val fetched = viewModel.getDiaryById(id)
                                    if (fetched != null) {
                                        val target = resolveDiaryEditorRouteTarget(fetched)
                                        continuationRootId = target.continuationRootId
                                        continuationReplyId = target.continuationReplyId
                                        editingId = target.editingDiary?.id
                                        editingTag = null
                                        showEditor = true
                                    }
                                }
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .padding(horizontal = Spacing.m).padding(bottom = FloatingControl.bottomClearance),
                )
            }
            else DiaryCaptureDock(
                expanded = dockExpanded,
                onExpand = { dockEvent(DiaryDockEvent.Expand) },
                onAdd = {
                    dockEvent(DiaryDockEvent.ActionSelected)
                    continuationRootId = null
                    continuationReplyId = null
                    editingId = null
                    editingTag = null
                    showEditor = true
                },
                onRecord = {
                    dockEvent(DiaryDockEvent.ActionSelected)
                    if (state.recordingState is DiaryRecordingState.Idle) requestVoicePermissions()
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(bottom = FloatingControl.bottomClearance)
                    .onGloballyPositioned { dockBounds = it.boundsInParent() },
            )
        }
    }

    if (showTagFilter) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showTagFilter = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(topStart = Radius.xl, topEnd = Radius.xl),
        ) {
            DiaryTagFilterSheet(
                tags = state.availableTags,
                selectedTag = state.selectedTag,
                onTagSelected = { tag ->
                    viewModel.filterByTag(tag)
                    showTagFilter = false
                },
                onClear = { viewModel.filterByTag(null) },
                onClose = { showTagFilter = false },
                onManage = { showTagFilter = false; showTagSettings = true },
            )
        }
    }

    if (showTagSettings) {
        // The sheet wraps to its content, with a bounded height so long tag content stays scrollable.
        val tagSheetMaxHeight = (LocalConfiguration.current.screenHeightDp * 0.82f).dp
        ModalBottomSheet(onDismissRequest = { showTagSettings = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.m), verticalAlignment = Alignment.CenterVertically) {
                Text(i18n.t("diary_tags.title"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { showTagSettings = false }) { Text(i18n.t("diary_tags.done")) }
            }
            DiaryTagSettingsContent(tagViewModel, Modifier.fillMaxWidth().heightIn(max = tagSheetMaxHeight))
        }
    }

    if (showEditor && (editingId == null || editingDiary != null)) {
        val draftKey = "${continuationRootId ?: 0}-${editingId ?: 0}"
        val appContext = context.applicationContext
        fun checkpoint(draft: DiaryEditorDraft?) = DiaryDraftFiles.update(appContext, draftKey, draft) {
            viewModel.setError("日记草稿写入失败")
        }
        fun closeEditor() {
            checkpoint(null)
            showEditor = false
            continuationRootId = null
            continuationReplyId = null
            editingId = null
            editingTag = null
        }
        DiaryDraftHost(draftKey, onLoadFailed = {
            showEditor = false
            viewModel.setError("日记草稿读取失败，原草稿已保留")
        }) { restoredDraft ->
            val currentDiaryId = continuationReplyId ?: editingDiary?.id
            DiaryEditorSheet(
                existingDiary = editingDiary,
                restoredDraft = restoredDraft,
                onDraftChanged = ::checkpoint,
                continuationRootId = continuationRootId,
                isSaving = state.isSaving,
                tagVocabulary = tagState.vocabulary.copy(names = tagState.vocabulary.names.sortedByDescending { tagState.counts[it] ?: 0 }),
                initialTagState = tagState.provenance[editingDiary?.id],
                latestTags = tagState.editorTags[editingDiary?.id],
                onGenerateTags = tagViewModel::generate,
                tagStatus = tagState.taskStatuses[editingDiary?.id],
                initialTagToEdit = editingTag,
                recordingState = state.recordingState.takeIf {
                    (editingDiary?.id == state.recordingState.diaryId || continuationReplyId == state.recordingState.diaryId) &&
                        it !is DiaryRecordingState.Idle
                },
                onPauseResumeRecording = {
                    recordingController.pauseResume(state.recordingState is DiaryRecordingState.Paused)
                },
                onStopRecording = recordingController::stop,
                attachments = remember(currentDiaryId) { viewModel.editorAttachments(currentDiaryId) }.collectAsState(initial = emptyList()).value,
                onDeleteAttachment = viewModel::deleteAttachment,
                onRetryTranscription = viewModel::retryTranscription,
                onOpenTranscriptionSettings = onMyClick,
                onLoadPolishedTranscripts = viewModel::loadPolishedTranscripts,
                onDismiss = {
                    val replyToDiscard = continuationReplyId
                    if (replyToDiscard != null) {
                        viewModel.viewModelScope.launch { viewModel.discardDraftReply(replyToDiscard) }
                    }
                    closeEditor()
                },
                onSave = { content, tags, mood, images, tagDraft, polishedTranscripts ->
                    val existingId = editingDiary?.id
                    viewModel.saveDiary(
                        existingId = existingId,
                        content = content,
                        tags = tags,
                        mood = mood,
                        images = images,
                        tagDraft = tagDraft,
                        polishedTranscripts = polishedTranscripts,
                        onSaved = {
                            closeEditor()
                        },
                    )
                },
                onCaptureIdea = { content, tags, mood, images, tagDraft, polishedTranscripts ->
                    viewModel.saveDiary(
                        content = content,
                        tags = tags,
                        mood = mood,
                        images = images,
                        existingId = editingDiary?.id,
                        tagDraft = tagDraft,
                        polishedTranscripts = polishedTranscripts,
                        onSaved = { savedDiary ->
                            closeEditor()
                            prepareIdeaCapture(savedDiary)
                        },
                    )
                },
                onSaveContinuation = { content, mood, images, polishedTranscripts ->
                    val rootId = continuationRootId
                    val replyId = continuationReplyId
                    if (rootId != null) {
                        viewModel.viewModelScope.launch {
                            val savedId = viewModel.saveReplyAndGetId(
                                rootId = rootId,
                                content = content,
                                mood = mood,
                                images = images,
                                existingReplyId = replyId,
                                polishedTranscripts = polishedTranscripts,
                            )
                            val resolution = resolveContinuationSaveResult(
                                rootId = rootId,
                                replyId = replyId,
                                savedReplyId = savedId,
                                error = state.error,
                            )
                            if (resolution.shouldClose) {
                                closeEditor()
                            }
                        }
                    }
                },
                onStartRecording = if (continuationRootId != null) { draft ->
                    val rootId = continuationRootId
                    if (rootId != null && state.recordingState is DiaryRecordingState.Idle) {
                        requestContinuationVoicePermissions(
                            rootId,
                            continuationReplyId,
                            draft,
                        )
                    }
                } else null,
            )
        }
    }

    state.selectedThread?.let { snapshot ->
        DiaryThreadSheet(
            snapshot = snapshot,
            onDismiss = { viewModel.closeThread() },
            onContinue = {
                val rootId = snapshot.root.id
                viewModel.closeThread()
                continuationRootId = rootId
                continuationReplyId = null
                editingId = null
                editingTag = null
                showEditor = true
            },
            onVoiceContinue = {
                val rootId = snapshot.root.id
                viewModel.closeThread()
                requestContinuationVoicePermissions(rootId, null, null)
            },
            onEditOriginal = {
                val root = snapshot.root
                viewModel.closeThread()
                continuationRootId = null
                continuationReplyId = null
                editingTag = null
                editingId = root.id
                showEditor = true
            },
            onRetrySummary = {
                viewModel.retryThreadSummary(snapshot.root.id)
            },
            onRetryTranscription = viewModel::retryTranscription,
            onDeleteAttachment = viewModel::deleteAttachment,
        )
    }

    capturingInput?.let { input ->
        IdeaTopicCaptureSheet(
            source = input.source,
            initialContent = input.content,
            onCaptured = { topicId -> capturingInput = null; onTopic(topicId) },
            onDismiss = { capturingInput = null },
        )
    }

    showDeleteDialog?.let { diary ->
        ConfirmDialog(
            title = "删除日记",
            message = "确定要删除这篇日记吗？",
            onConfirm = {
                viewModel.deleteDiary(diary.id, recordingController::stop)
                showDeleteDialog = null
            },
            onDismiss = { showDeleteDialog = null },
        )
    }
}

@Composable
private fun ActiveDiaryTagFilterChip(tag: String, onClear: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        Surface(
            shape = RoundedCornerShape(Radius.circular),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            Row(
                modifier = Modifier.padding(start = Spacing.s, end = Spacing.xxs, top = Spacing.xxs, bottom = Spacing.xxs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.xxs),
            ) {
                Text(
                    text = "#$tag",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                IconButton(onClick = onClear, modifier = Modifier.size(IconSize.l)) {
                    Icon(Icons.Default.Close, contentDescription = "清除筛选", modifier = Modifier.size(IconSize.xs))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiaryTagFilterSheet(
    tags: List<String>,
    selectedTag: String?,
    onTagSelected: (String) -> Unit,
    onClear: () -> Unit,
    onClose: () -> Unit,
    onManage: () -> Unit,
) {
    val i18n: com.dailysatori.service.i18n.I18nService = org.koin.compose.koinInject()
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = Spacing.m, end = Spacing.m, bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
                Text("按标签筛选", style = MaterialTheme.typography.titleMedium)
                Text("选择一个标签，只看相关日记", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onClose) { Text("关闭") }
        }

        TextButton(onClick = onManage) { Text(i18n.t("diary_tags.title")) }
        if (selectedTag != null) {
            TextButton(onClick = onClear) { Text("清除当前筛选") }
        }

        if (tags.isEmpty()) {
            Text(
                text = "暂无标签",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = Spacing.s),
            )
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.s), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                tags.forEach { tag ->
                    FilterChip(
                        selected = selectedTag == tag,
                        onClick = { onTagSelected(tag) },
                        label = { Text("#$tag") },
                    )
                }
            }
        }
    }
}
