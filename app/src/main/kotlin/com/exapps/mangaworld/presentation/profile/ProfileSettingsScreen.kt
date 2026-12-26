package com.exapps.mangaworld.presentation.profile
import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.util.suspendRunCatching
import androidx.compose.ui.res.stringResource

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.exapps.mangaworld.domain.model.CommunityProfile
import com.exapps.mangaworld.domain.model.UserFollow
import com.exapps.mangaworld.domain.repository.ProfilePrivacyFlag
import com.exapps.mangaworld.BuildConfig
import com.exapps.mangaworld.presentation.theme.MangaColors
import com.exapps.mangaworld.presentation.theme.Spacing
import com.exapps.mangaworld.presentation.theme.MangaCorner
import com.exapps.mangaworld.presentation.theme.semanticColors
import com.exapps.mangaworld.presentation.auth.getGoogleIdToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ─── ViewModel ──────────────────────────────────────────────────────────────

/** Wave-2B (ACC-04): how the current account must re-authenticate before deletion. */
enum class DeleteReauthMethod { PASSWORD, GOOGLE, FACEBOOK, UNSUPPORTED }

// ─── Helpers ─────────────────────────────────────────────────────────────────

private fun formatJoinDate(context: android.content.Context, timestamp: Long): String {
    if (timestamp == 0L) return context.getString(R.string.unknown)
    return try {
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
        sdf.format(Date(timestamp))
    } catch (_: Exception) { context.getString(R.string.unknown) }
}

