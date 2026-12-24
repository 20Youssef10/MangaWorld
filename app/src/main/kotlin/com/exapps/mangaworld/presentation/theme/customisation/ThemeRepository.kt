package com.exapps.mangaworld.presentation.theme.customisation

import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Thin delegate over [SettingsRepository] for theme customisation.
 *
 * Every write goes to the local DataStore-backed settings repository
 * only — nothing here touches `FirebaseSyncManager`, so no setter
 * triggers a cloud push itself; values roam on the next snapshot push
 * (deferred semantics, see [ThemeViewModel]). Unchanged-value guards
 * live in [ThemeViewModel] (the current value is not available
 * synchronously here).
 */
@Singleton
class ThemeRepository @Inject constructor(
    private val settingsRepository: SettingsRepository
) {
    val preferences: Flow<ThemePreferences> =
        settingsRepository.getAppSettings().map { it.toThemePreferences() }

    /**
     * Select a preset, coupling [AppTheme] mode for non-default presets:
     * `paper` -> LIGHT, `void_purple`/`emerald` -> DARK. Selecting
     * `dark_core` deliberately leaves the mode untouched — the dark_core
     * mode is user-controlled separately via [setMode], and forcing DARK
     * here would stomp a LIGHT-mode dark_core user.
     */
    suspend fun selectPreset(presetId: String) {
        settingsRepository.setThemePreset(presetId)
        when (presetId) {
            "paper" -> settingsRepository.updateTheme(AppTheme.LIGHT)
            "void_purple", "emerald" -> settingsRepository.updateTheme(AppTheme.DARK)
            else -> Unit
        }
    }

    suspend fun setMode(mode: AppTheme) = settingsRepository.updateTheme(mode)

    suspend fun setDynamicColors(enabled: Boolean) =
        settingsRepository.setDynamicColors(enabled)

    suspend fun setCustomAccent(argb: Long?) = settingsRepository.setCustomAccent(argb)

    suspend fun setShape(pref: ThemeShapePreference) = settingsRepository.setThemeShape(pref)

    suspend fun setDensity(pref: ThemeDensityPreference) =
        settingsRepository.setThemeDensity(pref)
}
