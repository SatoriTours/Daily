package com.dailysatori.ui.feature.aichat

import com.dailysatori.core.diagnostics.performanceTab
import com.dailysatori.service.diagnostics.PerformanceResult
import com.dailysatori.service.diagnostics.PerformanceScreen
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import com.dailysatori.ui.theme.MoreActionsIcon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import com.dailysatori.R
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import com.dailysatori.service.mcp.McpSearchResult
import com.dailysatori.service.mcp.searchResultOpenTarget
import com.dailysatori.ui.component.appbar.AppTopBar
import com.dailysatori.ui.feature.reminder.ReminderDraftCard
import com.dailysatori.ui.feature.reminder.ReminderDraftUiState
import com.dailysatori.ui.feature.reminder.ReminderViewModel
import com.dailysatori.ui.theme.BorderWidth
import com.dailysatori.ui.theme.IconSize
import com.dailysatori.ui.theme.Radius
import com.dailysatori.ui.theme.Spacing
import com.dailysatori.ui.theme.editorial
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import org.koin.androidx.compose.koinViewModel

@Composable
fun AiChatScreen(
    onArticleClick: (Long) -> Unit = {},
    onReminderClick: (String) -> Unit = {},
    onTaskCenterClick: () -> Unit = {},
    onBack: (() -> Unit)? = null,
    explicitContext: com.dailysatori.service.diary.DiaryThoughtChatContext? = null,
    contextLabel: String = "",
    includeThoughts: Boolean = true,
    onRemoveContext: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: AiChatViewModel,
    canAttachCurrentPage: Boolean = false,
    onAttachCurrentPage: () -> Unit = {},
    contextLoading: Boolean = false,
    contextError: Int? = null,
) {
    val referenceDetailViewModel: AiReferenceDetailViewModel = koinViewModel()
    val reminderViewModel: ReminderViewModel = koinViewModel()
    val state by viewModel.state.collectAsState()
    val referenceDetailState by referenceDetailViewModel.state.collectAsState()
    val reminderState by reminderViewModel.state.collectAsState()
    val reminderProfiles by reminderViewModel.profiles.collectAsState()
    val uiError by viewModel.uiErrors.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val androidContext = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var showMore by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val hazeState = rememberHazeState()
    val layoutDirection = LocalLayoutDirection.current
    KeepComposerListEndVisible(listState)
    var showReferenceSheet by remember { mutableStateOf(false) }
    var showMemorySheet by remember { mutableStateOf(false) }

    val loadOlderMessages = viewModel::loadOlderMessages
    val displayMessages = remember(state.messages) { aiChatDisplayMessages(state.messages) }
    val visibleMessages = remember(displayMessages) { aiChatVisibleMessages(displayMessages) }
    val showThinking = aiChatShowsThinkingBubble(
        isProcessing = state.isProcessing,
        hasStreamingAssistant = displayMessages.any { it.isStreaming && it.content.isNotBlank() },
    )
    val showStoppedStatus = aiChatShowsStoppedStatus(
        isProcessing = state.isProcessing,
        currentStep = state.currentStep,
        messages = displayMessages,
    )
    val activeStatusMessage = displayMessages.lastOrNull {
        it.taskDisplayState == TaskDisplayState.Waiting || it.taskDisplayState == TaskDisplayState.Processing
    }
    val localNewsTurn = state.localNews[state.sessionId]
    val localNewsRows = if (localNewsTurn != null) 1 else 0
    var hasCompletedInitialScroll by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(uiError) {
        uiError?.let {
            snackbarHostState.showSnackbar(it.resourceId?.let { id -> androidContext.getString(id) } ?: it.message)
            viewModel.clearUiError()
        }
    }

    LaunchedEffect(listState, state.canLoadOlderMessages, state.isLoadingOlderMessages, state.messages.size, visibleMessages.firstOrNull()?.id) {
        snapshotFlow {
            val visibleItems = listState.layoutInfo.visibleItemsInfo
            val firstVisibleItem = visibleItems.minByOrNull { it.index }
            aiChatShouldLoadOlder(
                firstVisibleItemIndex = firstVisibleItem?.index ?: 0,
                firstVisibleItemKey = firstVisibleItem?.key,
                oldestMessageId = visibleMessages.firstOrNull()?.id ?: displayMessages.firstOrNull()?.id,
                totalItemsCount = listState.layoutInfo.totalItemsCount,
                isScrollInProgress = listState.isScrollInProgress,
                canLoadOlder = state.canLoadOlderMessages,
                isLoadingOlder = state.isLoadingOlderMessages,
                messageCount = state.messages.size,
            )
        }.distinctUntilChanged().collect { shouldLoad ->
            if (shouldLoad) loadOlderMessages()
        }
    }

    LaunchedEffect(visibleMessages.size, localNewsRows) {
        if (!aiChatShouldForceInitialBottomScroll(hasCompletedInitialScroll, visibleMessages.size + localNewsRows)) {
            return@LaunchedEffect
        }
        val targetIndex = aiChatBottomScrollTargetIndex(
            messageCount = visibleMessages.size + localNewsRows,
            showThinking = showThinking,
            showStoppedStatus = showStoppedStatus,
        )
        if (targetIndex < 0) return@LaunchedEffect
        snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > targetIndex }
        listState.scrollToItem(targetIndex)
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.index == targetIndex } }.first { it }
        val bottomScrollOffset = aiChatBottomScrollOffsetForTarget(listState.layoutInfo, targetIndex)
        listState.scrollToItem(targetIndex, scrollOffset = bottomScrollOffset)
        hasCompletedInitialScroll = true
    }

    LaunchedEffect(visibleMessages.size, displayMessages.lastOrNull()?.content, state.isProcessing, showThinking, showStoppedStatus, localNewsTurn) {
        val targetIndex = aiChatBottomScrollTargetIndex(
            messageCount = visibleMessages.size + localNewsRows,
            showThinking = showThinking,
            showStoppedStatus = showStoppedStatus,
        )
        if (targetIndex < 0) return@LaunchedEffect
        val appendedStatusRows = if (showThinking || showStoppedStatus) 1 else 0
        val nearBottom = aiChatIsNearBottom(
            lastVisibleIndex = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index,
            targetIndex = targetIndex,
            appendedStatusRows = appendedStatusRows,
        )
        if (!listState.isScrollInProgress && nearBottom) {
            if (listState.layoutInfo.visibleItemsInfo.none { it.index == targetIndex }) {
                listState.scrollToItem(targetIndex)
            }
            val bottomScrollOffset = aiChatBottomScrollOffsetForTarget(listState.layoutInfo, targetIndex)
            if (displayMessages.lastOrNull()?.isStreaming == true) {
                // Streaming follows the newest text without restarting a scroll animation per update.
                listState.scrollToItem(targetIndex, scrollOffset = bottomScrollOffset)
            } else {
                listState.animateScrollToItem(targetIndex, scrollOffset = bottomScrollOffset)
            }
        }
    }

    fun openReference(result: McpSearchResult) {
        if (searchResultOpenTarget(result.type) != null) {
            showReferenceSheet = true
            referenceDetailViewModel.load(result)
        }
    }

    val sendCurrentInput = {
        if (!contextLoading && viewModel.state.value.sessionId == state.sessionId && state.draft.text.isNotBlank()) {
            val content = state.draft.text
            viewModel.sendMessage(
                content = content,
                explicitContext = explicitContext,
                includeThoughts = includeThoughts,
                onSuccess = {
                    if (!viewModel.state.value.cloudConsentAccepted) {
                        viewModel.promptCloudConsent()
                    }
                },
            )
        }
    }

    if (state.showSessions) {
        Box(Modifier.fillMaxSize().performanceTab(PerformanceScreen.CHAT_SESSIONS,
            if (state.sessionSummaries.isEmpty()) PerformanceResult.EMPTY else PerformanceResult.OK)) {
        SessionListScreen(
            sessions = state.sessionSummaries,
            currentSessionId = state.sessionId,
            onSelectSession = { viewModel.switchSession(it); viewModel.setSessionsVisible(false) },
            onNewSession = { viewModel.startNewSession(); viewModel.setSessionsVisible(false) },
            onDeleteSession = viewModel::deleteSession,
            onDismiss = { keyboard?.hide(); viewModel.setSessionsVisible(false) },
            snackbarHost = { SnackbarHost(snackbarHostState) },
        )
        }
        return
    }

    Scaffold(
        modifier = modifier.background(MaterialTheme.colorScheme.background).navigationBarsPadding().imePadding()
            .performanceTab(PerformanceScreen.CHAT_MESSAGES, when {
                state.isLoadingMessages -> null
                state.messages.isEmpty() -> PerformanceResult.EMPTY
                else -> PerformanceResult.OK
            }, state.sessionId),
        bottomBar = {
            ChatInputBar(
                value = state.draft,
                onValueChange = { viewModel.updateDraft(it, state.sessionId) },
                onSend = sendCurrentInput,
                onStop = viewModel::stopGeneration,
                isProcessing = state.isProcessing,
                canSend = !contextLoading,
                canEdit = state.canEditDraft,
                hazeState = hazeState,
            )
        },
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Column {
                AppTopBar(
                    title = androidx.compose.ui.res.stringResource(com.dailysatori.R.string.assistant_title),
                    showBack = onBack != null,
                    onBack = onBack,
                    showAssistant = false,
                    backIcon = Icons.Default.Close,
                    backContentDescription = stringResource(R.string.assistant_close),
                    actions = {
                        Box {
                            IconButton(onClick = { showMore = true }) {
                                Icon(MoreActionsIcon, stringResource(R.string.assistant_more))
                            }
                            DropdownMenu(
                                expanded = showMore,
                                onDismissRequest = { showMore = false },
                                shape = RoundedCornerShape(Radius.card),
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.assistant_session_history)) },
                                    onClick = { showMore = false; keyboard?.hide(); focus.clearFocus(); viewModel.setSessionsVisible(true) },
                                )
                                HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
                                DropdownMenuItem(text = { Text(stringResource(R.string.assistant_attach_page)) },
                                    enabled = canAttachCurrentPage,
                                    onClick = { showMore = false; onAttachCurrentPage() })
                                DropdownMenuItem(text = { Text(stringResource(R.string.assistant_memory)) },
                                    onClick = { showMore = false; showMemorySheet = true })
                                DropdownMenuItem(text = { Text(stringResource(R.string.assistant_tasks)) },
                                    onClick = { showMore = false; onTaskCenterClick() })
                                DropdownMenuItem(text = { Text(stringResource(R.string.assistant_cloud_consent)) },
                                    onClick = { showMore = false; viewModel.promptCloudConsent() })
                            }
                        }
                    },
                )
                HorizontalDivider(thickness = BorderWidth.xs, color = MaterialTheme.colorScheme.outline)
                if (contextLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                contextError?.let { Text(stringResource(it), Modifier.padding(horizontal = Spacing.m, vertical = Spacing.s),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                if (explicitContext != null) {
                    com.dailysatori.ui.feature.myspace.PersonalChatContextBanner(
                        label = contextLabel,
                        onRemove = onRemoveContext,
                    )
                }
            }
        },
    ) { padding ->
        if (state.isLoadingMessages && state.messages.isEmpty() && localNewsTurn == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else if (state.messages.isEmpty() && localNewsTurn == null) {
            AiChatWelcomeBrief(modifier = Modifier.fillMaxSize().padding(padding))
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(
                    start = padding.calculateStartPadding(layoutDirection),
                    top = padding.calculateTopPadding(),
                    end = padding.calculateEndPadding(layoutDirection),
                ).hazeSource(state = hazeState),
                verticalArrangement = Arrangement.spacedBy(Spacing.m),
                contentPadding = PaddingValues(
                    start = Spacing.m,
                    end = Spacing.m,
                    top = Spacing.m,
                    bottom = padding.calculateBottomPadding(),
                ),
            ) {
                items(
                    items = visibleMessages,
                    key = { it.id },
                    contentType = { aiChatMessageContentType(it) },
                ) { message ->
                    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                        MessageBubble(
                            message = message,
                            onReferenceClick = ::openReference,
                            onDelete = viewModel::deleteMessage,
                            onReAsk = { viewModel.reAsk(it, explicitContext, includeThoughts) },
                            onExcludeFromMemory = { viewModel.excludeMessage(it.messageId ?: it.id.toLong()) },
                            onCancelTurn = viewModel::cancelTurn,
                            onRetryTurn = viewModel::retryTurn,
                            onArticleClick = onArticleClick,
                            onReminderClick = onReminderClick,
                            onTaskCenterClick = onTaskCenterClick,
                            style = MessageBubbleStyle.AssistantEditorial,
                        )
                        message.reminderDrafts.forEach { draft ->
                            LaunchedEffect(draft.id) { reminderViewModel.registerDraft(draft) }
                            ReminderDraftCard(
                                state = reminderState.drafts[draft.id] ?: ReminderDraftUiState.from(draft),
                                onChange = { updated -> reminderViewModel.updateDraft(draft.id) { updated } },
                                onConfirm = { reminderViewModel.confirmDraft(draft.id) },
                                onCancel = { reminderViewModel.cancelDraft(draft.id) },
                                profiles = reminderProfiles,
                            )
                        }
                    }
                }
                if (showThinking) {
                    item(key = "thinking", contentType = "status") {
                        ThinkingIndicator(
                            requestStage = activeStatusMessage?.requestStage.orEmpty(),
                            taskState = activeStatusMessage?.taskDisplayState,
                        )
                    }
                }
                if (showStoppedStatus) {
                    item(key = "stopped", contentType = "status") {
                        AssistantStatusLine(text = state.currentStep)
                    }
                }
                if (localNewsTurn != null) {
                    item(key = "local_news", contentType = "local_news") { LocalNewsTurnCard(localNewsTurn) }
                }
            }
        }
    }

    if (showReferenceSheet) {
        AiReferenceDetailSheet(
            state = referenceDetailState,
            onDismiss = {
                showReferenceSheet = false
                referenceDetailViewModel.clear()
            },
            onArticleClick = { articleId ->
                showReferenceSheet = false
                referenceDetailViewModel.clear()
                onArticleClick(articleId)
            },
        )
    }

    if (showMemorySheet) {
        MemoryManagementSheet(
            memories = state.memories,
            onForget = viewModel::forgetMemory,
            onCorrect = viewModel::correctMemory,
            onDismiss = { showMemorySheet = false },
        )
    }

    if (state.showConsentPrompt) {
        CloudConsentDialog(
            onAgree = {
                viewModel.acceptCloudConsent()
            },
            onDecline = { viewModel.declineCloudConsent() },
        )
    }
}

