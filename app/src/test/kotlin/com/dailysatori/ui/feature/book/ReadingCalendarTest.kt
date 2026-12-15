package com.dailysatori.ui.feature.book

import com.dailysatori.service.book.BookArtTheme
import com.dailysatori.shared.db.Book_viewpoint
import kotlin.test.*

class ReadingCalendarTest {
    private fun point(id: Long, title: String, body: String = "") =
        Book_viewpoint(id, 5, title, body, "", "ready", "", "", "", 0, 0)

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

    @Test
    fun viewpointPreviewStripsMarkdownAndRepeatedTitleThenKeepsTwoSentences() {
        val content = "## 不落阶级\n\n**不落阶级**：不是用来标榜清高，而是提醒人放下固定标签。\n\n" +
            "> 禅宗常用[公案](https://example.com)让人看见当下的心。\n\n还有更多内容。"
        assertEquals(
            "不是用来标榜清高，而是提醒人放下固定标签。禅宗常用公案让人看见当下的心。",
            viewpointPreview("不落阶级", content, maxChars = 80),
        )
        assertEquals(
            "不落阶级不是固定标签，而是提醒人回到当下。",
            viewpointPreview("不落阶级", "不落阶级不是固定标签，而是提醒人回到当下。"),
        )
    }

    @Test
    fun viewpointPreviewCutsLongFirstSentenceAtNaturalClauseWithinLimit() {
        val preview = viewpointPreview(
            "标题",
            "这是一段很长的开场说明，它先交代背景和条件，然后继续补充更多细节，最后才落到真正的重点。第二句。",
            maxChars = 30,
        )
        assertTrue(preview.length <= 30, preview)
        assertTrue(preview.endsWith("…"), preview)
        assertTrue(preview.removeSuffix("…").endsWith("条件"), preview)
        assertTrue("第二句" !in preview, preview)
        assertEquals("这是一段很长的开场说明，它先交代背景和条件…", preview)
    }

    @Test
    fun viewpointPreviewDegradesToEmptyForBlankOrMarkdownOnlyContent() {
        assertEquals("", viewpointPreview("标题", ""))
        assertEquals("", viewpointPreview("标题", "  \n\t "))
        assertEquals("", viewpointPreview("标题", "---\n\n**  **\n> \n![图](https://example.com/a.png)"))
    }

    @Test
    fun coverTextUsesVerifiedZenQuoteOnlyForMatchingBookAndTitle() {
        val content = "不落阶级：不是用来标榜清高，而是提醒人放下固定标签。禅宗常用公案让人看见当下的心。"
        val explanation = "不是用来标榜清高，而是提醒人放下固定标签。禅宗常用公案让人看见当下的心。"
        for (book in listOf("禅宗公案", "《六祖坛经》")) {
            val cover = viewpointCoverText(book, "不落阶级", content)
            assertEquals("当何所务，即不落阶级？", cover.quote, book)
            assertEquals(explanation, cover.preview, book)
        }
        val other = viewpointCoverText("另一本书", "不落阶级", "不落阶级不是固定标签，而是提醒人回到当下。")
        assertEquals("不落阶级不是固定标签，而是提醒人回到当下。", other.quote)
        assertEquals("", other.preview)
    }

    @Test
    fun coverTextReusesUniqueSameBookDailyWisdomQuoteWithoutCrossBookMatch() {
        fun wisdom(id: String, book: String, quote: String) = WisdomEntry(
            id = id, book = book, author = "作者", ref = "品", edition = "底本", selfTranslated = false,
            quote = quote, content = "解读", story = "故事", storyTitle = "故事", storyNote = "注", artwork = 1,
        )
        val index = DailyWisdomQuoteIndex.from(listOf(wisdom("001", "六祖坛经", "不是风动，不是幡动，仁者心动。")))
        val found = viewpointCoverText("六祖坛经", "不是风动", "真正的风动不在外面，而在人心。", index)
        assertEquals("不是风动，不是幡动，仁者心动。", found.quote)
        assertEquals("真正的风动不在外面，而在人心。", found.preview)
        val crossBook = viewpointCoverText("另一本书", "不是风动", "真正的风动不在外面，而在人心。", index)
        assertEquals("真正的风动不在外面，而在人心。", crossBook.quote)
        assertEquals("", crossBook.preview)
        assertEquals(null, index.find("六祖坛经", "心动"))
        val ambiguous = DailyWisdomQuoteIndex.from(listOf(
            wisdom("001", "六祖坛经", "不是风动，不是幡动，仁者心动。"),
            wisdom("002", "六祖坛经", "不是风动，而是心在动。"),
        ))
        assertEquals(null, ambiguous.find("六祖坛经", "不是风动"))
    }

    @Test
    fun coverTextExtractsCompleteSentenceForShortConceptTitleAndDedupesPreview() {
        val content = "尊重别人的节奏，也给自己留下耐心。真正的陪伴，是让彼此在自己的节奏里慢慢成长。"
        val cover = viewpointCoverText("小王子", "尊重节奏", content)
        assertEquals("尊重别人的节奏，也给自己留下耐心。", cover.quote)
        assertEquals("真正的陪伴，是让彼此在自己的节奏里慢慢成长。", cover.preview)
        assertFalse(cover.preview.startsWith(cover.quote))

        val skipped = viewpointCoverText("小王子", "尊重节奏",
            "它只是等待。尊重别人的节奏，也给自己留下耐心。真正的陪伴，是让彼此慢慢成长。")
        assertEquals("尊重别人的节奏，也给自己留下耐心。", skipped.quote)
        assertEquals("真正的陪伴，是让彼此慢慢成长。", skipped.preview)
        val skippedEnd = viewpointCoverText("小王子", "尊重节奏",
            "它只是等待。尊重别人的节奏，也给自己留下耐心。")
        assertEquals("尊重别人的节奏，也给自己留下耐心。", skippedEnd.quote)
        assertEquals("", skippedEnd.preview)

        val heading = viewpointCoverText("小王子", "尊重节奏",
            "## 尊重节奏\n\n尊重别人的节奏，也给自己留下耐心。真正的陪伴，是让彼此慢慢成长。")
        assertEquals("尊重别人的节奏，也给自己留下耐心。", heading.quote)
    }

    @Test
    fun coverTextKeepsCompleteLongTitleAndSafelyFallsBackWhenNoUsableSentence() {
        val longTitle = "真正的自由不是随心所欲而是懂得承担自己每一个选择带来的后果与代价"
        val long = viewpointCoverText("一般书", longTitle,
            longTitle + "。自由不是逃避责任，而是在看清代价后仍愿意选择。")
        assertEquals(longTitle, long.quote)
        assertEquals("自由不是逃避责任，而是在看清代价后仍愿意选择。", long.preview)

        val empty = viewpointCoverText("某书", "耐心", "")
        assertEquals("耐心", empty.quote)
        assertEquals("", empty.preview)
        val noSentence = viewpointCoverText("某书", "耐心", "这只是半截。它也缺少主语。")
        assertEquals("耐心", noSentence.quote)
        assertEquals("这只是半截。它也缺少主语。", noSentence.preview)
        assertEquals("", viewpointCoverText("某书", "", "").quote)
    }
}
