package com.exapps.mangaworld.presentation.theme

import android.content.Context
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exapps.mangaworld.R

// ─── Brand Colors (accent roles follow LocalAccentColors; see AccentColors.kt) ─

object MangaColors {
    // ─── Accent roles (engine, 2026-12-18) ────────────────────────────────────
    // Composable getters over LocalAccentColors, mirroring the surface/text
    // getters below. In the DarkCore/LegacyLight frames these resolve to the
    // exact pre-engine brand hexes from BrandPalette, so existing call sites
    // render identically; presets (VoidPurple/Emerald/Paper) and a custom
    // accent re-point them. Compose-only: never read from remember{},
    // drawBehind/Canvas lambdas, top-level vals or plain helpers — capture
    // the colour in the composable body first (see audit fallout list).
    val Primary     : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.primary
    val PrimaryLight: Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.primaryLight
    val PrimaryDim  : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.primaryDim
    val Cyan        : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.secondary
    val CyanDim     : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.secondaryDim
    val Pink        : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.tertiary
    val Green       : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.success
    val Yellow      : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.warning
    val Orange      : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.orange
    val Error       : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.error

    // Gradient helpers (composable: rebuilt from the active accents)
    val GradientPurpleCyan: List<Color> @Composable @ReadOnlyComposable
        get() = listOf(LocalAccentColors.current.primary, LocalAccentColors.current.secondary)
    // 0x4D alpha ≈ 0.302 — the pre-engine literal glow colours.
    val GlowPurple    : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.primary.copy(alpha = 0.302f)
    val GlowCyan      : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.secondary.copy(alpha = 0.302f)

    // Semantic badge/status roles follow the preset accents...
    val NewBadge        : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.tertiary
    val PaidBadge       : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.warning
    val ReadColor       : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.success
    val OngoingColor    : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.success
    // ...except CompletedColor: a neutral grey status that is deliberately
    // NOT preset-divergent (it pairs with the fixed 20%-alpha grey pill in
    // StatusBadge, Components.kt), so it stays a plain val readable from
    // non-composable contexts.
    val CompletedColor  = Color(0xFF8888AA)
    val HiatusColor     : Color @Composable @ReadOnlyComposable get() = LocalAccentColors.current.orange

    // ─── Theme-dependent surface/text roles ───────────────────────────────────
    // Resolved at composition time from LocalThemeColors so every call-site
    // follows the active theme (Dark / Light / dynamic Material You). This
    // replaces the old dark-only static vals that left Light theme unreadable.
    //
    // Compose-only: never read these from a non-composable context (remember
    // blocks, LaunchedEffect, top-level vals). Use themeColors() there.
    val Background: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.Background
    val Surface: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.Surface
    val SurfaceContainer: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.SurfaceContainer
    val SurfaceHigh: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.SurfaceHigh
    val SurfaceHighest: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.SurfaceHighest
    val CardBg: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.CardBg
    val OnSurface: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.OnSurface
    val OnSurfaceVariant: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.OnSurfaceVariant
    val Muted: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.Muted
    val MutedLight: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.MutedLight
    val OutlineVariant: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.OutlineVariant
    val DividerColor: Color @Composable @ReadOnlyComposable get() = LocalThemeColors.current.DividerColor
}

/**
 * Theme-aware colors — these adapt to dynamic colors (Material You).
 * Use these instead of hardcoded MangaColors for backgrounds, surfaces, and text.
 */
@Immutable
data class ThemeColors(
    val Background: Color,
    val Surface: Color,
    val SurfaceContainer: Color,
    val SurfaceHigh: Color,
    val SurfaceHighest: Color,
    val CardBg: Color,
    val OnSurface: Color,
    val OnSurfaceVariant: Color,
    val Muted: Color,
    val MutedLight: Color,
    val OutlineVariant: Color,
    val DividerColor: Color
)

