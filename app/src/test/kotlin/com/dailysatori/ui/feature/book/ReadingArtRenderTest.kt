package com.dailysatori.ui.feature.book

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import android.graphics.Bitmap
import android.graphics.Canvas
import org.robolectric.shadows.ShadowDialog
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import com.dailysatori.shared.db.Book_viewpoint
import com.dailysatori.ui.theme.DailySatoriTheme
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "zh-rCN-w320dp-h710dp-xhdpi")
class ReadingArtRenderTest {
    @get:Rule val compose = createComposeRule()

    private val proofs = System.getenv("DAILY_READ_ART_PROOFS") == "1"
    private val resources get() = ApplicationProvider.getApplicationContext<Application>().resources
    private val art = if (proofs) ReadingArt.entries.filter {
        resources.getResourceEntryName(it.drawable).startsWith("reading_p")
    } else listOf(ReadingArt.Oak, ReadingArt.Lighthouse, ReadingArt.Tea, ReadingArt.Umbrella)

    private fun reading(painting: ReadingArt): LibraryReading {
        val point = Book_viewpoint(
            1, 1, "真正的陪伴，是让彼此在自己的节奏里慢慢成长",
            "尊重别人的节奏，也给自己留下耐心。", "午后，两人坐在${painting.imagery.first()}旁，互相讲起过去的故事。",
            "ready", "", """{"readingArtTheme":"${painting.theme.id}"}""", "", 0, 0,
        )
        val selected = readingArt(listOf(point)).single()
        assertEquals(painting, selected)
        return LibraryReading(point, "小王子", "圣埃克苏佩里", selected.drawable)
    }

    @Test fun personalCoversUseSelectedArtBehindCalendarAndLongQuote() {
        val current = mutableStateOf(reading(art.first()))
        compose.setContent {
            DailySatoriTheme {
                ReadingCalendarCover(current.value, "1 / 10", LocalDate.of(2026, 12, 13), false, emptyList(), {}, {}, {}, {})
            }
        }
        for (painting in art) {
            compose.runOnIdle { current.value = reading(painting) }
            compose.onNodeWithText("《小王子》 · 圣埃克苏佩里").assertIsDisplayed()
            compose.onNodeWithText("观点 1 / 10").assertIsDisplayed()
            compose.onNodeWithText("13").assertIsDisplayed()
            compose.onNodeWithText("真正", substring = true).assertIsDisplayed()
            compose.onNodeWithText("上滑阅读").assertIsDisplayed()
            if (proofs) save(compose.onRoot().captureToImage().asAndroidBitmap(), painting, "cover")
        }
    }

    @Test fun expandedPaperKeepsSelectedArtAndActions() = renderPaper(art, false)

    @Test fun darkPaperKeepsSubjectsVisible() =
        renderPaper(listOf(ReadingArt.Oak, ReadingArt.Gulls, ReadingArt.Balloons, ReadingArt.Umbrella,
            ReadingArt.Stag, ReadingArt.Chime, ReadingArt.Lemon, ReadingArt.Roses), true)

    private fun renderPaper(paintings: List<ReadingArt>, dark: Boolean) {
        val current = mutableStateOf(reading(paintings.first()))
        compose.setContent {
            DailySatoriTheme(darkTheme = dark) {
                ReadingPaperSheet(current.value, "1 / 10", onReflect = {}, onClose = {})
            }
        }
        for (painting in paintings) {
            compose.runOnIdle { current.value = reading(painting) }
            compose.onNodeWithText(current.value.quote).assertIsDisplayed()
            compose.onNodeWithText(current.value.content).assertIsDisplayed()
            compose.onNodeWithText("想一想").assertIsDisplayed()
            compose.onNodeWithContentDescription("收起阅读").assertIsDisplayed()
            // SDK 28 captureToImage reads the host Activity, not the sheet's Dialog.
            if (proofs) compose.runOnIdle {
                val root = checkNotNull(ShadowDialog.getLatestDialog().window).decorView
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                save(bitmap, painting, if (dark) "night" else "paper")
            }
        }
    }

    private fun save(bitmap: Bitmap, painting: ReadingArt, type: String) {
        val name = resources.getResourceEntryName(painting.drawable).removePrefix("reading_")
        val output = File("build/test-screenshots/reading-art", "$name-$type.png")
        output.parentFile.mkdirs()
        output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
