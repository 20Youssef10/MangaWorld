package com.exapps.mangaworld.presentation.diagnostics

import androidx.compose.foundation.layout.size
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.CacheManager
import com.exapps.mangaworld.core.data.WidgetSnapshotStore
import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.exapps.mangaworld.core.source.plugins.SourceUiMapper
import com.exapps.mangaworld.domain.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry,
    private val settingsRepository: SettingsRepository,
    private val widgetSnapshotStore: WidgetSnapshotStore,
    private val cacheManager: CacheManager,
    private val sourceUiMapper: SourceUiMapper
) : ViewModel() {
    private val _state = MutableStateFlow(DiagnosticsUiState())
    val state: StateFlow<DiagnosticsUiState> = _state.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _state.value = _state.value.copy(isLoading = true, error = null)
            val settings = settingsRepository.getAppSettings().first()
            val widgetUpdated = widgetSnapshotStore.lastUpdatedAt()
            val cacheSize = cacheManager.getImageCacheSizeBytes()
            val statuses = coroutineScope {
                registry.all().map { plugin ->
                    async {
                        val descriptor = plugin.descriptor
                        val entry = sourceUiMapper.entry(descriptor.id.value)
                            ?: return@async null
                        val scraper = plugin.scraper
                        val home = scraper.getHomeData()
                        val search = scraper.searchManga("solo", 1)
                        SourceDiagnosticStatus(
                            source = entry,
                            homeOk = home.isSuccess,
                            searchResults = search.getOrDefault(emptyList()).size,
                            hasCookie = settingsRepository.getCookies(
                                HostPolicy.hostOf(descriptor.baseUrl)
                            ).first()?.isNotBlank() == true,
                            error = home.exceptionOrNull()?.message ?: search.exceptionOrNull()?.message
                        )
                    }
                }.awaitAll().filterNotNull()
            }
            _state.value = DiagnosticsUiState(
                isLoading = false,
                appSettings = settings,
                imageCacheSizeBytes = cacheSize,
                widgetSnapshotUpdatedAt = widgetUpdated,
                sources = statuses.sortedBy { it.source.id }
            )
        }
    }
}
