package com.exapps.mangaworld.core.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.exapps.mangaworld.domain.model.*
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "mangaworld_prefs")

@Singleton
class AppPreferences @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.dataStore

    companion object {
        val KEY_THEME = stringPreferencesKey("theme")
        val KEY_ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val KEY_DOWNLOAD_WIFI_ONLY = booleanPreferencesKey("download_wifi_only")
        val KEY_AUTO_DOWNLOAD = booleanPreferencesKey("auto_download")
        val KEY_NOTIFICATIONS = booleanPreferencesKey("notifications")
        val KEY_NOTIFY_COMMENTS = booleanPreferencesKey("notifications_comments")
        val KEY_NOTIFY_LIKES = booleanPreferencesKey("notifications_likes")
        val KEY_NOTIFY_FOLLOWERS = booleanPreferencesKey("notifications_followers")
        val KEY_ENABLED_SOURCES = stringPreferencesKey("enabled_sources")
        val KEY_DYNAMIC_COLORS = booleanPreferencesKey("dynamic_colors")
        // Theme customisation (roams via Firestore sync; reset per-account below).
        val KEY_THEME_PRESET = stringPreferencesKey("theme_preset")
        val KEY_CUSTOM_ACCENT = longPreferencesKey("theme_custom_accent")
        val KEY_THEME_SHAPE = stringPreferencesKey("theme_shape")
        val KEY_THEME_DENSITY = stringPreferencesKey("theme_density")
        val KEY_BIOMETRIC_LOCK = booleanPreferencesKey("biometric_lock")
        val KEY_SECURE_READER = booleanPreferencesKey("secure_reader")
        val KEY_NOTIFICATION_MODE = stringPreferencesKey("notification_mode")
        val KEY_AUTO_CLEANUP = booleanPreferencesKey("auto_cleanup_downloads")
        val KEY_CLEANUP_HOURS = intPreferencesKey("cleanup_hours")
        val KEY_IMAGE_CACHE_LIMIT_MB = intPreferencesKey("image_cache_limit_mb")
        val KEY_CONTENT_BLACKLIST = stringPreferencesKey("content_blacklist")
        val KEY_SPOILER_COLLAPSE_DEFAULT = booleanPreferencesKey("spoiler_collapse_default")
        val KEY_MUTED_USERS = stringPreferencesKey("muted_users")
        val KEY_READING_LIST_STATUS = stringPreferencesKey("reading_list_status")
        val KEY_FAVORITE_GENRES = stringPreferencesKey("favorite_genres")
        val KEY_SYNC_TOMBSTONES = stringPreferencesKey("sync_tombstones")
        // FS-4: 500 silently dropped mass deletions (clear-history on 500+
        // rows). 2000 entries ≈ 120KB worst case — bounded, and clearHistory
        // additionally deletes cloud copies directly (paged, unbounded — U-11).
        // Mass deletes still lose their oldest tombstones to this cap; the
        // paged cloud wipe is what prevents their resurrection.
        const val MAX_SYNC_TOMBSTONES = 2000
        const val TOMBSTONE_TTL_MS = 90L * 24L * 60L * 60L * 1000L
        val KEY_LAST_POSITIONS_PUSH = longPreferencesKey("last_positions_push_ms")
        val KEY_SHOW_LIBRARY_PUBLIC = booleanPreferencesKey("show_library_public")
        val KEY_SHOW_FEATURED_SHELF = booleanPreferencesKey("show_featured_shelf")
        val KEY_SHOW_SUGGESTED_SHELF = booleanPreferencesKey("show_suggested_shelf")
        val KEY_SHOW_TRENDING_SHELF = booleanPreferencesKey("show_trending_shelf")
        val KEY_HOME_SHELF_ORDER = stringPreferencesKey("home_shelf_order")
        val KEY_LAST_SOURCE_ID = stringPreferencesKey("last_source_id")
        // U-10: timestamp guard for cloud settings apply (FirebaseSyncManager).
        val KEY_SETTINGS_APPLIED_AT = longPreferencesKey("settings_applied_at_ms")
        // U-10 finish: reader doc carries its own updatedAt — separate watermark
        // so a stale reader doc cannot be masked by a fresh user doc.
        val KEY_SETTINGS_READER_APPLIED_AT = longPreferencesKey("settings_reader_applied_at_ms")
        // E-5 gate persistence: a named→named account switch awaiting user
        // confirmation (see PendingAccountSwitchConfirmation below). Written
        // by FirebaseStartupCoordinator before the confirmation await so
        // process death mid-dialog replays the prompt on the next launch.
        val KEY_PENDING_SWITCH_FROM_UID = stringPreferencesKey("pending_switch_from_uid")
        val KEY_PENDING_SWITCH_TO_UID = stringPreferencesKey("pending_switch_to_uid")
        val KEY_PENDING_SWITCH_REQUESTED_AT = longPreferencesKey("pending_switch_requested_at_ms")
        val KEY_PENDING_GATE_UID = stringPreferencesKey("pending_gate_uid")

        val KEY_READER_MODE = stringPreferencesKey("reader_mode")
        val KEY_READER_FIT_MODE = stringPreferencesKey("reader_fit_mode")
        val KEY_BRIGHTNESS = floatPreferencesKey("brightness")
        val KEY_KEEP_SCREEN = booleanPreferencesKey("keep_screen")
        val KEY_SHOW_PAGE_NUM = booleanPreferencesKey("show_page_num")
        val KEY_AUTO_WEBTOON = booleanPreferencesKey("auto_webtoon")
        val KEY_INCOGNITO = booleanPreferencesKey("reader_incognito")
        val KEY_SMART_PREFETCH = booleanPreferencesKey("smart_prefetch")
        val KEY_HAPTICS = booleanPreferencesKey("reader_haptics")
        val KEY_IMAGE_FILTER = stringPreferencesKey("reader_image_filter")
        val KEY_AUTO_OPEN_NEXT = booleanPreferencesKey("reader_auto_next")
        val KEY_SHOW_LIVE_READERS = booleanPreferencesKey("reader_show_live_readers")
        val KEY_SHOW_REACTIONS = booleanPreferencesKey("reader_show_reactions")
        val KEY_DUAL_PAGE = booleanPreferencesKey("reader_dual_page")
        val KEY_WEBTOON_STITCH = booleanPreferencesKey("reader_webtoon_stitch")
        val KEY_PAGE_SPACING = intPreferencesKey("reader_page_spacing")
        val KEY_VOLUME_BUTTON = booleanPreferencesKey("reader_volume_button")
        val KEY_DOUBLE_TAP_ZOOM = booleanPreferencesKey("reader_double_tap_zoom")
        val KEY_TAP_LEFT_ACTION = stringPreferencesKey("reader_tap_left_action")
        val KEY_TAP_RIGHT_ACTION = stringPreferencesKey("reader_tap_right_action")
        val KEY_TAP_MIDDLE_ACTION = stringPreferencesKey("reader_tap_middle_action")
        // Audit 10.6: sources already shown the one-time reading-direction
        // suggestion (device-local prompt-once state, never synced; carried
        // by local backup only).
        val KEY_MODE_SUGGESTED_SOURCES = stringSetPreferencesKey("reader_mode_suggested_sources")

        // Normalized: "Example.COM" and "example.com" are one host and must
        // share one cookie row (callers pass raw URL-derived strings).
        fun cookieKey(domain: String) = stringPreferencesKey("cookie_" + domain.trim().lowercase())
        fun sourceNotificationKey(sourceId: String) = booleanPreferencesKey("notif_source_$sourceId")
    }

    /**
     * Uniform corruption policy (M-11), with the ACC-11 fail-closed carve-out:
     * a corrupt/unreadable DataStore file degrades to empty preferences (and
     * therefore to the documented defaults below) instead of throwing into
     * every collector — EXCEPT the biometric lock, which must never fail
     * open. On corruption the emitted sentinel carries
     * [KEY_BIOMETRIC_LOCK] = true, so a damaged store locks the app (the
     * device credential unlocks it; a healthy store that never enabled the
     * lock still reads false). Logged through the same `android.util.Log`
     * sink this file already uses for corrupt tombstone blobs (see
     * [decodeSyncTombstones]).
     */
    private val safeData: Flow<Preferences> =
        dataStore.data.catchCorruptionToBiometricLocked("AppPreferences")

    val appSettings: Flow<AppSettings> = safeData
        .map { prefs ->
            AppSettings(
                theme = prefs[KEY_THEME]?.let { t -> AppTheme.entries.firstOrNull { it.name == t } }
                    ?: AppTheme.DARK,
                downloadOnWifiOnly = prefs[KEY_DOWNLOAD_WIFI_ONLY] ?: true,
                autoDownloadNewChapters = prefs[KEY_AUTO_DOWNLOAD] ?: false,
                enableNotifications = prefs[KEY_NOTIFICATIONS] ?: true,
                notifyComments = prefs[KEY_NOTIFY_COMMENTS] ?: true,
                notifyLikes = prefs[KEY_NOTIFY_LIKES] ?: true,
                notifyFollowers = prefs[KEY_NOTIFY_FOLLOWERS] ?: true,
                enabledSources = prefs[KEY_ENABLED_SOURCES]
                    ?.split(",")?.filter { it.isNotBlank() }?.toSet()
                    ?: com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.ALL,
                onboardingCompleted = prefs[KEY_ONBOARDING_DONE] ?: false,
                useDynamicColors = prefs[KEY_DYNAMIC_COLORS] ?: true,
                // Any stored preset string passes through as-is (blank
                // excepted); the theme registry resolves unknown ids to
                // dark_core. No validation here beyond blank -> default.
                themePresetId = prefs[KEY_THEME_PRESET]
                    ?.takeIf { it.isNotBlank() } ?: "dark_core",
                customAccentArgb = prefs[KEY_CUSTOM_ACCENT],
                themeShape = prefs[KEY_THEME_SHAPE]
                    ?.let { name -> ThemeShapePreference.entries.firstOrNull { it.name == name } }
                    ?: ThemeShapePreference.DEFAULT,
                themeDensity = prefs[KEY_THEME_DENSITY]
                    ?.let { name -> ThemeDensityPreference.entries.firstOrNull { it.name == name } }
                    ?: ThemeDensityPreference.STANDARD,
                biometricLockEnabled = prefs[KEY_BIOMETRIC_LOCK] ?: false,
                secureReaderEnabled = prefs[KEY_SECURE_READER] ?: false,
                notificationDeliveryMode = prefs[KEY_NOTIFICATION_MODE]
                    ?.let { name -> NotificationDeliveryMode.entries.firstOrNull { it.name == name } }
                    ?: NotificationDeliveryMode.INSTANT,
                autoCleanupReadDownloads = prefs[KEY_AUTO_CLEANUP] ?: false,
                cleanupAfterHours = prefs[KEY_CLEANUP_HOURS] ?: 24,
                imageCacheLimitMb = prefs[KEY_IMAGE_CACHE_LIMIT_MB] ?: 250,
                contentBlacklist = prefs[KEY_CONTENT_BLACKLIST]
                    ?.split("\n")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?.toSet()
                    ?: emptySet(),
                spoilerCollapseDefault = prefs[KEY_SPOILER_COLLAPSE_DEFAULT] ?: true,
                mutedUserIds = prefs[KEY_MUTED_USERS]
                    ?.split(",")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?.toSet()
                    ?: emptySet(),
                readingListStatus = prefs[KEY_READING_LIST_STATUS],
                favoriteGenres = prefs[KEY_FAVORITE_GENRES]
                    ?.split("\n")
                    ?.map { it.trim() }
                    ?.filter { it.isNotBlank() }
                    ?: emptyList(),
                showLibraryPublic = prefs[KEY_SHOW_LIBRARY_PUBLIC] ?: false,
                showFeaturedShelf = prefs[KEY_SHOW_FEATURED_SHELF] ?: true,
                showSuggestedShelf = prefs[KEY_SHOW_SUGGESTED_SHELF] ?: true,
                showTrendingShelf = prefs[KEY_SHOW_TRENDING_SHELF] ?: true,
                homeShelfOrder = prefs[KEY_HOME_SHELF_ORDER]
                    ?.split(",")
                    ?.mapNotNull { part -> HomeShelf.entries.firstOrNull { it.name == part.trim() } }
                    ?.takeIf { parsed ->
                        parsed.size == HomeShelf.entries.size && parsed.toSet().size == parsed.size
                    }
                    ?: HomeShelf.entries,
                lastSourceId = prefs[KEY_LAST_SOURCE_ID] ?: "azora"
            )
        }

    val readerSettings: Flow<ReaderSettings> = safeData
        .map { prefs ->
            ReaderSettings(
                mode = prefs[KEY_READER_MODE]?.let { m -> ReaderMode.entries.firstOrNull { it.name == m } }
                    ?: ReaderMode.VERTICAL_SCROLL,
                fitMode = prefs[KEY_READER_FIT_MODE]?.let { m -> ReaderFitMode.entries.firstOrNull { it.name == m } }
                    ?: ReaderFitMode.FIT_WIDTH,
                brightness = prefs[KEY_BRIGHTNESS] ?: 1.0f,
                keepScreenOn = prefs[KEY_KEEP_SCREEN] ?: true,
                showPageNumber = prefs[KEY_SHOW_PAGE_NUM] ?: true,
                autoWebtoonDetection = prefs[KEY_AUTO_WEBTOON] ?: true,
                incognitoMode = prefs[KEY_INCOGNITO] ?: false,
                smartPrefetchEnabled = prefs[KEY_SMART_PREFETCH] ?: true,
                hapticsEnabled = prefs[KEY_HAPTICS] ?: true,
                imageFilter = prefs[KEY_IMAGE_FILTER]
                    ?.let { name -> ReaderImageFilter.entries.firstOrNull { it.name == name } }
                    ?: ReaderImageFilter.NONE,
                autoOpenNextChapter = prefs[KEY_AUTO_OPEN_NEXT] ?: false,
                showLiveReadersOverlay = prefs[KEY_SHOW_LIVE_READERS] ?: false,
                showReactionOverlay = prefs[KEY_SHOW_REACTIONS] ?: false,
                dualPageLandscape = prefs[KEY_DUAL_PAGE] ?: false,
                webtoonAutoStitch = prefs[KEY_WEBTOON_STITCH] ?: true,
                pageSpacing = prefs[KEY_PAGE_SPACING] ?: 0,
                volumeButtonPageTurn = prefs[KEY_VOLUME_BUTTON] ?: false,
                doubleTapZoom = prefs[KEY_DOUBLE_TAP_ZOOM] ?: true,
                tapLeftAction = prefs[KEY_TAP_LEFT_ACTION]
                    ?.let { TapAction.entries.firstOrNull { action -> action.name == it } }
                    ?: TapAction.PREV_PAGE,
                tapRightAction = prefs[KEY_TAP_RIGHT_ACTION]
                    ?.let { TapAction.entries.firstOrNull { action -> action.name == it } }
                    ?: TapAction.NEXT_PAGE,
                tapMiddleAction = prefs[KEY_TAP_MIDDLE_ACTION]
                    ?.let { TapAction.entries.firstOrNull { action -> action.name == it } }
                    ?: TapAction.TOGGLE_CONTROLS
            )
        }

    /**
     * Audit 10.6: sources whose one-time reading-direction suggestion has
     * already been spent (shown-and-acted, shown-and-dismissed, or silently
     * spent by a no-banner outcome). Empty on first run / corrupt store.
     */
    val modeSuggestedSources: Flow<Set<String>> = safeData.map { prefs ->
        prefs[KEY_MODE_SUGGESTED_SOURCES] ?: emptySet()
    }

    /** Audit 10.6: atomically add one source to the suggested-seen set. */
    suspend fun markModeSuggested(sourceId: String) {
        if (sourceId.isBlank()) return
        dataStore.edit { prefs ->
            val current = prefs[KEY_MODE_SUGGESTED_SOURCES] ?: emptySet()
            if (sourceId !in current) prefs[KEY_MODE_SUGGESTED_SOURCES] = current + sourceId
        }
    }

    /** Replace the suggested-seen set wholesale (local-backup restore). */
    suspend fun setModeSuggestedSources(values: Set<String>) =
        dataStore.edit { prefs ->
            prefs[KEY_MODE_SUGGESTED_SOURCES] =
                values.map { it.trim() }.filter { it.isNotBlank() }.toSet()
        }

    suspend fun setTheme(theme: AppTheme) =
        dataStore.edit { it[KEY_THEME] = theme.name }

    suspend fun setOnboardingDone(done: Boolean) =
        dataStore.edit { it[KEY_ONBOARDING_DONE] = done }

    suspend fun setDownloadWifiOnly(v: Boolean) =
        dataStore.edit { it[KEY_DOWNLOAD_WIFI_ONLY] = v }

    suspend fun setAutoDownload(v: Boolean) =
        dataStore.edit { it[KEY_AUTO_DOWNLOAD] = v }

    suspend fun setNotifications(v: Boolean) =
        dataStore.edit { it[KEY_NOTIFICATIONS] = v }

    suspend fun setNotifyComments(v: Boolean) =
        dataStore.edit { it[KEY_NOTIFY_COMMENTS] = v }

    suspend fun setNotifyLikes(v: Boolean) =
        dataStore.edit { it[KEY_NOTIFY_LIKES] = v }

    suspend fun setNotifyFollowers(v: Boolean) =
        dataStore.edit { it[KEY_NOTIFY_FOLLOWERS] = v }

    suspend fun setDynamicColors(v: Boolean) =
        dataStore.edit { it[KEY_DYNAMIC_COLORS] = v }

    suspend fun setThemePreset(presetId: String) =
        dataStore.edit { it[KEY_THEME_PRESET] = presetId.trim().ifBlank { "dark_core" } }

    suspend fun setCustomAccent(argb: Long?) =
        dataStore.edit { prefs ->
            if (argb == null) prefs.remove(KEY_CUSTOM_ACCENT) else prefs[KEY_CUSTOM_ACCENT] = argb
        }

    suspend fun setThemeShape(pref: ThemeShapePreference) =
        dataStore.edit { it[KEY_THEME_SHAPE] = pref.name }

    suspend fun setThemeDensity(pref: ThemeDensityPreference) =
        dataStore.edit { it[KEY_THEME_DENSITY] = pref.name }

    suspend fun setBiometricLock(v: Boolean) =
        dataStore.edit { it[KEY_BIOMETRIC_LOCK] = v }

    suspend fun setSecureReader(v: Boolean) =
        dataStore.edit { it[KEY_SECURE_READER] = v }

    suspend fun setNotificationMode(v: NotificationDeliveryMode) =
        dataStore.edit { it[KEY_NOTIFICATION_MODE] = v.name }

    suspend fun setAutoCleanup(v: Boolean) =
        dataStore.edit { it[KEY_AUTO_CLEANUP] = v }

    suspend fun setCleanupHours(v: Int) =
        dataStore.edit { it[KEY_CLEANUP_HOURS] = v }

    suspend fun setImageCacheLimitMb(v: Int) {
        dataStore.edit { it[KEY_IMAGE_CACHE_LIMIT_MB] = v }
        // U-36: mirror for the Coil builders, which cannot read DataStore
        // synchronously at startup (see ImageCacheLimitStore). Fired after
        // the canonical write so a torn value can never beat the store.
        com.exapps.mangaworld.core.data.ImageCacheLimitStore.writeMb(context, v)
    }

    suspend fun setContentBlacklist(values: Set<String>) =
        dataStore.edit { it[KEY_CONTENT_BLACKLIST] = values.joinToString("\n") }

    suspend fun setSpoilerCollapseDefault(value: Boolean) =
        dataStore.edit { it[KEY_SPOILER_COLLAPSE_DEFAULT] = value }

    suspend fun setMutedUsers(values: Set<String>) =
        dataStore.edit { it[KEY_MUTED_USERS] = values.joinToString(",") }

    /** Atomic add/remove inside one edit{} — the read-then-set pattern raced (M-review). */
    suspend fun addMutedUser(uid: String) = dataStore.edit { prefs ->
        val current = prefs[KEY_MUTED_USERS]
            ?.split(',')?.filter(String::isNotBlank)?.toSet().orEmpty()
        prefs[KEY_MUTED_USERS] = (current + uid).joinToString(",")
    }

    suspend fun removeMutedUser(uid: String) = dataStore.edit { prefs ->
        val current = prefs[KEY_MUTED_USERS]
            ?.split(',')?.filter(String::isNotBlank)?.toSet().orEmpty()
        prefs[KEY_MUTED_USERS] = (current - uid).joinToString(",")
    }

    suspend fun setReadingListStatus(value: String?) = dataStore.edit {
        if (value.isNullOrBlank()) it.remove(KEY_READING_LIST_STATUS)
        else it[KEY_READING_LIST_STATUS] = value
    }

    suspend fun setFavoriteGenres(values: List<String>) =
        dataStore.edit { it[KEY_FAVORITE_GENRES] = values.joinToString("\n") }

    suspend fun setShowLibraryPublic(enabled: Boolean) =
        dataStore.edit { it[KEY_SHOW_LIBRARY_PUBLIC] = enabled }

    suspend fun setShowFeaturedShelf(enabled: Boolean) =
        dataStore.edit { it[KEY_SHOW_FEATURED_SHELF] = enabled }

    suspend fun setShowSuggestedShelf(enabled: Boolean) =
        dataStore.edit { it[KEY_SHOW_SUGGESTED_SHELF] = enabled }

    suspend fun setShowTrendingShelf(enabled: Boolean) =
        dataStore.edit { it[KEY_SHOW_TRENDING_SHELF] = enabled }

    suspend fun setHomeShelfOrder(order: List<HomeShelf>) =
        dataStore.edit { it[KEY_HOME_SHELF_ORDER] = order.joinToString(",") { shelf -> shelf.name } }

    suspend fun setLastSourceId(sourceId: String) =
        dataStore.edit { it[KEY_LAST_SOURCE_ID] = sourceId.take(64) }

    /** U-10: local watermark of the newest cloud settings doc applied so far. */
    suspend fun getSettingsAppliedAt(): Long =
        safeData.first()[KEY_SETTINGS_APPLIED_AT] ?: 0L

    suspend fun setSettingsAppliedAt(timestampMs: Long) =
        dataStore.edit { it[KEY_SETTINGS_APPLIED_AT] = timestampMs }

    /** U-10 finish: reader-doc watermark (independent from the user-doc one). */
    suspend fun getSettingsReaderAppliedAt(): Long =
        safeData.first()[KEY_SETTINGS_READER_APPLIED_AT] ?: 0L

    suspend fun setSettingsReaderAppliedAt(timestampMs: Long) =
        dataStore.edit { it[KEY_SETTINGS_READER_APPLIED_AT] = timestampMs }

    suspend fun getSyncTombstones(): List<SyncTombstone> =
        decodeSyncTombstones(safeData.first()[KEY_SYNC_TOMBSTONES])

    suspend fun markSyncTombstone(collection: String, documentId: String, deletedAt: Long = System.currentTimeMillis()) {
        dataStore.edit { prefs ->
            val tombstones = decodeSyncTombstones(prefs[KEY_SYNC_TOMBSTONES]).associateBy { it.key }.toMutableMap()
            val tombstone = SyncTombstone(collection, documentId, deletedAt)
            val existing = tombstones[tombstone.key]
            if (existing == null || existing.deletedAt < deletedAt) tombstones[tombstone.key] = tombstone
            // Bound the blob: keep the 2000 newest (MAX_SYNC_TOMBSTONES), drop
            // anything acknowledged more than 90 days ago. Unbounded growth
            // slowed every sync read.
            val cutoff = System.currentTimeMillis() - TOMBSTONE_TTL_MS
            val pruned = tombstones.values
                .filter { it.deletedAt >= cutoff }
                .sortedByDescending { it.deletedAt }
                .take(MAX_SYNC_TOMBSTONES)
            prefs[KEY_SYNC_TOMBSTONES] = encodeSyncTombstones(pruned)
        }
    }

    suspend fun clearSyncTombstone(collection: String, documentId: String) {
        dataStore.edit { prefs ->
            val key = "$collection|$documentId"
            val remaining = decodeSyncTombstones(prefs[KEY_SYNC_TOMBSTONES]).filterNot { it.key == key }
            if (remaining.isEmpty()) prefs.remove(KEY_SYNC_TOMBSTONES)
            else prefs[KEY_SYNC_TOMBSTONES] = encodeSyncTombstones(remaining)
        }
    }

    /** FS-3: drop all tombstones on account switch (they belong to the old uid). */
    suspend fun clearSyncTombstones() {
        dataStore.edit { prefs -> prefs.remove(KEY_SYNC_TOMBSTONES) }
    }

    /**
     * E-5: record a pending account-switch confirmation (uid pair + time)
     * before FirebaseStartupCoordinator awaits the user's answer, so the
     * prompt survives process death and replays on the next interactive
     * start. Deliberately NOT part of [resetAccountScopedSettings]: the
     * marker must survive until the coordinator clears it on deny or at
     * wipe completion — a wipe-envelope failure must not silently spend it.
     */
    suspend fun persistPendingAccountSwitchConfirmation(
        fromUid: String,
        toUid: String,
        requestedAtMs: Long
    ) {
        dataStore.edit { prefs ->
            prefs[KEY_PENDING_SWITCH_FROM_UID] = fromUid
            prefs[KEY_PENDING_SWITCH_TO_UID] = toUid
            prefs[KEY_PENDING_SWITCH_REQUESTED_AT] = requestedAtMs
        }
    }

    /** E-5: the persisted pending-switch marker, or null when none is recorded. */
    suspend fun getPendingAccountSwitchConfirmation(): PendingAccountSwitchConfirmation? {
        val prefs = safeData.first()
        val fromUid = prefs[KEY_PENDING_SWITCH_FROM_UID]
        val toUid = prefs[KEY_PENDING_SWITCH_TO_UID]
        if (fromUid.isNullOrBlank() || toUid.isNullOrBlank()) return null
        return PendingAccountSwitchConfirmation(
            fromUid = fromUid,
            toUid = toUid,
            requestedAtMs = prefs[KEY_PENDING_SWITCH_REQUESTED_AT] ?: 0L
        )
    }

    /**
     * ACC-01 push-suppression mirror: the uid whose account-switch gate is
     * still pending (set by FirebaseStartupCoordinator's collector from
     * its StateFlow). FirebaseSyncManager refuses push/merge for any OTHER
     * uid while this is present, covering worker/voluntary lanes that run
     * before the interactive gate completes. Null = no gate pending.
     */
    val pendingGateUid: Flow<String?> = safeData.map { it[KEY_PENDING_GATE_UID] }

    suspend fun setPendingGateUid(uid: String?) {
        dataStore.edit { prefs ->
            if (uid.isNullOrBlank()) prefs.remove(KEY_PENDING_GATE_UID)
            else prefs[KEY_PENDING_GATE_UID] = uid
        }
    }

    /** E-5: drop the pending-switch marker (answered, or switch completed). */
    suspend fun clearPendingAccountSwitchConfirmation() {
        dataStore.edit { prefs ->
            prefs.remove(KEY_PENDING_SWITCH_FROM_UID)
            prefs.remove(KEY_PENDING_SWITCH_TO_UID)
            prefs.remove(KEY_PENDING_SWITCH_REQUESTED_AT)
        }
    }

    /**
     * M-1 (account switch): reset every account-scoped setting this store
     * carries, plus all sync watermarks, so the next account cannot inherit
     * the previous account's settings or have its own cloud docs masked by
     * the previous account's `updatedAt` watermarks (E-1).
     *
     * Removed keys are exactly the ones cloud sync writes/reads back
     * (user doc + reader doc — see `FirebaseSyncManager` push/apply lists,
     * read-only reference) minus the device-local keys preserved below, plus
     * `KEY_SYNC_TOMBSTONES` / `KEY_LAST_POSITIONS_PUSH` and both
     * `updatedAt` watermarks. Removing a key restores its documented flow
     * default; the new account's cloud docs then apply on the next pull
     * because both watermarks read back as 0. The pure key list lives in
     * [removeAccountScopedSettings] (top-level, unit-testable) — keep the
     * two in step.
     *
     * Deliberately preserved (device-local, never reset here):
     * `KEY_BIOMETRIC_LOCK` only. Removing the
     * biometric key would materialise its flow default (lock off on a
     * healthy store) for the incoming account. `KEY_SHOW_LIBRARY_PUBLIC` IS
     * removed (ACC-06): it is the previous account's privacy choice and must
     * not carry into the next account — its flow default is now private
     * (false, OVER-11), and an explicit cloud/profile value restores it.
     * `KEY_SECURE_READER` is NOT
     * preserved (Round-3 C L-2): unlike biometric it is a synced
     * user-doc field, and the reset runs before first merge, so the
     * new account's doc restores it before any push. Also preserved
     * by omission: onboarding, download/notification toggles sync never
     * carries, tap actions, `reading_list_status`, `favorite_genres`,
     * `last_source_id`, the home-shelf toggles (`show_*_shelf`) and order
     * (`home_shelf_order`, device-local display prefs sync never carries)
     * and `notif_source_*` toggles (all
     * device-local state, see the remove list).
     *
     * ACC-06: every `cookie_*` key IS removed (it was previously
     * preserved by omission). Site session cookies — including any
     * logged-in source session in plaintext DataStore — belong to the
     * outgoing account and must not survive into the next one.
     *
     * There is no stored fingerprint key to clear: the push fingerprint
     * (`FirebaseSyncManager.lastLocalFingerprint`) is in-memory only and
     * mixes in the uid, so a new account can never collide with the old
     * account's fingerprint. Callers must invoke this inside the
     * account-switch wipe, after the pre-wipe snapshot and before the
     * first pull/push for the new uid.
     */
    suspend fun resetAccountScopedSettings() {
        dataStore.edit { prefs -> prefs.removeAccountScopedSettings() }
        // Keep the synchronous Coil mirror consistent with the reset
        // canonical value (same choke point as setImageCacheLimitMb).
        com.exapps.mangaworld.core.data.ImageCacheLimitStore.writeMb(
            context,
            com.exapps.mangaworld.core.data.ImageCacheLimitStore.DEFAULT_IMAGE_CACHE_MB
        )
    }

    /** FS-5: watermark so position pushes only upload rows changed since last push. */
    suspend fun getLastPositionsPush(): Long =
        safeData.first()[KEY_LAST_POSITIONS_PUSH] ?: 0L

    suspend fun setLastPositionsPush(timestampMs: Long) {
        dataStore.edit { prefs -> prefs[KEY_LAST_POSITIONS_PUSH] = timestampMs }
    }

    suspend fun toggleSource(sourceId: String, enabled: Boolean) = dataStore.edit { prefs ->
        val current = prefs[KEY_ENABLED_SOURCES]?.split(",")?.toMutableSet()
            ?: com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.ALL.toMutableSet()
        if (enabled) current.add(sourceId) else current.remove(sourceId)
        prefs[KEY_ENABLED_SOURCES] = current.joinToString(",")
    }

    suspend fun setEnabledSources(sourceIds: Set<String>) = dataStore.edit { prefs ->
        prefs[KEY_ENABLED_SOURCES] = sourceIds.joinToString(",")
    }

    suspend fun setReaderMode(mode: ReaderMode) =
        dataStore.edit { it[KEY_READER_MODE] = mode.name }

    suspend fun setReaderFitMode(mode: ReaderFitMode) =
        dataStore.edit { it[KEY_READER_FIT_MODE] = mode.name }

    suspend fun setBrightness(v: Float) =
        dataStore.edit { it[KEY_BRIGHTNESS] = v }

    suspend fun setKeepScreen(v: Boolean) =
        dataStore.edit { it[KEY_KEEP_SCREEN] = v }

    suspend fun setShowPageNum(v: Boolean) =
        dataStore.edit { it[KEY_SHOW_PAGE_NUM] = v }

    suspend fun setAutoWebtoon(v: Boolean) =
        dataStore.edit { it[KEY_AUTO_WEBTOON] = v }

    suspend fun setIncognito(v: Boolean) =
        dataStore.edit { it[KEY_INCOGNITO] = v }

    suspend fun setSmartPrefetch(v: Boolean) =
        dataStore.edit { it[KEY_SMART_PREFETCH] = v }

    suspend fun setReaderHaptics(v: Boolean) =
        dataStore.edit { it[KEY_HAPTICS] = v }

    suspend fun setImageFilter(v: ReaderImageFilter) =
        dataStore.edit { it[KEY_IMAGE_FILTER] = v.name }

    suspend fun setAutoOpenNext(v: Boolean) =
        dataStore.edit { it[KEY_AUTO_OPEN_NEXT] = v }

    suspend fun setShowLiveReaders(v: Boolean) =
        dataStore.edit { it[KEY_SHOW_LIVE_READERS] = v }

    suspend fun setShowReactions(v: Boolean) =
        dataStore.edit { it[KEY_SHOW_REACTIONS] = v }

    suspend fun setDualPage(v: Boolean) =
        dataStore.edit { it[KEY_DUAL_PAGE] = v }

    suspend fun setWebtoonStitch(v: Boolean) =
        dataStore.edit { it[KEY_WEBTOON_STITCH] = v }

    suspend fun setPageSpacing(v: Int) =
        dataStore.edit { it[KEY_PAGE_SPACING] = v }

    suspend fun setVolumeButton(v: Boolean) =
        dataStore.edit { it[KEY_VOLUME_BUTTON] = v }

    suspend fun setDoubleTapZoom(v: Boolean) =
        dataStore.edit { it[KEY_DOUBLE_TAP_ZOOM] = v }

    suspend fun setTapActions(left: TapAction, right: TapAction, middle: TapAction) =
        dataStore.edit {
            it[KEY_TAP_LEFT_ACTION] = left.name
            it[KEY_TAP_RIGHT_ACTION] = right.name
            it[KEY_TAP_MIDDLE_ACTION] = middle.name
        }

    private fun decodeSyncTombstones(serialized: String?): List<SyncTombstone> = runCatching {
        val array = JSONArray(serialized ?: "[]")
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { item ->
                SyncTombstone(
                    collection = item.optString("collection"),
                    documentId = item.optString("documentId"),
                    deletedAt = item.optLong("deletedAt")
                ).takeIf { it.collection.isNotBlank() && it.documentId.isNotBlank() && it.deletedAt > 0L }
            }
        }
    }.getOrElse {
        // Corrupt blob previously discarded all tombstones silently (sync
        // correctness). Log loudly; the raw string stays in DataStore for
        // diagnostics instead of being overwritten until the next mark.
        android.util.Log.w("AppPreferences", "Sync tombstones corrupt, starting fresh: ${it.message}")
        emptyList()
    }

    private fun encodeSyncTombstones(tombstones: Collection<SyncTombstone>): String =
        JSONArray().apply {
            tombstones.forEach { tombstone ->
                put(JSONObject().apply {
                    put("collection", tombstone.collection)
                    put("documentId", tombstone.documentId)
                    put("deletedAt", tombstone.deletedAt)
                })
            }
        }.toString()

    fun getCookies(domain: String): Flow<String?> = safeData
        .map { it[cookieKey(domain)] }

    // Session bearer tokens stay in plaintext DataStore ONLY because allowBackup=false
    // keeps them off backups/cloud, and LocalBackupManager never exports cookie_*
    // keys. Revisit EncryptedPreferences if the backup policy ever changes.
    suspend fun saveCookies(domain: String, cookies: String) =
        dataStore.edit { it[cookieKey(domain)] = cookies }

    suspend fun clearCookies(domain: String) =
        dataStore.edit { it.remove(cookieKey(domain)) }

    // Source-specific notification settings (default: enabled)
    fun isSourceNotificationEnabled(sourceId: String): Flow<Boolean> = safeData
        .map { prefs -> prefs[sourceNotificationKey(sourceId)] ?: true }

    suspend fun setSourceNotification(sourceId: String, enabled: Boolean) =
        dataStore.edit { it[sourceNotificationKey(sourceId)] = enabled }
}

