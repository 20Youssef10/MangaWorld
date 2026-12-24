package com.exapps.mangaworld.presentation.theme.presets

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.R
import com.exapps.mangaworld.presentation.theme.AppThemeConfig
import com.exapps.mangaworld.presentation.theme.BrandPalette
import com.exapps.mangaworld.presentation.theme.DarkThemeColors
import com.exapps.mangaworld.presentation.theme.LightThemeColors

/**
 * DarkCore — the pre-engine default theme, preserved exactly.
 *
 * [DarkCoreColorScheme] is the pre-engine `DarkColorScheme` from `Theme.kt`
 * with every `MangaColors.*` accent read replaced by the identical
 * [BrandPalette] val (top-level scheme construction is not a composable
 * context, so it cannot read the composable accent getters). Roles,
 * values and omissions are unchanged, so the legacy
 * `MangaWorldTheme(darkTheme = true, useDynamicColors = false)` frame is
 * byte-identical to before the engine.
 */
internal val DarkCoreColorScheme = darkColorScheme(
    primary           = BrandPalette.PrimaryLight,
    onPrimary         = Color(0xFF370096),
    primaryContainer  = BrandPalette.Primary,
    onPrimaryContainer= Color(0xFFFCF6FF),
    secondary         = Color(0xFFBDF4FF),
    onSecondary       = Color(0xFF00363D),
    secondaryContainer= BrandPalette.Cyan,
    onSecondaryContainer = Color(0xFF00616D),
    tertiary          = Color(0xFFFFB1C1),
    onTertiary        = Color(0xFF66002A),
    tertiaryContainer = BrandPalette.Pink,
    error             = Color(0xFFFFB4AB),
    background        = DarkThemeColors.Background,
    onBackground      = DarkThemeColors.OnSurface,
    surface           = DarkThemeColors.Surface,
    onSurface         = DarkThemeColors.OnSurface,
    surfaceVariant    = DarkThemeColors.SurfaceHigh,
    onSurfaceVariant  = DarkThemeColors.OnSurfaceVariant,
    outline           = Color(0xFF948EA1),
    outlineVariant    = DarkThemeColors.OutlineVariant,
    inverseSurface    = Color(0xFFE5E1E8),
    inverseOnSurface = Color(0xFF1C1B1F),
    inversePrimary    = BrandPalette.PrimaryDim,
    surfaceTint       = BrandPalette.PrimaryLight,
    surfaceContainerLow      = DarkThemeColors.Surface,
    surfaceContainerLowest   = DarkThemeColors.Background,
    surfaceBright            = DarkThemeColors.SurfaceHighest,
    surfaceDim               = DarkThemeColors.Background,
    surfaceContainer  = DarkThemeColors.SurfaceContainer,
    surfaceContainerHigh = DarkThemeColors.SurfaceHigh,
    surfaceContainerHighest = DarkThemeColors.SurfaceHighest,
)

/**
 * The pre-engine light scheme, verbatim (it never read `MangaColors`
 * accents — every role was a literal), so the legacy light frame is
 * byte-identical. Served only as [LegacyLightConfig] (DarkCore preset +
 * light mode); it is not a standalone preset.
 */
internal val LegacyLightColorScheme = lightColorScheme(
    primary           = Color(0xFF6833EA),
    onPrimary         = Color(0xFFFFFFFF),
    primaryContainer  = Color(0xFFEDE7FF),
    onPrimaryContainer= Color(0xFF20005F),
    secondary         = Color(0xFF006B73),
    onSecondary       = Color(0xFFFFFFFF),
    secondaryContainer= Color(0xFFB2EEF8),
    onSecondaryContainer = Color(0xFF002025),
    tertiary          = Color(0xFF8C3256),
    onTertiary        = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD9E3),
    error             = Color(0xFFBA1A1A),
    onError           = Color(0xFFFFFFFF),
    background        = LightThemeColors.Background,
    onBackground      = LightThemeColors.OnSurface,
    surface           = LightThemeColors.Surface,
    onSurface         = LightThemeColors.OnSurface,
    surfaceVariant    = LightThemeColors.SurfaceHigh,
    onSurfaceVariant  = LightThemeColors.OnSurfaceVariant,
    outline           = Color(0xFF7A7581),
    outlineVariant    = LightThemeColors.OutlineVariant,
    inverseSurface    = Color(0xFF313033),
    inverseOnSurface = Color(0xFFF4EFF4),
    inversePrimary    = Color(0xFFD8C0FF),
    surfaceTint       = Color(0xFF6833EA),
    surfaceContainerLow      = LightThemeColors.Surface,
    surfaceContainerLowest   = LightThemeColors.Background,
    surfaceBright            = LightThemeColors.SurfaceHighest,
    surfaceDim               = LightThemeColors.Background,
    surfaceContainer  = LightThemeColors.SurfaceContainer,
    surfaceContainerHigh = LightThemeColors.SurfaceHigh,
    surfaceContainerHighest = LightThemeColors.SurfaceHighest,
)

/** DarkCore in its dark frame — today's default appearance, exactly. */
val DarkCoreConfig = AppThemeConfig(
    id = "dark_core",
    nameRes = R.string.theme_preset_dark_core,
    isDark = true,
    colorScheme = DarkCoreColorScheme,
    themeColors = DarkThemeColors,
    accents = BrandPalette.DarkCoreAccents,
    shapeScale = 1f,
    spacingScale = 1f,
    legacyLight = false
)

/**
 * DarkCore in its light frame — today's `DARK` preset under
 * `AppTheme.LIGHT` (or SYSTEM + light system), exactly. Accents stay the
 * brand palette (that is what the pre-engine app rendered in light mode:
 * fixed brand accents over light surfaces, with the *scheme* primaries
 * above carrying the light-adapted readable roles). [AppThemeConfig.legacyLight]
 * marks this frame so callers do not mistake it for a standalone light
 * preset (Paper is the light preset).
 */
val LegacyLightConfig = AppThemeConfig(
    id = "dark_core",
    nameRes = R.string.theme_preset_dark_core,
    isDark = false,
    colorScheme = LegacyLightColorScheme,
    themeColors = LightThemeColors,
    accents = BrandPalette.DarkCoreAccents,
    shapeScale = 1f,
    spacingScale = 1f,
    legacyLight = true
)
