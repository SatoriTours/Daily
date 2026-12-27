package com.dailysatori.ui.component

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.material3.MaterialTheme
import com.dailysatori.ui.theme.Spacing
import dev.chrisbanes.haze.HazeDefaults
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeEffect

@Composable
internal fun Modifier.floatingGlass(
    shape: Shape,
    hazeState: HazeState?,
    tint: Color = MaterialTheme.colorScheme.surface,
    tintAlpha: Float = 0.32f,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < colors.onSurface.luminance()
    val highlight = if (dark) colors.onSurface else colors.surface
    val glass = dropShadow(shape, Shadow(radius = Spacing.xs, color = colors.scrim.copy(alpha = 0.16f)))
        .clip(shape)
    val material = if (hazeState != null) {
        glass.hazeEffect(
            state = hazeState,
            style = HazeDefaults.style(
                backgroundColor = colors.surface,
                tint = HazeDefaults.tint(tint.copy(alpha = tintAlpha)),
                blurRadius = Spacing.xs + Spacing.xxs,
                noiseFactor = 0f,
            ).copy(fallbackTint = HazeDefaults.tint(tint)),
        )
    } else {
        // A Popup owns a separate window and cannot sample the page's Haze source.
        glass.background(tint.copy(alpha = 0.96f))
    }
    return material.background(
        Brush.verticalGradient(
            0f to highlight.copy(alpha = if (dark) 0.30f else 0.88f),
            0.085f to Color.Transparent,
            0.94f to Color.Transparent,
            1f to highlight.copy(alpha = if (dark) 0.18f else 0.72f),
        ),
    )
}
