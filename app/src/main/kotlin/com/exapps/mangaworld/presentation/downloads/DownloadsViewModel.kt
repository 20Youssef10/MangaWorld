package com.exapps.mangaworld.presentation.downloads

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.download.DownloadQueueManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DownloadsViewModel @Inject constructor(
    private val manager: DownloadQueueManager
) : ViewModel() {

    val tasks = manager.observeTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * H-3 double-tap guard: task ids whose retry/resume page resolution is
     * in flight. A second tap while resolving is ignored here AND the
     * manager re-reads the row inside its lock before resubmitting, so a
     * double-tap can never wipe a chapter directory under the first
     * retry's worker. The set is also exposed so the retry button can be
     * disabled while resolving.
     */
    private val _resolvingTaskIds = MutableStateFlow<Set<String>>(emptySet())
    val resolvingTaskIds: StateFlow<Set<String>> = _resolvingTaskIds.asStateFlow()

    fun cancelTask(id: String) = viewModelScope.launch { manager.cancelTask(id) }

    fun retryTask(id: String) = viewModelScope.launch {
        if (id in _resolvingTaskIds.value) return@launch
        _resolvingTaskIds.value = _resolvingTaskIds.value + id
        try {
            manager.retryTask(id)
        } finally {
            _resolvingTaskIds.value = _resolvingTaskIds.value - id
        }
    }

    fun resumeTask(id: String) = viewModelScope.launch {
        if (id in _resolvingTaskIds.value) return@launch
        _resolvingTaskIds.value = _resolvingTaskIds.value + id
        try {
            manager.resumeTask(id)
        } finally {
            _resolvingTaskIds.value = _resolvingTaskIds.value - id
        }
    }

    /** H-4 escape hatch: dismiss finished rows without touching files. */
    fun dismissTasks(ids: List<String>) = viewModelScope.launch { manager.dismissTasks(ids) }

    fun clearCompleted() = viewModelScope.launch { manager.clearCompleted() }
    fun pauseTask(id: String) = viewModelScope.launch { manager.pauseTask(id) }

    fun pauseAll() = viewModelScope.launch { manager.pauseAll() }
    fun resumeAll() = viewModelScope.launch { manager.resumeAll() }
    fun cancelAll() = viewModelScope.launch { manager.cancelAllDownloads() }
    fun cancelMangaDownloads(mangaId: String) = viewModelScope.launch {
        manager.cancelMangaDownloads(mangaId)
    }
}
