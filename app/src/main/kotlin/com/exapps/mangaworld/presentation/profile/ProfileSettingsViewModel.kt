package com.exapps.mangaworld.presentation.profile

import com.exapps.mangaworld.R
import com.exapps.mangaworld.core.util.suspendRunCatching
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.firebase.CloudinaryUploader
import com.exapps.mangaworld.core.di.FirstPartyClient
import com.exapps.mangaworld.core.di.IoDispatcher
import com.exapps.mangaworld.core.firebase.AccountMergeRequiredException
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.core.firebase.FirebaseStartupCoordinator
import com.exapps.mangaworld.core.firebase.FirebaseSyncManager
import com.exapps.mangaworld.core.firebase.ProviderManagementRequiresSignInException
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.UserFollow
import com.exapps.mangaworld.domain.repository.CommunityRepository
import com.exapps.mangaworld.domain.repository.ProfilePrivacyFlag
import com.exapps.mangaworld.domain.repository.SecurityRepository
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.exapps.mangaworld.presentation.auth.accountMergeMessage
import com.exapps.mangaworld.presentation.auth.ensureSocialProfile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import com.google.firebase.firestore.AggregateSource
import javax.inject.Inject

@HiltViewModel
class ProfileSettingsViewModel @Inject constructor(
    private val communityRepository: CommunityRepository,
    private val settingsRepository: SettingsRepository,
    private val sessionManager: FirebaseSessionManager,
    private val syncManager: FirebaseSyncManager,
    private val securityRepository: SecurityRepository,
    private val favoriteDao: FavoriteDao,
    private val historyDao: ReadingHistoryDao,
    private val readChapterDao: ReadChapterDao,
    private val cloudinaryUploader: CloudinaryUploader,
    // Wave-2B (ACC-04/05): post-server-success local wipe seam + the
    // dashboard purge call. The OkHttpClient MUST be the qualified
    // first-party client (core/di) — the unqualified shared client is
    // host-gated to scraper origins and would reject the dashboard
    // origin (NET-01 class). core.firebase imports are not census-counted.
    private val startupCoordinator: FirebaseStartupCoordinator,
    @FirstPartyClient private val okHttpClient: OkHttpClient,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val auth: com.google.firebase.auth.FirebaseAuth,
    private val firestore: com.google.firebase.firestore.FirebaseFirestore,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context
) : ViewModel() {

    private val _userEmail = MutableStateFlow<String?>(auth.currentUser?.email)
    val userEmail: StateFlow<String?> = _userEmail.asStateFlow()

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
    val appSettings = settingsRepository.getAppSettings()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    // Social lists (real data for the following/followers dialogs).
    private val _following = MutableStateFlow<List<UserFollow>>(emptyList())
    val following: StateFlow<List<UserFollow>> = _following.asStateFlow()
    private val _followers = MutableStateFlow<List<UserFollow>>(emptyList())
    val followers: StateFlow<List<UserFollow>> = _followers.asStateFlow()

    // Security centre (real data — login logs, devices, sessions).
    val loginLogs = securityRepository.observeLoginLogs()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val devices = securityRepository.observeDevices()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val sessions = securityRepository.observeSessions()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private val _securityBusy = MutableStateFlow(false)
    val securityBusy: StateFlow<Boolean> = _securityBusy.asStateFlow()
    private val _securityError = MutableStateFlow<String?>(null)
    val securityError: StateFlow<String?> = _securityError.asStateFlow()
    // Password-change confirmation (one-shot success message).
    private val _passwordMessage = MutableStateFlow<String?>(null)
    val passwordMessage: StateFlow<String?> = _passwordMessage.asStateFlow()
    // Profile/account write failures (a denial here must surface, never crash).
    private val _saveError = MutableStateFlow<String?>(null)
    val saveError: StateFlow<String?> = _saveError.asStateFlow()
    fun clearSaveError() { _saveError.value = null }

    // Wave-2B deletion flow busy flag (reauth + server purge in flight).
    private val _deleteBusy = MutableStateFlow(false)
    val deleteBusy: StateFlow<Boolean> = _deleteBusy.asStateFlow()

    // Lists export/import result (surfaced as a one-shot message).
    private val _listsMessage = MutableStateFlow<String?>(null)
    val listsMessage: StateFlow<String?> = _listsMessage.asStateFlow()

    private val _favoriteCount = MutableStateFlow(0)
    val favoriteCount: StateFlow<Int> = _favoriteCount.asStateFlow()
    // A-15: distinct "currently reading" count (readingStatus == "reading"),
    // not a second copy of the favorites total.
    private val _readingCount = MutableStateFlow(0)
    val readingCount: StateFlow<Int> = _readingCount.asStateFlow()
    private val _historyCount = MutableStateFlow(0)
    val historyCount: StateFlow<Int> = _historyCount.asStateFlow()
    private val _readCount = MutableStateFlow(0)
    val readCount: StateFlow<Int> = _readCount.asStateFlow()

    // Social counts
    private val _followingCount = MutableStateFlow(0)
    val followingCount: StateFlow<Int> = _followingCount.asStateFlow()
    private val _followersCount = MutableStateFlow(0)
    val followersCount: StateFlow<Int> = _followersCount.asStateFlow()
    private val _isFollowing = MutableStateFlow(false)
    val isFollowing: StateFlow<Boolean> = _isFollowing.asStateFlow()

    // Preferences
    private val _favoriteGenres = MutableStateFlow<List<String>>(emptyList())
    val favoriteGenres: StateFlow<List<String>> = _favoriteGenres.asStateFlow()
    private val _blockedUsers = MutableStateFlow<Set<String>>(emptySet())
    val blockedUsers: StateFlow<Set<String>> = _blockedUsers.asStateFlow()
    private val _commentsCount = MutableStateFlow(0)
    val commentsCount: StateFlow<Int> = _commentsCount.asStateFlow()
    private val _reviewsCount = MutableStateFlow(0)
    val reviewsCount: StateFlow<Int> = _reviewsCount.asStateFlow()

    var avatarUri by mutableStateOf<Uri?>(null); private set

    private val _linkedProviderIds = MutableStateFlow(sessionManager.linkedProviderIds())
    val linkedProviderIds: StateFlow<Set<String>> = _linkedProviderIds.asStateFlow()
    // A-16: guests have no editable profile — screens gate the editor and
    // avatar actions on this instead of failing at the Firestore rules.
    private val _isGuest = MutableStateFlow(sessionManager.currentUser()?.isAnonymous != false)
    val isGuest: StateFlow<Boolean> = _isGuest.asStateFlow()

    /** Guest tapped a profile action: prompt for a permanent account. */
    fun promptGuestSignIn() {
        _saveError.value = context.getString(R.string.settings_provider_guest_error)
    }

    // A-17: resolved display names for blocked uids (uid prefix fallback).
    private val _blockedUserNames = MutableStateFlow<Map<String, String>>(emptyMap())
    val blockedUserNames: StateFlow<Map<String, String>> = _blockedUserNames.asStateFlow()
    private val _providerLinkError = MutableStateFlow<String?>(null)
    val providerLinkError: StateFlow<String?> = _providerLinkError.asStateFlow()

    init {
        viewModelScope.launch {
            suspendRunCatching { profile.first { it != null } }
            _isLoading.value = false
            _favoriteCount.value = favoriteDao.getFavoritesList().size
            _historyCount.value = historyDao.getAll().size
            _readCount.value = readChapterDao.getTotalReadCount()
            // A-15: currently-reading count comes from readingStatus, not the
            // favorites total (any failure degrades to 0, never crashes init).
            _readingCount.value = suspendRunCatching { favoriteDao.getByStatus("reading").size }.getOrDefault(0)
            // Social counts + lists (real data for the section + dialogs).
            val uid = sessionManager.currentUserId()
            if (uid != null) {
                _followingCount.value = communityRepository.getFollowingCount(uid)
                _followersCount.value = communityRepository.getFollowersCount(uid)
                // Comments & reviews counts via Firestore aggregate queries
                try {
                    _commentsCount.value = firestore.collectionGroup("comments")
                        .whereEqualTo("authorUid", uid).count().get(AggregateSource.SERVER).await().count.toInt()
                    _reviewsCount.value = firestore.collectionGroup("reviews")
                        .whereEqualTo("authorUid", uid).count().get(AggregateSource.SERVER).await().count.toInt()
                } catch (_: Exception) {}
            }
        }
        // Keep this device's session row fresh (last-seen for the sessions list).
        viewModelScope.launch { suspendRunCatching { securityRepository.ensureCurrentSession() } }
        // Follow lists for the dialogs.
        viewModelScope.launch {
            val uid = sessionManager.currentUserId() ?: return@launch
            launch { communityRepository.observeFollowing(uid).collect { _following.value = it } }
            launch { communityRepository.observeFollowers(uid).collect { _followers.value = it } }
        }
        // Observe blocked users (+ resolve display names for the dialog).
        viewModelScope.launch {
            communityRepository.getBlockedUsers().collect { ids ->
                _blockedUsers.value = ids
                _blockedUserNames.value =
                    suspendRunCatching { communityRepository.getPublicUsernames(ids) }.getOrDefault(emptyMap())
            }
        }
        viewModelScope.launch {
            settingsRepository.getFavoriteGenres().collect { _favoriteGenres.value = it }
        }
        viewModelScope.launch {
            sessionManager.authState.collect {
                _linkedProviderIds.value = sessionManager.linkedProviderIds()
                _isGuest.value = it?.isAnonymous != false
            }
        }
    }

    fun updateAvatarUri(uri: Uri) { avatarUri = uri }

    fun uploadAvatar(uri: Uri) {
        viewModelScope.launch {
            // A-16: guests can't own a profile — prompt instead of failing at
            // the Firestore rules with a bare generic error. (Explicitly
            // anonymous only: a null session keeps the old backend-guarded
            // path so signed-out edge cases never lose the save attempt.)
            if (sessionManager.currentUser()?.isAnonymous == true) {
                _saveError.value = context.getString(R.string.settings_provider_guest_error)
                return@launch
            }
            val current = suspendRunCatching { communityRepository.getCurrentProfile() }.getOrNull()
            val result = cloudinaryUploader.uploadImage(uri, assetType = "avatar")
            // A-17: a failed upload previously did nothing at all — surface it.
            if (result == null) {
                _saveError.value = context.getString(R.string.profile_save_failed)
                return@launch
            }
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
                _saveError.value = context.getString(R.string.profile_save_failed)
                return@launch
            }
                val oldUrl = current?.avatarUrl
                if (oldUrl != null) {
                    val oldId = cloudinaryUploader.extractPublicId(oldUrl)
                    if (oldId != null) cloudinaryUploader.deleteImage(oldId)
                }
                avatarUri = null
                refreshProfile()
        }
    }

    /**
     * Birthday is pass-through (null clears it): the edit dialog always sends
     * the field state initialized from the profile, so bio-only saves keep it.
     * Display name and location are pass-through too (A-13): blank clears
     * them — the repo no longer restores the old value behind the user's back.
     */
    fun updateProfile(
        username: String,
        bio: String,
        displayName: String = "",
        location: String = "",
        birthday: Long? = null
    ) {
        viewModelScope.launch {
            // A-16: same guest gate as avatar upload (anonymous-only; see above).
            if (sessionManager.currentUser()?.isAnonymous == true) {
                _saveError.value = context.getString(R.string.settings_provider_guest_error)
                return@launch
            }
            val result = suspendRunCatching {
                val c = communityRepository.getCurrentProfile()
                communityRepository.upsertProfile(
                    username = username.ifBlank { c?.username ?: "" },
                    bio = bio,
                    isPublic = c?.isPublic ?: false,
                    avatarUrl = c?.avatarUrl,
                    bannerUrl = c?.bannerUrl,
                    displayName = displayName,
                    location = location,
                    birthday = birthday
                )
            }
            result.onSuccess { refreshProfile() }
                .onFailure { _saveError.value = context.getString(R.string.profile_save_failed) }
        }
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

    /**
     * Single-flag privacy writes (RA-5): each toggle persists exactly its own
     * key — never a read-modify-write triple, so a concurrent change from
     * another device can't be clobbered, and a failed profile read can't
     * reset sibling flags to true (the A-12 bug class, ex-RA-3).
     */
    fun setPublicAccount(isPublic: Boolean) {
        viewModelScope.launch {
            if (sessionManager.currentUser()?.isAnonymous != false) {
                _saveError.value = context.getString(R.string.settings_provider_guest_error)
                return@launch
            }
            val result = suspendRunCatching {
                communityRepository.updateProfilePrivacyFlag(
                    ProfilePrivacyFlag.IS_PUBLIC,
                    isPublic
                )
            }
            result.onSuccess { refreshProfile() }
                .onFailure { _saveError.value = context.getString(R.string.profile_save_failed) }
        }
    }

    fun setPrivacyFlag(flag: ProfilePrivacyFlag, value: Boolean) {
        viewModelScope.launch {
            if (sessionManager.currentUser()?.isAnonymous != false) {
                _saveError.value = context.getString(R.string.settings_provider_guest_error)
                return@launch
            }
            val result = suspendRunCatching {
                communityRepository.updateProfilePrivacyFlag(flag, value)
            }
            result.onSuccess { refreshProfile() }
                .onFailure { _saveError.value = context.getString(R.string.profile_save_failed) }
        }
    }

    fun toggleNotifications(enabled: Boolean) { viewModelScope.launch { settingsRepository.setNotificationsEnabled(enabled) } }
    fun toggleNotifyComments(enabled: Boolean) { viewModelScope.launch { settingsRepository.setNotifyCommentsEnabled(enabled) } }
    fun toggleNotifyLikes(enabled: Boolean) { viewModelScope.launch { settingsRepository.setNotifyLikesEnabled(enabled) } }
    fun toggleNotifyFollowers(enabled: Boolean) { viewModelScope.launch { settingsRepository.setNotifyFollowersEnabled(enabled) } }
    fun toggleBiometric(enabled: Boolean) { viewModelScope.launch { settingsRepository.setBiometricLock(enabled) } }
    fun toggleShowLibraryPublic(enabled: Boolean) {
        viewModelScope.launch {
            // Guests have no syncable library — the rules now reject anonymous
            // profile writes, so stop at a sign-in prompt instead of a denial.
            if (sessionManager.currentUser()?.isAnonymous != false) {
                _saveError.value = context.getString(R.string.settings_provider_guest_error)
                return@launch
            }
            val result = suspendRunCatching {
                settingsRepository.setShowLibraryPublic(enabled)
                communityRepository.updateProfilePrivacyFlag(
                    ProfilePrivacyFlag.SHOW_LIBRARY_PUBLIC,
                    enabled
                )
                // Enabling "public" must result in data being present: push now
                // instead of leaving a stale/empty cloud library behind.
                if (enabled) syncManager.pushLocalSnapshot(force = true)
            }
            result.onSuccess { refreshProfile() }
                .onFailure { _saveError.value = context.getString(R.string.profile_save_failed) }
        }
    }
    fun signOut() {
        viewModelScope.launch {
            try {
                // ACC-01: park the account gate on the outgoing named uid
                // and reset account-scoped stores BEFORE auth drops, while
                // the uid is still known. The coordinator's authState
                // collector repeats this idempotently on the null emission;
                // stating it here makes the ordering deterministic.
                sessionManager.currentUser()?.takeIf { !it.isAnonymous }?.uid?.let { outgoingUid ->
                    suspendRunCatching { startupCoordinator.handleSignedOut(outgoingUid) }
                }
                sessionManager.signOut()
            } finally {
                _userEmail.value = null
            }
        }
    }

    // ─── Security centre actions ──────────────────────────────────────────

    fun deleteLoginLog(id: String) {
        viewModelScope.launch { suspendRunCatching { securityRepository.deleteLoginLog(id) } }
    }

    fun clearLoginLogs() {
        viewModelScope.launch { suspendRunCatching { securityRepository.clearLoginLogs() } }
    }

    fun removeDevice(id: String) {
        viewModelScope.launch { suspendRunCatching { securityRepository.removeDevice(id) } }
    }

    fun revokeSession(id: String) {
        viewModelScope.launch {
            _securityBusy.value = true
            _securityError.value = null
            suspendRunCatching { securityRepository.revokeSession(id) }
                .onFailure { _securityError.value = context.getString(R.string.settings_security_action_failed) }
            _securityBusy.value = false
        }
    }

    /** True "sign out everywhere": server revokes tokens, then we drop local state. */
    fun signOutAllDevices(onSignedOut: () -> Unit) {
        viewModelScope.launch {
            _securityBusy.value = true
            _securityError.value = null
            val result = suspendRunCatching { securityRepository.signOutAllDevices() }
            _securityBusy.value = false
            result
                .onSuccess {
                    _userEmail.value = null
                    onSignedOut()
                }
                .onFailure { _securityError.value = context.getString(R.string.settings_security_action_failed) }
        }
    }

    fun clearSecurityError() { _securityError.value = null }

    // ─── Custom lists export/import ───────────────────────────────────────

    /** Serializes all user lists (+ items) to a versioned JSON document. */
    suspend fun exportListsJson(): String {
        val lists = communityRepository.observeUserLists().first()
        val arr = org.json.JSONArray()
        lists.take(MAX_EXPORT_LISTS).forEach { list ->
            val items = communityRepository.observeListItems(list.id).first()
            val itemsArr = org.json.JSONArray()
            items.take(MAX_EXPORT_ITEMS).forEach { item ->
                itemsArr.put(
                    org.json.JSONObject()
                        .put("mangaId", item.mangaId.take(MAX_TEXT))
                        .put("sourceId", item.sourceId.take(MAX_TEXT_SHORT))
                        .put("slug", item.slug.take(MAX_TEXT))
                        .put("title", item.title.take(MAX_TEXT_TITLE))
                        .put("coverUrl", item.coverUrl.take(MAX_URL))
                        .put("rating", item.rating)
                        .put("genres", org.json.JSONArray(item.genres.take(MAX_GENRES)))
                )
            }
            arr.put(
                org.json.JSONObject()
                    .put("name", list.name.take(MAX_TEXT_TITLE))
                    .put("description", list.description.take(MAX_TEXT_DESC))
                    .put("coverUrl", list.coverUrl.take(MAX_URL))
                    .put("rating", list.rating)
                    .put("genres", org.json.JSONArray(list.genres.take(MAX_GENRES)))
                    .put("isPublic", false)
                    .put("items", itemsArr)
            )
        }
        return org.json.JSONObject()
            .put("version", 1)
            .put("exportedAt", System.currentTimeMillis())
            .put("lists", arr)
            .toString()
    }

    /** Imports a document produced by [exportListsJson]; returns a user message. */
    fun importListsJson(raw: String) {
        viewModelScope.launch {
            _listsMessage.value = try {
                val root = org.json.JSONObject(raw)
                require(root.optInt("version", 0) == 1) { "version" }
                val lists = root.optJSONArray("lists") ?: org.json.JSONArray()
                require(lists.length() <= MAX_EXPORT_LISTS) { "lists" }
                var listCount = 0
                var itemCount = 0
                for (i in 0 until lists.length()) {
                    val obj = lists.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim().take(MAX_TEXT_TITLE)
                    if (name.isBlank()) continue
                    val items = obj.optJSONArray("items") ?: org.json.JSONArray()
                    require(items.length() <= MAX_EXPORT_ITEMS) { "items" }
                    val newId = communityRepository.createOrUpdateList(
                        listId = null,
                        name = name,
                        description = obj.optString("description").trim().take(MAX_TEXT_DESC),
                        coverUrl = obj.optString("coverUrl").take(MAX_URL),
                        rating = obj.optDouble("rating", 0.0).toFloat().coerceIn(0f, 5f),
                        genres = obj.optJSONArray("genres")?.let { g ->
                            (0 until g.length()).map { g.optString(it) }.filter { it.isNotBlank() }.take(MAX_GENRES)
                        } ?: emptyList(),
                        isPublic = false
                    )
                    listCount++
                    for (j in 0 until items.length()) {
                        val it = items.optJSONObject(j) ?: continue
                        val mangaId = it.optString("mangaId").trim()
                        val slug = it.optString("slug").trim()
                        if (mangaId.isBlank() || slug.isBlank()) continue
                        // Custom lists are online-manga only (Phase 1, item 7a).
                        val sourceId = it.optString("sourceId").trim()
                        if (sourceId.isBlank() || com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isLocal(sourceId)) continue
                        communityRepository.addMangaToList(
                            newId,
                            com.exapps.mangaworld.domain.model.CustomUserListItem(
                                mangaId = mangaId.take(MAX_TEXT),
                                sourceId = sourceId.take(MAX_TEXT_SHORT),
                                slug = slug.take(MAX_TEXT),
                                title = it.optString("title").trim().take(MAX_TEXT_TITLE),
                                coverUrl = it.optString("coverUrl").take(MAX_URL),
                                rating = it.optDouble("rating", 0.0).toFloat().coerceIn(0f, 5f),
                                genres = it.optJSONArray("genres")?.let { g ->
                                    (0 until g.length()).map { g.optString(it) }.filter { s -> s.isNotBlank() }.take(MAX_GENRES)
                                } ?: emptyList()
                            )
                        )
                        itemCount++
                    }
                }
                context.getString(R.string.settings_lists_imported, listCount, itemCount)
            } catch (_: Exception) {
                context.getString(R.string.settings_lists_import_failed)
            }
        }
    }

    fun clearListsMessage() { _listsMessage.value = null }
    fun setListsMessage(message: String) { _listsMessage.value = message }

    private companion object {
        const val MAX_EXPORT_LISTS = 50
        const val MAX_EXPORT_ITEMS = 500
        const val MAX_GENRES = 20
        const val MAX_TEXT = 256
        const val MAX_TEXT_SHORT = 64
        const val MAX_TEXT_TITLE = 200
        const val MAX_TEXT_DESC = 500
        const val MAX_URL = 2048
        // Wave-2B: the old client-side Firestore wipe scope (ACCOUNT_SUBCOLLECTIONS
        // et al.) is deleted with wipeUserData — the server purge
        // (dashboard DELETE /api/users, self-token path) is now the single
        // owner of cloud deletion, so there is no client list to keep in step.
        const val MIN_PASSWORD_LENGTH = 6
        // Client-side email gate (mirrors LoginViewModel; server is truth).
        val EMAIL_REGEX = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    }

    /**
     * Change the account password (A-11: password users previously had no
     * in-app credential management). Failures surface in the security section;
     * success shows a one-shot confirmation. Stale auth maps to re-login.
     */
    fun changePassword(newPassword: String) {
        if (newPassword.length < MIN_PASSWORD_LENGTH) {
            _securityError.value = context.getString(R.string.auth_error_password_weak)
            return
        }
        viewModelScope.launch {
            _securityBusy.value = true
            _securityError.value = null
            val result = suspendRunCatching { sessionManager.updatePassword(newPassword) }
            _securityBusy.value = false
            result
                .onSuccess { _passwordMessage.value = context.getString(R.string.settings_password_changed) }
                .onFailure { failure ->
                    _securityError.value = when (rootCause(failure)) {
                        is com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException ->
                            context.getString(R.string.settings_delete_account_reauth)
                        is com.google.firebase.FirebaseNetworkException ->
                            context.getString(R.string.str_215)
                        is com.google.firebase.auth.FirebaseAuthWeakPasswordException,
                        is com.google.firebase.auth.FirebaseAuthInvalidCredentialsException ->
                            context.getString(R.string.auth_error_password_weak)
                        else -> context.getString(R.string.settings_security_action_failed)
                    }
                }
        }
    }

    fun clearPasswordMessage() { _passwordMessage.value = null }

    /**
     * Wave-2B (ACC-04/05) deletion re-auth routing, derived from the
     * account's linked providers (`FirebaseUser.providerData`).
     * Engineering judgement: password wins when present (deterministic,
     * no Play Services round-trip); otherwise the sole social provider is
     * re-consented interactively. UNSUPPORTED (no password/Google/
     * Facebook provider — e.g. phone-only, which this app never creates)
     * surfaces the add-a-password fallback message; re-auth is NEVER
     * faked by skipping the gate.
     */
    fun deleteReauthMethod(): DeleteReauthMethod {
        val providers = auth.currentUser?.providerData
            ?.mapNotNull { it.providerId }
            ?.toSet()
            .orEmpty()
        return when {
            "password" in providers -> DeleteReauthMethod.PASSWORD
            "google.com" in providers -> DeleteReauthMethod.GOOGLE
            "facebook.com" in providers -> DeleteReauthMethod.FACEBOOK
            else -> DeleteReauthMethod.UNSUPPORTED
        }
    }

    fun reportDeleteReauthUnsupported() {
        _saveError.value = context.getString(R.string.settings_delete_reauth_password_required)
    }

    fun reportDeleteReauthFailed() {
        _saveError.value = context.getString(R.string.settings_delete_reauth_failed)
    }

    fun deleteAccountWithPassword(password: String, onDeleted: () -> Unit = {}) {
        val email = auth.currentUser?.email
        if (email.isNullOrBlank()) {
            reportDeleteReauthFailed()
            return
        }
        deleteAccountAfterReauth(onDeleted) {
            val user = requireNotNull(auth.currentUser) { "no user" }
            val credential = com.google.firebase.auth.EmailAuthProvider.getCredential(email, password)
            user.reauthenticate(credential).await()
        }
    }

    fun deleteAccountWithGoogleIdToken(idToken: String?, onDeleted: () -> Unit = {}) {
        if (idToken.isNullOrBlank()) {
            reportDeleteReauthFailed()
            return
        }
        deleteAccountAfterReauth(onDeleted) {
            val user = requireNotNull(auth.currentUser) { "no user" }
            val credential = com.google.firebase.auth.GoogleAuthProvider.getCredential(idToken, null)
            user.reauthenticate(credential).await()
        }
    }

    fun deleteAccountWithFacebookAccessToken(accessToken: String, onDeleted: () -> Unit = {}) {
        deleteAccountAfterReauth(onDeleted) {
            val user = requireNotNull(auth.currentUser) { "no user" }
            val credential = com.google.firebase.auth.FacebookAuthProvider.getCredential(accessToken)
            user.reauthenticate(credential).await()
        }
    }

    /**
     * ACC-04/05 ordering (D4: re-auth + server purge as single owner of
     * cloud deletion; local wipe only after server success):
     *  1. re-authenticate (fresh auth_time) — failure aborts, NOTHING wiped;
     *  2. server purge via DELETE /api/users (fresh ID token, own uid) —
     *     failure aborts, NOTHING wiped locally;
     *  3. local wipe (Room + downloads + prefs/stats via the coordinator
     *     envelope), then sign-out. A local-wipe failure still signs out:
     *     the account no longer exists server-side.
     * The old flow wiped Firestore first and only then called
     * `user.delete()`, so a recent-login failure left an emptied but
     * living account — the KDoc rationale for that order was false.
     */
    private fun deleteAccountAfterReauth(onDeleted: () -> Unit, reauthenticate: suspend () -> Unit) {
        if (_deleteBusy.value) return
        viewModelScope.launch {
            _deleteBusy.value = true
            try {
                val user = auth.currentUser
                if (user == null) {
                    _saveError.value = context.getString(R.string.settings_provider_sign_in_error)
                    return@launch
                }
                val uid = user.uid
                val reauthResult = suspendRunCatching { reauthenticate() }
                if (reauthResult.isFailure) {
                    _saveError.value = deleteReauthErrorMessage(reauthResult.exceptionOrNull())
                    return@launch
                }
                val purgeResult = purgeAccountOnServer(uid)
                if (purgeResult.isFailure) {
                    _saveError.value = context.getString(R.string.settings_delete_server_failed)
                    return@launch
                }
                suspendRunCatching { startupCoordinator.wipeLocalAccountDataAfterDeletion() }
                try { sessionManager.signOut() } catch (_: Exception) {}
                _userEmail.value = null
                onDeleted()
            } finally {
                _deleteBusy.value = false
            }
        }
    }

    /**
     * Network trouble reports connectivity; every other re-auth failure
     * reports the typed re-auth message — never a bare/generic failure.
     */
    private fun deleteReauthErrorMessage(failure: Throwable?): String {
        return when (rootCause(failure)) {
            is com.google.firebase.FirebaseNetworkException ->
                context.getString(R.string.str_215)
            else -> context.getString(R.string.settings_delete_reauth_failed)
        }
    }

    /**
     * Server purge (single owner of cloud deletion): POSTs nothing —
     * DELETE $DASHBOARD_BASE_URL/api/users with the fresh ID token in
     * Authorization and {"uid": uid} in the body, on the qualified
     * first-party client. The server re-verifies the token, freshness
     * (auth_time window) and uid equality before purging.
     */
    private suspend fun purgeAccountOnServer(uid: String): Result<Unit> = suspendRunCatching {
        val user = requireNotNull(auth.currentUser) { "no user" }
        val token = user.getIdToken(true).await().token ?: error("no token")
        val body = org.json.JSONObject().put("uid", uid).toString()
        val request = Request.Builder()
            .url("${CloudinaryUploader.DASHBOARD_BASE_URL}/api/users")
            .delete(body.toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Bearer $token")
            .build()
        val code = withContext(ioDispatcher) {
            okHttpClient.newCall(request).execute().use { it.code }
        }
        check(code in 200..299) { "server delete failed: $code" }
    }

    private fun rootCause(failure: Throwable?): Throwable? {
        var current = failure
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            val next = runCatching { current.cause }.getOrNull()
            if (next == null || next === current) break
            current = next
        }
        return current
    }

    fun blockUser(uid: String) {
        viewModelScope.launch { communityRepository.blockUser(uid) }
    }

    fun unblockUser(uid: String) {
        viewModelScope.launch { communityRepository.unblockUser(uid) }
    }

    fun setFavoriteGenres(genres: List<String>) {
        _favoriteGenres.value = genres
        viewModelScope.launch { settingsRepository.setFavoriteGenres(genres) }
    }

    fun linkGoogle(idToken: String) {
        viewModelScope.launch { linkProvider { sessionManager.linkGoogle(idToken) } }
    }

    fun linkFacebook(accessToken: String) {
        viewModelScope.launch { linkProvider { sessionManager.linkFacebook(accessToken) } }
    }

    fun unlinkProvider(providerId: String) {
        viewModelScope.launch { linkProvider { sessionManager.unlinkProvider(providerId) } }
    }

    /**
     * Attach email/password login to a social-only account (M-1). The email
     * defaults to the Auth account email; linkEmailPassword was previously
     * implemented but unreachable from any screen.
     */
    fun addPasswordProvider(email: String, password: String) {
        val normalizedEmail = email.trim()
        if (normalizedEmail.isBlank() || password.isBlank()) {
            _providerLinkError.value = context.getString(R.string.auth_error_empty_fields)
            return
        }
        if (!EMAIL_REGEX.matches(normalizedEmail)) {
            _providerLinkError.value = context.getString(R.string.invalid_email)
            return
        }
        if (password.length < MIN_PASSWORD_LENGTH) {
            _providerLinkError.value = context.getString(R.string.auth_error_password_weak)
            return
        }
        viewModelScope.launch { linkProvider { sessionManager.linkEmailPassword(normalizedEmail, password) } }
    }

    fun onProviderLinkError(message: String) {
        _providerLinkError.value = message
    }

    private suspend fun linkProvider(action: suspend () -> Unit) {
        _providerLinkError.value = null
        try {
            action()
            // M-1: providerData changes don't always re-emit authState (same
            // uid), so refresh explicitly after every successful link/unlink.
            _linkedProviderIds.value = sessionManager.linkedProviderIds()
        } catch (error: AccountMergeRequiredException) {
            _providerLinkError.value = accountMergeMessage(context, error.reason)
        } catch (error: ProviderManagementRequiresSignInException) {
            _providerLinkError.value = if (error.isGuestSession) {
                context.getString(R.string.settings_provider_guest_error)
            } else {
                context.getString(R.string.settings_provider_sign_in_error)
            }
        } catch (error: IllegalArgumentException) {
            _providerLinkError.value = error.message ?: context.getString(R.string.cannot_make_change)
        } catch (_: Exception) {
            _providerLinkError.value = context.getString(R.string.settings_provider_link_error)
        }
    }
}
