package com.exapps.mangaworld.presentation.theme.customisation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import com.exapps.mangaworld.domain.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Theme customisation view model.
 *
 * Device-local by construction: no `FirebaseSyncManager` injection and no
 * `saveAndSync`-style push — every setter writes only through
 * [ThemeRepository] to the local settings store. Each setter is guarded
 * against the current [preferences] value so redundant taps never write.
 */
@HiltViewModel
class ThemeViewModel @Inject constructor(
    private val themeRepository: ThemeRepository,
    private val settingsRepository: SettingsRepository
) : ViewModel() {

    val preferences: StateFlow<ThemePreferences> =
        settingsRepository.getAppSettings().map { it.toThemePreferences() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemePreferences())

    fun selectPreset(presetId: String) {
        if (presetId == preferences.value.selectedThemeId) return
        viewModelScope.launch { suspendRunCatching { themeRepository.selectPreset(presetId) } }
    }

    fun setMode(mode: AppTheme) {
        if (mode == preferences.value.mode) return
        viewModelScope.launch { suspendRunCatching { themeRepository.setMode(mode) } }
    }

    fun setDynamicColors(enabled: Boolean) {
        if (enabled == preferences.value.useDynamicColors) return
        viewModelScope.launch { suspendRunCatching { themeRepository.setDynamicColors(enabled) } }
    }

    fun setCustomAccent(argb: Long?) {
        if (argb == preferences.value.customAccentArgb) return
        viewModelScope.launch { suspendRunCatching { themeRepository.setCustomAccent(argb) } }
    }

    fun setShape(pref: ThemeShapePreference) {
        if (pref == preferences.value.shape) return
        viewModelScope.launch { suspendRunCatching { themeRepository.setShape(pref) } }
    }

    fun setDensity(pref: ThemeDensityPreference) {
        if (pref == preferences.value.density) return
        viewModelScope.launch { suspendRunCatching { themeRepository.setDensity(pref) } }
    }
}
