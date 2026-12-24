package com.exapps.mangaworld.presentation.theme.customisation

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Guard contract for [ThemeViewModel]: a setter called with the value the
 * preferences already hold must never write through to [ThemeRepository];
 * a different value writes exactly once. Mirrors the Main-dispatcher rule
 * in SettingsViewModelTest (UnconfinedTestDispatcher set as Main, so
 * `viewModelScope.launch` bodies run eagerly and calls are verifiable
 * immediately after the setter returns).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThemeViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val themeRepository = mockk<ThemeRepository>(relaxed = false)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        every { themeRepository.preferences } returns flowOf(
            ThemePreferences(selectedThemeId = "dark_core", customAccentArgb = null)
        )
        coEvery { themeRepository.selectPreset(any()) } returns Unit
        coEvery { themeRepository.setCustomAccent(any()) } returns Unit
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel() = ThemeViewModel(themeRepository)

    @Test
    fun selectPresetSameAsCurrentDoesNotWrite() {
        val vm = createViewModel()
        vm.selectPreset("dark_core")
        coVerify(exactly = 0) { themeRepository.selectPreset(any()) }
    }

    @Test
    fun selectPresetDifferentWritesOnce() {
        val vm = createViewModel()
        vm.selectPreset("paper")
        coVerify(exactly = 1) { themeRepository.selectPreset("paper") }
    }

    @Test
    fun setCustomAccentNullWhenAlreadyNullDoesNotWrite() {
        val vm = createViewModel()
        vm.setCustomAccent(null)
        coVerify(exactly = 0) { themeRepository.setCustomAccent(any()) }
    }

    @Test
    fun setCustomAccentValueWritesOnce() {
        val vm = createViewModel()
        vm.setCustomAccent(0xFF112233L)
        coVerify(exactly = 1) { themeRepository.setCustomAccent(0xFF112233L) }
    }
}
