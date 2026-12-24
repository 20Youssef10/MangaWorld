package com.exapps.mangaworld.presentation.localstorage

import com.exapps.mangaworld.R
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class LocalStorageViewModel @Inject constructor(
    private val manager: DownloadQueueManager,
    private val analyticsManager: FirebaseAnalyticsManager,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val sourceUiMapper: com.exapps.mangaworld.core.source.plugins.SourceUiMapper
) : ViewModel() {
    /** Resolved source display names (unknown ids absent — callers show R.string.unknown). */
    val sourceNames: StateFlow<Map<String, String>> = sourceUiMapper.entriesFlow()
        .map { rows -> rows.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val downloadedMangas = manager.observeDownloadedMangas()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** U-36 paydown: dialog state carries primitives, not the Room entity. */
    data class PendingDelete(val mangaId: String, val title: String)

    private val _confirmDelete = MutableStateFlow<PendingDelete?>(null)
    val confirmDelete: StateFlow<PendingDelete?> = _confirmDelete.asStateFlow()

    private val _autoTags = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val autoTags: StateFlow<Map<String, List<String>>> = _autoTags.asStateFlow()

    /** U-15: chapter counts computed off-Main (suspend IO) and hoisted out of composition. */
    private val _chapterCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val chapterCounts: StateFlow<Map<String, Int>> = _chapterCounts.asStateFlow()

    init {
        // Sync filesystem → DB so imported/downloaded manga always appear
        // U-15: the scan itself runs on IO inside the manager; launch stays on Main.
        viewModelScope.launch {
            manager.syncFileSystemWithDatabase()
        }
        viewModelScope.launch {
            manager.observeDownloadedMangas().collectLatest { mangas ->
                val counts = mangas.associate { entity ->
                    entity.mangaId to manager.countDownloadedChapters(entity.mangaId, entity.title)
                }
                _chapterCounts.value = counts
            }
        }
        viewModelScope.launch {
            manager.observeDownloadedMangas().collectLatest { mangas ->
                // Compute auto-tags from manga metadata (source + genres + status)
                val tags = mangas.associate { manga ->
                    val tagsList = mutableListOf<String>()
                    // Source tag — local/imported must show the imported label,
                    // never fall back to AZORA via fromId().
                    val sourceName = if (com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isLocal(manga.sourceId)) {
                        context.getString(com.exapps.mangaworld.R.string.source_imported)
                    } else {
                        sourceUiMapper.displayName(manga.sourceId)
                            ?: context.getString(com.exapps.mangaworld.R.string.unknown)
                    }
                    if (sourceName.isNotBlank()) tagsList.add(sourceName)
                    // Genre tags
                    try {
                        val genres = org.json.JSONArray(manga.genresJson)
                        for (i in 0 until genres.length()) {
                            val genre = genres.optString(i)
                            if (genre.isNotBlank()) tagsList.add(genre)
                        }
                    } catch (_: Exception) {}
                    // Status tag
                    if (manga.statusStr.isNotBlank() && manga.statusStr != "UNKNOWN") {
                        tagsList.add(manga.statusStr)
                    }
                    manga.mangaId to tagsList.distinct().take(4)
                }
                _autoTags.value = tags
            }
        }
    }

    fun promptDelete(mangaId: String, title: String) {
        _confirmDelete.value = PendingDelete(mangaId, title)
    }
    fun dismissDelete() { _confirmDelete.value = null }
    fun confirmDeleteManga() {
        val manga = _confirmDelete.value ?: return
        _confirmDelete.value = null
        // U-15: deleteDownloadedManga runs file IO on IO internally.
        viewModelScope.launch { manager.deleteDownloadedManga(manga.mangaId) }
    }
    suspend fun chapterCount(mangaId: String, title: String): Int =
        manager.countDownloadedChapters(mangaId, title)

    fun tagsFor(mangaId: String): List<String> = autoTags.value[mangaId].orEmpty()
}
