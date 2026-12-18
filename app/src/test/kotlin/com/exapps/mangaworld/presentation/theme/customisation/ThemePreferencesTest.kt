package com.exapps.mangaworld.presentation.theme.customisation

import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePreferencesTest {

    @Test
    fun defaultsFromAppSettings() {
        val prefs = AppSettings().toThemePreferences()

        assertEquals("dark_core", prefs.selectedThemeId)
        assertEquals(AppTheme.DARK, prefs.mode)
        assertEquals(true, prefs.useDynamicColors)
        assertNull(prefs.customAccentArgb)
        assertEquals(ThemeShapePreference.DEFAULT, prefs.shape)
        assertEquals(ThemeDensityPreference.STANDARD, prefs.density)
        assertFalse(prefs.usesExplicitPreset)
    }

    @Test
    fun fullMappingPassesEveryFieldThrough() {
        val settings = AppSettings(
            theme = AppTheme.LIGHT,
            useDynamicColors = false,
            themePresetId = "paper",
            customAccentArgb = 0xFF112233L,
            themeShape = ThemeShapePreference.SHARP,
            themeDensity = ThemeDensityPreference.COMPACT
        )

        val prefs = settings.toThemePreferences()

        assertEquals("paper", prefs.selectedThemeId)
        assertEquals(AppTheme.LIGHT, prefs.mode)
        assertEquals(false, prefs.useDynamicColors)
        assertEquals(0xFF112233L, prefs.customAccentArgb)
        assertEquals(ThemeShapePreference.SHARP, prefs.shape)
        assertEquals(ThemeDensityPreference.COMPACT, prefs.density)
        assertTrue(prefs.usesExplicitPreset)
    }

    @Test
    fun blankPresetIdMapsThroughUnchanged() {
        // Registry resolves a blank/unknown id to dark_core; mapping must
        // not validate it away here.
        val prefs = AppSettings(themePresetId = "").toThemePreferences()

        assertEquals("", prefs.selectedThemeId)
    }

    @Test
    fun unknownPresetIdMapsThroughUnchanged() {
        val prefs = AppSettings(themePresetId = "no_such_preset").toThemePreferences()

        assertEquals("no_such_preset", prefs.selectedThemeId)
        assertTrue(prefs.usesExplicitPreset)
    }

    @Test
    fun enumFieldsPassThrough() {
        for (shape in ThemeShapePreference.entries) {
            assertEquals(shape, AppSettings(themeShape = shape).toThemePreferences().shape)
        }
        for (density in ThemeDensityPreference.entries) {
            assertEquals(density, AppSettings(themeDensity = density).toThemePreferences().density)
        }
    }
}
