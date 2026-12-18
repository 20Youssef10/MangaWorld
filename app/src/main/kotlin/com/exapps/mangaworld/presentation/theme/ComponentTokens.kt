package com.exapps.mangaworld.presentation.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp

/**
 * Component shape/elevation tokens — the catalogue values the existing
 * shared components already render with (audit 2026-12-18). Deriving tokens
 * from the *current* literals means scale 1.0 reproduces today's rendering
 * exactly; only the shape scale (see [ThemeRegistry]) moves them.
 *
 * Sources (current effective literals):
 * - [buttonShape] 12.dp — `GradientButton` (`Components.kt`, clip + border + glow halo corner)
 * - [cardShape] 14.dp — `GlassCard` default (`Glassmorphism.kt`) and the many
 *   `Card(shape = RoundedCornerShape(14.dp))` call sites
 * - [dialogShape] 16.dp — `AppDialog` (`components/AppDialog.kt`, `RoundedCornerShape(16.dp)`)
 * - [chipShape] 100.dp pill — `GenreChip` (`Components.kt`); a pill stays a
 *   pill at any scale, so this token is deliberately unscaled
 * - [textFieldShape] 8.dp — Material3 `OutlinedTextField` default shape,
 *   which resolves to `MangaShapes.small` = `MangaCorner.md`
 * - [navElevation] 0.dp — `NavigationBar(tonalElevation = 0.dp)`, `MainActivity.kt`
 * - [dialogElevation] 6.dp — Material3 `AlertDialog` default tonal elevation
 * - [cardElevation] 0.dp — Material3 filled `Card` default elevation
 */
@Immutable
data class ComponentTokens(
    val buttonShape: Shape,
    val cardShape: Shape,
    val dialogShape: Shape,
    val chipShape: Shape,
    val textFieldShape: Shape,
    val navElevation: Dp,
    val dialogElevation: Dp,
    val cardElevation: Dp
) {
    companion object {
        /** Unscaled (scale 1) tokens — byte-identical to today's literals. */
        val Default = ComponentTokens(
            buttonShape = RoundedCornerShape(MangaCorner.xlBase),
            cardShape = RoundedCornerShape(MangaCorner.xxlBase),
            dialogShape = RoundedCornerShape(MangaCorner.xxxlBase),
            chipShape = RoundedCornerShape(MangaCorner.pill),
            textFieldShape = RoundedCornerShape(MangaCorner.mdBase),
            navElevation = ElevationTokens.navigationBar,
            dialogElevation = ElevationTokens.dialog,
            cardElevation = ElevationTokens.card
        )

        /**
         * Tokens at [shapeScale]. Pure (no composition read) so
         * `MangaThemeProvider` can build them from the resolved config and
         * JVM tests can call this directly. The pill chip shape is not
         * scaled on purpose (100.dp stays a pill); see [MangaCorner.pill].
         */
        fun scaled(shapeScale: Float): ComponentTokens = ComponentTokens(
            buttonShape = RoundedCornerShape(MangaCorner.xlBase * shapeScale),
            cardShape = RoundedCornerShape(MangaCorner.xxlBase * shapeScale),
            dialogShape = RoundedCornerShape(MangaCorner.xxxlBase * shapeScale),
            chipShape = RoundedCornerShape(MangaCorner.pill),
            textFieldShape = RoundedCornerShape(MangaCorner.mdBase * shapeScale),
            navElevation = ElevationTokens.navigationBar,
            dialogElevation = ElevationTokens.dialog,
            cardElevation = ElevationTokens.card
        )
    }
}

/** Active component tokens; default = today's unscaled catalogue. */
val LocalComponentTokens = staticCompositionLocalOf { ComponentTokens.Default }
