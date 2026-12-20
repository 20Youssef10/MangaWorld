package com.exapps.mangaworld.presentation.collections

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.CollectionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CollectionsViewModel @Inject constructor(
    private val collectionManager: CollectionManager
) : ViewModel() {

    val collections = collectionManager.collections
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun createCollection(name: String, description: String) {
        viewModelScope.launch {
            collectionManager.createCollection(name, description)
        }
    }

    fun deleteCollection(id: String) {
        viewModelScope.launch {
            collectionManager.deleteCollection(id)
        }
    }
}
