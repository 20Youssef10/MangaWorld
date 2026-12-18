package com.exapps.mangaworld.presentation.theme.presets

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.R
import com.exapps.mangaworld.presentation.theme.AccentColors
import com.exapps.mangaworld.presentation.theme.AppThemeConfig
import com.exapps.mangaworld.presentation.theme.ThemeColors

/**
 * Emerald — dark emerald preset (`id = "emerald"`).
 *
 * The starting primary `#059669` (emerald-600) only reaches 3.77:1 with
 * white text, so the white-on-primary AA floor forced the darker
 * `#047857` (emerald-700, 5.48:1 with white). Measured ratios
 * (WCAG sRGB math, mirrored in `PresetContrastTest`):
 *
 * - Muted `#9DB8A8` on Background/SurfaceContainer/SurfaceHigh: 8.93 / 7.47 / 6.21
 * - OnSurfaceVariant `#A7C4B5` on SurfaceContainer: 8.49
 * - OnSurface `#E3F2E8` on Background: 16.44
 * - primaryLight `#6EE7B7` on Background: 12.49 · secondary `#2DD4BF`: 10.23
 * - White on primary `#047857`: 5.48 · OutlineVariant `#6E8B78` on Background: ≥ 3.0
 */
val EmeraldThemeColors = ThemeColors(
    Background       = Color(0xFF08120E),
    Surface          = Color(0xFF0C1A14),
    SurfaceContainer = Color(0xFF12261C),
    SurfaceHigh      = Color(0xFF1B3529),
    SurfaceHighest   = Color(0xFF24473A),
    CardBg           = Color(0xFF0E1E17),
    OnSurface        = Color(0xFFE3F2E8),
    OnSurfaceVariant = Color(0xFFA7C4B5),
    Muted            = Color(0xFF9DB8A8),
    MutedLight       = Color(0xFFC9E4D4),
    OutlineVariant   = Color(0xFF6E8B78),
    DividerColor     = Color(0xFF16382A)
)

val EmeraldAccents = AccentColors(
    primary = Color(0xFF047857),
    primaryLight = Color(0xFF6EE7B7),
    primaryDim = Color(0xFF064E3B),
    secondary = Color(0xFF2DD4BF),
    secondaryDim = Color(0xFF0F766E),
    tertiary = Color(0xFFFB7185),
    success = Color(0xFF34D399),
    warning = Color(0xFFFBBF24),
    error = Color(0xFFF87171),
    orange = Color(0xFFFB923C)
)

internal val EmeraldColorScheme = darkColorScheme(
    primary           = EmeraldAccents.primaryLight,
    onPrimary         = Color(0xFF022C22),
    primaryContainer  = EmeraldAccents.primary,
    onPrimaryContainer= Color(0xFFFFFFFF),
    secondary         = Color(0xFFA7F3D0),
    onSecondary       = Color(0xFF042F2E),
    secondaryContainer= EmeraldAccents.secondary,
    onSecondaryContainer = Color(0xFF04211F),
    tertiary          = Color(0xFFFECDD3),
    onTertiary        = Color(0xFF881337),
    tertiaryContainer = EmeraldAccents.tertiary,
    error             = Color(0xFFFCA5A5),
    onError           = Color(0xFF450A0A),
    background        = EmeraldThemeColors.Background,
    onBackground      = EmeraldThemeColors.OnSurface,
    surface           = EmeraldThemeColors.Surface,
    onSurface         = EmeraldThemeColors.OnSurface,
    surfaceVariant    = EmeraldThemeColors.SurfaceHigh,
    onSurfaceVariant  = EmeraldThemeColors.OnSurfaceVariant,
    outline           = Color(0xFF8FA89B),
    outlineVariant    = EmeraldThemeColors.OutlineVariant,
    inverseSurface    = Color(0xFFE3F2E8),
    inverseOnSurface  = Color(0xFF0C1A14),
    inversePrimary    = EmeraldAccents.primaryDim,
    surfaceTint       = EmeraldAccents.primaryLight,
    surfaceContainerLow      = EmeraldThemeColors.Surface,
    surfaceContainerLowest   = EmeraldThemeColors.Background,
    surfaceBright            = EmeraldThemeColors.SurfaceHighest,
    surfaceDim               = EmeraldThemeColors.Background,
    surfaceContainer  = EmeraldThemeColors.SurfaceContainer,
    surfaceContainerHigh = EmeraldThemeColors.SurfaceHigh,
    surfaceContainerHighest = EmeraldThemeColors.SurfaceHighest,
)

val EmeraldConfig = AppThemeConfig(
    id = "emerald",
    nameRes = R.string.theme_preset_emerald,
    isDark = true,
    colorScheme = EmeraldColorScheme,
    themeColors = EmeraldThemeColors,
    accents = EmeraldAccents,
    shapeScale = 1f,
    spacingScale = 1f,
    legacyLight = false
)
