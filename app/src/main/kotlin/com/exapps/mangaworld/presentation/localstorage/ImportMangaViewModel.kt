package com.exapps.mangaworld.presentation.localstorage

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class ImportMangaViewModel @Inject constructor(
    private val downloadQueueManager: com.exapps.mangaworld.core.data.download.DownloadQueueManager
) : ViewModel() {

    /** Persist the imported manga to the Room database so LocalStorageScreen shows it. */
    suspend fun upsertImportedManga(entity: com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity) {
        downloadQueueManager.upsertDownloadedManga(entity)
    }
}
