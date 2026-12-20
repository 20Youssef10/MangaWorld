package com.exapps.mangaworld.presentation.cloud

import com.exapps.mangaworld.R
import com.exapps.mangaworld.presentation.auth.ensureSocialProfile
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseRemoteConfigManager
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.core.firebase.FirebaseStartupCoordinator
import com.exapps.mangaworld.core.firebase.FirebaseSyncManager
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.CloudRestoreStrategy
import com.exapps.mangaworld.domain.repository.CommunityRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class CloudSyncViewModel @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val sessionManager: FirebaseSessionManager,
    private val syncManager: FirebaseSyncManager,
    // SYNC-15: pre-restore snapshot seam (core.firebase — no core.data
    // import needed here; the coordinator owns LocalBackupManager).
    private val startupCoordinator: FirebaseStartupCoordinator,
    private val remoteConfigManager: FirebaseRemoteConfigManager,
    private val communityRepository: CommunityRepository,
    private val analyticsManager: FirebaseAnalyticsManager
) : ViewModel() {
    private val _state = MutableStateFlow(CloudSyncUiState())
    val state: StateFlow<CloudSyncUiState> = _state.asStateFlow()
    val currentUser = sessionManager.authState.stateIn(viewModelScope, SharingStarted.Eagerly, sessionManager.currentUser())
    private val _profileTick = MutableStateFlow(0)
    /**
     * Refreshable (not one-shot): [refreshProfile] re-reads Firestore, so a
     * profile provisioned after this screen opened (social signup) appears
     * without reopening the screen.
     */
    val profile = _profileTick.flatMapLatest { flow { emit(communityRepository.getCurrentProfile()) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun refreshProfile() { _profileTick.value += 1 }
    val notifications = communityRepository.observeNotifications()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun googleSignInIntent(): Intent = sessionManager.googleSignInClient().signInIntent
    fun hasGoogleSignIn(): Boolean = sessionManager.hasGoogleClientId()

    /**
     * ACC-02/X1: sign-in converges (merge) BEFORE any upload, and a failed
     * merge aborts the flow with NO force-push — the previous bug discarded
     * the merge result and pushed anyway, copying the guest/previous
     * library (and its tombstones) into the new account's cloud tree while
     * reporting "signed in and synced". Mirrors the startup coordinator's
     * mergeJustSucceeded gate. Returns true when the caller may push.
     */
    private suspend fun mergeBeforePushOrReport(): Boolean {
        val merged = suspendRunCatching { syncManager.mergeRemoteSnapshot() }
        if (merged.isFailure) {
            _state.value = CloudSyncUiState(
                errorMessage = context.getString(R.string.cloud_sync_merge_failed_cloud_untouched)
            )
            return false
        }
        return true
    }

    fun signInWithGoogleIdToken(idToken: String?) {
        if (idToken.isNullOrBlank()) { _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_no_token)); return }
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_signing_in))
            val authResult = suspendRunCatching {
                val uid = sessionManager.signInWithGoogleIdToken(idToken)
                if (uid != null) {
                    suspendRunCatching { communityRepository.ensureSocialProfile(sessionManager.currentUser(), uid) }
                }
            }
            if (authResult.isFailure) {
                _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_google_failed))
                return@launch
            }
            if (!mergeBeforePushOrReport()) return@launch
            suspendRunCatching {
                syncManager.pushLocalSnapshot(force = true); remoteConfigManager.refresh()
            }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_signed_in_synced)) }
                .onFailure { _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_google_failed)) }
        }
    }

    fun signInWithEmail(email: String, password: String) {
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_signing_in))
            val authResult = suspendRunCatching {
                val uid = sessionManager.signInWithEmail(email, password)
                if (uid != null) {
                    suspendRunCatching { communityRepository.ensureSocialProfile(sessionManager.currentUser(), uid) }
                }
            }
            if (authResult.isFailure) {
                _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_sign_in_failed))
                return@launch
            }
            if (!mergeBeforePushOrReport()) return@launch
            suspendRunCatching { syncManager.pushLocalSnapshot(force = true) }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_signed_in)) }
                .onFailure { _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_sign_in_failed)) }
        }
    }

    fun signUpWithEmail(email: String, password: String) {
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_creating))
            val authResult = suspendRunCatching {
                val uid = sessionManager.signUpWithEmail(email, password, displayName = "", username = "")
                if (uid != null) {
                    suspendRunCatching { communityRepository.ensureSocialProfile(sessionManager.currentUser(), uid) }
                }
            }
            if (authResult.isFailure) {
                _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_create_failed))
                return@launch
            }
            if (!mergeBeforePushOrReport()) return@launch
            suspendRunCatching { syncManager.pushLocalSnapshot(force = true) }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_created_synced)) }
                .onFailure { _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_create_failed)) }
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_uploading))
            suspendRunCatching { syncManager.pushLocalSnapshot(force = true) }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_uploaded)) }
                .onFailure { e -> _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_upload_failed)) }
        }
    }

    fun restoreFromCloud() {
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_fetching))
            suspendRunCatching { syncManager.previewRemoteSnapshot() }
                .onSuccess { preview ->
                    _state.value = CloudSyncUiState(
                        restorePreview = preview,
                        selectedRestoreStrategy = preview.suggestedStrategy,
                        statusMessage = context.getString(R.string.cloud_sync_review_conflicts)
                    )
                }
                .onFailure { e -> _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_preview_failed)) }
        }
    }

    /** ACC-03: chips only select — applying requires Apply + confirmation. */
    fun selectRestoreStrategy(strategy: CloudRestoreStrategy) {
        val current = _state.value
        if (current.restorePreview == null || current.busy) return
        _state.value = current.copy(selectedRestoreStrategy = strategy, showRestoreConfirm = false)
    }

    fun requestRestoreApply() {
        val current = _state.value
        val strategy = current.selectedRestoreStrategy ?: return
        val preview = current.restorePreview ?: return
        // Defence in depth behind the disabled UI: a truncated preview
        // refuses destructive strategies before any snapshot/apply work.
        if (preview.truncated && strategy != CloudRestoreStrategy.MERGE) {
            _state.value = current.copy(
                errorMessage = context.getString(R.string.cloud_sync_restore_truncated_refused),
                showRestoreConfirm = false
            )
            return
        }
        _state.value = current.copy(showRestoreConfirm = true)
    }

    fun cancelRestoreApply() {
        _state.value = _state.value.copy(showRestoreConfirm = false)
    }

    fun confirmRestoreApply() {
        val strategy = _state.value.selectedRestoreStrategy ?: run {
            cancelRestoreApply()
            return
        }
        cancelRestoreApply()
        applyRestore(strategy)
    }

    /**
     * SYNC-15/ACC-03: destructive strategies snapshot FIRST (abort +
     * typed error when the snapshot cannot be written — nothing is
     * restored), then delegate to the engine, which itself refuses
     * before deleting when its paginated fetch truncates (SYNC-01).
     * MERGE is non-destructive and needs no snapshot.
     */
    fun applyRestore(strategy: CloudRestoreStrategy) {
        viewModelScope.launch {
            val preview = _state.value.restorePreview
            if (preview != null && preview.truncated && strategy != CloudRestoreStrategy.MERGE) {
                _state.value = CloudSyncUiState(
                    restorePreview = preview,
                    selectedRestoreStrategy = strategy,
                    errorMessage = context.getString(R.string.cloud_sync_restore_truncated_refused)
                )
                return@launch
            }
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_applying))
            if (strategy != CloudRestoreStrategy.MERGE) {
                val snapshot = suspendRunCatching { startupCoordinator.exportRestoreSnapshot() }.getOrNull()
                if (snapshot == null) {
                    _state.value = CloudSyncUiState(
                        restorePreview = preview,
                        selectedRestoreStrategy = strategy,
                        errorMessage = context.getString(R.string.cloud_sync_restore_snapshot_failed)
                    )
                    return@launch
                }
            }
            suspendRunCatching { syncManager.applyRemoteRestore(strategy) }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_applied)) }
                .onFailure { e -> _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_restore_failed)) }
        }
    }

    fun saveProfile(username: String, bio: String, isPublic: Boolean) {
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_saving_profile))
            val currentProfile = profile.value
            suspendRunCatching { communityRepository.upsertProfile(username, bio, isPublic, currentProfile?.avatarUrl, displayName = currentProfile?.displayName ?: "") }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_profile_saved)) }
                .onFailure { e -> _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_profile_failed)) }
        }
    }

    fun markNotificationRead(id: String) { viewModelScope.launch { suspendRunCatching { communityRepository.markNotificationRead(id) } } }

    fun signOut() {
        viewModelScope.launch {
            _state.value = CloudSyncUiState(busy = true, statusMessage = context.getString(R.string.cloud_sync_signing_out))
            suspendRunCatching { sessionManager.signOut() }
                .onSuccess { _state.value = CloudSyncUiState(statusMessage = context.getString(R.string.cloud_sync_signed_out)) }
                .onFailure { e -> _state.value = CloudSyncUiState(errorMessage = context.getString(R.string.cloud_sync_sign_out_failed)) }
        }
    }

    fun clearMessages() { _state.value = CloudSyncUiState() }
    fun onScreenViewed() { analyticsManager.logScreen("cloud_sync") }
}