// ─── Screen ─────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileSettingsScreen(
    onBack: () -> Unit,
    onSignedOut: () -> Unit = {},
    onOpenCloudSync: () -> Unit,
    onOpenSources: () -> Unit,
    setFacebookCallbackManager: (com.facebook.CallbackManager) -> Unit,
    viewModel: ProfileSettingsViewModel = hiltViewModel()
) {
    // Same visit-refresh + blank-username repair as the profile screen.
    LaunchedEffect(Unit) {
        viewModel.refreshProfile()
        viewModel.healBlankProfile()
    }
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    val userEmail by viewModel.userEmail.collectAsStateWithLifecycle()
    val appSettings by viewModel.appSettings.collectAsStateWithLifecycle()
    val favoriteCount by viewModel.favoriteCount.collectAsStateWithLifecycle()
    val readingCount by viewModel.readingCount.collectAsStateWithLifecycle()
    val historyCount by viewModel.historyCount.collectAsStateWithLifecycle()
    val readCount by viewModel.readCount.collectAsStateWithLifecycle()
    val isGuest by viewModel.isGuest.collectAsStateWithLifecycle()
    val blockedUserNames by viewModel.blockedUserNames.collectAsStateWithLifecycle()
    val followingCount by viewModel.followingCount.collectAsStateWithLifecycle()
    val followersCount by viewModel.followersCount.collectAsStateWithLifecycle()
    val following by viewModel.following.collectAsStateWithLifecycle()
    val followers by viewModel.followers.collectAsStateWithLifecycle()
    val blockedUsers by viewModel.blockedUsers.collectAsStateWithLifecycle()
    val commentsCount by viewModel.commentsCount.collectAsStateWithLifecycle()
    val reviewsCount by viewModel.reviewsCount.collectAsStateWithLifecycle()
    val linkedProviderIds by viewModel.linkedProviderIds.collectAsStateWithLifecycle()
    val providerLinkError by viewModel.providerLinkError.collectAsStateWithLifecycle()
    val loginLogs by viewModel.loginLogs.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val securityBusy by viewModel.securityBusy.collectAsStateWithLifecycle()
    val securityError by viewModel.securityError.collectAsStateWithLifecycle()
    val passwordMessage by viewModel.passwordMessage.collectAsStateWithLifecycle()
    val saveError by viewModel.saveError.collectAsStateWithLifecycle()
    val deleteBusy by viewModel.deleteBusy.collectAsStateWithLifecycle()
    val listsMessage by viewModel.listsMessage.collectAsStateWithLifecycle()
    val avatarUri = viewModel.avatarUri

    var expandedSection by remember { mutableStateOf<String?>(null) }
    var showEditProfile by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDeletePassword by remember { mutableStateOf(false) }
    // Wave-2B: the shared Facebook callback serves both provider linking
    // and deletion re-auth; this flag routes a login result to re-auth.
    var facebookReauthPending by remember { mutableStateOf(false) }
    var showSignOutConfirm by remember { mutableStateOf(false) }
    var showSignOutAllConfirm by remember { mutableStateOf(false) }
    var showBlockedUsers by remember { mutableStateOf(false) }
    var showChangePassword by remember { mutableStateOf(false) }
    var showAddPassword by remember { mutableStateOf(false) }
    var showFollowingList by remember { mutableStateOf(false) }
    var showFollowersList by remember { mutableStateOf(false) }
    var showLoginLogs by remember { mutableStateOf(false) }
    var showDevices by remember { mutableStateOf(false) }
    var showSessions by remember { mutableStateOf(false) }

    val avatarLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { viewModel.uploadAvatar(it) }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val providerLinkErrorFormat = stringResource(R.string.fmt_078)
    val unknownErrorMessage = stringResource(R.string.unknown_error)
    val listsExportedMessage = stringResource(R.string.settings_lists_exported)
    val listsImportFailedMessage = stringResource(R.string.settings_lists_import_failed)
    val scope = rememberCoroutineScope()
    // Credential Manager replaces the legacy GoogleSignIn intent launchers.
    // Error mapping is preserved exactly: link failures (including user
    // cancel, which the legacy intent parse surfaced as an ApiException)
    // go to the provider-link error row; a null token stays silent here.
    val onLinkGoogle: () -> Unit = {
        scope.launch {
            try {
                val idToken = getGoogleIdToken(context)
                if (idToken != null) {
                    viewModel.linkGoogle(idToken)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                viewModel.onProviderLinkError(providerLinkErrorFormat.format(e.localizedMessage ?: unknownErrorMessage))
            }
        }
    }
    // Wave-2B: fresh interactive Google sign-in for deletion re-auth
    // (reauthenticate with the Google credential — never a fake skip).
    // Any Credential Manager failure (cancel included) reports the same
    // delete-reauth failure the legacy RESULT_CANCELED branch produced.
    val onDeleteWithGoogle: () -> Unit = {
        scope.launch {
            try {
                val idToken = getGoogleIdToken(context)
                viewModel.deleteAccountWithGoogleIdToken(idToken, onDeleted = { showDeleteConfirm = false; onSignedOut() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                viewModel.reportDeleteReauthFailed()
            }
        }
    }
    val facebookCallbackManager = remember { com.facebook.CallbackManager.Factory.create() }
    DisposableEffect(facebookCallbackManager) {
        val callback = object : com.facebook.FacebookCallback<com.facebook.login.LoginResult> {
            override fun onSuccess(result: com.facebook.login.LoginResult) {
                if (facebookReauthPending) {
                    facebookReauthPending = false
                    viewModel.deleteAccountWithFacebookAccessToken(
                        result.accessToken.token,
                        onDeleted = { showDeleteConfirm = false; onSignedOut() }
                    )
                } else {
                    viewModel.linkFacebook(result.accessToken.token)
                }
            }
            override fun onCancel() {
                if (facebookReauthPending) {
                    facebookReauthPending = false
                    viewModel.reportDeleteReauthFailed()
                }
            }
            override fun onError(error: com.facebook.FacebookException) {
                if (facebookReauthPending) {
                    facebookReauthPending = false
                    viewModel.reportDeleteReauthFailed()
                }
            }
        }
        val loginManager = com.facebook.login.LoginManager.getInstance()
        loginManager.registerCallback(facebookCallbackManager, callback)
        setFacebookCallbackManager(facebookCallbackManager)
        onDispose { loginManager.unregisterCallback(facebookCallbackManager) }
    }

    // Lists export/import via Storage Access Framework (no storage permission).
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            scope.launch {
                suspendRunCatching {
                    val json = viewModel.exportListsJson()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray())
                    } ?: error("no stream")
                    viewModel.setListsMessage(listsExportedMessage)
                }.onFailure {
                    viewModel.setListsMessage(listsImportFailedMessage)
                }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    input.readBytes().toString(Charsets.UTF_8)
                }
            }.onSuccess { raw ->
                if (raw != null) viewModel.importListsJson(raw)
                else viewModel.setListsMessage(listsImportFailedMessage)
            }.onFailure {
                viewModel.setListsMessage(listsImportFailedMessage)
            }
        }
    }

    Scaffold(
        containerColor = MangaColors.Background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.str_076), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back), tint = MangaColors.OnSurface) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MangaColors.Surface)
            )
        }
    ) { padding ->
        if (isLoading) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = MangaColors.Cyan) }
            return@Scaffold
        }

        Column(modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(bottom = Spacing.huge)) {
            ProfileHeroSection(profile, avatarUri) {
                // A-16: guests get a sign-in prompt, not a doomed upload.
                if (isGuest) viewModel.promptGuestSignIn() else avatarLauncher.launch("image/*")
            }
            Spacer(Modifier.height(20.dp))

            Section(stringResource(R.string.more_profile), Icons.Filled.Person, MangaColors.PrimaryLight, "profile", expandedSection, onToggle = { expandedSection = it }) {                // A-14: join date is the true creation time (updatedAt fallback
                // for pre-v8.4.5 profiles that predate createdAt).
                ProfileInfoSection(profile, formatJoinDate(context, profile?.createdAt?.takeIf { it > 0L } ?: profile?.updatedAt ?: 0L)) {
                    // A-16: guests get a sign-in prompt, not a doomed editor.
                    if (isGuest) viewModel.promptGuestSignIn() else showEditProfile = true
                }
            }
            Section(stringResource(R.string.settings_account), Icons.Filled.AccountCircle, MangaColors.PrimaryLight, "account", expandedSection, onToggle = { expandedSection = it }) {
                AccountInfoSection(userEmail, { showSignOutConfirm = true }, { showDeleteConfirm = true })
            }
            Section(stringResource(R.string.settings_security), Icons.Filled.Security, MangaColors.PrimaryLight, "security", expandedSection, onToggle = { expandedSection = it }) {                SecuritySection(
                    biometricEnabled = appSettings.biometricLockEnabled,
                    onToggleBiometric = viewModel::toggleBiometric,
                    loginCount = loginLogs.size,
                    deviceCount = devices.size,
                    sessionCount = sessions.size,
                    busy = securityBusy,
                    hasPasswordProvider = linkedProviderIds.contains("password"),
                    onOpenLoginLogs = { showLoginLogs = true },
                    onOpenDevices = { showDevices = true },
                    onOpenSessions = { showSessions = true },
                    onChangePassword = { showChangePassword = true },
                    onSignOutAll = { showSignOutAllConfirm = true }
                )
                securityError?.let { message ->
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = Spacing.md))
                }
                passwordMessage?.let { message ->
                    Text(message, color = MangaColors.Green, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = Spacing.md))
                }
            }
            Section(stringResource(R.string.settings_privacy), Icons.Filled.Visibility, MangaColors.PrimaryLight, "privacy", expandedSection, onToggle = { expandedSection = it }) {                // PL-4: all four flags render from the CLOUD profile (single
                // source of truth). The local DataStore pref lies after
                // reinstall (resets true) while the cloud flag may be false.
                PrivacySection(profile?.isPublic ?: true, profile?.showListsPublic ?: true, profile?.showActivityPublic ?: true, profile?.showLibraryPublic ?: true, blockedUsers.size,
                    isGuest = isGuest,
                    onGuestTap = { viewModel.promptGuestSignIn() },
                    onTogglePublic = { p -> viewModel.setPublicAccount(p) },
                    onToggleLists = { l -> viewModel.setPrivacyFlag(ProfilePrivacyFlag.SHOW_LISTS_PUBLIC, l) },
                    onToggleActivity = { a -> viewModel.setPrivacyFlag(ProfilePrivacyFlag.SHOW_ACTIVITY_PUBLIC, a) },
                    onToggleShowLibraryPublic = { enabled -> viewModel.toggleShowLibraryPublic(enabled) },
                    onShowBlockedUsers = { showBlockedUsers = true })
            }
            Section(stringResource(R.string.settings_library), Icons.Filled.LibraryBooks, MangaColors.PrimaryLight, "library", expandedSection, onToggle = { expandedSection = it }) {                LibrarySection(favoriteCount, readingCount, historyCount, readCount)
            }
            Section(stringResource(R.string.settings_notifications), Icons.Filled.Notifications, MangaColors.PrimaryLight, "notif", expandedSection, onToggle = { expandedSection = it }) {                NotificationSection(
                    masterEnabled = appSettings.enableNotifications,
                    onToggleMaster = viewModel::toggleNotifications,
                    commentsEnabled = appSettings.notifyComments,
                    onToggleComments = viewModel::toggleNotifyComments,
                    likesEnabled = appSettings.notifyLikes,
                    onToggleLikes = viewModel::toggleNotifyLikes,
                    followersEnabled = appSettings.notifyFollowers,
                    onToggleFollowers = viewModel::toggleNotifyFollowers
                )
            }
            Section(stringResource(R.string.settings_sync), Icons.Filled.CloudSync, MangaColors.PrimaryLight, "sync", expandedSection, onToggle = { expandedSection = it }) {                SyncSection(
                    totalItems = favoriteCount + historyCount,
                    linkedProviderIds = linkedProviderIds,
                    providerLinkError = providerLinkError,
                    listsMessage = listsMessage,
                    onOpenCloudSync = onOpenCloudSync,
                    onExportLists = { exportLauncher.launch("mangaworld-lists.json") },
                    onImportLists = { importLauncher.launch(arrayOf("application/json")) },
                    onDismissListsMessage = viewModel::clearListsMessage,
                    onLinkGoogle = onLinkGoogle,
                    onUnlinkProvider = viewModel::unlinkProvider,
                    onAddPassword = { showAddPassword = true },
                    onLinkFacebook = {
                        (context as? android.app.Activity)?.let { activity ->
                            com.facebook.login.LoginManager.getInstance().logInWithReadPermissions(
                                activity,
                                listOf("email", "public_profile")
                            )
                        }
                    }
                )
            }
            Section(stringResource(R.string.settings_sources), Icons.Filled.Tune, MangaColors.PrimaryLight, "content", expandedSection, onToggle = { expandedSection = it }) {                ContentSection(appSettings.enabledSources.size, appSettings.contentBlacklist.size, onOpenSources)
            }
            Section(stringResource(R.string.settings_social), Icons.Filled.People, MangaColors.PrimaryLight, "social", expandedSection, onToggle = { expandedSection = it }) {                SocialInteractionSection(followingCount, followersCount, commentsCount, reviewsCount,
                    onShowFollowing = { showFollowingList = true },
                    onShowFollowers = { showFollowersList = true })
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.app_version_label, BuildConfig.VERSION_NAME), color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.fillMaxWidth().padding(top = Spacing.md), textAlign = TextAlign.Center)
        }
    }

    if (showEditProfile) EditProfileDialog(profile, { showEditProfile = false }) { u, d, b, loc, bd ->
        viewModel.updateProfile(u, b, d, loc, bd); showEditProfile = false
    }
    // Wave-2B: confirming deletion routes to the provider's re-auth gate
    // before anything is wiped or sent to the server.
    if (showDeleteConfirm) ConfirmDialog(
        stringResource(R.string.settings_delete_account),
        stringResource(R.string.settings_delete_account_confirm),
        stringResource(R.string.delete),
        {
            when (viewModel.deleteReauthMethod()) {
                DeleteReauthMethod.PASSWORD -> showDeletePassword = true
                DeleteReauthMethod.GOOGLE -> onDeleteWithGoogle()
                DeleteReauthMethod.FACEBOOK -> {
                    facebookReauthPending = true
                    (context as? android.app.Activity)?.let { activity ->
                        com.facebook.login.LoginManager.getInstance().logInWithReadPermissions(
                            activity,
                            listOf("email", "public_profile")
                        )
                    } ?: run {
                        facebookReauthPending = false
                        viewModel.reportDeleteReauthFailed()
                    }
                }
                DeleteReauthMethod.UNSUPPORTED -> viewModel.reportDeleteReauthUnsupported()
            }
        },
        { showDeleteConfirm = false }
    )
    if (showDeletePassword) DeleteReauthPasswordDialog(
        busy = deleteBusy,
        onDismiss = { showDeletePassword = false },
        onConfirm = { password ->
            viewModel.deleteAccountWithPassword(password, onDeleted = {
                showDeletePassword = false
                showDeleteConfirm = false
                onSignedOut()
            })
        }
    )
    if (saveError != null) AlertDialog(
        onDismissRequest = viewModel::clearSaveError,
        containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.error_generic), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = { Text(saveError ?: "", color = MangaColors.OnSurfaceVariant) },
        confirmButton = { TextButton(onClick = viewModel::clearSaveError) { Text(stringResource(R.string.close), color = MangaColors.Cyan) } }
    )
    if (showSignOutConfirm) ConfirmDialog(stringResource(R.string.settings_sign_out), stringResource(R.string.settings_sign_out_confirm), stringResource(R.string.logout), { viewModel.signOut(); showSignOutConfirm = false; onSignedOut() }, { showSignOutConfirm = false })
    if (showBlockedUsers) BlockedUsersDialog(blockedUsers, blockedUserNames, onDismiss = { showBlockedUsers = false }, onUnblock = { uid -> viewModel.unblockUser(uid) })
    if (showFollowingList) UserListDialog(stringResource(R.string.settings_following), following, onDismiss = { showFollowingList = false })
    if (showFollowersList) UserListDialog(stringResource(R.string.settings_followers), followers, onDismiss = { showFollowersList = false })
    if (showLoginLogs) LoginLogsDialog(
        logs = loginLogs,
        onDelete = viewModel::deleteLoginLog,
        onClear = viewModel::clearLoginLogs,
        onDismiss = { showLoginLogs = false }
    )
    if (showDevices) DevicesDialog(
        devices = devices,
        busy = securityBusy,
        onRemove = viewModel::removeDevice,
        onSignOutAll = { showDevices = false; showSignOutAllConfirm = true },
        onDismiss = { showDevices = false }
    )
    if (showSessions) SessionsDialog(
        sessions = sessions,
        busy = securityBusy,
        onRevoke = viewModel::revokeSession,
        onSignOutAll = { showSessions = false; showSignOutAllConfirm = true },
        onDismiss = { showSessions = false }
    )
    if (showSignOutAllConfirm) ConfirmDialog(
        stringResource(R.string.settings_security_sign_out_all),
        stringResource(R.string.settings_security_sign_out_all_confirm),
        stringResource(R.string.logout),
        { viewModel.signOutAllDevices(onSignedOut); showSignOutAllConfirm = false },
        { showSignOutAllConfirm = false }
    )
    if (showChangePassword) ChangePasswordDialog(
        busy = securityBusy,
        onDismiss = { showChangePassword = false },
        onSave = { viewModel.changePassword(it); showChangePassword = false }
    )
    if (showAddPassword) AddPasswordDialog(
        initialEmail = userEmail ?: "",
        linkError = providerLinkError,
        onDismiss = { showAddPassword = false },
        onSave = { email, password -> viewModel.addPasswordProvider(email, password); showAddPassword = false }
    )
}

