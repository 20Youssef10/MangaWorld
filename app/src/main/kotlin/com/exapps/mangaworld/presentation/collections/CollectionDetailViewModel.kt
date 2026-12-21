package com.exapps.mangaworld.presentation.collections

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.exapps.mangaworld.core.data.CollectionManager
import com.exapps.mangaworld.domain.model.MangaCollection
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CollectionDetailViewModel @Inject constructor(
    private val collectionManager: CollectionManager,
    private val mangaCacheDao: MangaCacheDao
) : ViewModel() {

    private val _collection = MutableStateFlow<MangaCollection?>(null)
    val collection: StateFlow<MangaCollection?> = _collection.asStateFlow()

    fun loadCollection(collectionId: String) {
        viewModelScope.launch {
            collectionManager.collections.collect { collections ->
                _collection.value = collections.find { it.id == collectionId }
            }
        }
    }

    fun removeMangaFromCollection(collectionId: String, mangaId: String) {
        viewModelScope.launch {
            collectionManager.removeMangaFromCollection(collectionId, mangaId)
        }
    }

    suspend fun getCachedManga(mangaId: String): com.exapps.mangaworld.core.data.local.entity.MangaCacheEntity? {
        return mangaCacheDao.get(mangaId)
    }
}
