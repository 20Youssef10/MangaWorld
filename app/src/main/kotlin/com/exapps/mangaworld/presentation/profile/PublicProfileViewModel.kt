package com.exapps.mangaworld.presentation.profile

import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.CustomUserListItem
import com.exapps.mangaworld.domain.model.FavoriteManga
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.domain.repository.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import javax.inject.Inject

/** U-18: NonCancellable writes bounded by a 30s deadline. */
private fun CoroutineScope.launchNonCancellableTimed(block: suspend () -> Unit): Job =
    launch(NonCancellable) { withTimeout(30_000L) { block() } }

/** Second combine arm of the public-profile state (5-way: the 5th is the
 *  live source-name map, which arrives whenever the plugin registry changes). */
private data class CombinedLibraryState(
    val selectedId: String?,
    val items: List<CustomUserListItem>,
    val readingLists: Map<String, List<FavoriteManga>>,
    val libraryFailed: Boolean,
    val sourceNames: Map<String, String>
)

@HiltViewModel
class PublicProfileViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val communityRepository: CommunityRepository,
    private val libraryRepository: LibraryRepository,
    sessionManager: com.exapps.mangaworld.core.firebase.FirebaseSessionManager,
    sourceUiMapper: com.exapps.mangaworld.core.source.plugins.SourceUiMapper
) : ViewModel() {
    private val userId: String = savedStateHandle["userId"] ?: ""

    /**
     * Resolved display names (unknown ids stay absent — callers show
     * R.string.unknown). v9.2.3: read from the live row stream, so a source
     * registered after this screen was built still shows its real name.
     */
    private val liveSourceNames: StateFlow<Map<String, String>> = sourceUiMapper.entriesFlow()
        .map { rows -> rows.associate { entry -> entry.id to entry.name } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    // Reactive session (RA-6): a cold-start deep link into your own profile
    // must flip to the owner path once the session resolves, instead of
    // pinning the one-shot read taken before auth warmed up.
    private val viewer = sessionManager.authState
        .stateIn(viewModelScope, SharingStarted.Eagerly, sessionManager.currentUser())

    val isOwnProfile: StateFlow<Boolean> = viewer.map { it?.uid == userId }
        .stateIn(viewModelScope, SharingStarted.Eagerly, userId == sessionManager.currentUserId())

    // Guests can view but never follow (RA-2): the button is hidden for them,
    // mirroring the compose-button gating on community screens.
    val isGuestViewer: StateFlow<Boolean> = viewer.map { it?.isAnonymous != false }
        .stateIn(viewModelScope, SharingStarted.Eagerly, sessionManager.currentUser()?.isAnonymous != false)

    // Real follow state: observed from relationships/{me}/following/{them}.
    // The write path is NonCancellable + the button renders this flow, so a
    // failed toggle snaps back by itself instead of lying.
    val isFollowing: StateFlow<Boolean> = communityRepository.isFollowing(userId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _selectedListId = MutableStateFlow<String?>(null)
    private val _listItems = _selectedListId.flatMapLatest { id ->
        if (id == null) kotlinx.coroutines.flow.flowOf(emptyList())
        else communityRepository.observePublicListItems(userId, id)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _readingLists = MutableStateFlow<Map<String, List<FavoriteManga>>>(emptyMap())
    private val _libraryFailed = MutableStateFlow(false)

    // Freeze guard (same class as CommunityScreen): a throwing source must
    // fall back instead of starving the combine and pinning the screen on a
    // blank fallback profile.
    val state = combine(
        combine(
            communityRepository.observePublicProfile(userId).catch { emit(null) },
            communityRepository.observePublicLists(userId).catch { emit(emptyList()) },
            communityRepository.observePublicActivity(userId).catch { emit(emptyList()) }
        ) { profile, lists, activity -> Triple(profile, lists, activity) },
        combine(
            _selectedListId,
            _listItems,
            _readingLists,
            _libraryFailed,
            liveSourceNames
        ) { selectedId, items, readingLists, libraryFailed, sourceNames ->
            CombinedLibraryState(selectedId, items, readingLists, libraryFailed, sourceNames)
        }
    ) { (profile, lists, activity), library ->
        val readingLists = library.readingLists
        val libraryFailed = library.libraryFailed
        val sourceNames = library.sourceNames
        // Soft-deleted anchors (blanked text) are thread scaffolding, not
        // activity worth headlining — drop them instead of blank rows.
        val visibleActivity = if (profile?.showActivityPublic == true) {
            activity.filterNot { it.isDeleted }
        } else emptyList()
        PublicProfileUiState(
            profile = profile,
            lists = if (profile?.showListsPublic == true) lists else emptyList(),
            activity = visibleActivity,
            selectedListId = library.selectedId,
            listItems = library.items,
            readingLists = if (profile?.showLibraryPublic == true) readingLists else emptyMap(),
            libraryFailed = profile?.showLibraryPublic == true && libraryFailed,
            sourceNames = sourceNames
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, PublicProfileUiState())

    init {
        // collectLatest: a session flip mid-screen (sign-in/out, deep-link
        // race) swaps the data source instead of stranding the first guess.
        viewModelScope.launch {
            isOwnProfile.collectLatest { own ->
                if (own) {
                    val statuses = listOf("reading", "completed", "plan_to_read", "on_hold", "dropped")
                    val map = mutableMapOf<String, List<FavoriteManga>>()
                    for (status in statuses) {
                        map[status] = libraryRepository.getFavoritesByStatus(status)
                    }
                    _readingLists.value = map
                    _libraryFailed.value = false
                } else {
                    // Visitors: public reading-status library from Firestore
                    // (users/{uid}/favorites gated by showLibraryPublic). Grouped
                    // here so the same section UI renders for owners/visitors.
                    // A Failed outcome keeps rows empty but flags unavailable.
                    communityRepository.observePublicLibrary(userId).collect { load ->
                        when (load) {
                            is com.exapps.mangaworld.domain.repository.PublicLibraryState.Ready -> {
                                _readingLists.value = load.items.groupBy { it.readingStatus ?: "reading" }
                                _libraryFailed.value = false
                            }
                            com.exapps.mangaworld.domain.repository.PublicLibraryState.Failed -> {
                                _libraryFailed.value = true
                            }
                        }
                    }
                }
            }
        }
    }

    fun toggleListExpand(listId: String) {
        _selectedListId.value = if (_selectedListId.value == listId) null else listId
    }

    fun toggleFollow() {
        if (isOwnProfile.value) return
        viewModelScope.launchNonCancellableTimed {
            suspendRunCatching {
                if (isFollowing.value) communityRepository.unfollowUser(userId)
                else communityRepository.followUser(userId)
            }.onFailure {
                android.util.Log.w("PublicProfile", "Follow toggle failed: ${it.message}")
            }
        }
    }
}
