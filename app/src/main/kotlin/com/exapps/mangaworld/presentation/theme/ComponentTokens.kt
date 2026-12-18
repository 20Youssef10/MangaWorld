package com.exapps.mangaworld.presentation.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Component shape tokens — the catalogue values the existing shared
 * components already render with (audit 2026-12-18). Deriving tokens
 * from the *current* literals means scale 1.0 reproduces today's rendering
 * exactly; only the shape scale (see [ThemeRegistry]) moves them.
 *
 * Sources (current effective literals):
 * - [buttonShape] 12.dp — `GradientButton` (`Components.kt`, clip + border corner)
 * - [dialogShape] 16.dp — `AppDialog` (`components/AppDialog.kt`)
 * - [chipShape] 100.dp pill — `GenreChip` (`Components.kt`); a pill stays a
 *   pill at any scale, so this token is deliberately unscaled
 * - [cardShape] / [cardCornerRadius] 14.dp — `GlassCard` default
 *   (`components/Glassmorphism.kt`)
 * - [panelShape] / [panelCornerRadius] 20.dp — `NeonGlassPanel` default
 *   (`components/Glassmorphism.kt`)
 * - [sheetTopShape] 28.dp top corners — `GlassBottomSheet`
 *   (`components/Glassmorphism.kt`); no `MangaCorner` base exists at
 *   28.dp, so the literal lives here and [scaled] multiplies it
 */
@Immutable
data class ComponentTokens(
    val buttonShape: Shape,
    val dialogShape: Shape,
    val chipShape: Shape,
    val cardShape: Shape,
    val cardCornerRadius: Dp,
    val panelShape: Shape,
    val panelCornerRadius: Dp,
    val sheetTopShape: Shape
) {
    companion object {
        /** Unscaled (scale 1) tokens — byte-identical to today's literals. */
        val Default = ComponentTokens(
            buttonShape = RoundedCornerShape(MangaCorner.xlBase),
            dialogShape = RoundedCornerShape(MangaCorner.xxxlBase),
            chipShape = RoundedCornerShape(MangaCorner.pill),
            cardShape = RoundedCornerShape(MangaCorner.xxlBase),
            cardCornerRadius = MangaCorner.xxlBase,
            panelShape = RoundedCornerShape(MangaCorner.jumboBase),
            panelCornerRadius = MangaCorner.jumboBase,
            sheetTopShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        )

        /**
         * Tokens at [shapeScale]. Pure (no composition read) so
         * `MangaThemeProvider` can build them from the resolved config and
         * JVM tests can call this directly. The pill chip shape is not
         * scaled on purpose (100.dp stays a pill); see [MangaCorner.pill].
         */
        fun scaled(shapeScale: Float): ComponentTokens = ComponentTokens(
            buttonShape = RoundedCornerShape(MangaCorner.xlBase * shapeScale),
            dialogShape = RoundedCornerShape(MangaCorner.xxxlBase * shapeScale),
            chipShape = RoundedCornerShape(MangaCorner.pill),
            cardShape = RoundedCornerShape(MangaCorner.xxlBase * shapeScale),
            cardCornerRadius = MangaCorner.xxlBase * shapeScale,
            panelShape = RoundedCornerShape(MangaCorner.jumboBase * shapeScale),
            panelCornerRadius = MangaCorner.jumboBase * shapeScale,
            sheetTopShape = RoundedCornerShape(
                topStart = 28.dp * shapeScale,
                topEnd = 28.dp * shapeScale
            )
        )
    }
}

/** Active component tokens; default = today's unscaled catalogue. */
val LocalComponentTokens = staticCompositionLocalOf { ComponentTokens.Default }