/**
 * E-5: a named→named account switch whose destructive wipe is awaiting
 * user confirmation. Persisted by [AppPreferences.persistPendingAccountSwitchConfirmation]
 * so process death while the dialog is up does not lose the prompt; the
 * timestamp is informational (first-asked time) — no expiry is applied.
 */
data class PendingAccountSwitchConfirmation(
    val fromUid: String,
    val toUid: String,
    val requestedAtMs: Long
)

// ─── M-11 uniform DataStore corruption policy ────────────────────────────────
// Top-level (no store instance needed) so the policy is unit-testable without
// a DataStore file: sister stores in core.data apply this exact operator.

/**
 * Emit [emptyPreferences] when the upstream DataStore read fails with an
 * [IOException] — which includes DataStore's `CorruptionException` (it
 * extends `IOException`) — and log the failure through `android.util.Log`,
 * the sink this codebase already uses for corrupt preference blobs
 * (`decodeSyncTombstones`). The log call is `runCatching`-guarded because
 * `android.util.Log` is a throwing stub on plain JVM unit tests (the
 * `ReadingStatsStore.parseMap` pattern). Non-IO failures (programming
 * errors, cancellation) propagate instead of masquerading as empty settings.
 */
internal fun Flow<Preferences>.catchCorruptionToEmpty(tag: String): Flow<Preferences> =
    catch { cause ->
        if (cause is IOException) {
            runCatching {
                android.util.Log.w(tag, "DataStore read failed, emitting empty preferences: ${cause.message}")
            }
            emit(emptyPreferences())
        } else {
            throw cause
        }
    }