internal val DarkThemeColors = ThemeColors(
    Background       = Color(0xFF0F0F17),
    Surface          = Color(0xFF13131B),
    SurfaceContainer = Color(0xFF1A1A26),
    SurfaceHigh      = Color(0xFF292932),
    SurfaceHighest   = Color(0xFF34343D),
    CardBg           = Color(0xFF1B1B23),
    OnSurface        = Color(0xFFE4E1ED),
    OnSurfaceVariant = Color(0xFF9494B8),
    // Contrast (WCAG 2.x, measured against Background/SurfaceContainer/SurfaceHigh):
    // 5.99 / 5.41 / 4.53 — was #666680 at 3.43 / 3.10 / 2.59 (below AA for text).
    Muted            = Color(0xFF8E8EAA),
    MutedLight       = Color(0xFFAAAACC),
    // 3.79 / 3.42 — was #494455 at 2.04 / 1.84 (below 3:1 for UI/icons).
    OutlineVariant   = Color(0xFF6B6480),
    DividerColor     = Color(0xFF1A1A2E)
)

internal val LightThemeColors = ThemeColors(
    Background       = Color(0xFFFBF8FF),
    Surface          = Color(0xFFFFFFFF),
    SurfaceContainer = Color(0xFFF4F0FA),
    SurfaceHigh      = Color(0xFFEAE5F0),
    SurfaceHighest   = Color(0xFFDDD8E3),
    CardBg           = Color(0xFFF8F5FC),
    OnSurface        = Color(0xFF1C1B1F),
    OnSurfaceVariant = Color(0xFF49454F),
    // Contrast on #FBF8FF / #F4F0FA / #F8F5FC: 5.87 / 5.49 / 5.72 (was 3.25 / 3.04 / 3.16).
    Muted            = Color(0xFF5F5F7A),
    MutedLight       = Color(0xFF4F4F66),
    // 4.06 / 3.80 on light surfaces (was #CAC4D0 at 1.62 / 1.52).
    OutlineVariant   = Color(0xFF7D7889),
    DividerColor     = Color(0xFFE0DCE8)
)

val LocalThemeColors = staticCompositionLocalOf { DarkThemeColors }

// ─── Semantic Colors ──────────────────────────────────────────────────────────

/**
 * Semantic colour roles (audit §11) — intent-named aliases over the resolved
 * [ThemeColors] + Material3 [androidx.compose.material3.ColorScheme].
 *
 * Feature code should prefer these names ("canvas", "textSecondary",
 * "borderSubtle") over raw surface/text roles so a future palette change
 * touches one mapping in [MangaWorldTheme]. Accent and status roles stay on
 * the fixed brand values ([MangaColors]) except `link`/`statusError`, which
 * follow the scheme so they remain accessible in light/dynamic themes.
 */
@Immutable
data class SemanticColors(
    val canvas: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val sheet: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val onAccent: Color,
    val link: Color,
    val borderSubtle: Color,
    val borderAccent: Color,
    val accentPrimary: Color,
    val accentSecondary: Color,
    val accentContainer: Color,
    val onAccentContainer: Color,
    val statusSuccess: Color,
    val statusWarning: Color,
    val statusError: Color,
    val statusInfo: Color,
    val scrim: Color,
    val stateDisabled: Color,
    val focusRing: Color
)

val LocalSemanticColors = staticCompositionLocalOf {
    SemanticColors(
        canvas = DarkThemeColors.Background, // #0F0F17
        surface = DarkThemeColors.Surface, // #13131B
        surfaceRaised = DarkThemeColors.SurfaceContainer, // #1A1A26
        sheet = DarkThemeColors.Surface,
        textPrimary = DarkThemeColors.OnSurface,
        textSecondary = DarkThemeColors.OnSurfaceVariant,
        textTertiary = DarkThemeColors.Muted,
        onAccent = Color.White,
        // BrandPalette, not the composable MangaColors getters: a
        // staticCompositionLocalOf default lambda is not a composable
        // context. Values are identical to the pre-engine defaults.
        link = BrandPalette.PrimaryLight,
        borderSubtle = DarkThemeColors.OutlineVariant,
        borderAccent = BrandPalette.Primary,
        accentPrimary = BrandPalette.Primary,
        accentSecondary = BrandPalette.Cyan,
        accentContainer = BrandPalette.Primary,
        onAccentContainer = Color.White,
        statusSuccess = BrandPalette.Green,
        statusWarning = BrandPalette.Yellow,
        statusError = BrandPalette.Error, // Color(0xFFCF6679)
        statusInfo = BrandPalette.Cyan,
        scrim = Color(0x99000000),
        stateDisabled = DarkThemeColors.Muted,
        focusRing = BrandPalette.Primary
    )
}

