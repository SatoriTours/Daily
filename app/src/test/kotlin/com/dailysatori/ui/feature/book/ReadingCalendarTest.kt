package com.dailysatori.ui.feature.book

import com.dailysatori.service.book.BookArtTheme
import com.dailysatori.shared.db.Book_viewpoint
import java.time.LocalDate
import kotlin.test.*

class ReadingCalendarTest {
    private fun point(id: Long, title: String, body: String = "") =
        Book_viewpoint(id, 5, title, body, "", "ready", "", "", "", 0, 0)

    @Test
    fun rotationFollowsLocalDatesButNotReloadsOrManualSelection() {
        val date = LocalDate.of(2026, 12, 31)
        val points = (1L..5).map { point(it, "观点$it") }
        val state = BooksState(currentBookId = 5, readingDate = date).loaded(points)
        val next = date.plusDays(1)
        val manual = state.copy(currentPage = (state.currentPage + 2) % 5)
        assertEquals(manual.currentPage, manual.onDate(date).loaded(points).currentPage)
        assertEquals((state.currentPage + 1) % 5, manual.onDate(next).currentPage)
        assertEquals(state.currentPage, state.onDate(date.plusDays(5)).currentPage)
        assertEquals(0, state.loaded(emptyList()).currentPage)
        assertEquals(0, state.loaded(points.take(1)).currentPage)
        assertEquals(4, state.copy(viewpointsLoadedFor = null, requestedPage = 4).loaded(points).currentPage)
    }

    @Test
    fun matchesSemanticsAndUsesAStableFallbackAcrossTheDailyWrap() {
        val themes = listOf("初心", "自由", "成长", "勇气", "关系", "接纳", "坚持", "独处")
        val points = themes.mapIndexed { i, title -> point(i.toLong(), title, "坚持") }
        assertEquals(BookArtTheme.entries, readingArt(points).map { it.theme })
        val repeated = (1L..12).map { point(it, if (it < 5) "自由" else "题目$it") }
        val art = readingArt(repeated)
        assertEquals(art, readingArt(repeated))
        assertTrue((art + art.first()).zipWithNext().all { it.first != it.second })
        assertEquals(BookArtTheme.Garden, readingArt(listOf(point(1, "留一扇窗", "信任让彼此理解"))).single().theme)
        val pair = readingArt(listOf(point(1, "另一条路", "各自独处"), point(2, "独处也是机会")))
        assertEquals(BookArtTheme.Snow, pair.last().theme)
        assertNotEquals(pair.first(), pair.last())
    }

    @Test
    fun allHundredPaintingsAreReachableAndStayStableAcrossReloads() {
        val signals = listOf("湖面", "海浪", "树林", "日出", "花园", "雨天", "麦田", "雪山",
            "扁舟", "红梅", "街角书店", "海边列车", "绿植", "小狗", "梯田", "灯塔",
            "橘猫", "木栈道", "竹林", "白鹤", "骑行", "红邮筒", "陶杯", "阳台",
            "渔舟", "热气球", "撑伞", "海鸥", "石桌", "木长椅", "木桥", "毛线团", "麦垛",
            "银杏", "狐狸", "飞鱼", "锦鲤", "电车", "斑鸠", "红鹿", "木舟", "风车", "缆车",
            "白花", "雪屋", "莲池", "寄居蟹", "风铃", "瀑布", "飞燕", "古松", "牧童", "小雀",
            "渔网", "云海", "青蛙", "幼鹿", "渔翁", "兰花", "竹笋", "礁石", "乌篷船", "高粱",
            "登山", "柠檬", "雪人", "海湾", "露营", "花车", "果园", "天鹅", "车站", "南瓜",
            "滑冰", "蘑菇", "木门", "岩洞", "面包", "刺猬", "海星", "棉花", "拖鞋", "背包",
            "蜻蜓", "纸船", "松鼠", "风筝", "薰衣草", "木筏", "蓝莓派", "雪橇", "蜜蜂", "鸳鸯",
            "树屋", "海龟", "跑步", "蔷薇", "蜗牛", "稻草人", "极光")
        val rows = signals.mapIndexed { i, word -> point(i.toLong(), "从${word}读懂人生") }
        val pictures = readingArt(rows)
        assertEquals(100, pictures.map { it.drawable }.distinct().size)
        assertEquals(pictures, readingArt(rows.map { it.copy(id = it.id + 250, updated_at = 827) }))
        assertEquals(pictures, rows.map { readingArt(listOf(it)).single() })
    }

