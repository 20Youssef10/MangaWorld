package com.exapps.mangaworld.presentation.profile

import android.net.Uri
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.FavoriteManga
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.domain.repository.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import com.exapps.mangaworld.presentation.auth.ensureSocialProfile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class UserProfileViewModel @Inject constructor(
    private val communityRepository: CommunityRepository,
    private val libraryRepository: LibraryRepository,
    private val readingStatsStore: ReadingStatsStore,
    private val achievementRepository: com.exapps.mangaworld.core.firebase.AchievementRepository,
    private val cloudinaryUploader: com.exapps.mangaworld.core.firebase.CloudinaryUploader,
    private val sessionManager: com.exapps.mangaworld.core.firebase.FirebaseSessionManager,
    sourceUiMapper: com.exapps.mangaworld.core.source.plugins.SourceUiMapper
) : ViewModel() {
    /** Resolved source display names (unknown ids absent — cards show R.string.unknown). */
    val sourceNames: StateFlow<Map<String, String>> = sourceUiMapper.entriesFlow()
        .map { rows -> rows.associate { it.id to it.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())
    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _profileTick = MutableStateFlow(0)
    /**
     * Refreshable (not one-shot): [refreshProfile] re-reads Firestore, so a
     * profile provisioned after this screen opened (social signup) appears
     * without reopening the screen.
     */
    val profile = _profileTick.flatMapLatest { kotlinx.coroutines.flow.flow { emit(communityRepository.getCurrentProfile()) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun refreshProfile() { _profileTick.value += 1 }
    val notifications = communityRepository.observeNotifications(20)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val lists = communityRepository.observeUserLists()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _readingLists = MutableStateFlow<Map<String, List<FavoriteManga>>>(emptyMap())
    val readingLists: StateFlow<Map<String, List<FavoriteManga>>> = _readingLists.asStateFlow()

    val totalReadingTimeMs = readingStatsStore.totalReadingTimeMs
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    // Middle stat card ("read chapters"): the SERVER counter (dashboard
    // events endpoint increments it; the app only streams it read-only).
    val chaptersRead = achievementRepository.observeMetrics()
        .map { it.totalChaptersRead }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val currentStreak = readingStatsStore.currentStreak
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    /** Server-awarded achievement count + definition total (preview dots). */
    val achievementsUnlocked = achievementRepository.observeProgress()
        .map { progress -> progress.count { it.awarded } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val achievementsTotal = achievementRepository.observeDefinitions()
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    var avatarUri by mutableStateOf<Uri?>(null)
        private set
    var bannerUri by mutableStateOf<Uri?>(null)
        private set

    init {
        viewModelScope.launch {
            // Wait for profile to load (never crash the scope: a read failure
            // must degrade to empty state, not an instant app crash).
            suspendRunCatching { profile.first { it != null } }
            _isLoading.value = false
            // Load favourites by status
            val statuses = listOf("reading", "completed", "plan_to_read", "on_hold", "dropped")
            val map = mutableMapOf<String, List<FavoriteManga>>()
            for (status in statuses) {
                map[status] = libraryRepository.getFavoritesByStatus(status)
            }
            _readingLists.value = map
        }
    }

    fun updateAvatarUri(uri: Uri) { avatarUri = uri }
    fun updateBannerUri(uri: Uri) { bannerUri = uri }

    fun uploadAvatar(uri: Uri) {
        viewModelScope.launch {
            val current = suspendRunCatching { communityRepository.getCurrentProfile() }.getOrNull()
            val result = cloudinaryUploader.uploadImage(uri, assetType = "avatar")
            if (result != null) {
                suspendRunCatching {
                    communityRepository.upsertProfile(
                        username = current?.username ?: "",
                        bio = current?.bio ?: "",
                        // OVER-11: no existing profile here = first write = creation → private.
                        isPublic = current?.isPublic ?: false,
                        avatarUrl = result.url,
                        bannerUrl = current?.bannerUrl,
                        displayName = current?.displayName ?: ""
                    )
                }.onFailure {
                    android.util.Log.w("UserProfile", "avatar save failed", it)
                    return@launch
                }
                current?.avatarUrl?.let { url ->
                    cloudinaryUploader.extractPublicId(url)?.let { id -> launch { cloudinaryUploader.deleteImage(id) } }
                }
                avatarUri = null
                refreshProfile()
            }
        }
    }

    fun uploadBanner(uri: Uri) {
        viewModelScope.launch {
            val current = suspendRunCatching { communityRepository.getCurrentProfile() }.getOrNull()
            val result = cloudinaryUploader.uploadImage(uri, assetType = "banner")
            if (result != null) {
                suspendRunCatching {
                    communityRepository.upsertProfile(
                        username = current?.username ?: "",
                        bio = current?.bio ?: "",
                        isPublic = current?.isPublic ?: false,
                        avatarUrl = current?.avatarUrl,
                        bannerUrl = result.url,
                        displayName = current?.displayName ?: ""
                    )
                }.onFailure {
                    android.util.Log.w("UserProfile", "banner save failed", it)
                    return@launch
                }
                current?.bannerUrl?.let { url ->
                    cloudinaryUploader.extractPublicId(url)?.let { id -> launch { cloudinaryUploader.deleteImage(id) } }
                }
                bannerUri = null
                refreshProfile()
            }
        }
    }

    fun markRead(id: String) {
        viewModelScope.launch { suspendRunCatching { communityRepository.markNotificationRead(id) } }
    }

    /**
     * Self-heal (issue 2): a signed-in user with no username (social signup on
     * an older build) gets the email-derived profile on next visit, so they
     * stop looking like a guest.
     */
    fun healBlankProfile() {
        viewModelScope.launch {
            val user = sessionManager.currentUser() ?: return@launch
            if (user.isAnonymous) return@launch
            val current = suspendRunCatching { communityRepository.getCurrentProfile() }.getOrNull()
            if (current != null && current.username.isBlank()) {
                suspendRunCatching { communityRepository.ensureSocialProfile(user, user.uid) }
                refreshProfile()
            }
        }
    }
}