@Composable
fun semanticColors(): SemanticColors = LocalSemanticColors.current

// ─── Material3 Color Schemes ────────────────────────────────────────────────

// The DarkCore / LegacyLight schemes moved to presets/DarkCore.kt
// (DarkCoreColorScheme / LegacyLightColorScheme), built from BrandPalette
// and DarkThemeColors/LightThemeColors. They live there so the preset
// catalogue owns its schemes; Theme.kt no longer constructs schemes at
// top level. Values are unchanged from the pre-engine Dark/Light schemes.

// ─── Typography ───────────────────────────────────────────────────────────────

/**
 * App type system (v8.1): Cairo for titles/headlines, IBM Plex Sans Arabic for
 * everything else. Both are bundled static instances downloaded from the
 * official Google Fonts repo — bundled (not GMS Downloadable Fonts) because the
 * app supports devices without Play Services.
 *
 * Cairo Bold (wght=700) and Cairo Medium (wght=500) are static instances
 * instanced from the variable font at slnt=0.
 */
val CairoFontFamily = FontFamily(
    Font(R.font.cairo_medium, FontWeight.Medium),
    Font(R.font.cairo_bold, FontWeight.Bold)
)

val IbmPlexArabicFontFamily = FontFamily(
    Font(R.font.ibm_plex_arabic_regular, FontWeight.Normal),
    Font(R.font.ibm_plex_arabic_medium, FontWeight.Medium),
    Font(R.font.ibm_plex_arabic_semi_bold, FontWeight.SemiBold),
    Font(R.font.ibm_plex_arabic_bold, FontWeight.Bold)
)

val MangaTypography = Typography(
    // Cairo — titles, headlines, display
    displayLarge  = TextStyle(fontFamily = CairoFontFamily, fontSize = 48.sp, fontWeight = FontWeight.Bold, lineHeight = 56.sp, letterSpacing = 0.sp),
    displayMedium = TextStyle(fontFamily = CairoFontFamily, fontSize = 36.sp, fontWeight = FontWeight.Bold, lineHeight = 44.sp, letterSpacing = 0.sp),
    displaySmall  = TextStyle(fontFamily = CairoFontFamily, fontSize = 30.sp, fontWeight = FontWeight.Bold, lineHeight = 38.sp, letterSpacing = 0.sp),
    headlineLarge = TextStyle(fontFamily = CairoFontFamily, fontSize = 32.sp, fontWeight = FontWeight.Bold, lineHeight = 40.sp),
    headlineMedium= TextStyle(fontFamily = CairoFontFamily, fontSize = 24.sp, fontWeight = FontWeight.Bold, lineHeight = 32.sp),
    headlineSmall = TextStyle(fontFamily = CairoFontFamily, fontSize = 20.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp),
    titleLarge    = TextStyle(fontFamily = CairoFontFamily, fontSize = 20.sp, fontWeight = FontWeight.Bold, lineHeight = 28.sp),
    titleMedium   = TextStyle(fontFamily = CairoFontFamily, fontSize = 16.sp, fontWeight = FontWeight.Medium, lineHeight = 24.sp),
    titleSmall    = TextStyle(fontFamily = CairoFontFamily, fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp),
    // IBM Plex Sans Arabic — body, labels, buttons, inputs
    bodyLarge     = TextStyle(fontFamily = IbmPlexArabicFontFamily, fontSize = 16.sp, fontWeight = FontWeight.Normal, lineHeight = 24.sp),
    bodyMedium    = TextStyle(fontFamily = IbmPlexArabicFontFamily, fontSize = 14.sp, fontWeight = FontWeight.Normal, lineHeight = 20.sp),
    bodySmall     = TextStyle(fontFamily = IbmPlexArabicFontFamily, fontSize = 12.sp, fontWeight = FontWeight.Normal, lineHeight = 16.sp),
    // Labels: no letter-spacing — Arabic is cursive and tracking breaks the
    // joined baseline. Sizes raised one step (audit DS-05): labelSmall is the
    // most-used style in the app and was 10sp.
    labelLarge    = TextStyle(fontFamily = IbmPlexArabicFontFamily, fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 18.sp, letterSpacing = 0.sp),
    labelMedium   = TextStyle(fontFamily = IbmPlexArabicFontFamily, fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp, letterSpacing = 0.sp),
    labelSmall    = TextStyle(fontFamily = IbmPlexArabicFontFamily, fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 15.sp, letterSpacing = 0.sp),
)