// ─── Profile Hero ───────────────────────────────────────────────────────────

@Composable
private fun ProfileHeroSection(profile: CommunityProfile?, avatarUri: Uri?, onAvatarClick: () -> Unit) {
    val roleText = profile?.role?.let { when(it) { "super-admin" -> stringResource(R.string.profile_role_admin); "moderator" -> stringResource(R.string.profile_role_moderator); else -> stringResource(R.string.profile_role_viewer) } } ?: stringResource(R.string.profile_role_viewer)
    val displayNameText = profile?.displayName?.takeIf { it.isNotBlank() } ?: profile?.username ?: stringResource(R.string.guest)
    Column(modifier = Modifier.fillMaxWidth().background(MangaColors.Surface).padding(horizontal = Spacing.xxl, vertical = Spacing.xxxl), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.BottomEnd) {
            Box(modifier = Modifier.size(96.dp).clip(CircleShape).background(MangaColors.PrimaryLight.copy(alpha = 0.4f)), contentAlignment = Alignment.Center) {
                Box(modifier = Modifier.size(88.dp).clip(CircleShape).background(MangaColors.Background), contentAlignment = Alignment.Center) {
                    Box(modifier = Modifier.size(82.dp).clip(CircleShape).background(MangaColors.GlowPurple), contentAlignment = Alignment.Center) {
                        if (avatarUri != null) AsyncImage(model = avatarUri, contentDescription = null, modifier = Modifier.fillMaxSize().clip(CircleShape))
                        else if (!profile?.avatarUrl.isNullOrBlank()) AsyncImage(model = profile.avatarUrl, contentDescription = null, modifier = Modifier.fillMaxSize().clip(CircleShape))
                        else Text((displayNameText).take(1).uppercase(), color = MangaColors.PrimaryLight, style = MaterialTheme.typography.headlineMedium)
                    }
                }
            }
            IconButton(onClick = onAvatarClick, modifier = Modifier.minimumInteractiveComponentSize().size(28.dp).clip(CircleShape).background(MangaColors.Cyan)) {
                Icon(Icons.Filled.CameraAlt, stringResource(R.string.change_image), tint = MangaColors.Background, modifier = Modifier.size(14.dp))
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(displayNameText, color = MangaColors.OnSurface, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge.copy(textDirection = TextDirection.Content))
            if (!profile?.badgeLabel.isNullOrBlank()) { Spacer(Modifier.width(8.dp)); Text(profile.badgeLabel, color = MangaColors.Cyan, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.clip(RoundedCornerShape(MangaCorner.md)).background(MangaColors.GlowCyan).padding(horizontal = 10.dp, vertical = Spacing.sm)) }
        }
        if (profile?.username?.isNotBlank() == true && displayNameText != profile.username) {
            Spacer(Modifier.height(2.dp))
            Text(stringResource(R.string.profile_username_handle, profile.username), color = MangaColors.Muted, style = MaterialTheme.typography.labelMedium.copy(textDirection = TextDirection.Content))
        }
        if (!profile?.bio.isNullOrBlank()) { Spacer(Modifier.height(6.dp)); Text(profile.bio, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content), textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis) }
        Spacer(Modifier.height(8.dp))
        Text(roleText, color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall)
    }
}

