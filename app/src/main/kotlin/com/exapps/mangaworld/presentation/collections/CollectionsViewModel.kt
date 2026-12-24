package com.exapps.mangaworld.presentation.collections

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.data.CollectionManager
import com.exapps.mangaworld.core.util.suspendRunCatching
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CollectionsViewModel @Inject constructor(
    private val collectionManager: CollectionManager
) : ViewModel() {

    val collections = collectionManager.collections
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // DB-14 (Slice C): one-shot snackbar notices (string resource ids),
    // following the SourcesViewModel pattern — the screen formats them
    // in composition so stringResource stays configuration-aware there.
    private val _notice = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val notice: SharedFlow<Int> = _notice.asSharedFlow()

    fun createCollection(name: String, description: String) {
        viewModelScope.launch {
            val result = suspendRunCatching { collectionManager.createCollection(name, description) }
            // null on success = cap reached (CollectionManager writes
            // nothing then): surface the limit instead of silently
            // doing nothing. Failures keep the prior silent behaviour.
            if (result.isSuccess && result.getOrNull() == null) {
                _notice.emit(R.string.collections_limit_reached)
            }
        }
    }

    fun deleteCollection(id: String) {
        viewModelScope.launch {
            collectionManager.deleteCollection(id)
        }
    }
}
