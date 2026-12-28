package com.dailysatori.ui.feature.settings.contentsources

import android.app.Application
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.core.navigation.XFavoritesRssSettingsRoute
import com.dailysatori.core.navigation.popXFavoritesRssEntry
import com.dailysatori.data.repository.ExternalFavoriteItemRepository
import com.dailysatori.data.repository.ExternalFavoriteSourceRepository
import com.dailysatori.service.externalfavorites.XFavoritesRssReader
import com.dailysatori.service.externalfavorites.XFavoritesRssSourceService
import com.dailysatori.service.remotenews.RemoteNewsService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.theme.DailySatoriTheme
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

@Serializable
internal data object TestSourcesListRoute

/** Lightweight nav-scoped session VM mirroring XFavoritesRssSettingsViewModel's entry-scoped lifecycle. */
internal class NavScopedXSessionViewModel(
    val sourceId: Long? = null,
    private val onCommit: () -> Unit,
) : ViewModel() {
    private val _state = MutableStateFlow(XFavoritesRssSettingsState(sourceId = sourceId))
    val state: StateFlow<XFavoritesRssSettingsState> = _state.asStateFlow()
    private var eventCounter = 0L

    fun updateUrl(url: String) {
        _state.update { it.copy(urlInput = url, previewSummary = null, errorMessage = null) }
    }

    fun runPrimaryAction() {
        val current = _state.value
        if (current.canConfirmSwitch) {
            onCommit()
            val message = if (sourceId == null) "已保存 X 收藏私有 RSS" else "已切换为私有 RSS"
            _state.update {
                it.copy(
                    urlInput = "",
                    isAlreadyRss = true,
                    previewSummary = null,
                    pendingCompletion = XFavoritesRssCompletion(sourceId ?: 100L, message, ++eventCounter),
                )
            }
        } else if (current.urlInput.trim().startsWith("https://")) {
            _state.update {
                it.copy(
                    previewSummary = XFavoritesRssPreviewSummary(
                        newItems = 2,
                        existingItems = if (sourceId == null) 0 else 5,
                        feedEntries = 7,
                        scope = "current_window",
                        expiresAt = 9_999_999_999_999L,
                    ),
                    errorMessage = null,
                )
            }
        }
    }

    fun consumeCompletion(completion: XFavoritesRssCompletion) {
        _state.update { if (it.pendingCompletion == completion) it.copy(pendingCompletion = null) else it }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class XFavoritesRssSettingsScreenUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val longSecretUrl =
        "https://rss.example.test/private/very/long/path/for/x-bookmarks/feed.xml?account=tester&signature=very-long-secret-token-value-1234567890"

    @Test
    fun savedAccountSyncsInPlaceAndShowsProgressResultAndFailure() {
        var syncClicks = 0
        var cancelClicks = 0
        var uiState by mutableStateOf(
            XFavoritesRssSettingsState(
                sourceId = 7L,
                isAlreadyRss = true,
                isSourceLoaded = true,
                syncSupported = true,
                statusMessage = "已保存 X 收藏私有 RSS，可直接同步收藏",
            ),
        )

        composeRule.setContent {
            DailySatoriTheme(darkTheme = false) {
                XFavoritesRssSettingsContent(
                    state = uiState,
                    onBack = {},
                    onUrlChange = { uiState = uiState.copy(urlInput = it, previewSummary = null) },
                    onPrimaryAction = {},
                    onImeDone = {},
                    onSync = { syncClicks += 1 },
                    onCancelSync = { cancelClicks += 1 },
                )
            }
        }

        // The saved account offers sync first and does not ask for the address again.
        composeRule.onNodeWithText("同步收藏").assertIsDisplayed()
        composeRule.onNodeWithText("已保存 X 收藏私有 RSS，可直接同步收藏").assertIsDisplayed()
        composeRule.onNodeWithTag(SYNC_ACTION_TAG).assertIsEnabled().performClick()
        assertEquals(1, syncClicks)

        // A running sync shows real progress, refuses a second tap and stays cancellable.
        uiState = uiState.copy(
            statusMessage = null,
            syncWork = XFavoritesSyncSnapshot(
                taskId = 11L,
                createdAt = 1L,
                status = XFavoritesSyncStatus.RUNNING,
                phase = "import",
                pagesSeen = 3,
                maxPages = 10,
                pagesUnbounded = false,
                itemsSeen = 30,
                addedItems = 0,
                existingItems = 0,
                historyComplete = false,
                latestComplete = false,
            ),
        )
        composeRule.onNodeWithText("正在导入收藏文章 · 已读取 3 页 · 30 条").assertIsDisplayed()
        composeRule.onNodeWithTag(SYNC_ACTION_TAG).assertIsNotEnabled()
        composeRule.onNodeWithText("取消同步").performScrollTo().performClick()
        assertEquals(1, cancelClicks)

        // The last result and a failure both stay readable on this page.
        uiState = uiState.copy(
            syncWork = XFavoritesSyncSnapshot(
                taskId = 11L,
                createdAt = 1L,
                finishedAt = 2L,
                status = XFavoritesSyncStatus.SUCCEEDED,
                phase = "complete",
                pagesSeen = 6,
                maxPages = 10,
                pagesUnbounded = false,
                itemsSeen = 60,
                addedItems = 3,
                existingItems = 12,
                historyComplete = false,
                latestComplete = true,
            ),
        )
        composeRule.onNodeWithText("最新收藏已检查 · 新增 3 条 · 已存在 12 条").assertIsDisplayed()

        // A failed run shows the fixed sentence of its trusted code, never stored text.
        uiState = uiState.copy(
            syncWork = XFavoritesSyncSnapshot(
                taskId = 12L,
                createdAt = 1L,
                finishedAt = 2L,
                status = XFavoritesSyncStatus.FAILED,
                phase = "",
                pagesSeen = 0,
                maxPages = 1,
                pagesUnbounded = false,
                itemsSeen = 0,
                addedItems = 0,
                existingItems = 0,
                historyComplete = false,
                latestComplete = false,
                failureCode = "auth_failed",
            ),
        )
        composeRule.onNodeWithText("同步失败，请稍后重试").performScrollTo().assertIsDisplayed()

        uiState = uiState.copy(rssEntryNeedsCredentials = true)
        composeRule.onNodeWithText("检查地址或访问令牌", substring = true).assertIsDisplayed()
        uiState = uiState.copy(
            rssEntryNeedsCredentials = false,
            syncWork = uiState.syncWork?.copy(failureCode = "rss_page_access_denied"),
        )
        composeRule.onNodeWithText("RSS 后续页面拒绝访问", substring = true).assertIsDisplayed()

        uiState = uiState.copy(
            syncErrorMessage = "外部收藏同步失败：订阅暂时无法读取",
            syncWork = null,
        )
        composeRule.onNodeWithText("外部收藏同步失败：订阅暂时无法读取").assertIsDisplayed()
        composeRule.onNodeWithTag(SYNC_ACTION_TAG).assertIsEnabled()

        // A rejected cancel stays visible while the run continues, and cancelling is still offered.
        uiState = uiState.copy(
            syncErrorMessage = null,
            cancelError = "取消请求失败，同步可能仍在继续",
            syncWork = XFavoritesSyncSnapshot(
                taskId = 11L,
                createdAt = 1L,
                status = XFavoritesSyncStatus.RUNNING,
                phase = "latest",
                pagesSeen = 3,
                maxPages = 10,
                pagesUnbounded = false,
                itemsSeen = 30,
                addedItems = 0,
                existingItems = 0,
                historyComplete = false,
                latestComplete = false,
            ),
        )
        composeRule.onNodeWithText("取消请求失败，同步可能仍在继续 · 正在同步最新收藏")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("取消同步").assertIsEnabled()

        // A disabled source explains itself instead of offering a button that cannot work.
        uiState = uiState.copy(
            cancelError = null,
            syncWork = null,
            isSourceEnabled = false,
        )
        composeRule.onNodeWithText(X_SOURCE_DISABLED_SYNC_REASON).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag(SYNC_ACTION_TAG).assertIsNotEnabled()

        // An unconfirmed draft is excluded from the sync target in plain words.
        uiState = uiState.copy(isSourceEnabled = true, urlInput = longSecretUrl)
        composeRule.onNodeWithText("未测试的新地址不会参与同步，同步仍使用已保存的订阅").assertDoesNotExist()
        uiState = uiState.copy(urlInput = "https://rss.example.test/private/new", isUrlDraft = true)
        composeRule.onNodeWithText("未测试的新地址不会参与同步，同步仍使用已保存的订阅")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun v6LayoutHandlesNarrowScreenLongUrlFailurePreviewSuccessAndBack() {
        var uiState by mutableStateOf(XFavoritesRssSettingsState(sourceId = 7L))
        var backClicks = 0
        var primaryClicks = 0

        composeRule.setContent {
            DailySatoriTheme(darkTheme = true) {
                XFavoritesRssSettingsContent(
                    state = uiState,
                    onBack = { backClicks += 1 },
                    onUrlChange = { next ->
                        uiState = uiState.copy(urlInput = next, previewSummary = null, errorMessage = null)
                    },
                    onPrimaryAction = { primaryClicks += 1 },
                    onImeDone = { primaryClicks += 1 },
                )
            }
        }

        // Minimal V6 elements + accessible >= 48dp touch targets
        composeRule.onNodeWithText("内容来源").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText("X 收藏").assertIsDisplayed()
        // A stored API source shows the RSS form only after the user asks for that draft.
        composeRule.onNodeWithTag("content-transport-rss").performClick()
        composeRule.onNodeWithText("收藏 RSS 地址").assertIsDisplayed()
        composeRule.onNodeWithText("测试订阅").assertIsDisplayed()

        // Back works
        composeRule.onNodeWithText("内容来源").performClick()
        assertEquals(1, backClicks)

        // Enter long URL and trigger test
        composeRule.onNodeWithText("粘贴私有 X 收藏 RSS 的 HTTPS 地址").performTextInput(longSecretUrl)
        composeRule.onNodeWithText("测试订阅").assertIsEnabled().performClick()
        assertEquals(1, primaryClicks)

        // Failure state shows single actionable message and retry label
        uiState = uiState.copy(errorMessage = "预览已过期，请重新测试订阅")
        composeRule.onNodeWithText("预览已过期，请重新测试订阅").assertIsDisplayed()
        composeRule.onNodeWithText("重新测试").assertIsDisplayed().assertIsEnabled()

        // Success preview state shows V6 copy and explicit confirmation button
        uiState = uiState.copy(
            errorMessage = null,
            previewSummary = XFavoritesRssPreviewSummary(
                newItems = 2,
                existingItems = 10,
                feedEntries = 12,
                scope = "current_window",
                expiresAt = 9_999_999_999_999L,
            ),
        )
        composeRule.onNodeWithText("可用 · 2 条新收藏").assertIsDisplayed()
        composeRule.onNodeWithText("不补历史 · 旧收藏保留").assertIsDisplayed()
        composeRule.onNodeWithText("确认为收藏并切换").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(2, primaryClicks)

        // Clearing URL immediately invalidates preview and resets button label
        composeRule.onNodeWithContentDescription("清空地址").performClick()
        composeRule.onNodeWithText("测试订阅").assertIsDisplayed()
    }

    @Test
    fun typedXRouteScopesViewModelPerEntryReentryIsCleanAndParentRefreshesLabel() {
        val createdVms = mutableListOf<NavScopedXSessionViewModel>()
        var switchedInRepo = false
        var popCount = 0
        var lastSavedNotice: String? = null
        val xSourceId = 42L

        composeRule.setContent {
            val navController = rememberNavController()
            DailySatoriTheme(darkTheme = false) {
                NavHost(navController = navController, startDestination = TestSourcesListRoute) {
                    composable<TestSourcesListRoute> { entry ->
                        var isSwitched by remember { mutableStateOf(switchedInRepo) }
                        val notice by entry.savedStateHandle.getStateFlow<String?>("xRssSwitchedNotice", null).collectAsState()
                        LaunchedEffect(notice) {
                            if (notice != null) {
                                lastSavedNotice = notice
                                isSwitched = switchedInRepo
                                entry.savedStateHandle["xRssSwitchedNotice"] = null
                            }
                        }
                        Column {
                            Text(
                                text = if (isSwitched) "私有 RSS" else "旧 X API · 待切换",
                                modifier = Modifier.clickable {
                                    navController.navigate(XFavoritesRssSettingsRoute(xSourceId))
                                },
                            )
                        }
                    }
                    composable<XFavoritesRssSettingsRoute> { entry ->
                        val route = entry.toRoute<XFavoritesRssSettingsRoute>()
                        val owner = requireNotNull(LocalViewModelStoreOwner.current)
                        val vm = remember(owner, route.sourceId) {
                            ViewModelProvider(
                                owner,
                                object : ViewModelProvider.Factory {
                                    @Suppress("UNCHECKED_CAST")
                                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                                        NavScopedXSessionViewModel(route.sourceId) { switchedInRepo = true }
                                            .also(createdVms::add) as T
                                },
                            )[NavScopedXSessionViewModel::class.java]
                        }
                        val state by vm.state.collectAsState()
                        LaunchedEffect(state.pendingCompletion) {
                            val completion = state.pendingCompletion ?: return@LaunchedEffect
                            vm.consumeCompletion(completion)
                            navController.previousBackStackEntry?.savedStateHandle?.set("xRssSwitchedNotice", completion.message)
                            popCount += 1
                            navController.popBackStack()
                        }
                        XFavoritesRssSettingsContent(
                            state = state,
                            onBack = { navController.popBackStack() },
                            onUrlChange = vm::updateUrl,
                            onPrimaryAction = vm::runPrimaryAction,
                            onImeDone = vm::runPrimaryAction,
                        )
                    }
                }
            }
        }

        // 1. Enter X route, enter draft URL + preview, then leave without saving
        composeRule.onNodeWithText("旧 X API · 待切换").assertIsDisplayed().performClick()
        // The RSS form is a draft the user opens explicitly on this stored API source.
        composeRule.onNodeWithTag("content-transport-rss").performClick()
        composeRule.onNodeWithText("粘贴私有 X 收藏 RSS 的 HTTPS 地址").performTextInput(longSecretUrl)
        composeRule.onNodeWithText("测试订阅").performClick()
        composeRule.onNodeWithText("确认为收藏并切换").assertIsDisplayed()
        composeRule.onNodeWithText("内容来源").performClick()
        composeRule.onNodeWithText("旧 X API · 待切换").assertIsDisplayed()

        // 2. Re-enter same sourceId: brand-new NavBackStackEntry & ViewModel, clean empty URL & no preview
        composeRule.onNodeWithText("旧 X API · 待切换").performClick()
        composeRule.waitForIdle()
        assertEquals(2, createdVms.size)
        assertNotSame(createdVms[0], createdVms[1])
        assertEquals("", createdVms[1].state.value.urlInput)
        assertFalse(createdVms[1].state.value.canConfirmSwitch)
        // Re-entering starts without a draft; opening it again shows a clean, empty form.
        composeRule.onNodeWithText("收藏 RSS 地址").assertDoesNotExist()
        composeRule.onNodeWithTag("content-transport-rss").performClick()
        composeRule.onNodeWithText("测试订阅").performScrollTo().assertIsDisplayed()

        // 3. Test and confirm switch -> pops once, refreshes parent label to "私有 RSS", no secret in savedStateHandle
        composeRule.onNodeWithText("粘贴私有 X 收藏 RSS 的 HTTPS 地址").performScrollTo().performTextInput(longSecretUrl)
        composeRule.onNodeWithText("测试订阅").performScrollTo().performClick()
        composeRule.onNodeWithText("确认为收藏并切换").performScrollTo().performClick()
        composeRule.onNodeWithText("私有 RSS").assertIsDisplayed()
        assertEquals(1, popCount)
        assertEquals("已切换为私有 RSS", lastSavedNotice)
        assertFalse(lastSavedNotice.orEmpty().contains("very-long-secret-token"))

        // 4. Re-enter same sourceId after switch -> stays on X screen (never auto-pops!), brand-new clean VM
        composeRule.onNodeWithText("私有 RSS").performClick()
        composeRule.waitForIdle()
        assertEquals(3, createdVms.size)
        assertNotSame(createdVms[1], createdVms[2])
        assertTrue(createdVms[2].state.value.pendingCompletion == null)
        assertEquals("", createdVms[2].state.value.urlInput)
        composeRule.onNodeWithText("X 收藏").assertIsDisplayed()
        // A fresh entry never reopens the previous draft; the user opens it again explicitly.
        composeRule.onNodeWithText("收藏 RSS 地址").assertDoesNotExist()
        composeRule.onNodeWithTag("content-transport-rss").performClick()
        composeRule.onNodeWithText("测试订阅").performScrollTo().assertIsDisplayed()
        assertEquals(1, popCount)
    }

    @Test
    fun newXCreationFromEmptySourcesNavigatesViaTypedRoutePopsOnceToRefreshedListAndPreservesNewsAndGitHub() {
        val createdVms = mutableListOf<NavScopedXSessionViewModel>()
        var hasCreatedX = false
        var popCount = 0
        var newsClicks = 0
        var gitHubClicks = 0
        var lastSavedNotice: String? = null

        composeRule.setContent {
            val navController = rememberNavController()
            DailySatoriTheme(darkTheme = true) {
                NavHost(navController = navController, startDestination = TestSourcesListRoute) {
                    composable<TestSourcesListRoute> { entry ->
                        var showAdd by remember { mutableStateOf(false) }
                        var listHasX by remember { mutableStateOf(hasCreatedX) }
                        val notice by entry.savedStateHandle.getStateFlow<String?>("xRssSwitchedNotice", null).collectAsState()
                        LaunchedEffect(notice) {
                            if (notice != null) {
                                lastSavedNotice = notice
                                showAdd = false
                                listHasX = hasCreatedX
                                entry.savedStateHandle["xRssSwitchedNotice"] = null
                            }
                        }
                        if (showAdd) {
                            Column {
                                Text("新闻 RSS", modifier = Modifier.clickable { newsClicks += 1 })
                                Text(
                                    "X 收藏 RSS",
                                    modifier = Modifier.clickable {
                                        navController.navigate(XFavoritesRssSettingsRoute(null))
                                    },
                                )
                                Text("GitHub Stars", modifier = Modifier.clickable { gitHubClicks += 1 })
                            }
                        } else {
                            Column {
                                Text("新增来源", modifier = Modifier.clickable { showAdd = true })
                                Text(if (listHasX) "X 收藏 · 私有 RSS" else "尚无 X 收藏")
                            }
                        }
                    }
                    composable<XFavoritesRssSettingsRoute> { entry ->
                        val route = entry.toRoute<XFavoritesRssSettingsRoute>()
                        val owner = requireNotNull(LocalViewModelStoreOwner.current)
                        val vm = remember(owner, route.sourceId) {
                            ViewModelProvider(
                                owner,
                                object : ViewModelProvider.Factory {
                                    @Suppress("UNCHECKED_CAST")
                                    override fun <T : ViewModel> create(modelClass: Class<T>): T =
                                        NavScopedXSessionViewModel(route.sourceId) { hasCreatedX = true }
                                            .also(createdVms::add) as T
                                },
                            )[NavScopedXSessionViewModel::class.java]
                        }
                        val state by vm.state.collectAsState()
                        LaunchedEffect(state.pendingCompletion) {
                            val completion = state.pendingCompletion ?: return@LaunchedEffect
                            vm.consumeCompletion(completion)
                            navController.previousBackStackEntry?.savedStateHandle?.set(
                                "xRssSwitchedNotice",
                                completion.message,
                            )
                            popCount += 1
                            navController.popBackStack()
                        }
                        XFavoritesRssSettingsContent(
                            state = state,
                            onBack = { navController.popBackStack() },
                            onUrlChange = vm::updateUrl,
                            onPrimaryAction = vm::runPrimaryAction,
                            onImeDone = vm::runPrimaryAction,
                        )
                    }
                }
            }
        }

        // 1. Start with no X source, open Add Source, verify News RSS and GitHub Stars legacy entries remain wired
        composeRule.onNodeWithText("尚无 X 收藏").assertIsDisplayed()
        composeRule.onNodeWithText("新增来源").performClick()
        composeRule.onNodeWithText("新闻 RSS").performClick()
        composeRule.onNodeWithText("GitHub Stars").performClick()
        assertEquals(1, newsClicks)
        assertEquals(1, gitHubClicks)

        // 2. Open new X RSS route (sourceId == null), preview, confirm save -> pops once straight to refreshed list
        composeRule.onNodeWithText("X 收藏 RSS").performClick()
        composeRule.waitForIdle()
        assertEquals(1, createdVms.size)
        assertEquals(null, createdVms[0].sourceId)
        composeRule.onNodeWithText("粘贴私有 X 收藏 RSS 的 HTTPS 地址").performTextInput(longSecretUrl)
        composeRule.onNodeWithText("测试订阅").performClick()
        composeRule.onNodeWithText("可用 · 2 条新收藏").assertIsDisplayed()
        composeRule.onNodeWithText("不补历史 · 仅当前窗口").assertIsDisplayed()
        composeRule.onNodeWithText("确认为收藏并保存").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertEquals(1, popCount)
        assertEquals("已保存 X 收藏私有 RSS", lastSavedNotice)
        composeRule.onNodeWithText("X 收藏 · 私有 RSS").assertIsDisplayed()

        // 3. Re-opening new X RSS route creates a fresh clean VM with empty URL and no preview
        composeRule.onNodeWithText("新增来源").performClick()
        composeRule.onNodeWithText("X 收藏 RSS").performClick()
        composeRule.waitForIdle()
        assertEquals(2, createdVms.size)
        assertNotSame(createdVms[0], createdVms[1])
        assertEquals("", createdVms[1].state.value.urlInput)
        assertFalse(createdVms[1].state.value.canConfirmSwitch)
        composeRule.onNodeWithText("测试订阅").assertIsDisplayed()
    }

    @Test
    fun inFlightCommitBlocksToolbarAndSystemBackSchedulesOncePopsOnceAndStalePopNeverPopsParent() {
        val sampleRss = """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>X</title>
            |<item><guid>g-1</guid><title>Post 1</title><link>https://x.com/alice/status/5001</link><description>b1</description></item>
            |<item><guid>g-2</guid><title>Post 2</title><link>https://x.com/alice/status/5002</link><description>b2</description></item>
            |</channel></rss>""".trimMargin()
        val requestCount = AtomicInteger(0)
        val commitNetworkEntered = CountDownLatch(1)
        val commitNetworkRelease = CompletableDeferred<Unit>()
        val scheduleEntered = CountDownLatch(1)
        val scheduleRelease = CountDownLatch(1)
        val scheduledSourceIds = Collections.synchronizedList(mutableListOf<Long>())
        var noticeCount = 0
        var lastSavedNotice: String? = null
        var xEntryId: String? = null
        var capturedNavController: androidx.navigation.NavHostController? = null
        var triggerSystemBack: (() -> Unit)? = null

        AndroidSqliteDriver(
            DailySatoriDatabase.Schema,
            RuntimeEnvironment.getApplication(),
            null,
        ).use { driver ->
            val db = DailySatoriDatabase(driver)
            val sources = ExternalFavoriteSourceRepository(db)
            val items = ExternalFavoriteItemRepository(db)
            val client = HttpClient(MockEngine {
                val reqNo = requestCount.incrementAndGet()
                // Request 1 = unconfirmed preview; Request 2 = second entry preview; Request 3 = createFromPreview re-read
                if (reqNo == 3) {
                    commitNetworkEntered.countDown()
                    commitNetworkRelease.await()
                }
                respond(
                    content = sampleRss,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                )
            }) {
                followRedirects = false
            }
            val rssService = XFavoritesRssSourceService(
                sources = sources,
                items = items,
                reader = XFavoritesRssReader(RemoteNewsService(client)),
                nowMs = { 2_000_000L },
            )

            composeRule.setContent {
                val navController = rememberNavController()
                capturedNavController = navController
                val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                triggerSystemBack = { backDispatcher?.onBackPressed() }
                DailySatoriTheme(darkTheme = false) {
                    NavHost(navController = navController, startDestination = TestSourcesListRoute) {
                        composable<TestSourcesListRoute> { entry ->
                            var listHasX by remember { mutableStateOf(sources.getAll().isNotEmpty()) }
                            val notice by entry.savedStateHandle
                                .getStateFlow<String?>("xRssSwitchedNotice", null)
                                .collectAsState()
                            LaunchedEffect(notice) {
                                if (notice != null) {
                                    noticeCount += 1
                                    lastSavedNotice = notice
                                    listHasX = sources.getAll().isNotEmpty()
                                    entry.savedStateHandle["xRssSwitchedNotice"] = null
                                }
                            }
                            Column {
                                Text(
                                    text = if (listHasX) "父页：X 收藏 · 私有 RSS" else "父页：添加 X 收藏",
                                    modifier = Modifier.clickable { navController.navigate(XFavoritesRssSettingsRoute(null)) },
                                )
                            }
                        }
                        composable<XFavoritesRssSettingsRoute> { entry ->
                            xEntryId = entry.id
                            val owner = requireNotNull(LocalViewModelStoreOwner.current)
                            val vm = remember(owner) {
                                ViewModelProvider(
                                    owner,
                                    object : ViewModelProvider.Factory {
                                        @Suppress("UNCHECKED_CAST")
                                        override fun <T : ViewModel> create(modelClass: Class<T>): T =
                                            XFavoritesRssSettingsViewModel(
                                                sourceId = null,
                                                sourceRepo = sources,
                                                rssService = rssService,
                                                onSchedulePeriodicSync = { source ->
                                                    scheduledSourceIds.add(source.id)
                                                    scheduleEntered.countDown()
                                                    assertTrue(scheduleRelease.await(5, TimeUnit.SECONDS))
                                                },
                                                ioDispatcher = Dispatchers.IO,
                                                nowMs = { 2_000_000L },
                                            ) as T
                                    },
                                )[XFavoritesRssSettingsViewModel::class.java]
                            }
                            val state by vm.state.collectAsState()
                            LaunchedEffect(state.pendingCompletion) {
                                val completion = state.pendingCompletion ?: return@LaunchedEffect
                                vm.consumeCompletion(completion)
                                popXFavoritesRssEntry(navController, entry.id, completion.message)
                            }
                            XFavoritesRssSettingsContent(
                                state = state,
                                onBack = { popXFavoritesRssEntry(navController, entry.id) },
                                onUrlChange = vm::updateUrl,
                                onPrimaryAction = vm::runPrimaryAction,
                                onImeDone = vm::runPrimaryAction,
                            )
                        }
                    }
                }
            }

            // 1. Unconfirmed preview + system back leaves immediately, saves nothing, and stale pop is rejected
            composeRule.onNodeWithText("父页：添加 X 收藏").assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            val departedEntryId = requireNotNull(xEntryId)
            composeRule.onNodeWithText("粘贴私有 X 收藏 RSS 的 HTTPS 地址").performTextInput(longSecretUrl)
            composeRule.onNodeWithText("测试订阅").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching { composeRule.onNodeWithText("确认为收藏并保存").assertIsDisplayed() }.isSuccess
            }
            composeRule.runOnIdle { triggerSystemBack?.invoke() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("父页：添加 X 收藏").assertIsDisplayed()
            assertTrue(sources.getAll().isEmpty())
            assertTrue(scheduledSourceIds.isEmpty())
            var departedPopResult = true
            composeRule.runOnIdle {
                departedPopResult = popXFavoritesRssEntry(requireNotNull(capturedNavController), departedEntryId, "晚到通知")
            }
            composeRule.waitForIdle()
            assertFalse(departedPopResult)
            assertEquals(0, noticeCount)
            composeRule.onNodeWithText("父页：添加 X 收藏").assertIsDisplayed()

            // 2. Re-enter, preview, confirm save -> hold pre-commit feed re-read open
            composeRule.onNodeWithText("父页：添加 X 收藏").performClick()
            composeRule.waitForIdle()
            val activeEntryId = requireNotNull(xEntryId)
            composeRule.onNodeWithText("粘贴私有 X 收藏 RSS 的 HTTPS 地址").performTextInput(longSecretUrl)
            composeRule.onNodeWithText("测试订阅").performClick()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching { composeRule.onNodeWithText("确认为收藏并保存").assertIsDisplayed() }.isSuccess
            }
            composeRule.onNodeWithText("确认为收藏并保存").performClick()
            assertTrue(commitNetworkEntered.await(5, TimeUnit.SECONDS))
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching { composeRule.onNodeWithText("保存中…").assertIsDisplayed() }.isSuccess
            }

            // 2a. During in-flight pre-commit save, BOTH toolbar back and system back are blocked
            composeRule.onNodeWithText("内容来源").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("保存中…").assertIsDisplayed()
            composeRule.runOnIdle { triggerSystemBack?.invoke() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("保存中…").assertIsDisplayed()
            assertTrue(scheduledSourceIds.isEmpty())

            // 2b. Release network -> DB row commits and enters local periodic registration; hold it open
            commitNetworkRelease.complete(Unit)
            assertTrue(scheduleEntered.await(5, TimeUnit.SECONDS))
            composeRule.onNodeWithText("内容来源").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("保存中…").assertIsDisplayed()
            composeRule.runOnIdle { triggerSystemBack?.invoke() }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("保存中…").assertIsDisplayed()
            assertEquals(1, scheduledSourceIds.size)

            // 3. Release periodic registration -> the page stays on the saved account with its sync entry,
            // so the user can sync right there instead of hunting for another menu.
            scheduleRelease.countDown()
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                runCatching {
                    composeRule.onNodeWithText("已保存 X 收藏私有 RSS，可直接同步收藏").assertIsDisplayed()
                }.isSuccess
            }
            composeRule.waitForIdle()
            assertEquals(1, sources.getAll().size)
            assertEquals(listOf(sources.getAll().single().id), scheduledSourceIds.toList())
            composeRule.onNodeWithText("同步收藏").assertIsDisplayed()
            // This harness wires no sync queue, so the entry is honest about it instead of pretending.
            composeRule.onNodeWithTag(SYNC_ACTION_TAG).assertIsNotEnabled()
            assertEquals(0, noticeCount)
            assertEquals(null, lastSavedNotice)

            // 4. Leaving explicitly pops once to the refreshed parent row, and a stale pop of that entry is
            // still rejected so the parent is never popped twice.
            composeRule.onNodeWithText("内容来源").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("父页：X 收藏 · 私有 RSS").assertIsDisplayed()
            var stalePopResult = true
            composeRule.runOnIdle {
                stalePopResult = popXFavoritesRssEntry(requireNotNull(capturedNavController), activeEntryId, "陈旧通知")
            }
            composeRule.waitForIdle()
            assertFalse(stalePopResult)
            assertEquals(0, noticeCount)
            assertEquals(null, lastSavedNotice)
            composeRule.onNodeWithText("父页：X 收藏 · 私有 RSS").assertIsDisplayed()
            client.close()
        }
    }
}