// ─── Section Wrapper ────────────────────────────────────────────────────────

@Composable
private fun Section(title: String, icon: ImageVector, tint: Color, key: String, expanded: String?, onToggle: (String?) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val isExpanded = expanded == key
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xl, vertical = Spacing.sm).clip(RoundedCornerShape(MangaCorner.xxxl)).background(MangaColors.SurfaceContainer)) {
        Row(modifier = Modifier.fillMaxWidth().clickable { onToggle(if (isExpanded) null else key) }.padding(Spacing.xl), verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(36.dp).clip(RoundedCornerShape(MangaCorner.lg)).background(tint.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) { Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp)) }
            Spacer(Modifier.width(12.dp))
            Text(title, color = MangaColors.OnSurface, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Icon(if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = MangaColors.Muted, modifier = Modifier.size(20.dp))
        }
        AnimatedVisibility(visible = isExpanded, enter = expandVertically(), exit = shrinkVertically()) {
            Column(modifier = Modifier.padding(start = Spacing.xl, end = Spacing.xl, bottom = Spacing.xl), content = content)
        }
    }
}

// ─── Section Content ────────────────────────────────────────────────────────

@Composable private fun ProfileInfoSection(profile: CommunityProfile?, joinDateText: String, onEdit: () -> Unit) {
    val roleText = profile?.role?.let { when(it) { "super-admin" -> stringResource(R.string.profile_role_admin); "moderator" -> stringResource(R.string.profile_role_moderator); else -> stringResource(R.string.profile_role_viewer) } } ?: stringResource(R.string.profile_role_viewer)
    val displayNameText = profile?.displayName?.takeIf { it.isNotBlank() } ?: profile?.username ?: stringResource(R.string.guest)
    val birthdayText = profile?.birthday?.takeIf { it > 0L }?.let { formatJoinDate(androidx.compose.ui.platform.LocalContext.current, it) } ?: stringResource(R.string.profile_birthday_not_set)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Badge, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_display_name), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(displayNameText, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.AlternateEmail, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_username), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(profile?.username ?: stringResource(R.string.unspecified), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Info, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_bio), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(profile?.bio?.ifBlank { stringResource(R.string.no_bio) } ?: stringResource(R.string.no_bio), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.LocationOn, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_location), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(profile?.location?.ifBlank { stringResource(R.string.profile_birthday_not_set) } ?: stringResource(R.string.profile_birthday_not_set), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Cake, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_birthday), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(birthdayText, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.CalendarToday, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_join_date), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(joinDateText, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.EmojiEvents, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_role), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(roleText, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (!profile?.badgeLabel.isNullOrBlank()) Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Star, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.profile_badge), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(profile.badgeLabel, color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        OutlinedButton(onClick = onEdit, modifier = Modifier.fillMaxWidth().height(42.dp), shape = RoundedCornerShape(MangaCorner.xl), colors = ButtonDefaults.outlinedButtonColors(contentColor = MangaColors.Cyan)) { Text(stringResource(R.string.profile_edit), fontWeight = FontWeight.SemiBold) }
    }
}

