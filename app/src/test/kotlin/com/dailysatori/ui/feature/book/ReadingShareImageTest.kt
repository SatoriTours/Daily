package com.dailysatori.ui.feature.book

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.dailysatori.R
import com.dailysatori.shared.db.Book_viewpoint
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
class ReadingShareImageTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val date = LocalDate.of(2026, 12, 31)

    private fun library(
        status: String = "ready", title: String = "不落阶级",
        body: String = "不落阶级：不是用来标榜清高，而是提醒人放下固定标签。禅宗常用公案让人看见当下的心。",
        book: String = "禅宗公案", author: String = "作者", artwork: Int = R.drawable.reading_lake,
    ) = LibraryReading(
        Book_viewpoint(3, 8, title, body, "故事", status, "", "", "", 0, 0),
        book, author, artwork,
    )

    private fun wisdom(
        quote: String = "心平何劳持戒，行直何用修禅。", artwork: Int = R.drawable.reading_lake,
    ) = WisdomEntry(
        id = "350", book = "六祖坛经", author = "慧能", ref = "机缘品", edition = "宗宝本",
        selfTranslated = false, quote = quote, content = "解读", story = "故事",
        storyTitle = "故事", storyNote = "注", artwork = artwork,
    )

    private fun lotusLibrary() = LibraryReading(
        Book_viewpoint(
            3, 8, "心平何劳持戒，行直何用修禅。", "行直何用修禅。", "故事",
            "ready", "", "", "", 0, 0,
        ),
        "六祖坛经", "慧能", R.drawable.reading_p046,
    )

    private fun explicitEightQuote() = WisdomEntry(
        id = "999", book = "六祖坛经", author = "慧能", ref = "机缘品", edition = "宗宝本",
        selfTranslated = false, quote = "山高水长云淡风轻\n月白松青夜深人静", content = "解读",
        story = "故事", storyTitle = "故事", storyNote = "注", artwork = R.drawable.reading_lake,
    )

    @Test
    fun shareableReadingsRequireReadyOrWisdomContent() {
        assertTrue(library(status = "ready").canShareAsImage())
        assertFalse(library(status = "generating").canShareAsImage())
        assertFalse(library(status = "failed").canShareAsImage())
        assertFalse(library(status = "ready", title = "", body = "").canShareAsImage())
        assertTrue(wisdom().canShareAsImage())
        assertFalse(wisdom(artwork = 0).canShareAsImage())
    }

    @Test
    fun menuShareActionIsFirstCandidateOnlyForValidReading() {
        var shared: CalendarReading? = null
        val action = booksShareImageAction(library()) { shared = it }
        assertNotNull(action)
        assertEquals("分享为图片", action.label)
        assertNull(booksShareImageAction(library(status = "generating")) {})
        assertNull(booksShareImageAction(library(status = "failed")) {})
        assertNotNull(booksShareImageAction(wisdom()) {})
        action.perform()
        assertEquals("ready", (shared as? LibraryReading)?.viewpoint?.status)
    }

    @Test
    fun coverQuoteSourceReplacementAndLineBreaksAreReused() {
        val reading = library()
        val cover = viewpointCoverText(reading.book, reading.quote, reading.content)
        assertEquals(cover.quote, calendarCoverQuote(reading, DailyWisdomQuoteIndex.Empty))
        assertEquals(brokenQuote(cover.quote), readingShareQuote(reading, DailyWisdomQuoteIndex.Empty))
        val entry = wisdom()
        assertEquals(entry.composedQuote, readingShareQuote(entry, DailyWisdomQuoteIndex.Empty))
    }

    @Test
    fun actualLibraryLotusUsesWholePortraitPaintingWithExplicitTwoLines() {
        val reading = lotusLibrary()
        val quote = readingShareQuote(reading, DailyWisdomQuoteIndex.Empty)
        assertEquals(listOf(7, 7), quote.split('\n').map { it.length })
        for (showDate in listOf(true, false)) {
            val info = ReadingShareImage.measureQuote(app.resources, reading, showDate)
            assertNotNull(info)
            assertEquals(2, info.lineCount)
            assertTrue(info.lineWidths.all { it <= 904f }, info.lineWidths.toString() + " size=" + info.fontSize)
            val bitmap = ReadingShareImage.render(app.resources, reading, date, showDate = showDate)
            assertNotNull(bitmap)
            captureProof(if (showDate) "library-liuzu-lotus-date" else "library-liuzu-lotus-no-date", bitmap)
            assertEquals(1080, bitmap.width)
            assertEquals(1440, bitmap.height)
            bitmap.recycle()
        }
    }

    @Test
    fun id312KeepsThreeExplicitLinesWithAndWithoutDate() {
        val entry = loadDailyWisdom(app.resources).first { it.id == "312" }
        val quote = readingShareQuote(entry, DailyWisdomQuoteIndex.Empty)
        assertEquals(listOf(11, 11, 11), quote.split('\n').map { it.length })
        for (showDate in listOf(true, false)) {
            val info = ReadingShareImage.measureQuote(app.resources, entry, showDate)
            assertNotNull(info)
            assertEquals(3, info.lineCount)
            val bitmap = ReadingShareImage.render(app.resources, entry, date, showDate = showDate)
            assertNotNull(bitmap)
            captureProof(if (showDate) "id312-date" else "id312-no-date", bitmap)
            assertTrue(info.lineWidths.all { it <= 904f }, info.lineWidths.toString() + " size=" + info.fontSize)
            bitmap.recycle()
        }
    }

    @Test
    fun explicitEightCharacterLinesStayUnwrappedWithAndWithoutDate() {
        val entry = explicitEightQuote()
        val quote = readingShareQuote(entry, DailyWisdomQuoteIndex.Empty)
        assertEquals(listOf(8, 8), quote.split('\n').map { it.length })
        for (showDate in listOf(true, false)) {
            val info = ReadingShareImage.measureQuote(app.resources, entry, showDate)
            assertNotNull(info)
            assertEquals(2, info.lineCount)
            val bitmap = ReadingShareImage.render(app.resources, entry, date, showDate = showDate)
            assertNotNull(bitmap)
            captureProof(if (showDate) "explicit8-date" else "explicit8-no-date", bitmap)
            assertTrue(info.lineWidths.all { it <= 904f }, info.lineWidths.toString() + " size=" + info.fontSize)
            bitmap.recycle()
        }
    }

    @Test
    fun underlineEndSkipsChineseAndAsciiQuotesAndPunctuation() {
        val quoted = "“心平何劳持戒，\n行直何用修禅。”"
        assertEquals(quoted.indexOf("禅"), quoteUnderlineEnd(quoted))
        assertEquals(-1, quoteUnderlineEnd("“”「」『』（）《》。，！？\n "))
    }

    @Test
    fun rendersExactFullHdThreeByFourBitmapAndReordersWithoutDate() {
        val reading = wisdom().copy(id = "999")
        assertTrue(readingShareQuote(reading, DailyWisdomQuoteIndex.Empty).contains('\n'))
        val withDate = ReadingShareImage.render(app.resources, reading, date, showDate = true)
        assertNotNull(withDate)
        try {
            captureProof("reading-share-date", withDate)
            assertEquals(1080, withDate.width)
            assertEquals(1440, withDate.height)
            assertEquals(Bitmap.Config.ARGB_8888, withDate.config)
            assertTrue(Color.alpha(withDate.getPixel(10, 10)) == 255)
            val withoutDate = ReadingShareImage.render(app.resources, reading, date, showDate = false)
            assertNotNull(withoutDate)
            try {
                captureProof("reading-share-no-date", withoutDate)
                assertEquals(1080, withoutDate.width)
                assertEquals(1440, withoutDate.height)
                assertFalse(withDate.sameAs(withoutDate))
            } finally {
                withoutDate.recycle()
            }
        } finally {
            withDate.recycle()
        }
    }

    @Test
    fun rendersLongQuoteWithoutTruncationOrFailure() {
        val longQuote = "真正的自由不是随心所欲，而是懂得承担自己每一个选择带来的后果与代价。" +
            "人只有在看清边界之后，仍然愿意向前走，才会慢慢长出真正的从容与力量。".repeat(3)
        val reading = wisdom(quote = longQuote)
        val bitmap = ReadingShareImage.render(app.resources, reading, date, showDate = true)
        assertNotNull(bitmap)
        captureProof("reading-share-long", bitmap)
        assertEquals(1080, bitmap.width)
        assertEquals(1440, bitmap.height)
        bitmap.recycle()
    }

    private fun captureProof(name: String, bitmap: Bitmap) {
        val dir = System.getenv("DAILY_READING_SHARE_PROOFS") ?: return
        val file = File(dir, name + ".png")
        file.parentFile?.mkdirs()
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test
    fun rendersOffMainThreadForPreviewDispatcher() = runBlocking {
        val bitmap = withTimeout(10_000) {
            withContext(Dispatchers.Default) { ReadingShareImage.render(app.resources, wisdom(), date) }
        }
        assertNotNull(bitmap)
        bitmap.recycle()
    }

    @Test
    fun missingArtworkOrEmptyQuoteFailsInsteadOfSharingBlankImage() {
        assertNull(ReadingShareImage.render(app.resources, wisdom(artwork = 0), date))
        assertNull(ReadingShareImage.render(app.resources, library(status = "ready", title = "", body = ""), date))
    }

    @Test
    fun legacyGallerySaveWritesPngUnderPicturesDirectory() {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val name = "reading_share_test_" + System.nanoTime() + ".png"
        try {
            val result = saveReadingShareToGallery(app, bitmap, name)
            assertTrue(result.isSuccess)
            @Suppress("DEPRECATION")
            val file = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "DailySatori/" + name,
            )
            assertTrue(file.isFile)
            assertTrue(file.length() > 0)
            file.delete()
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun shareCacheUsesRestrictedPathAndFileProviderUri() {
        val bitmap = ReadingShareImage.render(app.resources, wisdom(), date)
        assertNotNull(bitmap)
        try {
            val uri = prepareReadingShareUri(app, bitmap)
            assertEquals("content", uri.scheme)
            assertEquals(app.packageName + READING_SHARE_AUTHORITY_SUFFIX, uri.authority)
            assertTrue(uri.toString().contains(READING_SHARE_CACHE_DIR))
            val dir = File(app.cacheDir, READING_SHARE_CACHE_DIR)
            assertTrue(dir.isDirectory)
            assertTrue(dir.listFiles().orEmpty().isNotEmpty())
            dir.listFiles().orEmpty().forEach { it.delete() }
        } finally {
            bitmap.recycle()
        }
    }
}
