package com.exapps.mangaworld.presentation.profile

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.firebase.CloudinaryUploader
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.repository.CommunityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class UserListsViewModel @Inject constructor(
    private val communityRepository: CommunityRepository,
    private val cloudinaryUploader: CloudinaryUploader
) : ViewModel() {
    private val _selectedListId = MutableStateFlow<String?>(null)
    val lists = communityRepository.observeUserLists().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val selectedListId: StateFlow<String?> = _selectedListId.asStateFlow()
    val items = _selectedListId.flatMapLatest { id ->
        if (id == null) kotlinx.coroutines.flow.flowOf(emptyList()) else communityRepository.observeListItems(id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun selectList(id: String?) { _selectedListId.value = id }
    fun saveList(listId: String?, name: String, description: String, coverUrl: String, rating: Float, genres: List<String>, isPublic: Boolean) {
        viewModelScope.launch {
            val existing = listId?.let { id -> lists.value.find { it.id == id } }
            val createdId = suspendRunCatching {
                communityRepository.createOrUpdateList(listId, name, description, coverUrl, rating, genres, isPublic)
            }.getOrNull() ?: return@launch
            if (existing != null && existing.coverUrl != coverUrl && existing.coverUrl.isNotBlank()) {
                cloudinaryUploader.extractPublicId(existing.coverUrl)?.let { id -> cloudinaryUploader.deleteImage(id) }
            }
            _selectedListId.value = createdId
        }
    }
    fun deleteList(id: String) {
        viewModelScope.launch {
            val list = lists.value.find { it.id == id }
            if (suspendRunCatching { communityRepository.deleteList(id) }.isSuccess) {
                list?.coverUrl?.takeIf { it.isNotBlank() }
                    ?.let { url -> cloudinaryUploader.extractPublicId(url) }
                    ?.let { id -> cloudinaryUploader.deleteImage(id) }
            }
        }
    }
    fun removeManga(listId: String, mangaId: String) { viewModelScope.launch { suspendRunCatching { communityRepository.removeMangaFromList(listId, mangaId) } } }

    suspend fun uploadCover(uri: Uri): CloudinaryUploader.UploadResult? {
        return cloudinaryUploader.uploadImage(uri, assetType = "list-cover")
    }
}
