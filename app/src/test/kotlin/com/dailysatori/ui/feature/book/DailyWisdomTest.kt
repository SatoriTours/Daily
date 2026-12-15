package com.dailysatori.ui.feature.book

import java.io.File
import java.time.LocalDate
import kotlinx.serialization.json.*
import kotlin.test.*

class DailyWisdomTest {
    private val catalog = File("src/main/res/raw/daily_wisdom.json")
    private val drawings = File("src/main/res/drawable-nodpi")
    private val approved = listOf(
        "001 002 003 005 006 007 009 011 012 014 015 016 017 018 019 020 021 022 023",
        "025 026 027 028 029 030 031 033 034 035",
        "036 037 038 039 040 041 044 045 046 047 048",
        "049 051 052 053 054 055 056 057 058 060 061 062 063 064 065 066",
        "068 069 071 072 073 074 075 076 077 078 079 082 083 084 085 086",
        "087 089 090 091 092 093 094 095 096 098 099 100 101 102 103 106",
        "107 108 109 110 111 112 113 114 116 117 118 120 121 122 124 125",
        "126 127 128 129 131 133 134 135 136 137 138 139 141 142 143 144",
        "145 146 147 148 149 150 151 154 155 156 157 158 159 160 162 164",
        "165 166 167 168 169 171 172 173 174 175 176 177 179 180 181 182",
        "183 185 186 187 189 190 191 192 193 194 195 197 198 199 200 201",
        "202 204 206 207 208 209 210 211 212 214 215 216",
        "217 218 219 220 221 222 223 224 225 227 228 229 230 231 232 233",
        "235 237 238 239 240 242 244 245 246 247 248 249 250 252 253 254",
        "255 256 257 258 259 260 263 264 265 266 267 268 270 271 272 273",
        "274 275 276 277 279 280 282 283 284 287 288 289 290 291 292 293",
        "294 295 296 297 298 300 301 302 303 304 305 306 308 309 310 311",
        "312 313 314 315 317 318 319 320 321 322 325 326 327 328 329 330",
        "331 332 333 335 336 337 339 340 341 343 344 345 346 347 348 349",
        "350 352 353 354 355 356 357 360 361 362 363 364 365",
    ).flatMap { it.split(" ") }
    private val selfTranslated = setOf(
        "006", "007", "015", "019", "021", "022", "029", "030", "031", "037", "038", "045", "046",
        "053", "054", "057", "061", "062", "066", "069", "078", "079", "086", "087", "090",
        "094", "095", "102", "103", "110", "111", "116", "118", "126", "127", "134", "135",
        "139", "142", "143", "151", "154", "159", "160", "167", "168", "175", "176", "177",
        "183", "189", "191", "192", "199", "200", "207", "208", "212", "215", "216",
        "224", "225", "227", "232", "233", "240", "248", "249", "250", "256", "257", "264",
        "265", "272", "273", "276", "280", "288", "289", "297", "298", "300", "305", "306",
        "309", "313", "314", "321", "322", "329", "330", "335", "337", "345", "346", "349",
        "353", "354", "361", "362",
    )

    private fun readings() = parseWisdom(catalog.readText()) { it.toInt() }

    @Test
    fun approvedTextKeepsItsOwnPageImageAndAttribution() {
        val entries = readings()
        assertEquals(305, entries.size)
        assertEquals(100, entries.count { it.selfTranslated })
        assertEquals("知是行之始，行是知之成。", entries.last().quote)
        assertEquals("卷上·第5条 · 维基文库", entries.last().sourceLine)
        assertEquals("相濡以沫，不如相忘于江湖。", entries.first().quote)
        assertTrue(entries.all { it.artwork == it.id.toInt() && it.sourceLine.contains(it.ref) })
        assertEquals("车辙里的一尾鲋鱼", entries.first().storyTitle)
        assertEquals("据《庄子·外物》寓言转述", entries.first().storyNote)
        assertFalse(entries.first().sourceLine.contains("自译"))
        assertTrue(entries.single { it.id == "021" }.sourceLine.contains("George Long 英译"))
        assertEquals(selfTranslated, entries.filter { "自译" in it.sourceLine }.map { it.id }.toSet())
        assertEquals("庄子", entries.single { it.id == "033" }.book)
        assertTrue(entries.single { it.id == "029" }.sourceLine.contains("Project Gutenberg · 45109"))
    }

    @Test
    fun longQuotesPreserveTheWholeTextAcrossLineBreaks() {
        val entries = readings().associateBy { it.id }
        for (id in listOf("041", "044", "047", "173", "181", "216", "232", "312", "315")) {
            val entry = entries.getValue(id)
            val lines = quoteLines(entry.quote, entry.quote.indices.toList())
            assertEquals(entry.quote, lines.replace("\n", ""))
            if (entry.quote.length <= 28) assertTrue('\n' in lines && lines.lines().all { it.isNotBlank() }, id)
            else assertEquals(entry.quote, lines)
        }
        assertTrue(entries.getValue("044").quote.endsWith("有胸中之山水。"))
        assertTrue(entries.getValue("047").quote.endsWith("枝、叶、花、实？"))
        assertTrue(entries.getValue("181").quote.endsWith("一时明白起来。"))
        assertTrue(entries.getValue("216").sourceLine.endsWith("Project Gutenberg · 1184 · 自译"))
    }

    @Test
    fun missingImageOrCorruptEntryNeverBorrowsAnotherPage() {
        val raw = catalog.readText()
        val subset = parseWisdom(raw) { if (it == "002") 0 else it.toInt() }
        assertEquals(listOf("001", "003", "005"), subset.take(3).map { it.id })
        assertEquals(3, subset[1].artwork)
        assertTrue(parseWisdom("broken") { 1 }.isEmpty())
        assertTrue(parseWisdom(raw) { 0 }.isEmpty())
        val one = Json.parseToJsonElement(raw).jsonArray.first()
        assertEquals(1, parseWisdom("[{},$one,$one]") { 1 }.size)
        val state = BooksState().withLibrary(emptyList(), emptyList())
        assertFalse(state.showingWisdom)
        assertEquals(0, state.currentPage)
    }

