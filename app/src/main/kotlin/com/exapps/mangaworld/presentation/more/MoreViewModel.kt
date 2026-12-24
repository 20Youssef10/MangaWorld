package com.exapps.mangaworld.presentation.more

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.domain.repository.CommunityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class MoreViewModel @Inject constructor(
    communityRepository: CommunityRepository
) : ViewModel() {
    val role = kotlinx.coroutines.flow.flow { emit(communityRepository.getCurrentProfile()?.role ?: "viewer") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "viewer")
}
