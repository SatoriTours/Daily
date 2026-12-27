package com.dailysatori.ui.feature.home

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeDefaults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HomeGlassStyleTest {
    @Test
    fun transparentTabContentCannotRevealSharpTextBehindTheBlur() {
        listOf(lightColorScheme(), darkColorScheme()).forEach { colors ->
            val style = homeBottomBarHazeStyle(colors.surface)
            assertEquals(1f, style.backgroundColor.alpha, "模糊内容后必须有不透明底色，不能让原始文字穿透")
            assertEquals(colors.surface, style.backgroundColor)
            assertEquals(HazeDefaults.tint(colors.surface), style.fallbackTint, "无法模糊时仍需遮住原始文字")
        }
    }

    @Test
    fun glassSoftensTextWhileKeepingTheBackdropVisible() {
        listOf(lightColorScheme(), darkColorScheme()).forEach { colors ->
            val style = homeBottomBarHazeStyle(colors.surface)
            val tint = style.tints.single().color
            assertEquals(6.dp, style.blurRadius)
            assertEquals(0f, style.noiseFactor)
            assertTrue(tint.alpha in 0f..<0.08f, "保持低遮色，让模糊后的色块和轮廓透出")
            assertEquals(colors.surface, tint.copy(alpha = 1f))
        }
    }
}