@Composable private fun AccountInfoSection(userEmail: String?, onSignOut: () -> Unit, onDeleteAccount: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Email, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_email), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(userEmail ?: stringResource(R.string.settings_unavailable), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onDeleteAccount).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Delete, null, tint = MangaColors.Error, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_delete_account), color = semanticColors().statusError, style = MaterialTheme.typography.bodyMedium) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onSignOut).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Logout, null, tint = MangaColors.Error, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_sign_out), color = semanticColors().statusError, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable private fun SecuritySection(
    biometricEnabled: Boolean,
    onToggleBiometric: (Boolean) -> Unit,
    loginCount: Int,
    deviceCount: Int,
    sessionCount: Int,
    busy: Boolean,
    hasPasswordProvider: Boolean,
    onOpenLoginLogs: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenSessions: () -> Unit,
    onChangePassword: () -> Unit,
    onSignOutAll: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Fingerprint, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_biometric), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Switch(checked = biometricEnabled, onCheckedChange = onToggleBiometric, colors = SwitchDefaults.colors(checkedThumbColor = MangaColors.Cyan, checkedTrackColor = MangaColors.CyanDim, uncheckedThumbColor = MangaColors.Muted, uncheckedTrackColor = MangaColors.SurfaceHigh)) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpenLoginLogs).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.History, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_login_history), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, loginCount), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpenDevices).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Devices, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_devices), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, deviceCount), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpenSessions).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Security, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.manage_sessions), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, sessionCount), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall) }
        // A-11: password users get in-app credential management (social-only
        // accounts have no password provider, so the row stays hidden).
        if (hasPasswordProvider) {
            Row(Modifier.fillMaxWidth().clickable(onClick = onChangePassword).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Lock, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_password_change), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)) }
        }
        Row(Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onSignOutAll).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Logout, null, tint = MangaColors.Error, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.settings_security_sign_out_all), color = semanticColors().statusError, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(color = MangaColors.Error, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable private fun PrivacySection(isPublic: Boolean, showLists: Boolean, showActivity: Boolean, showLibraryPublic: Boolean, blockedCount: Int, isGuest: Boolean, onGuestTap: () -> Unit, onTogglePublic: (Boolean) -> Unit, onToggleLists: (Boolean) -> Unit, onToggleActivity: (Boolean) -> Unit, onToggleShowLibraryPublic: (Boolean) -> Unit, onShowBlockedUsers: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // A-16 for privacy: guests can never back these flags with synced data
        // (anonymous pushes no-op; rules reject anonymous profile writes), so
        // toggles intercept to the sign-in prompt instead of failing silently.
        if (isGuest) {
            Text(stringResource(R.string.privacy_guest_note), color = MangaColors.Muted, style = MaterialTheme.typography.bodySmall)
        }
        PrivacyToggleRow(Icons.Filled.Public, stringResource(R.string.public_account), isPublic, isGuest, onGuestTap, onTogglePublic)
        PrivacyToggleRow(Icons.Filled.List, stringResource(R.string.settings_show_lists_public), showLists, isGuest, onGuestTap, onToggleLists)
        PrivacyToggleRow(Icons.Filled.History, stringResource(R.string.settings_show_activity_public), showActivity, isGuest, onGuestTap, onToggleActivity)
        PrivacyToggleRow(Icons.Filled.LibraryBooks, stringResource(R.string.settings_show_library_public), showLibraryPublic, isGuest, onGuestTap, onToggleShowLibraryPublic)
        Row(Modifier.fillMaxWidth().clickable(onClick = onShowBlockedUsers).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Block, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_block_users), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_023, blockedCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable private fun PrivacyToggleRow(icon: ImageVector, label: String, checked: Boolean, isGuest: Boolean, onGuestTap: () -> Unit, onToggle: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(label, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Switch(checked = checked, onCheckedChange = { if (isGuest) onGuestTap() else onToggle(it) }, colors = SwitchDefaults.colors(checkedThumbColor = MangaColors.Cyan, checkedTrackColor = MangaColors.CyanDim, uncheckedThumbColor = MangaColors.Muted, uncheckedTrackColor = MangaColors.SurfaceHigh)) }
}

@Composable private fun LibrarySection(favCount: Int, readingCount: Int, histCount: Int, readCount: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Favorite, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.favorite_manga), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_034, favCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        // A-15: this row shows the currently-reading count (readingStatus),
        // not a duplicate of the favorites total.
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.AutoStories, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.library_reading), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_034, readingCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.History, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.reading_history), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_034, histCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.MenuBook, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.read_chapters), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_017, readCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable private fun NotificationSection(
    masterEnabled: Boolean,
    onToggleMaster: (Boolean) -> Unit,
    commentsEnabled: Boolean,
    onToggleComments: (Boolean) -> Unit,
    likesEnabled: Boolean,
    onToggleLikes: (Boolean) -> Unit,
    followersEnabled: Boolean,
    onToggleFollowers: (Boolean) -> Unit
) {
    @Composable
    fun ToggleRow(icon: ImageVector, label: String, checked: Boolean, onToggle: (Boolean) -> Unit, rowEnabled: Boolean = true) {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) { Icon(icon, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(label, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Switch(checked = checked, onCheckedChange = onToggle, enabled = rowEnabled, colors = SwitchDefaults.colors(checkedThumbColor = MangaColors.Cyan, checkedTrackColor = MangaColors.CyanDim, uncheckedThumbColor = MangaColors.Muted, uncheckedTrackColor = MangaColors.SurfaceHigh)) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ToggleRow(Icons.Filled.Notifications, stringResource(R.string.settings_notifications_new_chapters), masterEnabled, onToggleMaster)
        ToggleRow(Icons.Filled.ChatBubble, stringResource(R.string.settings_notifications_comments), commentsEnabled && masterEnabled, onToggleComments, masterEnabled)
        ToggleRow(Icons.Filled.FavoriteBorder, stringResource(R.string.settings_notifications_likes), likesEnabled && masterEnabled, onToggleLikes, masterEnabled)
        ToggleRow(Icons.Filled.PersonAdd, stringResource(R.string.settings_notifications_followers), followersEnabled && masterEnabled, onToggleFollowers, masterEnabled)
    }
}

@Composable private fun SyncSection(
    totalItems: Int,
    linkedProviderIds: Set<String>,
    providerLinkError: String?,
    listsMessage: String?,
    onOpenCloudSync: () -> Unit,
    onExportLists: () -> Unit,
    onImportLists: () -> Unit,
    onDismissListsMessage: () -> Unit,
    onLinkGoogle: () -> Unit,
    onLinkFacebook: () -> Unit,
    onAddPassword: () -> Unit,
    onUnlinkProvider: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpenCloudSync).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Cloud, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_cloud_sync), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.open), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onExportLists).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Upload, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_export_lists), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_034, totalItems), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onImportLists).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Download, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_import_lists), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)) }
        listsMessage?.let { message ->
            Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CheckCircle, null, tint = MangaColors.Green, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(message, color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismissListsMessage) { Text(stringResource(R.string.close), color = MangaColors.Muted) }
            }
        }
        ProviderLinkRow(
            label = "Google",
            providerId = "google.com",
            linked = "google.com" in linkedProviderIds,
            canUnlink = linkedProviderIds.size > 1,
            onLink = onLinkGoogle,
            onUnlink = onUnlinkProvider
        )
        ProviderLinkRow(
            label = "Facebook",
            providerId = "facebook.com",
            linked = "facebook.com" in linkedProviderIds,
            canUnlink = linkedProviderIds.size > 1,
            onLink = onLinkFacebook,
            onUnlink = onUnlinkProvider
        )
        if ("password" in linkedProviderIds) {
            Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Email, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.settings_email), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.settings_provider_linked), color = MangaColors.Green, style = MaterialTheme.typography.bodySmall)
            }
        } else {
            // M-1: social-only accounts can attach email/password login here.
            Row(Modifier.fillMaxWidth().clickable(onClick = onAddPassword).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Password, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.settings_provider_add_password), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.link), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall)
            }
        }
        providerLinkError?.let { message ->
            Text(message, color = semanticColors().statusError, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun ProviderLinkRow(
    label: String,
    providerId: String,
    linked: Boolean,
    canUnlink: Boolean,
    onLink: () -> Unit,
    onUnlink: (String) -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = !linked, onClick = onLink)
            .padding(vertical = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
            Icon(Icons.Filled.Link, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(12.dp))
            Text(label, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            if (linked && canUnlink) {
                TextButton(onClick = { onUnlink(providerId) }) { Text(stringResource(R.string.remove), color = semanticColors().statusError) }
            } else {
                Text(if (linked) stringResource(R.string.settings_provider_linked) else stringResource(R.string.link), color = if (linked) MangaColors.Green else MangaColors.Cyan, style = MaterialTheme.typography.bodySmall)
            }
    }
}

@Composable private fun ContentSection(srcCount: Int, blacklistCount: Int, onOpenSources: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onOpenSources).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Tune, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.favorite_translation_sources), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.fmt_019, srcCount), color = MangaColors.Cyan, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Block, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Column(modifier = Modifier.weight(1f)) { Text(stringResource(R.string.content_filter_settings), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium); Text(stringResource(R.string.fmt_001, blacklistCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) } }
    }
}

