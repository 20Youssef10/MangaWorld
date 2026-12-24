package com.exapps.mangaworld.presentation.theme

import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.presentation.theme.presets.DarkCoreConfig
import com.exapps.mangaworld.presentation.theme.presets.PaperConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * [AppThemeConfig.withCustomAccent] contract, pure JVM.
 *
 * Luminance helpers duplicated from `ContrastTokenTest` (no shared
 * test-support module), so the invariants below are computed
 * independently of the production helpers in `AppThemeConfig.kt`.
 */
class CustomAccentTest {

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

    private fun assertCustomAccentInvariants(base: AppThemeConfig, argb: Long) {
        val chosen = Color(argb)
        val custom = base.withCustomAccent(argb)

        assertEquals("accent primary is the chosen colour", chosen, custom.accents.primary)
        // DarkCore-pattern contract: scheme primary is the *derived* light
        // colour (the raw chosen colour can fail AA as foreground), while
        // primaryContainer stays the chosen colour.
        assertEquals(
            "scheme primary is the derived primaryLight",
            custom.accents.primaryLight, custom.colorScheme.primary
        )
        assertEquals("scheme primaryContainer is the chosen colour", chosen, custom.colorScheme.primaryContainer)

        // Secondary/tertiary accents are untouched by a custom primary.
        assertEquals(base.accents.secondary, custom.accents.secondary)
        assertEquals(base.accents.tertiary, custom.accents.tertiary)

        // Derived primaryLight is readable as text on the frame background.
        assertContrast(
            "derived primaryLight on Background",
            custom.accents.primaryLight, custom.themeColors.Background, 4.5
        )
        // Scheme primary (the same derived colour) must also pass as
        // foreground on the frame background.
        assertContrast(
            "scheme primary on Background",
            custom.colorScheme.primary, custom.themeColors.Background, 4.5
        )

        // Whatever onPrimary was chosen (white or black), it is readable on
        // primary, and onPrimaryContainer is readable on primaryContainer.
        assertContrast("onPrimary on primary", custom.colorScheme.onPrimary, custom.colorScheme.primary, 4.5)
        assertContrast(
            "onPrimaryContainer on primaryContainer",
            custom.colorScheme.onPrimaryContainer, custom.colorScheme.primaryContainer, 4.5
        )
    }

    @Test
    fun nullCustomAccentReturnsConfigUnchanged() {
        assertSame(DarkCoreConfig, DarkCoreConfig.withCustomAccent(null))
        assertEquals(PaperConfig, PaperConfig.withCustomAccent(null))
    }

    @Test
    fun arbitraryCustomAccentOnDarkCore() {
        assertCustomAccentInvariants(DarkCoreConfig, 0xFF3366CC)
    }

    @Test
    fun veryLightYellowCustomAccentOnDarkCore() {
        // Worst case for white-on-primary: pure yellow. onPrimary must
        // fall back to black rather than ship unreadable white text.
        assertCustomAccentInvariants(DarkCoreConfig, 0xFFFFFF00)
        val custom = DarkCoreConfig.withCustomAccent(0xFFFFFF00)
        assertEquals(Color.Black, custom.colorScheme.onPrimary)
    }

    @Test
    fun darkNavyCustomAccentOnDarkCore() {
        // Worst case for primaryLight-on-dark: must be lightened toward
        // white until it reaches AA against the dark background.
        assertCustomAccentInvariants(DarkCoreConfig, 0xFF000080)
        val custom = DarkCoreConfig.withCustomAccent(0xFF000080)
        assertTrue(
            "navy primaryLight was lightened",
            contrastRatio(custom.accents.primaryLight, custom.themeColors.Background) >= 4.5
        )
    }

    @Test
    fun lightYellowCustomAccentOnPaperLightensDownward() {
        // Light frame: primaryLight must be darkened toward black until
        // AA against the light background.
        assertCustomAccentInvariants(PaperConfig, 0xFFFFFF00)
        assertCustomAccentInvariants(PaperConfig, 0xFF000080)
    }

    @Test
    fun translucentAlphaIsNormalisedToOpaque() {
        // L-3: the alpha byte is forced to 0xFF unconditionally, so a
        // translucent pick can never ship a transparent accent.
        val custom = DarkCoreConfig.withCustomAccent(0x003366CC)
        assertEquals(Color(0xFF3366CC), custom.accents.primary)
    }

    @Test
    fun accessibleOnColorPrefersWhiteThenFallsBack() {
        assertEquals(Color.White, accessibleOnColor(Color(0xFF7C4DFF)))
        assertEquals(Color.Black, accessibleOnColor(Color(0xFFFFFF00)))
        assertEquals(Color.White, accessibleOnColor(Color.Black))
        assertEquals(Color.Black, accessibleOnColor(Color.White))
    }
}
