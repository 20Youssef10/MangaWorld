package com.exapps.mangaworld.presentation.cloud
import com.exapps.mangaworld.R
import androidx.compose.ui.res.stringResource
import com.exapps.mangaworld.presentation.auth.ensureSocialProfile

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.firebase.FirebaseAnalyticsManager
import com.exapps.mangaworld.core.firebase.FirebaseRemoteConfigManager
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.core.firebase.FirebaseStartupCoordinator
import com.exapps.mangaworld.core.firebase.FirebaseSyncManager
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.CloudRestorePreview
import com.exapps.mangaworld.domain.model.CloudRestoreStrategy
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.semanticColors
import com.google.android.gms.auth.api.signin.GoogleSignIn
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

@Stable
data class CloudSyncUiState(
    val busy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val restorePreview: CloudRestorePreview? = null,
    /** ACC-03: chip selection only — nothing applies until Apply + confirm. */
    val selectedRestoreStrategy: CloudRestoreStrategy? = null,
    val showRestoreConfirm: Boolean = false
)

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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudSyncScreen(
    onBack: () -> Unit,
    onSignedOut: () -> Unit = {},
    viewModel: CloudSyncViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val user by viewModel.currentUser.collectAsStateWithLifecycle()
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    val notifications by viewModel.notifications.collectAsStateWithLifecycle()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var username by remember(profile?.username) { mutableStateOf(profile?.username.orEmpty()) }
    var bio by remember(profile?.bio) { mutableStateOf(profile?.bio.orEmpty()) }
    var isPublic by remember(profile?.isPublic) { mutableStateOf(profile?.isPublic ?: true) }

    val googleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
            val account = runCatching { task.getResult(java.lang.Exception::class.java) }.getOrNull()
            viewModel.signInWithGoogleIdToken(account?.idToken)
        }
    }

    LaunchedEffect(Unit) { viewModel.onScreenViewed(); viewModel.refreshProfile() }

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.str_159), color = MangaColors.OnSurface) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface)
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::clearMessages) {
                        Icon(Icons.Filled.Refresh, stringResource(R.string.update), tint = MangaColors.OnSurface)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(Modifier.height(4.dp))

            // Status banner
            AnimatedVisibility(visible = state.statusMessage != null || state.errorMessage != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(MangaCorner.xl),
                    colors = CardDefaults.cardColors(
                        containerColor = if (state.errorMessage != null)
                            MangaColors.Error.copy(alpha = 0.15f)
                        else MangaColors.Green.copy(alpha = 0.15f)
                    )
                ) {
                    Row(
                        Modifier.padding(Spacing.lg),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state.busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MangaColors.Primary
                            )
                        } else {
                            Icon(
                                if (state.errorMessage != null) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
                                null,
                                tint = if (state.errorMessage != null) MangaColors.Error else MangaColors.Green,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Text(
                            state.errorMessage ?: state.statusMessage ?: "",
                            color = if (state.errorMessage != null) semanticColors().statusError else MangaColors.OnSurface,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        if (state.errorMessage != null && !state.busy) {
                            TextButton(onClick = { viewModel.clearMessages() }) {
                                Text(stringResource(R.string.close), color = semanticColors().statusError, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // Account card
            AccountCard(
                user = user,
                isSigningIn = state.busy,
                email = email,
                password = password,
                onEmailChange = { email = it },
                onPasswordChange = { password = it },
                onEmailLogin = { viewModel.signInWithEmail(email, password) },
                onGoogleLogin = { googleLauncher.launch(viewModel.googleSignInIntent()) },
                hasGoogleSignIn = viewModel.hasGoogleSignIn(),
                onSignOut = { viewModel.signOut(); onSignedOut() }
            )

            // Profile card
            ProfileCard(
                username = username,
                bio = bio,
                isPublic = isPublic,
                badgeLabel = profile?.badgeLabel,
                isSaving = state.busy,
                onUsernameChange = { username = it },
                onBioChange = { bio = it },
                onPublicChange = { isPublic = it },
                onSave = { viewModel.saveProfile(username, bio, isPublic) }
            )

            // Sync actions
            SyncActionsCard(
                isSyncing = state.busy,
                // FS-13: guests are not signed in — the old `user != null`
                // check enabled Upload/Restore next to the "Local guest" label.
                // (Local val: smart cast is impossible on delegated properties.)
                isSignedIn = (user?.isAnonymous == false),
                onPush = viewModel::syncNow,
                onPull = viewModel::restoreFromCloud,
                restorePreview = state.restorePreview,
                selectedStrategy = state.selectedRestoreStrategy,
                showConfirm = state.showRestoreConfirm,
                onSelectStrategy = viewModel::selectRestoreStrategy,
                onRequestApply = viewModel::requestRestoreApply,
                onConfirmApply = viewModel::confirmRestoreApply,
                onCancelApply = viewModel::cancelRestoreApply
            )

            // Notifications
            if (notifications.isNotEmpty()) {
                NotificationsCard(
                    notifications = notifications.take(5),
                    onMarkRead = viewModel::markNotificationRead
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun AccountCard(
    user: com.google.firebase.auth.FirebaseUser?,
    isSigningIn: Boolean,
    email: String,
    password: String,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onEmailLogin: () -> Unit,
    onGoogleLogin: () -> Unit,
    hasGoogleSignIn: Boolean,
    onSignOut: () -> Unit
) {
    val isSignedIn = user != null && !user.isAnonymous

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MangaCorner.xxxl),
        colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
    ) {
        Column(Modifier.padding(Spacing.xl), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Header with status
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(MangaColors.Primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Person, null, tint = MangaColors.Primary, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.account), fontWeight = FontWeight.Bold, color = MangaColors.OnSurface)
                    Text(
                        when {
                            user == null -> stringResource(R.string.offline)
                            user.isAnonymous -> stringResource(R.string.local_guest)
                            else -> user.email ?: stringResource(R.string.online)
                        },
                        color = MangaColors.OnSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                // Status dot
                Box(Modifier.size(10.dp).clip(CircleShape).background(
                    if (isSignedIn) MangaColors.Green else MangaColors.Muted
                ))
            }

            if (isSignedIn) {
                // Signed in — show sign out
                OutlinedButton(
                    onClick = onSignOut,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isSigningIn,
                    shape = RoundedCornerShape(MangaCorner.lg),
                    border = ButtonDefaults.outlinedButtonBorder(enabled = !isSigningIn)
                ) {
                    Icon(Icons.Filled.Logout, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_sign_out))
                }
            } else {
                // Not signed in — show login form
                OutlinedTextField(
                    value = email, onValueChange = onEmailChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.settings_email)) },
                    singleLine = true,
                    shape = RoundedCornerShape(MangaCorner.lg)
                )
                OutlinedTextField(
                    value = password, onValueChange = onPasswordChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.auth_password_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(MangaCorner.lg)
                )
                Button(
                    onClick = onEmailLogin,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(MangaCorner.lg),
                    enabled = email.isNotBlank() && password.isNotBlank() && !isSigningIn
                ) {
                    Text(stringResource(R.string.auth_login))
                }
                if (hasGoogleSignIn) {
                    OutlinedButton(
                        onClick = onGoogleLogin,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(MangaCorner.lg),
                        enabled = !isSigningIn
                    ) {
                        Text(stringResource(R.string.continue_google_alt))
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileCard(
    username: String,
    bio: String,
    isPublic: Boolean,
    badgeLabel: String?,
    isSaving: Boolean,
    onUsernameChange: (String) -> Unit,
    onBioChange: (String) -> Unit,
    onPublicChange: (Boolean) -> Unit,
    onSave: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MangaCorner.xxxl),
        colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
    ) {
        Column(Modifier.padding(Spacing.xl), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(MangaColors.Cyan.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Badge, null, tint = MangaColors.Cyan, modifier = Modifier.size(24.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.more_profile), fontWeight = FontWeight.Bold, color = MangaColors.OnSurface)
                    if (!badgeLabel.isNullOrBlank()) {
                        Text(stringResource(R.string.fmt_048, badgeLabel), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            OutlinedTextField(
                value = username, onValueChange = onUsernameChange,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.profile_username)) },
                singleLine = true,
                shape = RoundedCornerShape(MangaCorner.lg)
            )
            OutlinedTextField(
                value = bio, onValueChange = onBioChange,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.short_bio)) },
                maxLines = 3,
                shape = RoundedCornerShape(MangaCorner.lg)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = isPublic, onCheckedChange = onPublicChange)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.cloud_sync_public_profile), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = onSave,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(MangaCorner.lg),
                enabled = username.isNotBlank() && !isSaving
            ) {
                Text(stringResource(R.string.profile_save))
            }
        }
    }
}