// ─── Shapes ───────────────────────────────────────────────────────────────────

object MangaCorner {
    // Base (unscaled) corner radii — the pre-engine values. Scale-aware
    // getters below multiply these by LocalThemeScaling.shapeScale; at
    // scale 1f every getter returns exactly its base. Non-composable code
    // (MangaShapes, buildShapes, ComponentTokens) reads the bases.
    internal val xsBase   = 4.dp
    internal val smBase   = 6.dp
    internal val mdBase   = 8.dp
    internal val lgBase   = 10.dp
    internal val xlBase   = 12.dp
    internal val xxlBase  = 14.dp
    internal val xxxlBase = 16.dp
    internal val hugeBase = 18.dp
    internal val jumboBase= 20.dp

    val xs  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xsBase   * LocalThemeScaling.current.shapeScale
    val sm  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = smBase   * LocalThemeScaling.current.shapeScale
    val md  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = mdBase   * LocalThemeScaling.current.shapeScale
    val lg  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = lgBase   * LocalThemeScaling.current.shapeScale
    val xl  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xlBase   * LocalThemeScaling.current.shapeScale
    val xxl : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xxlBase  * LocalThemeScaling.current.shapeScale
    val xxxl: androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xxxlBase * LocalThemeScaling.current.shapeScale
    val huge: androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = hugeBase * LocalThemeScaling.current.shapeScale
    val jumbo: androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = jumboBase * LocalThemeScaling.current.shapeScale

    // Pill stays unscaled on purpose: a pill must remain a pill at every
    // shape scale, and it is also read from non-composable token code.
    val pill = 100.dp
}

/**
 * Legacy unscaled Material3 shapes (scale 1), built from the base corner
 * values. Kept for compatibility; `MangaThemeProvider` installs
 * `buildShapes(config.shapeScale)` instead, which equals this at 1f.
 */
val MangaShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(MangaCorner.xsBase),
    small      = androidx.compose.foundation.shape.RoundedCornerShape(MangaCorner.mdBase),
    medium     = androidx.compose.foundation.shape.RoundedCornerShape(MangaCorner.xlBase),
    large      = androidx.compose.foundation.shape.RoundedCornerShape(MangaCorner.xxxlBase),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(MangaCorner.jumboBase),
)

// ─── Spacing System ──────────────────────────────────────────────────────────

object Spacing {
    // Base (unscaled) spacing — the pre-engine values. Getters multiply by
    // LocalThemeScaling.spacingScale; at scale 1f each returns its base
    // exactly. Compose-only (like the surface getters): capture the Dp in
    // the composable body before crossing into drawBehind/Canvas/remember.
    internal val xsBase   = 2.dp    // icon-to-text gaps, micro padding
    internal val smBase   = 4.dp    // small internal gaps
    internal val mdBase   = 8.dp    // common inner padding, chip padding
    internal val lgBase   = 12.dp   // section content padding, field spacing
    internal val xlBase   = 16.dp   // standard page horizontal padding
    internal val xxlBase  = 20.dp   // setting section padding
    internal val xxxlBase = 24.dp   // section spacers, card padding
    internal val hugeBase = 32.dp   // empty state padding, form horizontal padding
    internal val jumboBase= 40.dp   // login/signup form top spacer

    val xs  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xsBase   * LocalThemeScaling.current.spacingScale
    val sm  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = smBase   * LocalThemeScaling.current.spacingScale
    val md  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = mdBase   * LocalThemeScaling.current.spacingScale
    val lg  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = lgBase   * LocalThemeScaling.current.spacingScale
    val xl  : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xlBase   * LocalThemeScaling.current.spacingScale
    val xxl : androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xxlBase  * LocalThemeScaling.current.spacingScale
    val xxxl: androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = xxxlBase * LocalThemeScaling.current.spacingScale
    val huge: androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = hugeBase * LocalThemeScaling.current.spacingScale
    val jumbo: androidx.compose.ui.unit.Dp @Composable @ReadOnlyComposable get() = jumboBase * LocalThemeScaling.current.spacingScale
}

