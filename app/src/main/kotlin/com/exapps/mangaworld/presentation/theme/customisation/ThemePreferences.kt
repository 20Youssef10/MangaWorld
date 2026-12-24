package com.exapps.mangaworld.presentation.theme.customisation

import androidx.compose.runtime.Immutable
import com.exapps.mangaworld.R
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference

/**
 * Theme customisation state as consumed by the theme engine/UI.
 *
 * All fields map from the synced [AppSettings] fields and roam via the
 * snapshot push (push map + rules allow-listed, ruleset `d0cdde0b…`) and
 * in local backups. [ThemeViewModel] writes locally only — changes reach
 * Firestore on the next snapshot push (deferred, not immediate).
 */
@Immutable
data class ThemePreferences(
    val selectedThemeId: String = "dark_core",
    val mode: AppTheme = AppTheme.DARK,
    val useDynamicColors: Boolean = true,
    val customAccentArgb: Long? = null,
    val shape: ThemeShapePreference = ThemeShapePreference.DEFAULT,
    val density: ThemeDensityPreference = ThemeDensityPreference.STANDARD
) {
    /** True when an explicit preset overrides the default dark_core look. */
    val usesExplicitPreset: Boolean get() = selectedThemeId != "dark_core"
}

/**
 * One curated custom-accent choice: a packed ARGB long plus the string
 * resource naming it. Palette definitions live here in the theme layer;
 * the engine's custom-accent application guarantees AA on-colours for any
 * pick, so swatches need no local contrast handling.
 */
@Immutable
data class CuratedAccent(val argb: Long, val labelRes: Int)

/** The curated custom-accent palette offered in settings, in display order. */
val CuratedThemeAccents: List<CuratedAccent> = listOf(
    CuratedAccent(0xFF7C4DFFL, R.string.theme_accent_violet),
    CuratedAccent(0xFF047857L, R.string.theme_accent_emerald),
    CuratedAccent(0xFF0277BDL, R.string.theme_accent_ocean),
    CuratedAccent(0xFFAD1457L, R.string.theme_accent_rose),
    CuratedAccent(0xFFC62828L, R.string.theme_accent_crimson),
    CuratedAccent(0xFF8D6E00L, R.string.theme_accent_amber)
)

/** Pure mapping — JVM-testable; stored strings pass through unchanged. */
fun AppSettings.toThemePreferences(): ThemePreferences = ThemePreferences(
    selectedThemeId = themePresetId,
    mode = theme,
    useDynamicColors = useDynamicColors,
    customAccentArgb = customAccentArgb,
    shape = themeShape,
    density = themeDensity
)