    @Test
    fun localRotationWrapsAcrossTheYearAndPreservesAnExplicitPageUntilTomorrow() {
        val date = LocalDate.of(2026, 12, 31)
        val entries = readings().take(3)
        val state = BooksState(wisdom = entries, readingDate = date).withLibrary(emptyList(), emptyList())
        assertTrue(state.showingWisdom)
        assertNull(state.currentBookId)
        assertTrue(state.viewpoints.isEmpty())
        assertEquals((state.currentPage + 1) % entries.size, state.onDate(date.plusDays(1)).currentPage)
        assertEquals(state.currentPage, state.onDate(date.plusDays(3)).currentPage)
        val explicit = state.selectReading(null, wisdomPage = 2)
        assertEquals(2, explicit.onDate(date).currentPage)
        assertEquals(2, explicit.withLibrary(emptyList(), emptyList()).currentPage)
        assertEquals(state.onDate(date.plusDays(1)).currentPage, explicit.onDate(date.plusDays(1)).currentPage)
    }

    @Test
    fun rotationAndSearchReturnUsePageOrderRatherThanSparseManuscriptNumbers() {
        val entries = readings()
        val firstDay = LocalDate.ofEpochDay(0)
        val start = BooksState(wisdom = entries, readingDate = firstDay).withLibrary(emptyList(), emptyList())
        assertEquals(305, start.pageCount)
        val ids = (0L..305L).map { entries[start.onDate(firstDay.plusDays(it)).currentPage].id }
        assertEquals(approved + "001", ids)
        val end = start.selectReading(null, wisdomPage = 304)
        assertEquals("365", entries[end.currentPage].id)
        assertEquals("305 / 305", entries.last().progressLabel(booksReadingProgressText(end.currentPage, end.pageCount)))
        assertEquals(end, end.settlePage("wisdom:365", "missing"))
        val hit = end.selectReading(42).withLibrary(
            listOf(com.dailysatori.shared.db.Book(42, "示例", "", "", "", "", 0, 0, 0)), emptyList(),
        )
        assertFalse(hit.showingWisdom)
        assertEquals(0, hit.pageCount)
        assertEquals(304, hit.selectReading(null, wisdomPage = end.currentPage).currentPage)
    }

    @Test
    fun realLibraryAndSearchSelectionTakePriorityAndReturnRestoresWisdom() {
        val book = com.dailysatori.shared.db.Book(42, "示例", "", "", "", "", 0, 0, 0)
        val initial = BooksState(wisdom = readings())
        assertEquals(book.id, initial.withLibrary(listOf(book), emptyList()).currentBookId)
        val searched = initial.selectReading(book.id, 1).withLibrary(listOf(book), emptyList())
        assertFalse(searched.showingWisdom)
        assertEquals(1L, searched.pendingSelection?.viewpointId)
        val restored = searched.selectReading(null, wisdomPage = 3).withLibrary(listOf(book), emptyList())
        assertTrue(restored.showingWisdom)
        assertEquals(3, restored.currentPage)
        assertNull(restored.currentBookId)
        assertTrue(searched.withLibrary(emptyList(), emptyList()).showingWisdom)
    }

    @Test
    fun onlyApprovedEntriesAreBundledWithOneDistinctLocalImageEach() {
        assertTrue(catalog.isFile, "The built-in collection must work without a download")
        val entries = Json.parseToJsonElement(catalog.readText()).jsonArray.map { it.jsonObject }
        assertEquals(approved, entries.map { it.getValue("id").jsonPrimitive.content })
        val art = drawings.listFiles().orEmpty().filter { it.name.startsWith("wisdom_") }
        assertEquals(approved.map { "wisdom_$it.jpg" }.sorted(), art.map { it.name }.sorted())
        val images = art.map { it.readBytes() }
        assertEquals(art.size, images.map { it.contentHashCode() }.distinct().size)
        images.forEach {
            assertTrue(it.size > 4 && it[0] == 0xff.toByte() && it[1] == 0xd8.toByte())
            assertTrue(it[it.lastIndex - 1] == 0xff.toByte() && it.last() == 0xd9.toByte())
        }
    }

    @Test
    fun exactDisplayFieldsIncludeAttributionButNoNetworkOrEditorialMetadata() {
        val expected = setOf("id", "book", "author", "ref", "quote", "edition", "storyTitle",
            "storyNote", "story", "content", "selfTranslated")
        assertTrue(catalog.isFile, "Missing offline content")
        val parsed = readings().associateBy { it.id }
        for (element in Json.parseToJsonElement(catalog.readText()).jsonArray) {
            val item = element.jsonObject
            assertEquals(expected, item.keys)
            assertTrue(item.values.all { it.jsonPrimitive.content.isNotBlank() })
            assertFalse(Regex("https?://|file://|授权待核|apiToken", RegexOption.IGNORE_CASE).containsMatchIn(item.toString()))
            assertEquals(item.getValue("id").jsonPrimitive.content in selfTranslated,
                item.getValue("selfTranslated").jsonPrimitive.boolean)
            val reading = parsed.getValue(item.getValue("id").jsonPrimitive.content)
            assertTrue(reading.content.lines().size == 1 && reading.story.lines().size == 1, reading.id)
            assertEquals(item.getValue("content").jsonPrimitive.content, reading.content)
            assertEquals(item.getValue("story").jsonPrimitive.content, reading.story)
        }
    }
}
