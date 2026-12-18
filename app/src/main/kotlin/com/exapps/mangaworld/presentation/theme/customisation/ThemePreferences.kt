package com.exapps.mangaworld.presentation.theme.customisation

import androidx.compose.runtime.Immutable
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference

/**
 * Theme customisation state as consumed by the theme engine/UI.
 *
 * Device-local by construction: [selectedThemeId], [customAccentArgb],
 * [shape] and [density] are never Firestore-synced (no push-map or rules
 * change) and ride along in local backups only. [mode] and
 * [useDynamicColors] are the (synced) [AppSettings] fields they map from,
 * but [ThemeViewModel] writes them locally only — the change reaches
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

/** Pure mapping — JVM-testable; stored strings pass through unchanged. */
fun AppSettings.toThemePreferences(): ThemePreferences = ThemePreferences(
    selectedThemeId = themePresetId,
    mode = theme,
    useDynamicColors = useDynamicColors,
    customAccentArgb = customAccentArgb,
    shape = themeShape,
    density = themeDensity
)
