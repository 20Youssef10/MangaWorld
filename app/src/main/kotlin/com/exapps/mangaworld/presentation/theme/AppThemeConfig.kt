package com.exapps.mangaworld.presentation.theme

import androidx.annotation.StringRes
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Fully-resolved theme for one frame of composition.
 *
 * A config carries everything `MangaThemeProvider` needs — no `Context`, no
 * dynamic-colour lookup — which keeps [ThemeRegistry.resolve] a pure
 * function and therefore plain-JVM testable.
 *
 * [shapeScale] / [spacingScale] are the resolved multipliers produced by
 * [ThemeRegistry] from the persisted `ThemeShapePreference` /
 * `ThemeDensityPreference` enums (contract with the settings slice):
 * shape DEFAULT 1f · ROUNDED 1.3f · SHARP 0.45f;
 * density COMPACT 0.85f · STANDARD 1f · COMFORTABLE 1.15f.
 *
 * [legacyLight] is true only for the DarkCore preset's light frame
 * (`id == "dark_core"` + [androidx.compose.material3.ColorScheme] light
 * variant of the pre-engine light scheme). It exists so the legacy
 * `MangaWorldTheme(darkTheme, useDynamicColors)` overload can reproduce
 * the pre-engine light rendering byte-identically (see `Theme.kt`).
 */
@Immutable
data class AppThemeConfig(
    val id: String,
    @StringRes val nameRes: Int,
    val isDark: Boolean,
    val colorScheme: ColorScheme,
    val themeColors: ThemeColors,
    val accents: AccentColors,
    val shapeScale: Float = 1f,
    val spacingScale: Float = 1f,
    val legacyLight: Boolean = false
) {
    /**
     * This config with a user-picked custom accent applied as the primary.
     *
     * - `null` returns `this` unchanged (same instance).
     * - Otherwise `accents.primary` becomes the chosen colour and
     *   `accents.primaryLight` is derived by mixing the chosen colour
     *   toward white (dark background) or black (light background) in
     *   5% steps — capped at 20 iterations — until its WCAG contrast
     *   against [themeColors.Background] reaches 4.5:1. Secondary and
     *   tertiary accents are unchanged.
     * - The scheme's `primary` and `primaryContainer` become the chosen
     *   colour; `onPrimary` / `onPrimaryContainer` become
     *   [accessibleOnColor] of it (white preferred, black when white
     *   would fail AA on a light custom accent). For any background,
     *   white or black always reaches ≥ 4.5:1 (the worst case is
     *   ≈ 4.58:1 at the crossover luminance), so the
     *   darken/lighten-container fallback below is belt-and-braces and
     *   unreachable in practice — it guarantees `primaryContainer` vs
     *   `onPrimary` ≥ 4.5:1 even if the accessible-colour proof is
     *   ever broken by a future edit.
     *
     * [customAccentArgb] is a packed ARGB long (e.g. `0xFF3366CC`). An
     * alpha byte of `0x00` is normalised to opaque `0xFF`.
     */
    fun withCustomAccent(customAccentArgb: Long?): AppThemeConfig {
        if (customAccentArgb == null) return this
        val alphaByte = (customAccentArgb ushr 24) and 0xFFL
        val argb = if (alphaByte == 0L) customAccentArgb or 0xFF000000L else customAccentArgb
        val chosen = Color(argb)

        val derivedLight = derivePrimaryLight(chosen, themeColors.Background)
        val newAccents = accents.copy(primary = chosen, primaryLight = derivedLight)

        var container = chosen
        var onPrimary = accessibleOnColor(container)
        var onContainer = accessibleOnColor(container)
        // Fallback required by the engine contract: if neither white nor
        // black were readable on the container, blend the container toward
        // black/white until white passes and use white text. (See KDoc:
        // unreachable for the white/black pair, kept so the invariant
        // "scheme primaryContainer vs onPrimary ≥ 4.5" holds by
        // construction rather than by proof.)
        if (contrastRatio(onPrimary, container) < MIN_CONTRAST_AA) {
            val target = if (relativeLuminance(themeColors.Background) < 0.5) Color.White else Color.Black
            var steps = 0
            while (contrastRatio(Color.White, container) < MIN_CONTRAST_AA && steps < MAX_MIX_STEPS) {
                container = mixColor(container, target, 0.05f * (steps + 1))
                steps++
            }
            onPrimary = Color.White
            onContainer = Color.White
        }

        val newScheme = colorScheme.copy(
            primary = chosen,
            onPrimary = onPrimary,
            primaryContainer = container,
            onPrimaryContainer = onContainer
        )
        return copy(accents = newAccents, colorScheme = newScheme)
    }
}

