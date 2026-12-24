package com.exapps.mangaworld.presentation.theme.presets

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.R
import com.exapps.mangaworld.presentation.theme.AccentColors
import com.exapps.mangaworld.presentation.theme.AppThemeConfig
import com.exapps.mangaworld.presentation.theme.ThemeColors

/**
 * Paper — light warm preset (`id = "paper"`), the engine's light frame.
 *
 * Unlike LegacyLight (brand accents on cool light surfaces), Paper's
 * accents are light-frame values: [AccentColors.primaryLight] is a
 * *darker* violet here because in a light frame it is read as text on
 * the background, so it must clear AA as foreground (8.01:1 measured).
 * Measured ratios (WCAG sRGB math, mirrored in `PresetContrastTest`):
 *
 * - Muted `#5F5647` on Background/SurfaceContainer/SurfaceHigh: 6.65 / 6.10 / 5.47
 * - OnSurfaceVariant `#4E4638` on SurfaceContainer: 7.86
 * - OnSurface `#211A12` on Background: 15.83
 * - primaryLight `#4C2BC0` on Background: 8.01 · secondary `#006876`: 5.97
 * - White on primary `#5B3DF0`: 6.23 · OutlineVariant `#8A7D68` on Background: 3.71
 */
val PaperThemeColors = ThemeColors(
    Background       = Color(0xFFFAF5EC),
    Surface          = Color(0xFFFFFDF7),
    SurfaceContainer = Color(0xFFF3EBDD),
    SurfaceHigh      = Color(0xFFEADFC9),
    SurfaceHighest   = Color(0xFFDFCDB0),
    CardBg           = Color(0xFFFFF9EF),
    OnSurface        = Color(0xFF211A12),
    OnSurfaceVariant = Color(0xFF4E4638),
    Muted            = Color(0xFF5F5647),
    MutedLight       = Color(0xFF4A4234),
    OutlineVariant   = Color(0xFF8A7D68),
    DividerColor     = Color(0xFFE5DCC8)
)

val PaperAccents = AccentColors(
    primary = Color(0xFF5B3DF0),
    primaryLight = Color(0xFF4C2BC0),
    primaryDim = Color(0xFF3F2496),
    secondary = Color(0xFF006876),
    secondaryDim = Color(0xFF00545F),
    tertiary = Color(0xFFAD1457),
    success = Color(0xFF2E7D32),
    warning = Color(0xFF7A5C00),
    error = Color(0xFFBA1A1A),
    orange = Color(0xFFA64A00)
)

internal val PaperColorScheme = lightColorScheme(
    primary           = PaperAccents.primary,
    onPrimary         = Color(0xFFFFFFFF),
    primaryContainer  = Color(0xFFDCD3FF),
    onPrimaryContainer= Color(0xFF20005F),
    secondary         = PaperAccents.secondary,
    onSecondary       = Color(0xFFFFFFFF),
    secondaryContainer= Color(0xFFBFEFEB),
    onSecondaryContainer = Color(0xFF002025),
    tertiary          = PaperAccents.tertiary,
    onTertiary        = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD9E8),
    error             = PaperAccents.error,
    onError           = Color(0xFFFFFFFF),
    background        = PaperThemeColors.Background,
    onBackground      = PaperThemeColors.OnSurface,
    surface           = PaperThemeColors.Surface,
    onSurface         = PaperThemeColors.OnSurface,
    surfaceVariant    = PaperThemeColors.SurfaceHigh,
    onSurfaceVariant  = PaperThemeColors.OnSurfaceVariant,
    outline           = Color(0xFF7A6F5C),
    outlineVariant    = PaperThemeColors.OutlineVariant,
    inverseSurface    = Color(0xFF211A12),
    inverseOnSurface  = Color(0xFFFAF5EC),
    inversePrimary    = Color(0xFFCDBDFF),
    surfaceTint       = PaperAccents.primary,
    surfaceContainerLow      = PaperThemeColors.Surface,
    surfaceContainerLowest   = PaperThemeColors.Background,
    surfaceBright            = PaperThemeColors.SurfaceHighest,
    surfaceDim               = PaperThemeColors.Background,
    surfaceContainer  = PaperThemeColors.SurfaceContainer,
    surfaceContainerHigh = PaperThemeColors.SurfaceHigh,
    surfaceContainerHighest = PaperThemeColors.SurfaceHighest,
)

val PaperConfig = AppThemeConfig(
    id = "paper",
    nameRes = R.string.theme_preset_paper,
    isDark = false,
    colorScheme = PaperColorScheme,
    themeColors = PaperThemeColors,
    accents = PaperAccents,
    shapeScale = 1f,
    spacingScale = 1f,
    legacyLight = false
)