    @Test
    fun sameThemeUsesEveryVariantAndNeverRepeatsAcrossTheWrap() {
        val rows = (1L..27L).map { point(it, "自由与探索的第${it}步") }
        val pictures = readingArt(rows)
        assertEquals(ReadingArt.entries.filter { it.theme == BookArtTheme.Sea }.toSet(), pictures.toSet())
        assertTrue(pictures.all { it.theme == BookArtTheme.Sea })
        assertTrue((pictures + pictures.first()).zipWithNext().none { it.first == it.second })
        assertEquals(pictures, readingArt(rows))
    }

    @Test
    fun hintsConstrainTheThemeAndUntrustedMetadataFallsBackToLocalWords() {
        assertEquals(8, BookArtTheme.entries.size)
        assertEquals(100, ReadingArt.entries.size)
        val old = point(9, "坚守心里的灯塔", "热茶")
        for (theme in BookArtTheme.entries) {
            val pool = ReadingArt.entries.filter { it.theme == theme }
            assertTrue(pool.size in 12..13)
            val hint = """{"readingArtTheme":"${theme.id}"}"""
            val hinted = old.copy(outline_json = hint)
            assertTrue(readingArt(List(10) { hinted }).all { it in pool })
            val sameTheme = readingArt((1L..27L).map { point(it, "观点$it").copy(outline_json = hint) })
            assertEquals(pool.toSet(), sameTheme.toSet())
            assertTrue((sameTheme + sameTheme.first()).zipWithNext().none { it.first == it.second })
        }
        assertEquals(ReadingArt.Tea, readingArt(listOf(old.copy(outline_json = """{"readingArtTheme":"rain"}"""))).single())
        for (legacy in listOf("", "[1]", "{broken", """{"info":"rain"}""", """{"readingArtTheme":"wrong"}""",
            """{"readingArtTheme":["rain"]}""", """{"artTheme":"rain"}""")) {
            assertEquals(ReadingArt.Lighthouse, readingArt(listOf(old.copy(outline_json = legacy))).single())
        }
        val varied = readingArt((1L..10L).map { point(it, "观点$it") })
        assertEquals(10, varied.distinct().size)
        val mix = listOf("自由", "勇气", "成长", "关系", "初心", "接纳", "坚持", "独处", "自由", "关系")
        assertEquals(10, readingArt(mix.mapIndexed { i, title -> point(i.toLong(), title) }).distinct().size)
    }

    @Test
    fun shortQuotesKeepPhrasesAndPunctuationIntactWithoutChangingText() {
        val title = "真正重要的东西，只有用心才能看见。"
        val lines = quoteLines(title, listOf(2, 4, 5, 7, 8, 10, 12, 14, 16, 17))
        assertEquals("真正重要的东西，\n只有用心\n才能看见。", lines)
        assertEquals(title, lines.replace("\n", ""))
        assertEquals("在路上", quoteLines("在路上", emptyList()))
        assertEquals("Stay curious", quoteLines("Stay curious", emptyList()))
        val long = "要认真做事，也要认真生活。".repeat(6)
        assertEquals(long, quoteLines(long, emptyList()))
    }

    @Test
    fun lunarLabelsCoverMonthEdgesAndLeapMonth() {
        assertEquals("农历正月初一", lunarLabel(0, 1, false))
        assertEquals("农历闰六月初十", lunarLabel(5, 10, true))
        assertEquals("农历冬月二十", lunarLabel(10, 20, false))
        assertEquals("农历腊月三十", lunarLabel(11, 30, false))
    }
}