/**
 * ACC-11 fail-closed variant: identical to [catchCorruptionToEmpty] except
 * the emitted sentinel enables the biometric lock. A corrupt store must
 * never silently disable a security control (the empty-preferences default
 * for `biometric_lock` is false, which unlocked the app on corruption and
 * kept it unlocked until backgrounding). Trade-off, chosen by the verifier
 * as the smallest fix: a never-enabled user whose store corrupts is locked
 * once and unlocks via the device credential. A healthy store is untouched
 * (absent key still means never-enabled = false).
 */
internal fun Flow<Preferences>.catchCorruptionToBiometricLocked(tag: String): Flow<Preferences> =
    catch { cause ->
        if (cause is IOException) {
            runCatching {
                android.util.Log.w(tag, "DataStore read failed, emitting biometric-locked sentinel: ${cause.message}")
            }
            emit(preferencesOf(AppPreferences.KEY_BIOMETRIC_LOCK to true))
        } else {
            throw cause
        }
    }

// ─── M-1 account-switch reset key list ───────────────────────────────────────
// Top-level on MutablePreferences so the exact removed/preserved key sets are
// unit-testable on the JVM (the DataStore wrapper itself is not).

/**
 * Remove every account-scoped key (synced user/reader settings plus sync
 * watermarks, tombstones and the positions-push watermark). See
 * [AppPreferences.resetAccountScopedSettings] for the full contract and the
 * device-local keys deliberately preserved by omission here.
 */