/**
 * Resolved shape/spacing multipliers for the active config.
 *
 * Provided by `MangaThemeProvider` from [AppThemeConfig.shapeScale] /
 * [AppThemeConfig.spacingScale] so the `Spacing` / `MangaCorner` composable
 * getters in `Theme.kt` read two floats from one stable local instead of
 * rebuilding a config lookup per token read. Default is the unscaled
 * (1f, 1f) frame, byte-identical to the pre-engine tokens.
 */
@Immutable
data class ThemeScaling(
    val shapeScale: Float = 1f,
    val spacingScale: Float = 1f
)

val LocalThemeScaling = staticCompositionLocalOf { ThemeScaling() }

/**
 * Active resolved config. The default lambda is evaluated lazily on first
 * read without a provider, so referencing DarkCore here cannot create an
 * initialisation cycle with `presets/DarkCore.kt`.
 */
val LocalThemeConfig = staticCompositionLocalOf {
    com.exapps.mangaworld.presentation.theme.presets.DarkCoreConfig
}

// ─── Pure contrast helpers (no Android APIs; JVM-unit-testable) ──────────────

internal const val MIN_CONTRAST_AA = 4.5
internal const val MAX_MIX_STEPS = 20

/** WCAG 2.x relative luminance from the sRGB channels of [color]. */
fun relativeLuminance(color: Color): Double {
    fun linearize(channel: Float): Double {
        val value = channel.toDouble()
        return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * linearize(color.red) +
        0.7152 * linearize(color.green) +
        0.0722 * linearize(color.blue)
}

/** WCAG 2.x contrast ratio between [foreground] and [background] (1.0–21.0). */
fun contrastRatio(foreground: Color, background: Color): Double {
    val foregroundLuminance = relativeLuminance(foreground)
    val backgroundLuminance = relativeLuminance(background)
    val lighter = max(foregroundLuminance, backgroundLuminance)
    val darker = min(foregroundLuminance, backgroundLuminance)
    return (lighter + 0.05) / (darker + 0.05)
}

/**
 * [preferred] (white by default) if it reaches AA against [background],
 * otherwise whichever of white/black has the higher contrast against it.
 */
fun accessibleOnColor(background: Color, preferred: Color = Color.White): Color {
    if (contrastRatio(preferred, background) >= MIN_CONTRAST_AA) return preferred
    val whiteContrast = contrastRatio(Color.White, background)
    val blackContrast = contrastRatio(Color.Black, background)
    return if (whiteContrast >= blackContrast) Color.White else Color.Black
}

/** Linear blend of two colours in sRGB channel space; [fraction] 0..1. */
internal fun mixColor(from: Color, to: Color, fraction: Float): Color {
    val f = fraction.coerceIn(0f, 1f)
    fun channel(a: Float, b: Float) = a + (b - a) * f
    return Color(
        red = channel(from.red, to.red),
        green = channel(from.green, to.green),
        blue = channel(from.blue, to.blue),
        alpha = from.alpha
    )
}

/**
 * Mix [chosen] toward white on a dark [background] (or black on a light
 * one) in 5% steps, capped at [MAX_MIX_STEPS], until AA against
 * [background]. Returns [chosen] itself when it already passes.
 */
internal fun derivePrimaryLight(chosen: Color, background: Color): Color {
    if (contrastRatio(chosen, background) >= MIN_CONTRAST_AA) return chosen
    val target = if (relativeLuminance(background) < 0.5) Color.White else Color.Black
    var result = chosen
    var steps = 0
    while (steps < MAX_MIX_STEPS && contrastRatio(result, background) < MIN_CONTRAST_AA) {
        steps++
        result = mixColor(chosen, target, steps * 0.05f)
    }
    return result
}
