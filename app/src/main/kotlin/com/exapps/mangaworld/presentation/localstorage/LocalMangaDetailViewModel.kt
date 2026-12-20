package com.exapps.mangaworld.presentation.localstorage

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.download.DownloadStorage
import com.exapps.mangaworld.core.data.local.dao.DownloadedMangaDao
import com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class LocalMangaDetailViewModel @Inject constructor(
    private val downloadedMangaDao: DownloadedMangaDao
) : ViewModel() {
    var manga by mutableStateOf<DownloadedMangaEntity?>(null)
        private set
    var chapters by mutableStateOf<List<Pair<String, File>>>(emptyList())
        private set

    fun load(mangaId: String, externalFilesDir: File?) {
        viewModelScope.launch {
            val entity = downloadedMangaDao.get(mangaId)
            manga = entity
            // DB-04: never build a path from the raw mangaId (`../` escapes
            // the downloads root; the plain name also misses canonical
            // hashed dirs). Resolve through DownloadStorage's descent-
            // checked roots instead.
            // DB-09: enumerate the UNION of manga roots (canonical + plain
            // + title legacy) so chapters living in a not-yet-migrated
            // legacy root stay listed beside a canonical dir.
            // DB-10: each listed child must be a chapter directory under
            // one of those roots (title root included).
            val downloadsRoot = File(externalFilesDir, "downloads")
            val roots = DownloadStorage.existingMangaDirectories(downloadsRoot, mangaId, entity?.title)
            chapters = roots.flatMap { root ->
                root.listFiles()
                    ?.filter { dir ->
                        dir.isDirectory && !dir.name.startsWith(".") &&
                            DownloadStorage.isChapterDirectory(downloadsRoot, mangaId, dir, entity?.title)
                    }
                    .orEmpty()
            }
                .sortedBy { it.name?.replace("[^0-9.]".toRegex(), "")?.toFloatOrNull() ?: 0f }
                .mapNotNull { dir -> dir.name?.let { it to dir } }
        }
    }
}