// ─── Animation System ────────────────────────────────────────────────────────

object Anim {
    /** Standard screen transition duration */
    const val screenEnter = 220
    const val screenExit  = 180

    /** Fast micro-interaction (ripple, scale, color change) */
    const val fast = 120

    /** Standard content transition (expand/collapse, fade) */
    const val medium = 220

    /** Slow content transition (page transition, shimmer) */
    const val slow = 400

    /** Shimmer loop duration */
    const val shimmer = 1200
}

/**
 * True when the system animator scale is 0 (reduced-motion / animations off).
 *
 * Deliberately reads [android.provider.Settings.Global.ANIMATOR_DURATION_SCALE]
 * instead of LocalMotionDurationScale, whose API signature varies across
 * Compose BOM versions.
 */
fun Context.animatorScaleZero(): Boolean =
    android.provider.Settings.Global.getFloat(contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) <= 0f

// ─── Theme Composable ─────────────────────────────────────────────────────────

/**
 * Legacy theme entry point — signature and behaviour preserved exactly.
 *
 * Delegates to the config overload below with the DarkCore
 * ([darkTheme] = true) or LegacyLight (false) frame, so dynamic colour
 * (scheme from the system on API 31+, every [ThemeColors] role re-derived
 * via `ThemeColors.fromScheme` in ThemeProvider.kt, accents staying on
 * the brand palette) and the non-dynamic path funnel through the one
 * provider call site there. For those frames the resolved semantic
 * colours move to `resolveSemanticColors` (ThemeProvider.kt), which
 * reproduces the pre-engine mapping field-for-field (including `link` /
 * `statusError` following the scheme), so legacy frames render
 * byte-identically to before the engine.
 */
@Composable
fun MangaWorldTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    useDynamicColors: Boolean = true,
    content: @Composable () -> Unit
) {
    MangaWorldTheme(
        config = if (darkTheme) {
            com.exapps.mangaworld.presentation.theme.presets.DarkCoreConfig
        } else {
            com.exapps.mangaworld.presentation.theme.presets.LegacyLightConfig
        },
        useDynamicColors = useDynamicColors,
        content = content
    )
}

/**
 * Engine entry point: install a fully-resolved [AppThemeConfig]
 * (see [ThemeRegistry.resolve]). Prefer this in new call sites; the
 * legacy overload above remains for existing callers and previews.
 *
 * When [useDynamicColors] is set (and the device runs API 31+), the
 * system dynamic scheme replaces the config's scheme and surface/text
 * roles are re-derived from it via `ThemeColors.fromScheme`; accents and
 * scales stay as configured. The effective config is computed FIRST and
 * [MangaThemeProvider] is invoked exactly once — the dynamic branch never
 * wraps the provider call, so toggling dynamic colours (or selecting /
 * leaving a preset at the call site) cannot flip a composition call site
 * above the content and dispose its `remember` state.
 */
@Composable
fun MangaWorldTheme(
    config: AppThemeConfig,
    useDynamicColors: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val effectiveConfig = if (useDynamicColors && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val scheme = if (config.isDark) {
            dynamicDarkColorScheme(context)
        } else {
            dynamicLightColorScheme(context)
        }
        config.copy(
            colorScheme = scheme,
            themeColors = config.themeColors.fromScheme(scheme)
        )
    } else {
        config
    }
    MangaThemeProvider(effectiveConfig, content)
}

/** Access theme-aware colors from any composable */
@Composable
fun themeColors(): ThemeColors = LocalThemeColors.current

/**
 * Theme-aware replacement for the static MangaColors surface/text vals.
 * Provides the same color roles as MangaColors.Background, MangaColors.Surface, etc.
 * but adapts to the current theme (light/dark/dynamic).
 *
 * Usage: val colors = mangaColors()
 *        Box(Modifier.background(colors.background))
 */
@Composable
fun mangaColors() = LocalThemeColors.current
