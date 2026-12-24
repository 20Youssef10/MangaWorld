package com.exapps.mangaworld.presentation.reader

import com.exapps.mangaworld.domain.model.ReaderImageFilter
import com.exapps.mangaworld.domain.model.TapAction
import com.exapps.mangaworld.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Pure settings-delegation setters extracted from ReaderViewModel
 * (behaviour-preserving): each setter persists via [settingsRepo] on [scope];
 * the few that also mirror into [state] keep that update, in the same order.
 * ReaderViewModel's public member functions delegate here unchanged.
 */
internal class ReaderSettingsSetters(
    private val settingsRepo: SettingsRepository,
    private val state: MutableStateFlow<ReaderUiState>,
    private val scope: CoroutineScope
) {

    fun setBrightness(value: Float) = scope.launch {
        settingsRepo.updateBrightness(value)
    }

    fun setImageFilter(filter: ReaderImageFilter) = scope.launch {
        settingsRepo.updateImageFilter(filter)
    }

    fun setAutoOpenNextChapter(enabled: Boolean) = scope.launch {
        settingsRepo.updateAutoOpenNextChapter(enabled)
    }

    fun setShowLiveReadersOverlay(enabled: Boolean) = scope.launch {
        settingsRepo.updateShowLiveReadersOverlay(enabled)
    }

    fun setShowReactionOverlay(enabled: Boolean) = scope.launch {
        settingsRepo.updateShowReactionOverlay(enabled)
    }

    fun setDualPageLandscape(enabled: Boolean) = scope.launch {
        settingsRepo.updateDualPageLandscape(enabled)
    }

    fun setWebtoonAutoStitch(enabled: Boolean) = scope.launch {
        settingsRepo.updateWebtoonAutoStitch(enabled)
    }

    fun setIncognito(enabled: Boolean) = scope.launch {
        settingsRepo.updateIncognitoMode(enabled)
    }

    fun setKeepScreenOn(enabled: Boolean) = scope.launch {
        settingsRepo.updateKeepScreenOn(enabled)
    }

    fun setHaptics(enabled: Boolean) = scope.launch {
        settingsRepo.updateReaderHaptics(enabled)
    }

    fun setSmartPrefetch(enabled: Boolean) = scope.launch {
        settingsRepo.updateSmartPrefetch(enabled)
    }

    fun setPageSpacing(spacing: Int) = scope.launch {
        settingsRepo.updatePageSpacing(spacing)
        state.update { it.copy(pageSpacing = spacing) }
    }

    fun setVolumeButton(enabled: Boolean) = scope.launch {
        settingsRepo.updateVolumeButtonPageTurn(enabled)
        state.update { it.copy(volumeButtonPageTurn = enabled) }
    }

    fun setDoubleTapZoom(enabled: Boolean) = scope.launch {
        settingsRepo.updateDoubleTapZoom(enabled)
        state.update { it.copy(doubleTapZoom = enabled) }
    }

    fun setTapActions(left: TapAction, right: TapAction, middle: TapAction) = scope.launch {
        settingsRepo.updateTapActions(left, right, middle)
        state.update {
            it.copy(tapLeftAction = left, tapRightAction = right, tapMiddleAction = middle)
        }
    }

    fun setShowPageNumber(enabled: Boolean) = scope.launch {
        settingsRepo.updateShowPageNumber(enabled)
        state.update { it.copy(showPageNumber = enabled) }
    }
}