@Composable private fun SocialInteractionSection(followingCount: Int, followersCount: Int, commentsCount: Int, reviewsCount: Int, onShowFollowing: () -> Unit, onShowFollowers: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().clickable(onClick = onShowFollowing).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.PersonAdd, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_following), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, followingCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().clickable(onClick = onShowFollowers).padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.People, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_followers), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, followersCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Comment, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_comments_count), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, commentsCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.RateReview, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(12.dp)); Text(stringResource(R.string.settings_reviews_count), color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)); Text(stringResource(R.string.settings_count_format, reviewsCount), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
}

// ─── Dialogs ────────────────────────────────────────────────────────────────

@Composable private fun EditProfileDialog(profile: CommunityProfile?, onDismiss: () -> Unit, onSave: (String, String, String, String, Long?) -> Unit) {
    var username by remember { mutableStateOf(profile?.username ?: "") }
    var displayName by remember { mutableStateOf(profile?.displayName ?: "") }
    var bio by remember { mutableStateOf(profile?.bio ?: "") }
    var location by remember { mutableStateOf(profile?.location ?: "") }
    var birthday by remember { mutableStateOf(profile?.birthday?.takeIf { it > 0L }) }
    val context = androidx.compose.ui.platform.LocalContext.current

    val normalizedUsername = username.trim().lowercase()
    val usernameError = when {
        normalizedUsername.isEmpty() -> stringResource(R.string.auth_error_username_required)
        normalizedUsername.length < 3 -> stringResource(R.string.auth_error_username_short)
        normalizedUsername.length > 20 -> stringResource(R.string.auth_error_username_long)
        !normalizedUsername.matches(com.exapps.mangaworld.domain.UsernameRules.REGEX) -> stringResource(R.string.str_012)
        else -> null
    }

    fun openBirthdayPicker() {
        val cal = java.util.Calendar.getInstance()
        birthday?.takeIf { it > 0L }?.let { cal.timeInMillis = it }
        android.app.DatePickerDialog(
            context,
            { _, year, month, day ->
                cal.set(java.util.Calendar.YEAR, year)
                cal.set(java.util.Calendar.MONTH, month)
                cal.set(java.util.Calendar.DAY_OF_MONTH, day)
                birthday = cal.timeInMillis
            },
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH),
            cal.get(java.util.Calendar.DAY_OF_MONTH)
        ).show()
    }

    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.profile_edit), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = displayName, onValueChange = { displayName = it },
                label = { Text(stringResource(R.string.profile_display_name)) },
                placeholder = { Text(stringResource(R.string.profile_username_display_name_hint)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            OutlinedTextField(
                value = username, onValueChange = { username = it },
                label = { Text(stringResource(R.string.profile_username)) },
                placeholder = { Text(stringResource(R.string.auth_username_rules)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            if (usernameError != null) {
                Text(usernameError, color = MangaColors.Yellow, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(
                value = bio, onValueChange = { bio = it },
                label = { Text(stringResource(R.string.profile_bio)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp), maxLines = 4,
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            OutlinedTextField(
                value = location, onValueChange = { location = it.take(64) },
                label = { Text(stringResource(R.string.profile_location)) },
                placeholder = { Text(stringResource(R.string.profile_location_hint)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = ::openBirthdayPicker,
                    modifier = Modifier.weight(1f).height(56.dp),
                    shape = RoundedCornerShape(MangaCorner.xs),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MangaColors.OnSurface)
                ) {
                    Text(
                        birthday?.takeIf { it > 0L }?.let { formatJoinDate(context, it) }
                            ?: stringResource(R.string.profile_birthday_not_set),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
                if (birthday != null) {
                    TextButton(onClick = { birthday = null }) { Text(stringResource(R.string.clear), color = MangaColors.Muted) }
                }
            }
            Text(stringResource(R.string.profile_birthday), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.labelSmall)
        }},
        confirmButton = {
            Button(
                onClick = { onSave(normalizedUsername, displayName.trim(), bio.trim(), location.trim(), birthday) },
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Cyan),
                enabled = usernameError == null && normalizedUsername.isNotBlank()
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) } }
    )
}

@Composable private fun ChangePasswordDialog(busy: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    val mismatch = password.isNotBlank() && confirm.isNotBlank() && password != confirm
    val tooShort = password.isNotBlank() && password.length < 6
    val canSave = !busy && password.length >= 6 && !mismatch
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.settings_password_change), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text(stringResource(R.string.settings_password_new_hint)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { passwordVisible = !passwordVisible }) {
                        Text(stringResource(if (passwordVisible) R.string.hide else R.string.show), color = MangaColors.Cyan)
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            OutlinedTextField(
                value = confirm, onValueChange = { confirm = it },
                label = { Text(stringResource(R.string.auth_confirm_password)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            if (tooShort) {
                Text(stringResource(R.string.auth_error_password_weak), color = MangaColors.Yellow, style = MaterialTheme.typography.bodySmall)
            }
            if (mismatch) {
                Text(stringResource(R.string.auth_error_passwords_mismatch), color = MangaColors.Yellow, style = MaterialTheme.typography.bodySmall)
            }
        }},
        confirmButton = {
            Button(
                onClick = { onSave(password) },
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Cyan),
                enabled = canSave
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) } }
    )
}

@Composable private fun DeleteReauthPasswordDialog(busy: Boolean, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.settings_delete_account), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.settings_delete_reauth_password_hint), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text(stringResource(R.string.auth_password_hint)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { passwordVisible = !passwordVisible }) {
                        Text(stringResource(if (passwordVisible) R.string.hide else R.string.show), color = MangaColors.Cyan)
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
        }},
        confirmButton = {
            Button(
                onClick = { onConfirm(password) },
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Error),
                enabled = !busy && password.isNotBlank()
            ) { Text(stringResource(R.string.delete), color = Color.White) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) } }
    )
}

