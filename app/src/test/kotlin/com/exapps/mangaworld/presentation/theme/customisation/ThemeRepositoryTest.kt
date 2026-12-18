package com.exapps.mangaworld.presentation.theme.customisation

import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeRepositoryTest {

    private fun repositoryWith(settings: AppSettings): Pair<ThemeRepository, SettingsRepository> {
        val settingsRepository: SettingsRepository = mockk(relaxed = true)
        every { settingsRepository.getAppSettings() } returns flowOf(settings)
        return ThemeRepository(settingsRepository) to settingsRepository
    }

    @Test
    fun preferencesFlowEmitsMappedValue() = runTest {
        val stored = AppSettings(
            theme = AppTheme.SYSTEM,
            themePresetId = "emerald",
            customAccentArgb = 0xFF00FF00L
        )
        val (repository, _) = repositoryWith(stored)

        val prefs = repository.preferences.first()

        assertEquals("emerald", prefs.selectedThemeId)
        assertEquals(AppTheme.SYSTEM, prefs.mode)
        assertEquals(0xFF00FF00L, prefs.customAccentArgb)
    }

    @Test
    fun selectPresetPaperSetsPresetAndLightMode() = runTest {
        val (repository, settingsRepository) = repositoryWith(AppSettings())

        repository.selectPreset("paper")

        coVerify(exactly = 1) { settingsRepository.setThemePreset("paper") }
        coVerify(exactly = 1) { settingsRepository.updateTheme(AppTheme.LIGHT) }
    }

    @Test
    fun selectPresetVoidPurpleSetsPresetAndDarkMode() = runTest {
        val (repository, settingsRepository) = repositoryWith(AppSettings(theme = AppTheme.LIGHT))

        repository.selectPreset("void_purple")

        coVerify(exactly = 1) { settingsRepository.setThemePreset("void_purple") }
        coVerify(exactly = 1) { settingsRepository.updateTheme(AppTheme.DARK) }
    }

    @Test
    fun selectPresetEmeraldSetsPresetAndDarkMode() = runTest {
        val (repository, settingsRepository) = repositoryWith(AppSettings(theme = AppTheme.LIGHT))

        repository.selectPreset("emerald")

        coVerify(exactly = 1) { settingsRepository.setThemePreset("emerald") }
        coVerify(exactly = 1) { settingsRepository.updateTheme(AppTheme.DARK) }
    }

    @Test
    fun selectPresetDarkCoreSetsPresetOnlyAndLeavesModeUntouched() = runTest {
        val (repository, settingsRepository) =
            repositoryWith(AppSettings(theme = AppTheme.LIGHT, themePresetId = "paper"))

        repository.selectPreset("dark_core")

        coVerify(exactly = 1) { settingsRepository.setThemePreset("dark_core") }
        coVerify(exactly = 0) { settingsRepository.updateTheme(any()) }
    }
}
