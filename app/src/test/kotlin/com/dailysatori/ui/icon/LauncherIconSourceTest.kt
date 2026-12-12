package com.dailysatori.ui.icon

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.w3c.dom.Element

class LauncherIconSourceTest {
    private val background = icon("drawable/ic_launcher_background")
    private val foreground = icon("drawable/ic_launcher_foreground")
    private val monochrome = icon("drawable/ic_launcher_monochrome")

    @Test
    fun daybreakUsesInkGradientSunAndPaperPages() {
        assertEquals("M0 0H150V150H0Z", background.paths().single())
        assertEquals(listOf("#286584", "#13374D", "25", "25", "69", "125"), background.gradients().single())
        assertEquals(listOf("#FFCB89", "#F28B61", "28.4", "20.4", "34.76", "41.6"), foreground.gradients().single())

        val (sun, backPage, pages) = foreground.paths()
        assertEquals("M39 20.4 A10.6 10.6 0 1 1 39 41.6 A10.6 10.6 0 1 1 39 20.4Z", sun)
        assertTrue(backPage.startsWith("M56 78 C63 66 73 56 81 52"))
        assertTrue(pages.startsWith("M16.5 45 Q16.5 42.6 18.9 42.8"))
        assertTrue(pages.contains("M52.2 77.5 V55.5 C52.2 43.5 63 30.5 74 25"))
        assertEquals(listOf("", "#A3D1E4", "#FFFAEF"), foreground.fills())
    }

    @Test
    fun adaptiveLayersMapTheArtworkToTheCenter72Of108Dp() {
        for (layer in listOf(background, foreground, monochrome)) {
            assertEquals(
                listOf("108dp", "108dp", "150", "150"),
                layer.attrs("width", "height", "viewportWidth", "viewportHeight"),
            )
        }
        for (layer in listOf(foreground, monochrome)) {
            assertEquals(listOf("25", "25"), layer.elements("group").single().attrs("translateX", "translateY"))
        }
        assertEquals(foreground.paths(), monochrome.paths())
        assertEquals(List(3) { "#FFFFFF" }, monochrome.fills())
        assertTrue(monochrome.gradients().isEmpty())
    }

    @Test
    fun legacyIconsKeepTheSameArtworkAndColors() {
        for (name in listOf("ic_launcher", "ic_launcher_round")) {
            val legacy = icon("mipmap/$name")
            assertEquals(listOf("100", "100"), legacy.attrs("viewportWidth", "viewportHeight"))
            assertEquals(foreground.paths(), legacy.paths().drop(1))
            assertEquals(foreground.fills(), legacy.fills().drop(1))
            assertEquals(listOf("#286584", "#13374D", "0", "0", "44", "100"), legacy.gradients().first())
            assertEquals(foreground.gradients(), legacy.gradients().drop(1))
        }
    }

    private fun icon(path: String): Element = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/$path.xml")).documentElement

    private fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { nodes ->
        List(nodes.length) { nodes.item(it) as Element }
    }

    private fun Element.attrs(vararg names: String) = names.map { getAttribute("android:$it") }
    private fun Element.paths() = elements("path").map { it.getAttribute("android:pathData") }
    private fun Element.fills() = elements("path").map { it.getAttribute("android:fillColor") }
    private fun Element.gradients() = elements("gradient").map {
        it.attrs("startColor", "endColor", "startX", "startY", "endX", "endY")
    }
}
