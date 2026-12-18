package com.exapps.mangaworld.presentation.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Preset-divergent accent roles.
 *
 * One instance per preset (see `presentation.theme.presets`); the active
 * instance is provided by `MangaThemeProvider` ([LocalAccentColors]) and read
 * through the composable getters on [MangaColors] in `Theme.kt`.
 *
 * Role mapping from the pre-engine brand palette:
 * - [primary] / [primaryLight] / [primaryDim] — the purple brand scale
 * - [secondary] / [secondaryDim] — the cyan pair (the "Cyan role")
 * - [tertiary] — the pink role
 * - [success] — the green role, [warning] — the yellow role,
 *   [orange] — the orange role, [error] — the brand error red-pink
 */
@Immutable
data class AccentColors(
    val primary: Color,
    val primaryLight: Color,
    val primaryDim: Color,
    val secondary: Color,
    val secondaryDim: Color,
    val tertiary: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val orange: Color
)

/**
 * The exact pre-engine brand hexes, as plain (non-composable) vals.
 *
 * This is the single non-composable source of truth for:
 * - top-level `ColorScheme` construction (the DarkCore / LegacyLight schemes
 *   in `presets/DarkCore.kt` are built from these so they stay byte-identical
 *   to the pre-engine `DarkColorScheme` / `LightColorScheme`),
 * - the [LocalSemanticColors] default (a `staticCompositionLocalOf` default
 *   lambda is not a composable context),
 * - Glance widgets (`widgets/WidgetTheme.kt` cannot read CompositionLocals),
 * - plain JVM unit tests (see `ContrastTokenTest`).
 *
 * Values are copied verbatim from the pre-engine `MangaColors` accent vals
 * (Theme.kt, 2026-12-18 audit). Do not "improve" a hex here without moving
 * every consumer: changing a value here changes DarkCore everywhere.
 */
object BrandPalette {
    val Primary      = Color(0xFF7C4DFF)   // Purple
    val PrimaryLight = Color(0xFFCDBDFF)
    val PrimaryDim   = Color(0xFF4F00D0)
    val Cyan         = Color(0xFF00E5FF)   // secondary role
    val CyanDim      = Color(0xFF00A3B4)   // secondaryDim role
    val Pink         = Color(0xFFFF4081)   // tertiary role
    val Green        = Color(0xFF4CAF50)   // success role
    val Yellow       = Color(0xFFFFD700)   // warning role
    val Orange       = Color(0xFFFF9800)
    val Error        = Color(0xFFCF6679)

    /** 0x4D alpha = 77/255 ≈ 0.302 — the pre-engine literal glow colours. */
    val GlowPurple   = Color(0x4D7C4DFF)
    val GlowCyan     = Color(0x4D00E5FF)

    /** DarkCore accents: the brand palette under its role names. */
    val DarkCoreAccents = AccentColors(
        primary = Primary,
        primaryLight = PrimaryLight,
        primaryDim = PrimaryDim,
        secondary = Cyan,
        secondaryDim = CyanDim,
        tertiary = Pink,
        success = Green,
        warning = Yellow,
        error = Error,
        orange = Orange
    )
}

/**
 * Active accents. Default is DarkCore (built from [BrandPalette]) so any
 * context that reads accents without a [MangaThemeProvider] above it —
 * previews, the widget-adjacent test fixtures — sees today's brand.
 */
val LocalAccentColors = staticCompositionLocalOf { BrandPalette.DarkCoreAccents }

/** Active accents from any composable (mirrors [themeColors] / [semanticColors]). */
@Composable
@ReadOnlyComposable
fun accentColors(): AccentColors = LocalAccentColors.current
