package com.dailysatori.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.dailysatori.R
import com.dailysatori.core.recording.DiaryRecordingState
import com.dailysatori.shared.db.Diary_record
import com.dailysatori.ui.component.appbar.AppTopBar
import com.dailysatori.ui.component.card.DiaryCard
import com.dailysatori.ui.feature.aichat.*
import com.dailysatori.ui.feature.book.*
import com.dailysatori.ui.feature.diary.DiaryCaptureDock
import com.dailysatori.ui.feature.diary.DiaryRecordingControls
import com.dailysatori.ui.theme.*
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith

/** In-memory Chinese examples rendered by the production composables on an Android device. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalMaterial3Api::class)
class FloatingGlassDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: ComponentActivity
    private val dark get() = InstrumentationRegistry.getArguments().getString("glassDark") == "true"
    private val narrow get() = InstrumentationRegistry.getArguments().getString("glassNarrow") == "true"

    private fun show(content: @Composable () -> Unit) {
        // Launch the debug test host from the visible Android shell entry on MIUI.
        val launch = instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n ${instrumentation.targetContext.packageName}/androidx.activity.ComponentActivity",
        )
        val result = ParcelFileDescriptor.AutoCloseInputStream(launch).bufferedReader().use { it.readText() }
        check("Status: ok" in result) { result }
        instrumentation.runOnMainSync {
            activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<ComponentActivity>().single()
            activity.enableEdgeToEdge()
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            activity.setContent {
                DailySatoriTheme(darkTheme = dark) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
                        Box((if (narrow) Modifier.widthIn(max = 300.dp) else Modifier).fillMaxSize()) { content() }
                    }
                }
            }
        }
    }

    @After fun closeFixtureActivity() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
    }

    @Test fun diaryDockAndRecording() {
        var expanded by mutableStateOf(false)
        var recording by mutableStateOf<DiaryRecordingState>(DiaryRecordingState.Idle)
        var wrote = 0
        var opened = 0
        show {
            val hazeState = rememberHazeState()
            Scaffold(topBar = { AppTopBar("日记", showAssistant = false) }) { padding ->
                Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
                    LazyColumn(
                        Modifier.fillMaxSize().hazeSource(state = hazeState),
                        contentPadding = PaddingValues(Spacing.m),
                        verticalArrangement = Arrangement.spacedBy(Spacing.m),
                    ) {
                        items(14) { index ->
                            val diary = Diary_record(
                                index.toLong() + 1,
                                "雨停以后\n\n" + sample + if (index % 2 == 0) "\n\n$supplement" else "",
                                "散步,日常", null, null, 1798333200000, 1798333200000, null,
                            )
                            DiaryCard(diary, onEdit = {}, onDelete = {})
                        }
                    }
                    if (recording == DiaryRecordingState.Idle) {
                        DiaryCaptureDock(
                            expanded, { expanded = true }, { wrote++; expanded = false },
                            { recording = DiaryRecordingState.Recording(1, 1, 103_000); expanded = false },
                            Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(bottom = Spacing.l),
                            hazeState,
                        )
                    } else {
                        DiaryRecordingControls(
                            recording,
                            onPauseResume = {
                                recording = if (recording is DiaryRecordingState.Paused) {
                                    DiaryRecordingState.Recording(1, 1, 103_000)
                                } else DiaryRecordingState.Paused(1, 1, 103_000)
                            },
                            onStop = { recording = DiaryRecordingState.Idle },
                            onOpenDiary = { opened++ },
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                                .padding(horizontal = Spacing.m).padding(bottom = Spacing.l),
                            hazeState = hazeState,
                        )
                    }
                }
            }
        }
        val expand = label(R.string.diary_dock_expand)
        compose.onNodeWithContentDescription(expand).assertWidthIsAtLeast(Height.touchTarget).performClick()
        take("diary-shortcuts")
        compose.onNodeWithContentDescription(label(R.string.diary_feed_write_now)).performClick()
        assertEquals(1, wrote)
        compose.onNodeWithContentDescription(expand).performClick()
        compose.onNodeWithContentDescription(label(R.string.diary_feed_record_voice)).performClick()
        compose.onNodeWithText("01:43").assertIsDisplayed()
        take("diary-recording")
        compose.onNodeWithText("01:43").performClick()
        assertEquals(1, opened)
        compose.onNodeWithContentDescription("暂停").performClick()
        compose.onNodeWithText("录音已暂停").assertIsDisplayed()
        compose.onNodeWithContentDescription("继续").performClick()
        compose.onNodeWithText(label(R.string.diary_recording_action_finish)).performClick()
        compose.onNodeWithContentDescription(expand).assertIsDisplayed()
    }

    @Test fun assistantDraftAndMessagePopup() {
        val initialDraft = "能把这段话整理成三个观察吗？"
        var draft by mutableStateOf(TextFieldValue(initialDraft, TextRange(initialDraft.length)))
        var processing by mutableStateOf(false)
        var submitted = ""
        var stopped = 0
        var excluded = false
        var keyboardVisible by mutableStateOf(false)
        lateinit var fixtureList: LazyListState
        show {
            val visible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            val focus = LocalFocusManager.current
            SideEffect { keyboardVisible = visible }
            val hazeState = rememberHazeState()
            val listState = rememberLazyListState(initialFirstVisibleItemIndex = 2)
            SideEffect { fixtureList = listState }
            KeepComposerListEndVisible(listState)
            Scaffold(
                modifier = Modifier.navigationBarsPadding().imePadding(),
                topBar = { AppTopBar("AI 助手", showAssistant = false) },
                bottomBar = {
                    ChatInputBar(
                        draft, { draft = it }, { submitted = draft.text }, { processing = false; stopped++ },
                        processing, hazeState = hazeState,
                    )
                },
            ) { padding ->
                LazyColumn(
                    Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()).hazeSource(state = hazeState).testTag("chat"),
                    state = listState,
                    contentPadding = PaddingValues(start = Spacing.m, top = Spacing.m, end = Spacing.m, bottom = padding.calculateBottomPadding()),
                    verticalArrangement = Arrangement.spacedBy(Spacing.m),
                ) {
                    items(14) { index ->
                        val content = when {
                            index == 2 -> "从一场散步里，可以记下哪些细节？"
                            index == 13 -> "最后一条示例消息"
                            index % 2 == 0 -> "还可以从声音和光线入手吗？"
                            else -> "## 记录日常\n\n$sample\n\n$supplement"
                        }
                        MessageBubble(
                            ChatMessageUi("glass-$index", if (index % 2 == 0) "user" else "assistant", content, 1L),
                            onExcludeFromMemory = { excluded = true },
                            style = MessageBubbleStyle.AssistantEditorial,
                        )
                    }
                }
            }
            LaunchedEffect(processing) { if (processing) focus.clearFocus() }
        }
        take("assistant-input")
        val userMessage = compose.onNodeWithText("从一场散步里，可以记下哪些细节？")
        userMessage.performTouchInput { longClick() }
        compose.onNodeWithText("复制").assertIsDisplayed()
        take("assistant-menu")
        instrumentation.uiAutomation.executeShellCommand("input tap 90 190").close()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("复制").fetchSemanticsNodes().isEmpty() }
        userMessage.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText(label(R.string.assistant_msg_exclude)).performClick()
        assertTrue(excluded)
        compose.onNodeWithContentDescription(label(R.string.assistant_send)).performClick()
        assertEquals(initialDraft, submitted)
        compose.runOnIdle { processing = true }
        compose.onNodeWithContentDescription(label(R.string.assistant_stop)).performClick()
        assertEquals(1, stopped)

        val chatList = compose.onNodeWithTag("chat")
        chatList.performScrollToIndex(13)
        val lastMessage = compose.onNodeWithText("最后一条示例消息")
        lastMessage.assertIsDisplayed()
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick()
        compose.waitUntil(8_000) { keyboardVisible }
        editor.performTextReplacement("一段保留在本地的草稿\n第二行\n第三行\n第四行")
        assertTrue(draft.text.contains("第四行"))
        val layoutAfterDraft = compose.runOnIdle { fixtureList.layoutInfo }
        assertTrue(
            lastMessage.isDisplayed(),
            "viewportEnd=${layoutAfterDraft.viewportEndOffset}, padding=${layoutAfterDraft.afterContentPadding}, " +
                "visible=${layoutAfterDraft.visibleItemsInfo.map { it.index to it.offset }}",
        )
        assertTrue(lastMessage.getUnclippedBoundsInRoot().bottom <= editor.getUnclippedBoundsInRoot().top - Spacing.s)
        compose.onNodeWithContentDescription(label(R.string.assistant_send)).assertIsDisplayed()

        chatList.performTouchInput { swipeDown(startY = height * 0.2f, endY = height * 0.85f, durationMillis = 360) }
        val olderIndex = compose.runOnIdle { fixtureList.firstVisibleItemIndex }
        assertTrue(!lastMessage.isDisplayed())
        editor.performTextReplacement("一段保留在本地的草稿\n第二行\n第三行\n第四行\n第五行")
        assertEquals(olderIndex, compose.runOnIdle { fixtureList.firstVisibleItemIndex })
        assertTrue(!lastMessage.isDisplayed())
    }

    @Test fun bookReflectionDraft() {
        var input by mutableStateOf("")
        var sent = ""
        var processing by mutableStateOf(false)
        var messages by mutableStateOf(emptyList<BookReflectionMessageUi>())
        show {
            ModalBottomSheet(
                onDismissRequest = {},
                sheetState = rememberModalBottomSheetState(
                    skipPartiallyExpanded = true,
                    confirmValueChange = { it != SheetValue.Hidden },
                ),
                containerColor = MaterialTheme.colorScheme.background,
                modifier = if (narrow) Modifier.widthIn(max = 300.dp) else Modifier,
            ) {
                BookReflectionSheet(
                    BookReflectionState(
                        viewpointId = 1, bookTitle = "沿河散步", viewpointTitle = "观察的练习",
                        messages = messages, isProcessing = processing,
                    ),
                    inputText = input, onInputChange = { input = it },
                    onSend = { sent = input }, onStop = { processing = false },
                    onPromptClick = {}, onGenerateSummary = {}, onNewQuestion = {}, onShowCurrent = {},
                    onShowHistory = {}, onShowSettled = {}, onSelectSession = {}, onDeleteSession = {}, onRetryLatest = {},
                )
            }
        }
        compose.onNodeWithContentDescription(label(R.string.assistant_send)).assertIsNotEnabled()
        compose.runOnIdle {
            input = "把书里的观点放进一次真实的散步，会有什么发现？"
            messages = (1..8).map { index ->
                BookReflectionMessageUi(
                    "book-$index", if (index % 2 == 0) "assistant" else "user",
                    if (index % 2 == 0) "## 观察笔记\n\n$sample\n\n$supplement" else "如何把观察写成有用的笔记？",
                    1L, "ready", "",
                )
            } + BookReflectionMessageUi(
                "book-last", "assistant", List(8) { sample + supplement }.joinToString("\n\n") + "\n\n读书对话到此。",
                1L, "ready", "",
            )
        }
        val lastMessage = compose.onNodeWithText("读书对话到此。")
        val footer = compose.onNodeWithText("沉淀")
        val send = compose.onNodeWithContentDescription(label(R.string.assistant_send))
        take("book-end")
        compose.waitUntil(7_000) { lastMessage.isDisplayed() && footer.isDisplayed() }
        assertTrue(footer.getUnclippedBoundsInRoot().bottom <= send.getUnclippedBoundsInRoot().top)
        compose.onNode(hasScrollToIndexAction()).performTouchInput {
            swipeDown(startY = centerY, endY = centerY + height / 5f, durationMillis = 420)
        }
        take("book-input")
        compose.onNodeWithContentDescription(label(R.string.assistant_send)).performClick()
        assertEquals(input, sent)
        compose.runOnIdle { processing = true }
        compose.onNodeWithContentDescription(label(R.string.assistant_stop)).performClick()
        compose.onNodeWithContentDescription(label(R.string.assistant_send)).assertIsEnabled()
        val unfocusedBottom = send.getUnclippedBoundsInRoot().bottom
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextReplacement("读书草稿\n结合散步观察\n再问一个具体问题")
        compose.waitUntil(8_000) { send.getUnclippedBoundsInRoot().bottom < unfocusedBottom }
        assertTrue(input.endsWith("具体问题"))
        send.assertIsDisplayed()
    }

    private fun label(id: Int) = activity.getString(id)

    private fun take(name: String) {
        if (narrow) return
        compose.waitForIdle()
        instrumentation.waitForIdleSync()
        val output = File(activity.cacheDir, "glass-device").apply { mkdirs() }
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(output, "$name-${if (dark) "dark" else "light"}.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val sample = "沿着河边慢慢走，留意树影的变化。雨刚停，石板路上的倒影把路灯和窗户连在一起。"
        const val supplement = "没有急着给这段经历下结论，只记下当时看见的颜色、听见的声音，以及心情的变化。"
    }
}
