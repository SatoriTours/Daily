package com.dailysatori.ui.feature.home

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeIaTest {
    @Test fun startHeadlineSubscriptionOnlyForTheSelectedForegroundNewsTab() {
        assertTrue(isHeadlineTarget(TODAY_TAB_INDEX, null, null, true, false))
        for (other in listOf(MY_TAB_INDEX, DIARY_TAB_INDEX, READING_TAB_INDEX))
            assertFalse(isHeadlineTarget(other, null, null, true, false))
        assertFalse(isHeadlineTarget(TODAY_TAB_INDEX, 1L, null, true, false))
        assertFalse(isHeadlineTarget(TODAY_TAB_INDEX, null, 1L, true, false))
        assertFalse(isHeadlineTarget(TODAY_TAB_INDEX, null, null, false, false))
        assertFalse(isHeadlineTarget(TODAY_TAB_INDEX, null, null, true, true))
    }

    @Test
    fun reminderBadgeIsOnlyAttachedToMyTabAndHidesAtZero() {
        assertEquals(3, homeReminderBadgeCount(MY_TAB_INDEX, 3))
        assertEquals(0, homeReminderBadgeCount(MY_TAB_INDEX, 0))
        assertEquals(0, homeReminderBadgeCount(MY_TAB_INDEX, -1))
        assertEquals(0, homeReminderBadgeCount(DIARY_TAB_INDEX, 3))
        assertEquals(0, homeReminderBadgeCount(TODAY_TAB_INDEX, 3))
        assertEquals(0, homeReminderBadgeCount(READING_TAB_INDEX, 3))
    }
    @Test
    fun myTabDisplaysTodaysReminderBadge() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()
        assertTrue(source.contains("reminderViewModel.todayPendingCount.collectAsStateWithLifecycle()"))
        assertFalse(source.contains("reminderViewModel.reminders.collect"))
        val model = File("src/main/kotlin/com/dailysatori/ui/feature/reminder/ReminderViewModel.kt").readText()
        assertTrue(model.contains("combine(repository.observeBadgeCandidates(), localDayTicker())"))
        assertTrue(model.contains("ReminderSummary.todayPendingCount(reminders, today)"))
        assertTrue(source.contains("BadgedBox("))
        assertTrue(source.contains("homeReminderBadgeCount(index, todayReminderCount)"))
    }

    @Test
    fun homeTabsUseWeChatStyleInformationArchitecture() {
        assertEquals(listOf("今日", "日记", "读书", "我的"), tabs.map { it.label })
        assertEquals(0, TODAY_TAB_INDEX)
        assertEquals(1, DIARY_TAB_INDEX)
        assertEquals(2, READING_TAB_INDEX)
        assertEquals(3, MY_TAB_INDEX)
        assertTrue(tabs.indices.all(::homeBottomBarVisibleForTab))
    }

    @Test
    fun homeScreenRoutesTopLevelTabsToExpectedSurfaces() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()

        assertTrue(source.contains("TODAY_TAB_INDEX -> UnifiedNewsScreen"))
        assertTrue(source.contains("DIARY_TAB_INDEX -> DiaryScreen"))
        assertFalse(source.contains("DiaryTheme"))
        assertTrue(source.contains("DiaryScreen(onMyClick = onConfigureAi)"))
        assertFalse(source.contains("AiChatScreen("))
        assertTrue(source.contains("READING_TAB_INDEX -> BooksScreen"))
        assertTrue(source.contains("MY_TAB_INDEX -> MySpaceScreen"))
        assertFalse(source.contains("RECORDS_TAB_INDEX"))
        assertFalse(source.contains("RecordsScreen"))
        assertFalse(source.contains("TabItem(\"记录\""))
        assertFalse(source.contains("TabItem(\"新闻汇总\""))
    }

    @Test
    fun restoredFiveTabIndexCannotLeaveTheFourTabHomeBlank() {
        assertEquals(MY_TAB_INDEX, homeTabStateSaver.restore(4))
        assertEquals(TODAY_TAB_INDEX, homeTabStateSaver.restore(-1))
        assertEquals(READING_TAB_INDEX, homeTabStateSaver.restore(READING_TAB_INDEX))
    }

    @Test
    fun selectedBookStillSwitchesToReadingTab() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()

        assertTrue(source.contains("if (selectedBookId != null) selectedIndex = READING_TAB_INDEX"))
    }

    @Test
    fun bottomBarUsesCompactFloatingLiquidGlassStyle() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()

        assertTrue(source.contains("private val HomeBottomBarHeight = Height.touchTarget"),
            "紧凑底栏沿用统一的 48dp 触控目标高度，而不是 64dp")
        assertTrue(source.contains(".height(HomeBottomBarHeight)"), "底栏按该 48dp 常量布局")
        assertTrue(source.contains("private val HomeBottomBarIconSize = IconSize.l"))
        assertTrue(source.contains("RoundedCornerShape(Radius.xl)"), "底栏保持 24dp 悬浮圆角而非全药丸")
        assertFalse(source.contains("BorderStroke("))
        assertFalse(source.contains("border ="))
        assertTrue(source.contains(".navigationBarsPadding()"))
        assertFalse(source.contains("label = { Text(tab.label"), "底栏只保留图标，不显示文字")
        assertTrue(source.contains("if (calendar) {\n                    Text(tab.label"))
        assertTrue(source.contains("R.string.my_space_title"), "无文字图标保留无障碍标签")
        assertTrue(source.contains(".selectable(selected = selected, role = Role.Tab"), "每个入口至少保持可点击的标签页语义")
        assertTrue(source.contains("heightIn(min = Height.touchTarget)") || source.contains(".height(HomeBottomBarHeight)"),
            "图标入口保留足够触控高度")
        assertTrue(source.contains("MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)"), "选中态使用淡蓝圆角底")
        assertTrue(source.contains("consumeWindowInsets(innerPadding)"))
        assertFalse(source.contains("alwaysShowLabel = true"))
        assertTrue(source.contains("else -> tab.label"))
    }

    @Test
    fun onlyReadingCoverUsesLabeledNavigation() {
        for (tab in listOf(TODAY_TAB_INDEX, DIARY_TAB_INDEX, MY_TAB_INDEX)) {
            assertFalse(showReadingCoverNavigation(tab, true))
        }
        assertFalse(showReadingCoverNavigation(READING_TAB_INDEX, false))
        assertTrue(showReadingCoverNavigation(READING_TAB_INDEX, true))
    }

    @Test
    fun noHomeTabReservesAssistantComposerSpace() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()
        val tabContent = source.extractCallBlock("Crossfade(")

        assertTrue(tabContent.contains("modifier = Modifier.fillMaxSize()"))
        assertFalse(tabContent.contains("HomeAiInputHeight"))
        assertFalse(tabContent.contains("padding(bottom ="))
        assertFalse(source.contains("homeBottomBarContentBottomPadding"))
    }

    @Test
    fun homeBottomBarOnlyRendersInsideHomeTabs() {
        val source = File("src/main/kotlin/com/dailysatori/ui/feature/home/HomeScreen.kt").readText()
        val gate = "if (shouldShowHomeBottomBar(selectedIndex, isHotNewsDetailOpen))"
        assertTrue(source.contains(gate))
        val bottomBarGate = source.substringAfter(gate)

        assertTrue(bottomBarGate.contains("HomeBottomBarSurface("))
        assertFalse(source.contains("showMy"))
    }

    private fun String.extractCallBlock(anchor: String): String {
        assertTrue(contains(anchor), "Missing call anchor: $anchor")
        val start = indexOf(anchor)
        val bodyStart = indexOf('{', start)
        assertTrue(bodyStart >= 0, "Missing block body for call anchor: $anchor")

        var depth = 0
        for (index in bodyStart until length) {
            when (this[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return substring(start, index + 1)
                }
            }
        }
        throw AssertionError("Missing closing brace for call anchor: $anchor")
    }
}
