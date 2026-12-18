package com.exapps.mangaworld.presentation.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextDirection

/**
 * Material3 [Shapes] at [shapeScale], built from the unscaled
 * [MangaCorner] base values. Pure (no composition read) so it can be
 * unit-tested and reused by non-composable callers. At scale 1f this
 * reproduces the legacy unscaled shapes exactly
 * (extraSmall 4 / small 8 / medium 12 / large 16 / extraLarge 20 dp);
 * `MangaThemeProvider` installs `buildShapes(config.shapeScale)`.
 */
fun buildShapes(shapeScale: Float): Shapes = Shapes(
    extraSmall = RoundedCornerShape(MangaCorner.xsBase * shapeScale),
    small = RoundedCornerShape(MangaCorner.mdBase * shapeScale),
    medium = RoundedCornerShape(MangaCorner.xlBase * shapeScale),
    large = RoundedCornerShape(MangaCorner.xxxlBase * shapeScale),
    extraLarge = RoundedCornerShape(MangaCorner.jumboBase * shapeScale)
)

/**
 * Material You mapping: every [ThemeColors] role is derived from the dynamic
 * [scheme] (previously five roles — CardBg/Muted/MutedLight/OutlineVariant/
 * DividerColor — stayed static, so the toggle was only half-applied).
 * Kept verbatim from the pre-engine implementation; used by the dynamic-colour
 * path in `MangaWorldTheme(config, useDynamicColors)` (Theme.kt).
 */
internal fun ThemeColors.fromScheme(scheme: ColorScheme): ThemeColors = copy(
    Background = scheme.background,
    Surface = scheme.surface,
    SurfaceContainer = scheme.surfaceContainer,
    SurfaceHigh = scheme.surfaceContainerHigh,
    SurfaceHighest = scheme.surfaceContainerHighest,
    CardBg = scheme.surfaceContainerLow,
    OnSurface = scheme.onSurface,
    OnSurfaceVariant = scheme.onSurfaceVariant,
    Muted = scheme.onSurfaceVariant,
    MutedLight = scheme.onSurfaceVariant,
    OutlineVariant = scheme.outlineVariant,
    DividerColor = scheme.outlineVariant
)

/**
 * Semantic layer for [config] — the pre-engine `MangaWorldTheme` mapping,
 * moved here unchanged in structure: surface/text roles follow
 * [AppThemeConfig.themeColors]; `link` follows `colorScheme.primary`;
 * `statusError` follows `colorScheme.error`; accent/status roles follow
 * the config's [AccentColors] (brand values for DarkCore/LegacyLight, so
 * the legacy frames resolve byte-identically to before the engine).
 *
 * Pure function of the config — no composition read.
 */
internal fun resolveSemanticColors(config: AppThemeConfig): SemanticColors {
    val themeColors = config.themeColors
    val accents = config.accents
    return SemanticColors(
        canvas = themeColors.Background,
        surface = themeColors.Surface,
        surfaceRaised = themeColors.SurfaceContainer,
        sheet = themeColors.Surface,
        textPrimary = themeColors.OnSurface,
        textSecondary = themeColors.OnSurfaceVariant,
        textTertiary = themeColors.Muted,
        onAccent = Color.White,
        link = config.colorScheme.primary,
        borderSubtle = themeColors.OutlineVariant,
        borderAccent = accents.primary,
        accentPrimary = accents.primary,
        accentSecondary = accents.secondary,
        accentContainer = accents.primary,
        onAccentContainer = Color.White,
        statusSuccess = accents.success,
        statusWarning = accents.warning,
        statusError = config.colorScheme.error,
        statusInfo = accents.secondary,
        scrim = Color(0x99000000),
        stateDisabled = themeColors.Muted,
        focusRing = accents.primary
    )
}

/**
 * Provides every theme local for [config] and installs Material3.
 *
 * This is the single composition entry point of the engine: presets and
 * the legacy overload both funnel through here, so surface/text roles,
 * accents, scales, component tokens and semantic colours can never
 * disagree about which frame is active.
 */
@Composable
fun MangaThemeProvider(
    config: AppThemeConfig,
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(
        // Default font for every Text that does not set one explicitly: Text()
        // merges its style into LocalTextStyle, so ad-hoc TextStyle(fontSize=…)
        // usages inherit IBM Plex instead of the platform default. Typography
        // styles carry their own families (Cairo/IBM Plex) and win on merge.
        // textDirection = Content fixes glyph order for mixed Arabic/Latin.
        // Alignment is handled per-string via LocalizedText/contentTextAlign:
        // TextAlign.Start follows the app layout (RTL) and would right-align
        // English titles, so dynamic content uses absolute Left/Right instead.
        LocalTextStyle provides LocalTextStyle.current.copy(
            fontFamily = IbmPlexArabicFontFamily,
            textDirection = TextDirection.Content
        ),
        LocalThemeColors provides config.themeColors,
        LocalAccentColors provides config.accents,
        LocalThemeScaling provides ThemeScaling(
            shapeScale = config.shapeScale,
            spacingScale = config.spacingScale
        ),
        LocalComponentTokens provides ComponentTokens.scaled(config.shapeScale),
        LocalSemanticColors provides resolveSemanticColors(config)
    ) {
        MaterialTheme(
            colorScheme = config.colorScheme,
            typography = MangaTypography,
            shapes = buildShapes(config.shapeScale),
            content = content
        )
    }
}
