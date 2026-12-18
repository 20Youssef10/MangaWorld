package com.exapps.mangaworld.presentation.theme

import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.presentation.theme.presets.LegacyLightConfig
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * WCAG 2.x contrast floors for every engine frame.
 *
 * Surface/text roles are asserted for **every** config in
 * [ThemeRegistry.presets] plus LegacyLight. Accent-as-foreground checks
 * (`primaryLight` / `secondary` on `Background`) are asserted for the
 * four presets; LegacyLight is checked through its *scheme* primaries
 * instead, because its accents are deliberately the brand-on-dark values
 * (`#CDBDFF`, `#00E5FF`) preserved byte-identically from the pre-engine
 * light frame — as foregrounds on a light background they cannot pass,
 * and never did: the pre-engine light frame carried its readable roles
 * in the scheme (`primary #6833EA`, `secondary #006B73`). Asserting
 * scheme primaries for LegacyLight therefore pins the same invariant
 * (readable accent foregrounds in the frame) without rewriting history.
 *
 * Luminance helpers are duplicated from `ContrastTokenTest` on purpose:
 * plain-JVM tests here share no test-support module.
 */
class PresetContrastTest {

    private fun linearize(channel: Float): Double {
        val value = channel.toDouble()
        return if (value <= 0.04045) value / 12.92 else ((value + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val lighter = max(luminance(foreground), luminance(background))
        val darker = min(luminance(foreground), luminance(background))
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertContrast(label: String, fg: Color, bg: Color, minimum: Double) {
        val ratio = contrastRatio(fg, bg)
        assertTrue("$label contrast ratio $ratio is below required $minimum", ratio >= minimum)
    }

    private fun assertSurfaceTextRoles(config: AppThemeConfig) {
        val tc = config.themeColors
        val id = "${config.id}${if (config.legacyLight) "/legacyLight" else ""}"
        assertContrast("$id Muted on Background", tc.Muted, tc.Background, 4.5)
        assertContrast("$id Muted on SurfaceContainer", tc.Muted, tc.SurfaceContainer, 4.5)
        assertContrast("$id Muted on SurfaceHigh", tc.Muted, tc.SurfaceHigh, 4.5)
        assertContrast("$id OnSurfaceVariant on SurfaceContainer", tc.OnSurfaceVariant, tc.SurfaceContainer, 4.5)
        assertContrast("$id OnSurface on Background", tc.OnSurface, tc.Background, 7.0)
        assertContrast("$id OutlineVariant on Background", tc.OutlineVariant, tc.Background, 3.0)
    }

    @Test
    fun everyPresetMeetsSurfaceTextFloors() {
        for (config in ThemeRegistry.presets) {
            assertSurfaceTextRoles(config)
        }
        assertSurfaceTextRoles(LegacyLightConfig)
    }

    @Test
    fun everyPresetAccentForegroundsMeetAa() {
        for (config in ThemeRegistry.presets) {
            val bg = config.themeColors.Background
            assertContrast("${config.id} primaryLight on Background", config.accents.primaryLight, bg, 4.5)
            assertContrast("${config.id} secondary on Background", config.accents.secondary, bg, 4.5)
            assertContrast("${config.id} white on primary", Color.White, config.accents.primary, 4.5)
        }
    }

    @Test
    fun legacyLightSchemePrimariesMeetAa() {
        // See class KDoc: LegacyLight's readable accent foregrounds live in
        // its scheme, exactly as in the pre-engine light frame.
        val scheme = LegacyLightConfig.colorScheme
        val bg = LegacyLightConfig.themeColors.Background
        assertContrast("legacyLight scheme primary on Background", scheme.primary, bg, 4.5)
        assertContrast("legacyLight scheme secondary on Background", scheme.secondary, bg, 4.5)
        assertContrast("legacyLight white on scheme primary", Color.White, scheme.primary, 4.5)
    }
}
