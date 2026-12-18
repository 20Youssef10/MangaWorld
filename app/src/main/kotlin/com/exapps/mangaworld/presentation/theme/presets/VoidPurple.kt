package com.exapps.mangaworld.presentation.theme.presets

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.R
import com.exapps.mangaworld.presentation.theme.AccentColors
import com.exapps.mangaworld.presentation.theme.AppThemeConfig
import com.exapps.mangaworld.presentation.theme.ThemeColors

/**
 * VoidPurple — dark cosmic purple preset (`id = "void_purple"`).
 *
 * Surface ramp deepens DarkCore's blue-black toward violet; the brand
 * purple primary is kept (it is already on-hue) while the cyan role
 * becomes lavender and the tertiary becomes a softer rose. Final hexes
 * were pre-computed with the WCAG sRGB luminance math mirrored in
 * `PresetContrastTest` (see `tmp/review/theme-engine-audit-2026-12-18.md`
 * for the measured ratios):
 *
 * - Muted `#A99BCB` on Background/SurfaceContainer/SurfaceHigh: 7.74 / 7.03 / 6.08
 * - OnSurfaceVariant `#B9A8D9` on SurfaceContainer: 8.25
 * - OnSurface `#EDE7FF` on Background: 16.42
 * - primaryLight `#CDBDFF` on Background: 11.58 · secondary `#C5A3FF`: 9.45
 * - White on primary `#7C4DFF`: 4.81 · OutlineVariant `#7A68A8` on Background: 4.11
 */
val VoidPurpleThemeColors = ThemeColors(
    Background       = Color(0xFF0D0817),
    Surface          = Color(0xFF140B24),
    SurfaceContainer = Color(0xFF1C1033),
    SurfaceHigh      = Color(0xFF2A1B4A),
    SurfaceHighest   = Color(0xFF37245E),
    CardBg           = Color(0xFF180D2B),
    OnSurface        = Color(0xFFEDE7FF),
    OnSurfaceVariant = Color(0xFFB9A8D9),
    Muted            = Color(0xFFA99BCB),
    MutedLight       = Color(0xFFC9BDE8),
    OutlineVariant   = Color(0xFF7A68A8),
    DividerColor     = Color(0xFF1E1233)
)

val VoidPurpleAccents = AccentColors(
    primary = Color(0xFF7C4DFF),
    primaryLight = Color(0xFFCDBDFF),
    primaryDim = Color(0xFF4F00D0),
    secondary = Color(0xFFC5A3FF),
    secondaryDim = Color(0xFF9D7BFF),
    tertiary = Color(0xFFFF7EB6),
    success = Color(0xFF4CAF50),
    warning = Color(0xFFFFD700),
    error = Color(0xFFCF6679),
    orange = Color(0xFFFF9800)
)

internal val VoidPurpleColorScheme = darkColorScheme(
    primary           = VoidPurpleAccents.primaryLight,
    onPrimary         = Color(0xFF370096),
    primaryContainer  = VoidPurpleAccents.primary,
    onPrimaryContainer= Color(0xFFFCF6FF),
    secondary         = Color(0xFFE3D5FF),
    onSecondary       = Color(0xFF2A0A5E),
    secondaryContainer= VoidPurpleAccents.secondary,
    onSecondaryContainer = Color(0xFF38106B),
    tertiary          = Color(0xFFFFC2D9),
    onTertiary        = Color(0xFF5C0A2E),
    tertiaryContainer = VoidPurpleAccents.tertiary,
    error             = Color(0xFFFFB4AB),
    background        = VoidPurpleThemeColors.Background,
    onBackground      = VoidPurpleThemeColors.OnSurface,
    surface           = VoidPurpleThemeColors.Surface,
    onSurface         = VoidPurpleThemeColors.OnSurface,
    surfaceVariant    = VoidPurpleThemeColors.SurfaceHigh,
    onSurfaceVariant  = VoidPurpleThemeColors.OnSurfaceVariant,
    outline           = Color(0xFF9A8AB0),
    outlineVariant    = VoidPurpleThemeColors.OutlineVariant,
    inverseSurface    = Color(0xFFEDE7FF),
    inverseOnSurface  = Color(0xFF1B1030),
    inversePrimary    = VoidPurpleAccents.primaryDim,
    surfaceTint       = VoidPurpleAccents.primaryLight,
    surfaceContainerLow      = VoidPurpleThemeColors.Surface,
    surfaceContainerLowest   = VoidPurpleThemeColors.Background,
    surfaceBright            = VoidPurpleThemeColors.SurfaceHighest,
    surfaceDim               = VoidPurpleThemeColors.Background,
    surfaceContainer  = VoidPurpleThemeColors.SurfaceContainer,
    surfaceContainerHigh = VoidPurpleThemeColors.SurfaceHigh,
    surfaceContainerHighest = VoidPurpleThemeColors.SurfaceHighest,
)

val VoidPurpleConfig = AppThemeConfig(
    id = "void_purple",
    nameRes = R.string.theme_preset_void_purple,
    isDark = true,
    colorScheme = VoidPurpleColorScheme,
    themeColors = VoidPurpleThemeColors,
    accents = VoidPurpleAccents,
    shapeScale = 1f,
    spacingScale = 1f,
    legacyLight = false
)