@Composable
private fun SyncActionsCard(
    isSyncing: Boolean,
    isSignedIn: Boolean,
    onPush: () -> Unit,
    onPull: () -> Unit,
    restorePreview: com.exapps.mangaworld.domain.model.CloudRestorePreview?,
    selectedStrategy: CloudRestoreStrategy?,
    showConfirm: Boolean,
    onSelectStrategy: (CloudRestoreStrategy) -> Unit,
    onRequestApply: () -> Unit,
    onConfirmApply: () -> Unit,
    onCancelApply: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MangaCorner.xxxl),
        colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
    ) {
        Column(Modifier.padding(Spacing.xl), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(MangaColors.Primary.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.CloudSync, null, tint = MangaColors.Primary, modifier = Modifier.size(24.dp))
                }
                Text(stringResource(R.string.more_sync), fontWeight = FontWeight.Bold, color = MangaColors.OnSurface)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onPush,
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(MangaCorner.lg),
                    enabled = isSignedIn && !isSyncing
                ) {
                    Icon(Icons.Filled.CloudUpload, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.upload))
                }
                OutlinedButton(
                    onClick = onPull,
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(MangaCorner.lg),
                    enabled = isSignedIn && !isSyncing
                ) {
                    Icon(Icons.Filled.CloudDownload, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.restore))
                }
            }

            if (!isSignedIn) {
                Text(stringResource(R.string.str_290), color = MangaColors.Muted, style = MaterialTheme.typography.bodySmall)
            }

            // Restore preview
            restorePreview?.let { preview ->
                HorizontalDivider(color = MangaColors.Muted.copy(alpha = 0.15f))
                Text(stringResource(R.string.restore_preview), fontWeight = FontWeight.SemiBold, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium)
                // FS-11: truncated previews must say so — counts are partial.
                if (preview.truncated) {
                    Text(stringResource(R.string.cloud_sync_preview_truncated), color = MangaColors.Yellow, style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SyncStat(stringResource(R.string.local), preview.localFavorites, MangaColors.Cyan)
                    SyncStat(stringResource(R.string.cloud_alt), preview.remoteFavorites, MangaColors.Primary)
                }
                Text(stringResource(R.string.fmt_063, preview.localFavorites, preview.remoteFavorites), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.fmt_051, preview.localHistory, preview.remoteHistory), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall)

                // ACC-03: chips are selection-only. Destructive strategies
                // are disabled while the preview is truncated (the engine
                // also refuses, but the user must see why immediately).
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CloudRestoreStrategy.entries.forEach { strategy ->
                        val destructiveBlocked = preview.truncated && strategy != CloudRestoreStrategy.MERGE
                        FilterChip(
                            selected = selectedStrategy == strategy,
                            onClick = { onSelectStrategy(strategy) },
                            enabled = !isSyncing && !destructiveBlocked,
                            label = { Text(when(strategy) {
                                CloudRestoreStrategy.MERGE -> stringResource(R.string.merge)
                                CloudRestoreStrategy.REMOTE_OVERWRITE -> stringResource(R.string.str_002)
                                CloudRestoreStrategy.KEEP_LOCAL -> stringResource(R.string.local_storage)
                            }, fontSize = 11.sp) },
                            shape = RoundedCornerShape(MangaCorner.md)
                        )
                    }
                }

                val strategy = selectedStrategy
                val applyBlocked = strategy == null ||
                    (preview.truncated && strategy != CloudRestoreStrategy.MERGE)
                Button(
                    onClick = onRequestApply,
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(MangaCorner.lg),
                    enabled = !isSyncing && !applyBlocked
                ) {
                    Text(stringResource(R.string.apply))
                }
                if (preview.truncated) {
                    Text(
                        stringResource(R.string.cloud_sync_restore_truncated_refused),
                        color = MangaColors.Yellow,
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if (showConfirm && strategy != null) {
                    RestoreConfirmDialog(
                        preview = preview,
                        strategy = strategy,
                        onConfirm = onConfirmApply,
                        onDismiss = onCancelApply
                    )
                }
            }
        }
    }
}

