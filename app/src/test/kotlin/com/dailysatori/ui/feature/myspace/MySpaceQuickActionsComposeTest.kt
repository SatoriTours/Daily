package com.dailysatori.ui.feature.myspace

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.dailysatori.data.repository.SettingRepository
import com.dailysatori.service.i18n.I18nService
import com.dailysatori.shared.db.DailySatoriDatabase
import com.dailysatori.ui.feature.profile.ProfileUiState
import com.dailysatori.ui.theme.DailySatoriTheme
import kotlin.math.abs
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h800dp-xhdpi")
class MySpaceQuickActionsComposeTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var driver: AndroidSqliteDriver

    @Before
    fun setUp() {
        driver = AndroidSqliteDriver(DailySatoriDatabase.Schema, app, null)
        val i18n = I18nService(SettingRepository(DailySatoriDatabase(driver)))
        i18n.loadTranslationBundle(
            "zh",
            app.assets.open("i18n/zh.txt").bufferedReader().use { it.readText() },
        )
        startKoin { modules(module { single { i18n } }) }
    }

    @After
    fun tearDown() {
        runCatching { stopKoin() }
        driver.close()
    }

    @Test
    fun fourEntriesStayAlignedAndFourTwoDigitStatusesAreRightAlignedSingleLineItems() {
        var taskClicks = 0
        var pendingClicks = 0
        val state = ProfileUiState(
            pendingTaskCount = 23,
            runningTaskCount = 12,
            queuedTaskCount = 34,
            pausedTaskCount = 56,
            taskAttentionCount = 23,
        )
        compose.setContent {
            DailySatoriTheme(darkTheme = true) {
                Surface(Modifier.fillMaxWidth()) {
                    MyQuickActions(
                        state = state,
                        onAddReminder = {},
                        onChat = {},
                        onFavorites = {},
                        onTasks = { taskClicks++ },
                        onTaskFailures = { pendingClicks++ },
                    )
                }
            }
        }

        val entryLabels = listOf("与我聊聊", "我的收藏", "添加提醒", "任务中心")
        val entries = entryLabels.map { compose.onNodeWithText(it).fetchSemanticsNode() }
        val top = entries.first().boundsInRoot.top
        val height = entries.first().boundsInRoot.height
        entries.forEach { entry ->
            assertEquals(top, entry.boundsInRoot.top, 1f, "four entry icons/titles must align")
            assertEquals(height, entry.boundsInRoot.height, 1f, "four entry icons/titles must share height")
            assertTrue(entry.boundsInRoot.width >= 48f && entry.boundsInRoot.height >= 48f,
                "entry touch target must stay at least 48dp")
        }
        val taskEntry = entries.last()

        val statusTexts = listOf("待处理 23", "执行中 12", "排队中 34", "已暂停 56")
        val statusNodes = statusTexts.map { compose.onNodeWithText(it).fetchSemanticsNode() }
        statusNodes.forEachIndexed { index, node ->
            assertNotNull(node.config.getOrNull(SemanticsProperties.HideFromAccessibility),
                "status text must not become a second accessibility focus")
            assertEquals(null, node.config.getOrNull(SemanticsActions.OnClick),
                "status text must not expose a duplicate click node")
            assertTrue(node.boundsInRoot.top >= taskEntry.boundsInRoot.bottom,
                "status summary belongs below the four entries")
            assertTrue(node.boundsInRoot.right <= taskEntry.boundsInRoot.right + 1f,
                "status summary must stay right aligned with the task entry")
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(statusTexts[index])
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertEquals(1, layout.lineCount, "each status item stays on one line without truncation")
            assertEquals(statusTexts[index].length, layout.getLineEnd(0),
                "status item must lay out its full text without clipping")
            assertFalse(layout.isLineEllipsized(0), "status item must not be ellipsized")
        }
        val rightEdge = statusNodes.maxOf { it.boundsInRoot.right }
        assertTrue(abs(rightEdge - taskEntry.boundsInRoot.right) <= 1.5f,
            "the rightmost status item must align to the task entry right edge")
        assertTrue(compose.onAllNodes(hasText("/", substring = true)).fetchSemanticsNodes().isEmpty(),
            "status summary must not use slash separators")

        val stateDescriptions = compose.onAllNodes(
            androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription),
        ).fetchSemanticsNodes()
        assertEquals(1, stateDescriptions.size, "summary must be announced once at the task entry")
        assertEquals(
            "待处理 23，执行中 12，排队中 34，已暂停 56",
            stateDescriptions.single().config[SemanticsProperties.StateDescription],
        )

        compose.onNodeWithText("任务中心").performClick()
        compose.waitForIdle()
        assertEquals(1, taskClicks, "task entry still opens task center")
        compose.onNodeWithText("待处理 23").performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(1, taskClicks)
        assertEquals(1, pendingClicks, "tapping Pending opens actionable failures")
    }

    @Test
    fun zeroCountsHideTheSummaryRowAndAnnounceNoTasksOnce() {
        compose.setContent {
            DailySatoriTheme(darkTheme = true) {
                Surface(Modifier.fillMaxWidth()) {
                    MyQuickActions(
                        state = ProfileUiState(),
                        onAddReminder = {},
                        onChat = {},
                        onFavorites = {},
                        onTasks = {},
                    )
                }
            }
        }

        compose.onNodeWithText("任务中心").assertExists()
        (listOf("待处理", "执行中", "排队中", "已暂停")).forEach {
            assertTrue(compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isEmpty(),
                "zero category must not render: " + it)
        }
        val descriptions = compose.onAllNodes(
            androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription),
        )
        descriptions.assertCountEquals(1)
        assertEquals(
            "当前无任务",
            descriptions.fetchSemanticsNodes().single().config[SemanticsProperties.StateDescription],
        )
    }

    @Test
    fun fourTwoDigitStatusesWrapOnlyAsWholeItemsOnNarrowWidth() {
        val state = ProfileUiState(
            pendingTaskCount = 23,
            runningTaskCount = 12,
            queuedTaskCount = 34,
            pausedTaskCount = 56,
            taskAttentionCount = 23,
        )
        compose.setContent {
            DailySatoriTheme(darkTheme = true) {
                Surface {
                    Box(Modifier.width(130.dp)) {
                        MyQuickActions(
                            state = state,
                            onAddReminder = {},
                            onChat = {},
                            onFavorites = {},
                            onTasks = {},
                        )
                    }
                }
            }
        }

        val taskEntry = compose.onNodeWithText("任务中心").fetchSemanticsNode().boundsInRoot
        val statusTexts = listOf("待处理 23", "执行中 12", "排队中 34", "已暂停 56")
        val nodes = statusTexts.associateWith { text ->
            compose.onNodeWithText(text).fetchSemanticsNode()
        }
        val lines = nodes.values.groupBy { kotlin.math.round(it.boundsInRoot.top) }
        assertTrue(lines.size >= 2, "narrow width must wrap whole status items onto another line")
        nodes.forEach { (text, node) ->
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(1, layouts.single().lineCount, "wrapped item must not split internally: " + text)
            assertEquals(text.length, layouts.single().getLineEnd(0))
            assertFalse(layouts.single().isLineEllipsized(0))
        }
        lines.values.forEach { lineNodes ->
            val rightEdge = lineNodes.maxOf { it.boundsInRoot.right }
            assertTrue(abs(rightEdge - taskEntry.right) <= 1.5f,
                "each wrapped status line stays right aligned with the task entry")
        }
    }
}
