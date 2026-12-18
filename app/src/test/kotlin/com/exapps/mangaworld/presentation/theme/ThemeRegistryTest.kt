package com.exapps.mangaworld.presentation.theme

import androidx.compose.ui.graphics.Color
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.presentation.theme.presets.DarkCoreConfig
import com.exapps.mangaworld.presentation.theme.presets.EmeraldConfig
import com.exapps.mangaworld.presentation.theme.presets.LegacyLightConfig
import com.exapps.mangaworld.presentation.theme.presets.PaperConfig
import com.exapps.mangaworld.presentation.theme.presets.VoidPurpleConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM contract for [ThemeRegistry]: preset ids, mode resolution and
 * the shape/density scale mapping shared with the settings slice.
 */
class ThemeRegistryTest {

    @Test
    fun presetIdsAreUniqueAndCoverTheContract() {
        val ids = ThemeRegistry.presets.map { it.id }
        assertEquals(listOf("dark_core", "void_purple", "emerald", "paper"), ids)
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun getByIdUnknownAndNullFallBackToDarkCore() {
        assertEquals("dark_core", ThemeRegistry.getById(null).id)
        assertEquals("dark_core", ThemeRegistry.getById("does-not-exist").id)
        assertEquals("dark_core", ThemeRegistry.getById("").id)
        assertEquals("void_purple", ThemeRegistry.getById("void_purple").id)
        assertEquals("emerald", ThemeRegistry.getById("emerald").id)
        assertEquals("paper", ThemeRegistry.getById("paper").id)
    }

    @Test
    fun getByIdReturnsCatalogueConfigValueForEveryId() {
        // getById delegates to resolve(DARK, systemDark = true): for known
        // ids the result must stay value-equal to the catalogue entry
        // (default scales, no custom accent), and unknown/null fall back
        // to the DarkCore dark frame.
        assertEquals(DarkCoreConfig, ThemeRegistry.getById(null))
        assertEquals(DarkCoreConfig, ThemeRegistry.getById("bogus"))
        assertEquals(DarkCoreConfig, ThemeRegistry.getById("dark_core"))
        assertEquals(VoidPurpleConfig, ThemeRegistry.getById("void_purple"))
        assertEquals(EmeraldConfig, ThemeRegistry.getById("emerald"))
        assertEquals(PaperConfig, ThemeRegistry.getById("paper"))
        for (preset in ThemeRegistry.presets) {
            assertEquals(preset, ThemeRegistry.getById(preset.id))
        }
    }

    @Test
    fun dynamicColorsAvailableMatrix() {
        val shape = ThemeShapePreference.DEFAULT
        val density = ThemeDensityPreference.STANDARD
        // Untouched DarkCore (and unknown ids, which fall back to it): available.
        assertTrue(ThemeRegistry.dynamicColorsAvailable("dark_core", null, shape, density))
        assertTrue(ThemeRegistry.dynamicColorsAvailable(null, null, shape, density))
        assertTrue(ThemeRegistry.dynamicColorsAvailable("bogus", null, shape, density))
        // Any customisation switches dynamic colours off.
        assertFalse(ThemeRegistry.dynamicColorsAvailable("dark_core", 0xFF112233L, shape, density))
        assertFalse(
            ThemeRegistry.dynamicColorsAvailable(
                "dark_core", null, ThemeShapePreference.ROUNDED, density
            )
        )
        assertFalse(
            ThemeRegistry.dynamicColorsAvailable(
                "dark_core", null, shape, ThemeDensityPreference.COMFORTABLE
            )
        )
        // Any explicit preset switches dynamic colours off.
        assertFalse(ThemeRegistry.dynamicColorsAvailable("void_purple", null, shape, density))
        assertFalse(ThemeRegistry.dynamicColorsAvailable("paper", null, shape, density))
        assertFalse(ThemeRegistry.dynamicColorsAvailable("emerald", null, shape, density))
    }

    @Test
    fun resolveDarkCoreFollowsModeAndSystem() {
        val dark = ThemeRegistry.resolve("dark_core", AppTheme.DARK, systemDark = false)
        assertTrue(dark.isDark)
        assertFalse(dark.legacyLight)

        val light = ThemeRegistry.resolve("dark_core", AppTheme.LIGHT, systemDark = true)
        assertFalse(light.isDark)
        assertTrue(light.legacyLight)

        val systemDark = ThemeRegistry.resolve("dark_core", AppTheme.SYSTEM, systemDark = true)
        assertTrue(systemDark.isDark)
        assertFalse(systemDark.legacyLight)

        val systemLight = ThemeRegistry.resolve("dark_core", AppTheme.SYSTEM, systemDark = false)
        assertFalse(systemLight.isDark)
        assertTrue(systemLight.legacyLight)
    }

    @Test
    fun resolveDarkCoreNullAndUnknownBehaveLikeDarkCore() {
        val fromNull = ThemeRegistry.resolve(null, AppTheme.LIGHT, systemDark = true)
        assertEquals("dark_core", fromNull.id)
        assertTrue(fromNull.legacyLight)

        val fromUnknown = ThemeRegistry.resolve("mystery", AppTheme.DARK, systemDark = true)
        assertEquals("dark_core", fromUnknown.id)
        assertTrue(fromUnknown.isDark)
    }

    @Test
    fun resolveNamedPresetsIgnoreMode() {
        for (mode in AppTheme.entries) {
            for (systemDark in listOf(true, false)) {
                val voidPurple = ThemeRegistry.resolve("void_purple", mode, systemDark)
                assertEquals("void_purple", voidPurple.id)
                assertTrue(voidPurple.isDark)
                assertFalse(voidPurple.legacyLight)

                val emerald = ThemeRegistry.resolve("emerald", mode, systemDark)
                assertEquals("emerald", emerald.id)
                assertTrue(emerald.isDark)
                assertFalse(emerald.legacyLight)

                val paper = ThemeRegistry.resolve("paper", mode, systemDark)
                assertEquals("paper", paper.id)
                assertFalse(paper.isDark)
                assertFalse(paper.legacyLight)
            }
        }
    }

    @Test
    fun scaleMappingMatchesTheEngineContract() {
        assertEquals(1f, shapeScaleFor(ThemeShapePreference.DEFAULT), 0f)
        assertEquals(1.3f, shapeScaleFor(ThemeShapePreference.ROUNDED), 0f)
        assertEquals(0.45f, shapeScaleFor(ThemeShapePreference.SHARP), 0f)

        assertEquals(0.85f, spacingScaleFor(ThemeDensityPreference.COMPACT), 0f)
        assertEquals(1f, spacingScaleFor(ThemeDensityPreference.STANDARD), 0f)
        assertEquals(1.15f, spacingScaleFor(ThemeDensityPreference.COMFORTABLE), 0f)

        // Object-member delegates agree with the top-level functions.
        assertEquals(1.3f, ThemeRegistry.shapeScaleFor(ThemeShapePreference.ROUNDED), 0f)
        assertEquals(0.85f, ThemeRegistry.spacingScaleFor(ThemeDensityPreference.COMPACT), 0f)
    }

    @Test
    fun darkCoreFramesMatchBaselineHexes() {
        // Byte-identity pin (L-6): literal hexes, not BrandPalette references,
        // so a BrandPalette edit fails here instead of silently repainting
        // the legacy DarkCore frames.
        assertEquals(Color(0xFF7C4DFF), DarkCoreConfig.accents.primary)
        assertEquals(Color(0xFFCDBDFF), DarkCoreConfig.accents.primaryLight)
        assertEquals(Color(0xFF00E5FF), DarkCoreConfig.accents.secondary)
        assertEquals(Color(0xFFFF4081), DarkCoreConfig.accents.tertiary)
        assertEquals(Color(0xFF0F0F17), DarkCoreConfig.themeColors.Background)
        assertEquals(Color(0xFF13131B), DarkCoreConfig.themeColors.Surface)
        assertEquals(Color(0xFF8E8EAA), DarkCoreConfig.themeColors.Muted)
        assertEquals(Color(0xFF6B6480), DarkCoreConfig.themeColors.OutlineVariant)
        assertEquals(Color(0xFFFBF8FF), LegacyLightConfig.themeColors.Background)
        assertEquals(Color(0xFFFBF8FF), LegacyLightConfig.colorScheme.background)
    }

    @Test
    fun resolveAppliesScalesAndDefaultsToUnscaled() {
        val scaled = ThemeRegistry.resolve(
            presetId = "emerald",
            mode = AppTheme.DARK,
            systemDark = true,
            shape = ThemeShapePreference.SHARP,
            density = ThemeDensityPreference.COMFORTABLE
        )
        assertEquals(0.45f, scaled.shapeScale, 0f)
        assertEquals(1.15f, scaled.spacingScale, 0f)

        val defaulted = ThemeRegistry.resolve("paper", AppTheme.LIGHT, systemDark = false)
        assertEquals(1f, defaulted.shapeScale, 0f)
        assertEquals(1f, defaulted.spacingScale, 0f)
    }
}