@Composable
private fun RestoreConfirmDialog(
    preview: com.exapps.mangaworld.domain.model.CloudRestorePreview,
    strategy: CloudRestoreStrategy,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    // Preview carries per-collection TOTALS only (no overlap sets), so the
    // dialog states them honestly and names the strategy's consequence
    // instead of inventing exact local-only/cloud-only deletion counts.
    val strategyLabel = when (strategy) {
        CloudRestoreStrategy.MERGE -> stringResource(R.string.merge)
        CloudRestoreStrategy.REMOTE_OVERWRITE -> stringResource(R.string.str_002)
        CloudRestoreStrategy.KEEP_LOCAL -> stringResource(R.string.local_storage)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MangaColors.Background,
        title = {
            Text(
                stringResource(R.string.cloud_sync_restore_confirm_title),
                color = MangaColors.OnSurface,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    stringResource(R.string.cloud_sync_restore_strategy_label, strategyLabel),
                    color = MangaColors.OnSurface,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    stringResource(R.string.fmt_063, preview.localFavorites, preview.remoteFavorites),
                    color = MangaColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(R.string.fmt_051, preview.localHistory, preview.remoteHistory),
                    color = MangaColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(R.string.cloud_sync_restore_counts_annotations, preview.localAnnotations, preview.remoteAnnotations),
                    color = MangaColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    stringResource(R.string.cloud_sync_restore_counts_read_marks, preview.localReadMarks, preview.remoteReadMarks),
                    color = MangaColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
                when (strategy) {
                    CloudRestoreStrategy.REMOTE_OVERWRITE -> Text(
                        stringResource(R.string.cloud_sync_restore_confirm_overwrite),
                        color = semanticColors().statusError,
                        style = MaterialTheme.typography.bodySmall
                    )
                    CloudRestoreStrategy.KEEP_LOCAL -> Text(
                        stringResource(R.string.cloud_sync_restore_confirm_keep_local),
                        color = semanticColors().statusError,
                        style = MaterialTheme.typography.bodySmall
                    )
                    CloudRestoreStrategy.MERGE -> Text(
                        stringResource(R.string.cloud_sync_restore_confirm_merge),
                        color = MangaColors.OnSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (preview.truncated) {
                    Text(
                        stringResource(R.string.cloud_sync_restore_truncated_refused),
                        color = MangaColors.Yellow,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Text(
                    stringResource(R.string.cloud_sync_restore_confirm_snapshot_note),
                    color = MangaColors.OnSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Error),
                enabled = !(preview.truncated && strategy != CloudRestoreStrategy.MERGE)
            ) { Text(stringResource(R.string.apply), color = Color.White) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel), color = MangaColors.Muted)
            }
        }
    )
}

@Composable
private fun SyncStat(label: String, value: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("$value", color = color, fontWeight = FontWeight.Bold, fontSize = 20.sp)
        Text(label, color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun NotificationsCard(
    notifications: List<com.exapps.mangaworld.domain.model.CommunityNotification>,
    onMarkRead: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(MangaCorner.xxxl),
        colors = CardDefaults.cardColors(containerColor = MangaColors.SurfaceContainer)
    ) {
        Column(Modifier.padding(Spacing.xl), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.size(44.dp).clip(CircleShape).background(MangaColors.Yellow.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.NotificationsActive, null, tint = MangaColors.Yellow, modifier = Modifier.size(24.dp))
                }
                Text(stringResource(R.string.profile_community_notifications), fontWeight = FontWeight.Bold, color = MangaColors.OnSurface)
            }

            notifications.forEach { item ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onMarkRead(item.id) },
                    shape = RoundedCornerShape(MangaCorner.lg),
                    colors = CardDefaults.cardColors(
                        containerColor = if (item.read) MangaColors.Surface else MangaColors.GlowPurple
                    )
                ) {
                    Column(Modifier.padding(Spacing.lg)) {
                        Text(item.title, color = MangaColors.OnSurface, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
                        Text(item.body, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 2)
                    }
                }
            }
        }
    }
}
