package com.dailysatori.ui.feature.unifiednews

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import com.dailysatori.ui.component.appbar.HomeCompactTab
import com.dailysatori.ui.theme.DailySatoriTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w360dp-h640dp-xhdpi")
class UnifiedNewsPagerComposeTest {
    @get:Rule val compose = createComposeRule()

    private val summary = UnifiedNewsSourceSelection.Summary
    private val sourceA = UnifiedNewsSourceSelection.RemoteSource(1, "订阅甲")
    private val sourceB = UnifiedNewsSourceSelection.RemoteSource(2, "订阅乙")
    private val hotlists = UnifiedNewsSourceSelection.Hotlists
    private val selection = MutableStateFlow<UnifiedNewsSourceSelection>(summary)
    private val pages = mutableStateOf(listOf(summary, sourceA, sourceB, hotlists))
    private var scrollToTopCount = 0

    @Test
    fun clickingBWhileAIsBeingAppliedKeepsBSelectedAndDisplayed() {
        var clickedB = false
        showPager { applied, tabs ->
            if (applied == sourceA && !clickedB) {
                clickedB = true
                tabs[2].onClick()
            }
        }
        compose.onNodeWithText("订阅甲").performClick()
        assertPage(sourceB)
        compose.runOnIdle { assertEquals(true, clickedB) }
        compose.onNodeWithText("订阅乙").performClick()
        compose.runOnIdle { assertEquals(1, scrollToTopCount) }
    }

    @Test
    fun realSwipeExternalSelectionAndSourceChangesFollowStableIdentity() {
        showPager()
        compose.onNodeWithTag("source-pager").performTouchInput { swipeLeft() }
        assertPage(sourceA)
        compose.runOnIdle { selection.value = sourceB }
        assertPage(sourceB)
        compose.runOnIdle { pages.value = listOf(summary, sourceB, hotlists, sourceA) }
        assertPage(sourceB)
        compose.runOnIdle {
            pages.value = listOf(summary, hotlists, sourceA)
            selection.value = summary
        }
        assertPage(summary)
    }

    private fun showPager(onApplied: (UnifiedNewsSourceSelection, List<HomeCompactTab>) -> Unit = { _, _ -> }) {
        compose.setContent {
            val selected by selection.collectAsState()
            val currentPages = rememberUpdatedState(pages.value)
            val pager = rememberUnifiedNewsSourcePager(currentPages, selected, { selection.value }) { selection.value = it }
            val key = remember(currentPages) { unifiedNewsSourcePagerKey(currentPages) }
            val tabs = pages.value.mapIndexed { index, source ->
                HomeCompactTab(label(source)) {
                    pager.selectUnifiedNewsTab(index, selection.value == source,
                        onSelect = { selection.value = source }, onReselect = { scrollToTopCount++ })
                }
            }
            SideEffect { onApplied(selected, tabs) }
            DailySatoriTheme {
                Column(Modifier.fillMaxSize()) {
                    NewsFocusHeader(tabs, pager.currentPage.coerceIn(pages.value.indices), {}, {})
                    HorizontalPager(pager, Modifier.weight(1f).testTag("source-pager"), key = key) { index ->
                        currentPages.value.getOrNull(index)?.let { Text("正文 ${label(it)}") }
                    }
                }
            }
        }
    }

    private fun assertPage(source: UnifiedNewsSourceSelection) {
        compose.onNodeWithText(label(source)).assertIsSelected()
        compose.onNodeWithText("正文 ${label(source)}").assertIsDisplayed()
        compose.runOnIdle { assertEquals(source, selection.value) }
    }

    private fun label(source: UnifiedNewsSourceSelection): String = when (source) {
        is UnifiedNewsSourceSelection.RemoteSource -> source.name
        summary -> "汇总"
        else -> "热榜"
    }
}