internal fun MutablePreferences.removeAccountScopedSettings() {
    // ACC-06: site session cookies (cookie_*) are per-account bearer state;
    // none may survive a switch/sign-out reset into the next account.
    asMap().keys.filter { it.name.startsWith("cookie_") }.forEach { remove(it) }
    // Sync watermarks + per-account sync state.
    remove(AppPreferences.KEY_SETTINGS_APPLIED_AT)
    remove(AppPreferences.KEY_SETTINGS_READER_APPLIED_AT)
    remove(AppPreferences.KEY_LAST_POSITIONS_PUSH)
    remove(AppPreferences.KEY_SYNC_TOMBSTONES)
    // User-doc settings carried by cloud sync. Round-3 C L-2:
    // secureReaderEnabled IS a synced user-doc field (unlike the
    // genuinely device-local biometric flag, which sync never carries),
    // so it is removed here with the rest — the reset runs before the
    // first merge, so the new account's own doc restores its value
    // before anything pushes; preserving it would let the old account's
    // value be first-pushed into the new account's doc.
    remove(AppPreferences.KEY_SECURE_READER)
    remove(AppPreferences.KEY_THEME)
    remove(AppPreferences.KEY_ENABLED_SOURCES)
    remove(AppPreferences.KEY_DYNAMIC_COLORS)
    // Theme customisation resets with the theme keys above (the incoming
    // account's own cloud doc restores its values before any push):
    // (dark_core / no custom accent / DEFAULT shape / STANDARD density).
    remove(AppPreferences.KEY_THEME_PRESET)
    remove(AppPreferences.KEY_CUSTOM_ACCENT)
    remove(AppPreferences.KEY_THEME_SHAPE)
    remove(AppPreferences.KEY_THEME_DENSITY)
    remove(AppPreferences.KEY_NOTIFICATION_MODE)
    remove(AppPreferences.KEY_AUTO_CLEANUP)
    remove(AppPreferences.KEY_CLEANUP_HOURS)
    remove(AppPreferences.KEY_IMAGE_CACHE_LIMIT_MB)
    remove(AppPreferences.KEY_CONTENT_BLACKLIST)
    remove(AppPreferences.KEY_SPOILER_COLLAPSE_DEFAULT)
    remove(AppPreferences.KEY_MUTED_USERS)
    // ACC-06: the public-library flag is the outgoing account's privacy
    // choice; removing it restores the private flow default for the next
    // account instead of inheriting the previous account's exposure.
    remove(AppPreferences.KEY_SHOW_LIBRARY_PUBLIC)
    // Reader-doc settings carried by cloud sync. Tap actions are not in the
    // reader doc the sync layer writes, so they stay device-local.
    remove(AppPreferences.KEY_READER_MODE)
    remove(AppPreferences.KEY_READER_FIT_MODE)
    remove(AppPreferences.KEY_BRIGHTNESS)
    remove(AppPreferences.KEY_PAGE_SPACING)
    remove(AppPreferences.KEY_KEEP_SCREEN)
    remove(AppPreferences.KEY_SHOW_PAGE_NUM)
    remove(AppPreferences.KEY_AUTO_WEBTOON)
    remove(AppPreferences.KEY_INCOGNITO)
    remove(AppPreferences.KEY_SMART_PREFETCH)
    remove(AppPreferences.KEY_HAPTICS)
    remove(AppPreferences.KEY_IMAGE_FILTER)
    remove(AppPreferences.KEY_AUTO_OPEN_NEXT)
    remove(AppPreferences.KEY_SHOW_LIVE_READERS)
    remove(AppPreferences.KEY_SHOW_REACTIONS)
    remove(AppPreferences.KEY_DUAL_PAGE)
    remove(AppPreferences.KEY_WEBTOON_STITCH)
    remove(AppPreferences.KEY_VOLUME_BUTTON)
    remove(AppPreferences.KEY_DOUBLE_TAP_ZOOM)
}
