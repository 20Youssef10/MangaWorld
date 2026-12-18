package com.exapps.mangaworld.widgets

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.glance.GlanceTheme
import androidx.glance.color.ColorProviders
import androidx.glance.color.colorProviders
import androidx.glance.unit.ColorProvider
import com.exapps.mangaworld.presentation.theme.BrandPalette
import com.exapps.mangaworld.presentation.theme.DarkThemeColors
import com.exapps.mangaworld.presentation.theme.LightThemeColors
import com.exapps.mangaworld.presentation.theme.presets.LegacyLightColorScheme

/**
 * MangaWorld brand palette — mirrors the in-app theme tokens
 * (`presentation/theme/Theme.kt`): purple/cyan accents on near-black surfaces.
 * (The old red "Dark Blood" widget palette was a second brand identity and has
 * been aligned to the app brand in the design audit.)
 *
 * NOTE: We intentionally do NOT use dynamicLightColorScheme/dynamicDarkColorScheme
 * (Material You). Those pull colors from the user's wallpaper and would silently
 * override the MangaWorld brand identity on Android 12+. Brand colors are fixed
 * and only flex with WidgetTheme (system/light/dark/monochrome) chosen in settings.
 */
private object MangaColors {
    // Brand accents — referenced from BrandPalette (the single plain-val
    // source of truth) instead of duplicated hex literals. Glance widgets
    // cannot read CompositionLocals, so widgets intentionally stay on the
    // DarkCore brand frame: theme presets and custom accents in the app
    // do NOT recolour widgets (see theme-engine audit, 2026-12-18).
    val Primary = BrandPalette.Primary
    val PrimaryDim = BrandPalette.PrimaryDim
    val GlowPurple = BrandPalette.GlowPurple
    val Error = BrandPalette.Error

    // Dark theme surfaces — app DarkThemeColors roles (same values).
    val DarkBackground = DarkThemeColors.Background
    val DarkSurface = DarkThemeColors.Surface
    val DarkSurfaceVariant = DarkThemeColors.SurfaceContainer
    val DarkOutline = GlowPurple // faint brand hairline border around cards
    val DarkOnSurface = DarkThemeColors.OnSurface
    val DarkOnSurfaceVariant = DarkThemeColors.OnSurfaceVariant

    // Light theme surfaces — app LightThemeColors roles + light scheme roles.
    val LightPrimary = LegacyLightColorScheme.primary
    val LightPrimaryContainer = LegacyLightColorScheme.primaryContainer
    val LightOnPrimaryContainer = LegacyLightColorScheme.onPrimaryContainer
    val LightBackground = LightThemeColors.Background
    val LightSurface = LightThemeColors.Surface
    val LightSurfaceVariant = LightThemeColors.SurfaceContainer
    val LightOutline = Color(0xFFCAC4D0) // pre-contrast-fix outline, kept: no current token equals it and light widgets already shipped with it
    val LightOnSurface = LightThemeColors.OnSurface
    val LightOnSurfaceVariant = LightThemeColors.OnSurfaceVariant
    val LightError = LegacyLightColorScheme.error

    // Monochrome — pure grayscale, brand accent swapped for a near-white accent
    // so the "أحادي اللون" preview swatch (grey pill) in the mock is honored.
    val MonoAccent = Color(0xFFB0B0B0)
    val MonoBackground = Color(0xFF121212)
    val MonoSurface = Color(0xFF1B1B1B)
    val MonoSurfaceVariant = Color(0xFF2A2A2A)
    val MonoOnSurface = Color(0xFFF2F2F2)
    val MonoOnSurfaceVariant = Color(0xFFAFAFAF)
}

private data class WidgetPalette(
    val primary: Color,
    val onPrimary: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val background: Color,
    val onBackground: Color,
    val surface: Color,
    val onSurface: Color,
    val surfaceVariant: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val error: Color,
    val onError: Color
)