@Composable private fun AddPasswordDialog(initialEmail: String, linkError: String?, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var email by remember { mutableStateOf(initialEmail) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    val mismatch = password.isNotBlank() && confirm.isNotBlank() && password != confirm
    val canSave = email.isNotBlank() && password.length >= 6 && !mismatch
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.settings_provider_add_password), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = email, onValueChange = { email = it },
                label = { Text(stringResource(R.string.settings_email)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it },
                label = { Text(stringResource(R.string.settings_password_new_hint)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { passwordVisible = !passwordVisible }) {
                        Text(stringResource(if (passwordVisible) R.string.hide else R.string.show), color = MangaColors.Cyan)
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            OutlinedTextField(
                value = confirm, onValueChange = { confirm = it },
                label = { Text(stringResource(R.string.auth_confirm_password)) },
                modifier = Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = MangaColors.OnSurface, unfocusedTextColor = MangaColors.OnSurface)
            )
            if (mismatch) {
                Text(stringResource(R.string.auth_error_passwords_mismatch), color = MangaColors.Yellow, style = MaterialTheme.typography.bodySmall)
            }
            linkError?.let { message ->
                Text(message, color = semanticColors().statusError, style = MaterialTheme.typography.bodySmall)
            }
        }},
        confirmButton = {
            Button(
                onClick = { onSave(email.trim(), password) },
                colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Cyan),
                enabled = canSave
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) } }
    )
}