@Composable
private fun AiChatWelcomeBrief(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.padding(horizontal = Spacing.l),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(Spacing.m),
        ) {
            Surface(
                modifier = Modifier.width(BorderWidth.s).fillMaxHeight(),
                shape = RoundedCornerShape(Radius.circular),
                color = MaterialTheme.colorScheme.outline,
            ) {}
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Text(
                    text = androidx.compose.ui.res.stringResource(com.dailysatori.R.string.my_space_ai),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = androidx.compose.ui.res.stringResource(com.dailysatori.R.string.my_space_chat_hint),
                    style = MaterialTheme.typography.headlineSmall.editorial(),
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "可以搜索记忆、追问文章，也可以把零散想法整理成可继续写下去的日记草稿。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(Spacing.xs))
                WelcomePromptRow(index = "01", title = "整理今天", body = "从新闻、日记和文章里提炼一条主线。")
                WelcomePromptRow(index = "02", title = "追问文章", body = "把阅读里的疑问变成连续批注。")
                WelcomePromptRow(index = "03", title = "搜索记忆", body = "回看过去写下的片段和线索。")
            }
        }
    }
}

@Composable
private fun WelcomePromptRow(index: String, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.s)) {
        Text(
            text = index,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
        )
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

fun aiChatShowsTopProgressIndicator(isProcessing: Boolean, currentStep: String): Boolean = false

fun aiChatShowsThinkingBubble(isProcessing: Boolean, hasStreamingAssistant: Boolean): Boolean =
    isProcessing && !hasStreamingAssistant

fun aiChatDisplayMessages(messages: List<ChatMessageUi>): List<ChatMessageUi> = messages

fun aiChatVisibleMessages(messages: List<ChatMessageUi>): List<ChatMessageUi> = messages.filter { message ->
    if (message.role == "user") return@filter true
    val hasContentOrExtras = message.content.isNotBlank() ||
        message.searchResults.isNotEmpty() ||
        message.references.isNotEmpty() ||
        message.actions.isNotEmpty() ||
        message.reminderDrafts.isNotEmpty()
    val hasTerminalStatus = message.taskDisplayState == TaskDisplayState.Failed ||
        message.taskDisplayState == TaskDisplayState.Cancelled ||
        message.taskDisplayState == TaskDisplayState.RequiresResume
    val hasInlineError = message.isError && message.errorMessage.isNotBlank()
    hasContentOrExtras || hasTerminalStatus || hasInlineError
}

fun aiChatShowsStoppedStatus(
    isProcessing: Boolean,
    currentStep: String,
    messages: List<ChatMessageUi>,
): Boolean = !isProcessing &&
    currentStep == aiChatStoppedStatusText() &&
    messages.lastOrNull()?.taskDisplayState != TaskDisplayState.Cancelled

internal fun assistantActiveStatusResource(
    requestStage: String,
    taskState: TaskDisplayState?,
): Int = assistantRequestStageResource(requestStage) ?: when (taskState) {
    TaskDisplayState.Waiting -> R.string.assistant_task_waiting
    else -> R.string.assistant_status_processing
}

fun aiChatMessageContentType(message: ChatMessageUi): String = if (message.role == "user") "user" else "assistant"

fun aiChatBottomScrollTargetIndex(
    messageCount: Int,
    showThinking: Boolean,
    showStoppedStatus: Boolean,
): Int = if (messageCount <= 0) -1 else messageCount - 1 + if (showThinking || showStoppedStatus) 1 else 0

fun aiChatIsNearBottom(
    lastVisibleIndex: Int?,
    targetIndex: Int,
    appendedStatusRows: Int,
): Boolean = lastVisibleIndex == null || lastVisibleIndex >= targetIndex - 1 - appendedStatusRows

fun aiChatShouldForceInitialBottomScroll(hasCompletedInitialScroll: Boolean, messageCount: Int): Boolean =
    !hasCompletedInitialScroll && messageCount > 0

fun aiChatBottomScrollOffset(itemSize: Int, viewportSize: Int, afterContentPadding: Int): Int {
    val visibleViewport = (viewportSize - afterContentPadding).coerceAtLeast(0)
    return (itemSize - visibleViewport).coerceAtLeast(0)
}

private fun aiChatBottomScrollOffsetForTarget(
    layoutInfo: androidx.compose.foundation.lazy.LazyListLayoutInfo,
    targetIndex: Int,
): Int {
    val targetItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex } ?: return 0
    return aiChatBottomScrollOffset(
        itemSize = targetItem.size,
        viewportSize = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset,
        afterContentPadding = layoutInfo.afterContentPadding,
    )
}

fun aiChatShouldLoadOlder(
    firstVisibleItemIndex: Int,
    firstVisibleItemKey: Any?,
    oldestMessageId: String?,
    totalItemsCount: Int,
    isScrollInProgress: Boolean,
    canLoadOlder: Boolean,
    isLoadingOlder: Boolean,
    messageCount: Int,
): Boolean = messageCount > 0 && totalItemsCount > 0 && canLoadOlder && !isLoadingOlder && isScrollInProgress &&
    firstVisibleItemIndex <= 1 && firstVisibleItemKey == oldestMessageId

@Composable
private fun ThinkingIndicator(requestStage: String, taskState: TaskDisplayState?) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xxs),
        horizontalArrangement = Arrangement.spacedBy(Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(IconSize.xs),
            strokeWidth = BorderWidth.m,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(assistantActiveStatusResource(requestStage, taskState)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AssistantStatusLine(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xxs),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