private fun darkPalette(accent: Color = MangaColors.Primary) = WidgetPalette(
    primary = accent,
    onPrimary = Color.White,
    primaryContainer = MangaColors.PrimaryDim,
    onPrimaryContainer = Color.White,
    background = MangaColors.DarkBackground,
    onBackground = MangaColors.DarkOnSurface,
    surface = MangaColors.DarkSurface,
    onSurface = MangaColors.DarkOnSurface,
    surfaceVariant = MangaColors.DarkSurfaceVariant,
    onSurfaceVariant = MangaColors.DarkOnSurfaceVariant,
    outline = MangaColors.DarkOutline,
    error = MangaColors.Error,
    onError = Color.White
)

private fun lightPalette(accent: Color = MangaColors.LightPrimary) = WidgetPalette(
    primary = accent,
    onPrimary = Color.White,
    primaryContainer = MangaColors.LightPrimaryContainer,
    onPrimaryContainer = MangaColors.LightOnPrimaryContainer,
    background = MangaColors.LightBackground,
    onBackground = MangaColors.LightOnSurface,
    surface = MangaColors.LightSurface,
    onSurface = MangaColors.LightOnSurface,
    surfaceVariant = MangaColors.LightSurfaceVariant,
    onSurfaceVariant = MangaColors.LightOnSurfaceVariant,
    outline = MangaColors.LightOutline,
    error = MangaColors.LightError,
    onError = Color.White
)

private fun monochromePalette() = WidgetPalette(
    primary = MangaColors.MonoAccent,
    onPrimary = Color.Black,
    primaryContainer = Color(0xFF3A3A3A),
    onPrimaryContainer = Color.White,
    background = MangaColors.MonoBackground,
    onBackground = MangaColors.MonoOnSurface,
    surface = MangaColors.MonoSurface,
    onSurface = MangaColors.MonoOnSurface,
    surfaceVariant = MangaColors.MonoSurfaceVariant,
    onSurfaceVariant = MangaColors.MonoOnSurfaceVariant,
    outline = Color(0x33FFFFFF),
    error = MangaColors.Error,
    onError = Color.Black
)

private fun isSystemInDarkMode(context: Context): Boolean {
    val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    return mode == Configuration.UI_MODE_NIGHT_YES
}

internal fun widgetColorProviders(context: Context, theme: WidgetTheme): ColorProviders {
    val palette = when (theme) {
        WidgetTheme.SYSTEM -> if (isSystemInDarkMode(context)) darkPalette() else lightPalette()
        WidgetTheme.LIGHT -> lightPalette()
        WidgetTheme.DARK -> darkPalette()
        WidgetTheme.MONOCHROME -> monochromePalette()
    }

    fun cp(color: Color) = ColorProvider(color)

    return colorProviders(
        primary = cp(palette.primary),
        onPrimary = cp(palette.onPrimary),
        primaryContainer = cp(palette.primaryContainer),
        onPrimaryContainer = cp(palette.onPrimaryContainer),
        secondary = cp(palette.primary),
        onSecondary = cp(palette.onPrimary),
        secondaryContainer = cp(palette.surfaceVariant),
        onSecondaryContainer = cp(palette.onSurfaceVariant),
        tertiary = cp(palette.primary),
        onTertiary = cp(palette.onPrimary),
        tertiaryContainer = cp(palette.primaryContainer),
        onTertiaryContainer = cp(palette.onPrimaryContainer),
        error = cp(palette.error),
        errorContainer = cp(palette.primaryContainer),
        onError = cp(palette.onError),
        onErrorContainer = cp(palette.onPrimary),
        background = cp(palette.background),
        onBackground = cp(palette.onBackground),
        surface = cp(palette.surface),
        onSurface = cp(palette.onSurface),
        surfaceVariant = cp(palette.surfaceVariant),
        onSurfaceVariant = cp(palette.onSurfaceVariant),
        outline = cp(palette.outline),
        inverseOnSurface = cp(palette.background),
        inverseSurface = cp(palette.onSurface),
        inversePrimary = cp(palette.onPrimary)
    )
}

/**
 * Wraps widget content with the MangaWorld brand theme, honoring the user's
 * WidgetTheme preference (system/light/dark/monochrome) from WidgetSettingsManager.
 */
@Composable
internal fun MangaWidgetTheme(
    context: Context,
    theme: WidgetTheme = WidgetTheme.SYSTEM,
    content: @Composable () -> Unit
) {
    GlanceTheme(colors = widgetColorProviders(context, theme)) {
        content()
    }
}
