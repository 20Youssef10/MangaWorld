package com.exapps.mangaworld.presentation.theme

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * WCAG 2.x contrast floors for the design-system tokens (audit phase 1).
 *
 * Luminance is computed from the sRGB channels here instead of calling
 * Color.luminance(), so the test stays a plain JVM unit test. The token
 * sets are internal specifically so this suite can read them; the
 * MangaColors surface roles and accent roles are @Composable getters and
 * must not be read from a test — read BrandPalette / AccentColors instead.
 */
class ContrastTokenTest {

    private fun linearize(channel: Float): Double {
        val value = channel.toDouble()
        return if (value <= 0.04045) {
            value / 12.92
        } else {
            ((value + 0.055) / 1.055).pow(2.4)
        }
    }

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)

    private fun contrastRatio(foreground: Color, background: Color): Double {
        val foregroundLuminance = luminance(foreground)
        val backgroundLuminance = luminance(background)
        val lighter = max(foregroundLuminance, backgroundLuminance)
        val darker = min(foregroundLuminance, backgroundLuminance)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertContrast(label: String, foreground: Color, background: Color, minimum: Double) {
        val ratio = contrastRatio(foreground, background)
        assertTrue("$label contrast ratio $ratio is below required $minimum", ratio >= minimum)
    }

    @Test
    fun darkMutedMeetsAaOnSurfaces() {
        assertContrast(
            "dark Muted on Background",
            DarkThemeColors.Muted, DarkThemeColors.Background, 4.5
        )
        assertContrast(
            "dark Muted on SurfaceContainer",
            DarkThemeColors.Muted, DarkThemeColors.SurfaceContainer, 4.5
        )
        assertContrast(
            "dark Muted on SurfaceHigh",
            DarkThemeColors.Muted, DarkThemeColors.SurfaceHigh, 4.5
        )
    }

    @Test
    fun darkOutlineVariantMeetsUiContrast() {
        assertContrast(
            "dark OutlineVariant on Background",
            DarkThemeColors.OutlineVariant, DarkThemeColors.Background, 3.0
        )
        assertContrast(
            "dark OutlineVariant on SurfaceContainer",
            DarkThemeColors.OutlineVariant, DarkThemeColors.SurfaceContainer, 3.0
        )
    }

    @Test
    fun darkTextRolesMeetAa() {
        assertContrast(
            "dark OnSurfaceVariant on SurfaceContainer",
            DarkThemeColors.OnSurfaceVariant, DarkThemeColors.SurfaceContainer, 4.5
        )
        assertContrast(
            "dark MutedLight on SurfaceContainer",
            DarkThemeColors.MutedLight, DarkThemeColors.SurfaceContainer, 4.5
        )
        assertContrast(
            "dark OnSurface on SurfaceContainer",
            DarkThemeColors.OnSurface, DarkThemeColors.SurfaceContainer, 7.0
        )
    }

    @Test
    fun whiteOnPrimaryMeetsAa() {
        assertContrast(
            "white on Primary",
            Color.White, BrandPalette.Primary, 4.5
        )
    }

    @Test
    fun lightMutedMeetsAa() {
        assertContrast(
            "light Muted on Background",
            LightThemeColors.Muted, LightThemeColors.Background, 4.5
        )
        assertContrast(
            "light Muted on SurfaceContainer",
            LightThemeColors.Muted, LightThemeColors.SurfaceContainer, 4.5
        )
    }

    @Test
    fun lightOutlineVariantMeetsUiContrast() {
        assertContrast(
            "light OutlineVariant on Background",
            LightThemeColors.OutlineVariant, LightThemeColors.Background, 3.0
        )
    }

    @Test
    fun lightTextRolesMeetAa() {
        assertContrast(
            "light OnSurface on Background",
            LightThemeColors.OnSurface, LightThemeColors.Background, 7.0
        )
        assertContrast(
            "light MutedLight on Surface",
            LightThemeColors.MutedLight, LightThemeColors.Surface, 4.5
        )
    }
}
