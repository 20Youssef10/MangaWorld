package com.exapps.mangaworld.presentation.latest

import com.exapps.mangaworld.R
import androidx.compose.foundation.lazy.items
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.domain.model.isBlockedBy
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.core.widget.WidgetShortcutCoordinator
import com.exapps.mangaworld.domain.model.LatestChapterItem
import com.exapps.mangaworld.domain.repository.LibraryRepository
import com.exapps.mangaworld.domain.repository.MangaRepository
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.exapps.mangaworld.presentation.utils.filterLatestUpdates
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LatestUpdatesViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val mangaRepository: MangaRepository,
    private val settingsRepository: SettingsRepository,
    private val libraryRepository: LibraryRepository,
    private val widgetShortcutCoordinator: WidgetShortcutCoordinator,
    private val sourceUiMapper: com.exapps.mangaworld.core.source.plugins.SourceUiMapper
) : ViewModel() {
    private val _state = MutableStateFlow(LatestUpdatesUiState())
    val state: StateFlow<LatestUpdatesUiState> = _state.asStateFlow()

    init { refresh() }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(isLoading = true, error = null) }
            val result = suspendRunCatching {
                val settings = settingsRepository.getAppSettings().first()
                val enabled = settings.enabledSources
                // v9.2.3: read the LIVE row stream's current value (first()
                // on an already-current flow returns immediately) so a source
                // registered after this ViewModel was built is included.
                val sources = sourceUiMapper.entriesFlow().first().filter {
                    // v9.2.5 (audit B13): enabled AND servable.
                    it.id in enabled &&
                        it.rowState == com.exapps.mangaworld.core.source.plugins.PluginRowState.SERVING
                }
                coroutineScope {
                    sources.map { entry ->
                        async {
                            mangaRepository.getHomeData(
                                com.exapps.mangaworld.core.source.plugins.SourceId(entry.id)
                            ).getOrNull()?.latestChapters.orEmpty()
                        }
                    }.awaitAll().flatten()
                }
                    .distinctBy { it.chapterUrl }
                    .sortedByDescending { it.publishedAt ?: 0L }
                    .filterNot { it.isBlockedBy(settings.contentBlacklist) }
                    .let { items -> sources to items }
            }

            result.onSuccess { (sources, items) ->
                val readStates = items.associate { item ->
                    item.chapterUrl to libraryRepository.isChapterRead(item.mangaId, item.chapterNumber)
                }
                _state.update {
                    val next = it.copy(
                        isLoading = false,
                        allItems = items,
                        readStates = readStates,
                        availableSources = sources,
                        selectedSource = it.selectedSource?.takeIf { src -> sources.any { entry -> entry.id == src.value } },
                        error = null
                    )
                    next.copy(items = filterItems(next))
                }
            }.onFailure { e ->
                _state.update { it.copy(isLoading = false, error = context.getString(R.string.str_229)) }
            }

            if (result.isSuccess) {
                widgetShortcutCoordinator.refreshWidgets()
            }
        }
    }

    fun setSource(sourceId: String?) {
        val source = sourceId?.let { com.exapps.mangaworld.core.source.plugins.SourceId(it) }
        _state.update { current ->
            val next = current.copy(selectedSource = source)
            next.copy(items = filterItems(next))
        }
    }

    fun setUnreadOnly(enabled: Boolean) {
        viewModelScope.launch {
            _state.update { current ->
                val next = current.copy(unreadOnly = enabled)
                next.copy(items = filterItems(next))
            }
        }
    }

    private fun filterItems(state: LatestUpdatesUiState): List<LatestChapterItem> {
        return filterLatestUpdates(state.allItems, state.selectedSource, state.unreadOnly, state.readStates)
    }
}