@Composable private fun ConfirmDialog(title: String, message: String, confirmText: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(title, color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = { Text(message, color = MangaColors.OnSurfaceVariant) },
        confirmButton = { Button(onClick = onConfirm, colors = ButtonDefaults.buttonColors(containerColor = MangaColors.Error)) { Text(confirmText, color = Color.White) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel), color = MangaColors.Muted) } }
    )
}

@Composable private fun BlockedUsersDialog(blockedUsers: Set<String>, displayNames: Map<String, String>, onDismiss: () -> Unit, onUnblock: (String) -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.settings_blocked_users_title), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            if (blockedUsers.isEmpty()) {
                Text(stringResource(R.string.settings_blocked_empty), color = MangaColors.OnSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    blockedUsers.forEach { uid ->
                        // A-17: resolved name when available, uid prefix only
                        // as a last resort for private/denied profiles.
                        val label = displayNames[uid] ?: (uid.take(16) + "...")
                        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Person, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(12.dp))
                            Text(label, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            TextButton(onClick = { onUnblock(uid) }) { Text(stringResource(R.string.settings_unblock), color = MangaColors.Cyan) }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), color = MangaColors.Muted) } }
    )
}

@Composable private fun UserListDialog(title: String, users: List<UserFollow>, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(title, color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            if (users.isEmpty()) {
                Text(stringResource(R.string.dialog_no_users), color = MangaColors.OnSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    users.forEach { user ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(modifier = Modifier.size(36.dp).clip(CircleShape).background(MangaColors.PrimaryLight.copy(alpha = 0.3f)), contentAlignment = Alignment.Center) {
                                if (user.avatarUrl != null) AsyncImage(model = user.avatarUrl, contentDescription = null, modifier = Modifier.fillMaxSize().clip(CircleShape))
                                else Text(user.username.take(1).uppercase(), color = MangaColors.PrimaryLight, style = MaterialTheme.typography.bodyMedium)
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(user.username, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), color = MangaColors.Muted) } }
    )
}

// ─── Security centre dialogs ──────────────────────────────────────────────────

@Composable private fun LoginLogsDialog(
    logs: List<com.exapps.mangaworld.domain.model.LoginLogEntry>,
    onDelete: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.settings_login_history), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            if (logs.isEmpty()) {
                Text(stringResource(R.string.settings_login_history_empty), color = MangaColors.OnSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    TextButton(onClick = onClear, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.settings_security_clear_logs), color = semanticColors().statusError) }
                    logs.forEach { log ->
                        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Smartphone, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(log.deviceLabel.ifBlank { stringResource(R.string.settings_unavailable) }, color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "${formatJoinDate(context, log.createdAt)}${if (log.provider.isNotBlank()) " · ${log.provider}" else ""}${if (log.appVersion.isNotBlank()) " · v${log.appVersion}" else ""}",
                                    color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall
                                )
                            }
                            IconButton(onClick = { onDelete(log.id) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Filled.Delete, stringResource(R.string.settings_security_remove), tint = MangaColors.Muted, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), color = MangaColors.Muted) } }
    )
}

@Composable private fun DevicesDialog(
    devices: List<com.exapps.mangaworld.domain.model.DeviceEntry>,
    busy: Boolean,
    onRemove: (String) -> Unit,
    onSignOutAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.settings_devices), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            if (devices.isEmpty()) {
                Text(stringResource(R.string.settings_security_empty), color = MangaColors.OnSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    TextButton(onClick = onSignOutAll, enabled = !busy, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.settings_security_sign_out_all), color = semanticColors().statusError) }
                    devices.forEach { device ->
                        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Smartphone, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        device.platform.ifBlank { stringResource(R.string.settings_unavailable) },
                                        color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium
                                    )
                                    if (device.isCurrent) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.settings_security_current), color = MangaColors.Cyan, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                Text(
                                    "••${device.tokenSuffix} · ${formatJoinDate(context, device.updatedAt)}",
                                    color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall
                                )
                            }
                            if (!device.isCurrent) {
                                IconButton(onClick = { onRemove(device.id) }, modifier = Modifier.size(28.dp)) {
                                    Icon(Icons.Filled.Delete, stringResource(R.string.settings_security_remove), tint = MangaColors.Muted, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), color = MangaColors.Muted) } }
    )
}

@Composable private fun SessionsDialog(
    sessions: List<com.exapps.mangaworld.domain.model.SessionEntry>,
    busy: Boolean,
    onRevoke: (String) -> Unit,
    onSignOutAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    AlertDialog(onDismissRequest = onDismiss, containerColor = MangaColors.Background,
        title = { Text(stringResource(R.string.manage_sessions), color = MangaColors.OnSurface, fontWeight = FontWeight.Bold) },
        text = {
            if (sessions.isEmpty()) {
                Text(stringResource(R.string.settings_security_empty), color = MangaColors.OnSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xl))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    TextButton(onClick = onSignOutAll, enabled = !busy, modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.settings_security_sign_out_all), color = semanticColors().statusError) }
                    // ACC-14: per-session revoke only cuts push delivery —
                    // say so where the button lives, not behind the label.
                    Text(stringResource(R.string.settings_security_revoke_note), color = MangaColors.OnSurfaceVariant, style = MaterialTheme.typography.labelSmall)
                    sessions.forEach { session ->
                        Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.Security, null, tint = MangaColors.Muted, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        session.deviceLabel.ifBlank { stringResource(R.string.settings_unavailable) },
                                        color = MangaColors.OnSurface, style = MaterialTheme.typography.bodyMedium
                                    )
                                    if (session.isCurrent) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.settings_security_current), color = MangaColors.Cyan, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                                Text(
                                    formatJoinDate(context, session.lastSeenAt),
                                    color = MangaColors.Muted, style = MaterialTheme.typography.labelSmall
                                )
                            }
                            if (!session.revoked && !session.isCurrent) {
                                TextButton(onClick = { onRevoke(session.id) }, enabled = !busy) { Text(stringResource(R.string.settings_security_revoke_push_only), color = semanticColors().statusError) }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close), color = MangaColors.Muted) } }
    )
}
