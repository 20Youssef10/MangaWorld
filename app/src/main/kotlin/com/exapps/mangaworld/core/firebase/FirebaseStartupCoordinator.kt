package com.exapps.mangaworld.core.firebase

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.exapps.mangaworld.core.data.CacheManager
import com.exapps.mangaworld.core.data.NotificationCenterStore
import com.exapps.mangaworld.core.data.ReadingGoalsStore
import com.exapps.mangaworld.core.data.BookmarkManager
import com.exapps.mangaworld.core.data.CollectionManager
import com.exapps.mangaworld.core.data.LocalBackupManager
import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.core.data.SuggestionsManager
import com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox
import com.exapps.mangaworld.core.data.download.DownloadStorage
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReaderAnnotationDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import com.exapps.mangaworld.core.util.suspendRunCatching
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FirebaseStartupCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val remoteConfigManager: FirebaseRemoteConfigManager,
    private val sessionManager: FirebaseSessionManager,
    private val syncManager: FirebaseSyncManager,
    private val favoriteDao: FavoriteDao,
    private val historyDao: ReadingHistoryDao,
    private val readerAnnotationDao: ReaderAnnotationDao,
    private val readChapterDao: ReadChapterDao,
    private val progressDao: ReadingProgressDao,
    // M-1a/b: transaction boundary for the wipe + DL download contracts.
    // DatabaseModule already provides both as @Singleton (no new binding).
    private val database: MangaDatabase,
    private val downloadTaskDao: DownloadTaskDao,
    private val prefs: AppPreferences,
    private val topicManager: FirebaseTopicManager,
    private val messagingRegistrar: FirebaseMessagingRegistrar,
    private val userInsightsCoordinator: FirebaseUserInsightsCoordinator,
    private val notificationPolicyManager: NotificationPolicyManager,
    private val telemetry: FirebaseTelemetry,
    private val backupManager: LocalBackupManager,
    private val readingStatsStore: ReadingStatsStore,
    private val readingGoalsStore: ReadingGoalsStore,
    private val collectionManager: CollectionManager,
    private val bookmarkManager: BookmarkManager,
    // ACC-07/16 + NET-08 wipe-envelope stores (post-commit, idempotent).
    private val suggestionsManager: SuggestionsManager,
    private val communityWriteOutbox: CommunityWriteOutbox,
    private val cacheManager: CacheManager
) {
    /**
     * U-09/E-5: confirmation gate for a named→named switch when the local
     * library is non-empty. The callback must return true to proceed with
     * the wipe. Production wiring (Round-2 M-1): MainActivity installs
     * [awaitAccountSwitchConfirmation] in onCreate, which publishes
     * [pendingAccountSwitchConfirmation] for its Compose dialog and
     * suspends until the user answers; the bridge lives here so Activity
     * recreation re-renders the same pending request. Null (no UI host
     * armed — ACC-09) DEFERS the destructive wipe: the marker is persisted
     * and [handleAccountSwitch] returns false (no snapshot, no wipe, no
     * merge/push), and [replayPendingAccountSwitchIfAny] re-drives the
     * gate on the next interactive start. When a UI host is armed, the
     * pending request is additionally persisted via [AppPreferences]
     * before awaiting, so process death mid-dialog replays the prompt on
     * the next interactive start (see
     * [preparePendingAccountSwitchConfirmation]).
     */
    @Volatile
    var onAccountSwitchRequiresConfirmation: (suspend () -> Boolean)? = null

    /**
     * E-5 bridge state for the MainActivity confirmation dialog: non-null
     * only while [awaitAccountSwitchConfirmation] is suspended awaiting
     * the user's answer. The UI host resolves it via
     * [resolveAccountSwitchConfirmation].
     */
    val pendingAccountSwitchConfirmation =
        MutableStateFlow<CompletableDeferred<Boolean>?>(null)

    // ─── ACC-01 in-session gate state ─────────────────────────────────────
    // Serializes initialize() against the authState collector so a sign-in
    // landing mid-startup cannot merge/push ahead of the gate. Held across
    // the confirmation await by design: later transitions queue behind the
    // one decision that matters, and [handleAuthTransition] dedupes repeats.
    private val gateMutex = Mutex()

    /**
     * The OUTGOING uid whose account gate has not yet passed this process
     * (ACC-01): while a named→named switch is awaiting confirmation,
     * headless-deferred, declined, or a named uid has signed out, this
     * holds the PREVIOUS account's uid — never the incoming one. Parking
     * the incoming uid would unblock exactly the lanes it must freeze
     * (`gateBlocks(outgoing, incoming)` is true; `gateBlocks(incoming,
     * incoming)` is false), letting the frozen previous Room upload into
     * the new cloud tree. Non-null = external sync lanes for any other
     * uid stay suppressed until the gate passes (cleared only on a passed
     * gate, `initialize` named-arrival and the non-switch path); the next
     * named arrival is judged against the RETAINED identity flags (same
     * uid merges, a different named uid snapshots+wipes first).
     */
    private val _pendingGateUid = MutableStateFlow<String?>(null)
    val pendingGateUid: StateFlow<String?> = _pendingGateUid.asStateFlow()

    /** Uid the gate last passed for this process (dedupe for authState). */
    @Volatile
    private var gatedUid: String? = null

    /** Last authState identity this coordinator has acted on. */
    @Volatile
    private var lastSeenUid: String? = null

    @Volatile
    private var lastSeenAnonymous: Boolean = true

    /**
     * ACC-01: drive the cold-start gate from live auth changes for the whole
     * process lifetime. Started once from `MangaWorldApp` in application
     * scope; never returns normally (collection is infinite), so callers
     * launch it fire-and-forget.
     */
    suspend fun collectAuthState() {
        // Persisted mirror for sync-lane push suppression (ACC-01):
        // FirebaseSyncManager/worker lanes read AppPreferences, not this
        // in-memory flow, and must stay blocked across process restarts
        // until the gate completes and clears the flow.
        coroutineScope {
            async {
                _pendingGateUid.collect { gated ->
                    suspendRunCatching { prefs.setPendingGateUid(gated) }
                }
            }
            sessionManager.authState.collect { user ->
                handleAuthTransition(
                    uid = user?.uid,
                    anonymous = user?.isAnonymous ?: true
                )
            }
        }
    }

    /**
     * ACC-09 replay: when a persisted pending-switch marker exists and the
     * current session is exactly its `toUid`, re-drive the transition so
     * the (now armed) UI host renders the same
     * [pendingAccountSwitchConfirmation] flow. Called from
     * `MangaWorldApp` on Activity start; a no-op when nothing is pending
     * or the session has moved on.
     */
    suspend fun replayPendingAccountSwitchIfAny() {
        val marker = suspendRunCatching { prefs.getPendingAccountSwitchConfirmation() }
            .getOrNull() ?: return
        val user = sessionManager.currentUser() ?: return
        if (user.uid != marker.toUid || user.isAnonymous) return
        handleAuthTransition(uid = user.uid, anonymous = false)
    }

    /**
     * One auth identity transition (pure seam over
     * [collectAuthState]'s FirebaseUser mapping, unit-tested directly):
     *
     * - named → null/anonymous (sign-out): account-scoped store resets run
     *   and the named identity is RETAINED in the persisted flags (never
     *   advanced to the guest uid — that permanent overwrite disabled the
     *   gate forever). The Room library is retained-frozen: no wipe here,
     *   because the NEXT named arrival decides — same uid merges normally,
     *   a different named uid goes through snapshot+wipe first.
     * - arrival of a named uid: the existing [handleAccountSwitch] gate
     *   runs under [gateMutex] BEFORE any merge/push for that uid, and
     *   only a passed gate clears [pendingGateUid] and merges.
     * - guest → named / same uid: non-switch paths inside
     *   [handleAccountSwitch] merge as before (guest library migrates).
     *
     * Never throws into the collector: failures are logged/breadcrumbed
     * and surface as a still-pending gate, retried on the next emission.
     */
    internal suspend fun handleAuthTransition(uid: String?, anonymous: Boolean) {
        val unchanged = uid == lastSeenUid && (anonymous || uid == null) == lastSeenAnonymous &&
            // A null uid has no anonymous flag; treat null as anonymous-seen.
            (uid == null || anonymous == lastSeenAnonymous)
        if (unchanged && (uid == null || uid == gatedUid)) return

        if (uid == null || anonymous) {
            val previousNamedUid = lastSeenUid?.takeIf { lastSeenUid != null && !lastSeenAnonymous }
            lastSeenUid = uid
            lastSeenAnonymous = true
            if (previousNamedUid != null) {
                handleSignedOut(previousNamedUid)
            }
            return
        }

        lastSeenUid = uid
        lastSeenAnonymous = false
        if (uid == gatedUid && _pendingGateUid.value == null) return
        val passed = gateMutex.withLock {
            if (uid == gatedUid && _pendingGateUid.value == null) {
                true
            } else {
                val ok = suspendRunCatching { handleAccountSwitch(uid) }.getOrElse { throwable ->
                    logW("authState gate threw, staying pending (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}", throwable)
                    telemetry.crashlyticsLog("account_switch_gate_threw error=${throwable.javaClass.simpleName}")
                    false
                }
                if (ok) {
                    _pendingGateUid.value = null
                    gatedUid = uid
                    mergeAndPushForUid(uid)
                } else {
                    // ACC-01: stay parked on the OUTGOING uid (retained
                    // identity), never the incoming one — parking the
                    // incoming uid would unfreeze this uid's push lanes
                    // over the previous account's retained Room.
                    _pendingGateUid.value = outgoingUidForPendingGate(uid)
                }
                ok
            }
        }
        if (!passed) {
            logW("authState transition held pending gate (uid ${uid.take(4)}…)")
        }
    }

    /**
     * Sign-out lane (ACC-01): run the account-scoped store resets and park
     * the gate on the outgoing named uid. Deliberately NO Room wipe and NO
     * identity-flag advance — the retained flags are what let a same-account
     * re-login merge normally while a different named uid still gates.
     */
    internal suspend fun handleSignedOut(previousNamedUid: String) {
        _pendingGateUid.value = previousNamedUid
        if (gatedUid == previousNamedUid) gatedUid = null
        suspendRunCatching { resetAccountScopedStores() }
            .onFailure { throwable ->
                logW("sign-out store reset failed; pending gate retained (uid ${previousNamedUid.take(4)}…): ${throwable.javaClass.simpleName}", throwable)
                telemetry.crashlyticsLog("account_signout_reset_failed error=${throwable.javaClass.simpleName}")
            }
    }

    /**
     * ACC-01: the outgoing uid an unpassed gate must park on. Authoritative
     * source is the RETAINED identity flag (`KEY_LAST_UID` — advanced only
     * on a passed gate / non-switch arrival, so on any failed switch it
     * still names the previous account); fall back to the currently parked
     * uid (sign-out lane), then — degenerate same-uid failure only — the
     * incoming uid itself.
     */
    private fun outgoingUidForPendingGate(incomingUid: String): String {
        val retainedUid = prefsStore.getString(KEY_LAST_UID, null)
        if (!retainedUid.isNullOrBlank() && retainedUid != incomingUid) return retainedUid
        val parkedUid = _pendingGateUid.value
        if (!parkedUid.isNullOrBlank() && parkedUid != incomingUid) return parkedUid
        return retainedUid?.takeIf { it.isNotBlank() } ?: parkedUid ?: incomingUid
    }

    /**
     * The post-commit store envelope shared by the switch wipe and the
     * sign-out reset: synced settings + cookies (ACC-06), reading totals
     * (ACC-08), in-memory sync watermarks, notification centre +
     * suggestions + saved filters + community outbox (ACC-07), muted
     * manga / chapter baselines / suggestion prefs (ACC-16), the session
     * row, and the HTTP cache (NET-08). Idempotent; callers wrap it so a
     * failure aborts before identity flags advance (wipe) or is logged
     * with the gate left pending (sign-out).
     */
    private suspend fun resetAccountScopedStores() {
        prefs.resetAccountScopedSettings()
        readingStatsStore.resetAccountStats()
        syncManager.resetAccountScopedState()
        NotificationCenterStore.clear(context)
        suggestionsManager.clear()
        clearSavedFilters()
        clearCommunityOutbox()
        clearAccountNotificationState()
        cacheManager.clearHttpCache()
    }

    /** ACC-07: SavedFiltersManager has no bulk clear; remove its `__pf_` keys directly. */
    private fun clearSavedFilters() {
        runCatching {
            val saved = context.getSharedPreferences("saved_filters", Context.MODE_PRIVATE)
            val editor = saved.edit()
            saved.all.keys.filter { it.startsWith(SAVED_FILTER_PREFIX) }.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    /**
     * ACC-07: pending community writes belong to the outgoing uid — drop
     * them through the outbox itself. Terminal-failure diagnostics stay
     * (keyed by write id, no uid, no delivery consequence).
     */
    private suspend fun clearCommunityOutbox() {
        communityWriteOutbox.pending().forEach { write ->
            communityWriteOutbox.remove(write.id)
        }
    }

    /**
     * ACC-16 (+ the ACC-07 session row): clear the three notification
     * SharedPreferences files' account keys directly — muted manga,
     * `max_chapter_*` baselines, and the whole suggestion-pref file
     * (its only key is the last-suggestion timestamp). Device-local keys
     * in `notification_prefs` (app-start/inactivity stamps) are kept.
     */
    private fun clearAccountNotificationState() {
        runCatching {
            context.getSharedPreferences("notification_prefs", Context.MODE_PRIVATE)
                .edit().remove("muted_manga").apply()
        }
        runCatching {
            val chapterPrefs = context.getSharedPreferences("chapter_update_prefs", Context.MODE_PRIVATE)
            val editor = chapterPrefs.edit()
            chapterPrefs.all.keys
                .filter { it.startsWith("max_chapter_") }
                .forEach { editor.remove(it) }
            editor.apply()
        }
        runCatching {
            context.getSharedPreferences("suggestion_notification_prefs", Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
        runCatching {
            context.getSharedPreferences("security_prefs", Context.MODE_PRIVATE)
                .edit().remove("session_id").apply()
        }
    }

    /**
     * E-5: suspend until the user answers the account-switch confirmation
     * dialog (true = wipe, false = abort with flags unchanged). Install
     * as [onAccountSwitchRequiresConfirmation] from the UI host.
     */
    suspend fun awaitAccountSwitchConfirmation(): Boolean {
        // Reuse a replayed deferred when preparePendingAccountSwitchConfirmation
        // already published one for this switch (process-death replay); the
        // dialog may even have been answered before this await began.
        val deferred = pendingAccountSwitchConfirmation.value
            ?: CompletableDeferred<Boolean>().also { pendingAccountSwitchConfirmation.value = it }
        val confirmed = deferred.await()
        if (!confirmed) {
            // Denied: the question is answered and no wipe will run, so the
            // persisted marker is spent (re-asked — and re-persisted — on a
            // later launch). A confirm is deliberately NOT cleared here:
            // the marker must survive until wipe completion, so death
            // between confirm and wipe-complete still replays the prompt.
            // Cancellation/process death never reach this line either way.
            clearPendingAccountSwitchMarker()
        }
        return confirmed
    }

    /** E-5: answer the pending confirmation (UI host buttons). No-op when nothing is pending. */
    fun resolveAccountSwitchConfirmation(confirmed: Boolean) {
        val deferred = pendingAccountSwitchConfirmation.value ?: return
        pendingAccountSwitchConfirmation.value = null
        deferred.complete(confirmed)
    }

    /**
     * E-5 persistence: make a named→named confirmation survive process
     * death. Reads the persisted marker:
     * - it already names exactly this switch → keep it (original
     *   timestamp preserved) and, when a UI host is armed ([publish]),
     *   re-publish a fresh deferred on [pendingAccountSwitchConfirmation]
     *   so the dialog renders on this launch and
     *   [awaitAccountSwitchConfirmation] reuses that same deferred;
     * - no matching marker → persist one now, before any await. A marker
     *   naming a different pair is overwritten, never replayed. A persist
     *   failure only loses the cross-process replay (the in-memory gate
     *   still applies this process) and never blocks the switch.
     *
     * Publishing is gated on a UI host being armed: on the headless path
     * nobody could answer, so no dialog-shaped state is published and the
     * caller DEFERs (ACC-09) — the marker persists for interactive replay
     * and is cleared only when the switch actually completes (or is
     * denied, via [awaitAccountSwitchConfirmation]).
     */
    private suspend fun preparePendingAccountSwitchConfirmation(
        fromUid: String,
        toUid: String,
        publish: Boolean
    ) {
        val marker = suspendRunCatching { prefs.getPendingAccountSwitchConfirmation() }.getOrNull()
        if (marker != null && marker.fromUid == fromUid && marker.toUid == toUid) {
            if (publish && pendingAccountSwitchConfirmation.value == null) {
                pendingAccountSwitchConfirmation.value = CompletableDeferred()
            }
            return
        }
        suspendRunCatching {
            prefs.persistPendingAccountSwitchConfirmation(fromUid, toUid, System.currentTimeMillis())
        }.onFailure { throwable ->
            logW("pending-switch marker persist failed; confirmation stays in-memory only this process (switch ${fromUid.take(4)}…): ${throwable.javaClass.simpleName}")
        }
    }

    /**
     * E-5 persistence: drop the published deferred and the persisted
     * marker. Fail-safe — a clear failure is logged and swallowed; a
     * surviving stale marker can never replay for a different uid pair
     * (prepare matches the exact pair) and is overwritten by the next
     * switch, so it never blocks or re-prompts spuriously.
     */
    private suspend fun clearPendingAccountSwitchMarker() {
        pendingAccountSwitchConfirmation.value = null
        suspendRunCatching { prefs.clearPendingAccountSwitchConfirmation() }
            .onFailure { throwable ->
                logW("pending-switch marker clear failed; stale marker is inert: ${throwable.javaClass.simpleName}")
            }
    }
    private val prefsStore by lazy {
        context.getSharedPreferences("firebase_startup_prefs", Context.MODE_PRIVATE)
    }

    suspend fun initialize() {
        val uid = sessionManager.ensureFirebaseSession()
        telemetry.setCrashlyticsUserId(uid)

        // Run independent operations in parallel to reduce cold-start latency
        coroutineScope {
            val insightsJob = async { userInsightsCoordinator.start() }
            val configJob = async { remoteConfigManager.refresh() }
            val tokenJob = async { suspendRunCatching { messagingRegistrar.syncCurrentToken() } }
            insightsJob.await()
            configJob.await()
            tokenJob.await()
        }

        if (uid != null) {
            // Record the identity this process booted with so the authState
            // collector can dedupe its first emission against this gate run.
            lastSeenUid = uid
            lastSeenAnonymous = sessionManager.currentUser()?.isAnonymous ?: true
            // FS-3/ACC-01: isolate accounts — a named→named switch wipes the
            // previous account's library before anything can push it into
            // the new tree. Gate + merge/push run under gateMutex so a live
            // authState transition cannot interleave a merge ahead of this
            // gate (and vice versa). A failed/aborted/deferred wipe (U-09,
            // ACC-09) aborts initialize before merge/push — merging or
            // pushing a stale library would contaminate the new uid. The
            // next launch (or the interactive replay) retries with flags
            // still on the old uid/bytes.
            val passed = gateMutex.withLock {
                val ok = handleAccountSwitch(uid)
                if (ok) {
                    // Only a NAMED arrival passes/clears the gate. A guest
                    // arrival parks pendingGateUid on the retained named uid
                    // (handleAccountSwitch) — clearing it here would silently
                    // unfreeze the previous library for the next arrival.
                    val namedArrival =
                        sessionManager.currentUser()?.takeIf { !it.isAnonymous }?.uid == uid
                    if (namedArrival) _pendingGateUid.value = null
                    gatedUid = uid
                    mergeAndPushForUid(uid)
                }
                ok
            }
            if (!passed) return
        } else {
            lastSeenUid = null
            lastSeenAnonymous = true
        }

        suspendRunCatching {
            // Bounded concurrency: N serial subscribeToTopic round-trips stall
            // cold start with 100+ favorites. Failures stay logged in the manager.
            val favorites = favoriteDao.getFavoritesList()
            coroutineScope {
                favorites.chunked(10).forEach { chunk ->
                    chunk.map { fav ->
                        async { topicManager.subscribeToManga(fav.mangaId) }
                    }.awaitAll()
                }
            }
        }
        suspendRunCatching { notificationPolicyManager.checkAndSendReminders() }
    }

    /**
     * Merge-then-push for a uid whose gate has PASSED (shared by
     * [initialize] and the authState lane; caller holds [gateMutex]).
     * All sync flags are per-UID — a new account gets its own first merge
     * and its own push throttle instead of inheriting the old one.
     */
    private suspend fun mergeAndPushForUid(uid: String) {
        val pushKey = "last_push_sync_$uid"
        val mergeKey = "initial_merge_done_$uid"

        // Item 6: first launch with a session pulls remote state once, so
        // history/favorites appear on a second device without a manual restore.
        // Merge (never overwrite) + tombstones make this safe in both directions.
        // Fresh UIDs merge BEFORE any push so the first push can't upload a
        // stranger's library over the new account's cloud (FS-3).
        // U-10: gate the first forced push on merge success (below) — a
        // fresh/wiped device with a failed merge never uploads stale
        // settings over the cloud truth.
        val mergeJustSucceeded = !prefsStore.getBoolean(mergeKey, false) &&
            suspendRunCatching { syncManager.mergeRemoteSnapshot() }.isSuccess
        if (mergeJustSucceeded) {
            prefsStore.edit().putBoolean(mergeKey, true).apply()
        }
        val merged = prefsStore.getBoolean(mergeKey, false) || mergeJustSucceeded

        // Throttle full sync to once per hour to avoid redundant Firestore writes on every app launch
        val lastSync = prefsStore.getLong(pushKey, 0L)
        val now = System.currentTimeMillis()
        if (merged && now - lastSync > 3_600_000L) { // 1 hour
            // Stamp only on success (#26): stamping a failed push would
            // suppress the retry until the next hour window.
            // U-13: cancellation-aware — a cancelled push must abort startup
            // instead of being reported as "push failed" and letting the
            // coordinator continue into the topic/reminder lanes.
            if (suspendRunCatching { syncManager.pushLocalSnapshot(force = true) }.isSuccess) {
                prefsStore.edit().putLong(pushKey, now).apply()
            }
        }
    }

    /**
     * FS-3: detect account switches. Only a named→different-named transition
     * wipes the local library — guest→named migrates the guest library
     * (merge + push). A named→anonymous/null arrival RETAINS the named
     * identity flags (ACC-01): advancing them to the guest uid permanently
     * disabled this gate, because no later named arrival could ever look
     * like a switch. Retention is what lets a same-account re-login merge
     * normally while a different named uid still gates; the Room library
     * stays frozen (not wiped) until that next named arrival decides.
     *
     * U-09: the KEY_LAST_UID/KEY_LAST_NAMED flags advance only after a
     * successful wipe (or on a non-switch path). On wipe/snapshot/confirm
     * failure this returns false without writing flags, so the next
     * initialize() call still sees the old uid/bytes and retries the full
     * gate → snapshot → wipe. There is deliberately no
     * `if (lastUid == uid) return` early-exit: it would return before the
     * retry condition is evaluated and must never treat a failed wipe as
     * switched — the unchanged-flag re-evaluation is the retry.
     *
     * @return true when initialize() may proceed to merge/push, false to abort.
     */
    private suspend fun handleAccountSwitch(uid: String): Boolean {
        val lastUid = prefsStore.getString(KEY_LAST_UID, null)
        val lastNamed = prefsStore.getBoolean(KEY_LAST_NAMED, false)
        val named = sessionManager.currentUser()?.takeIf { !it.isAnonymous }?.uid == uid
        val isNamedSwitch = lastUid != null && lastUid != uid && lastNamed && named
        if (!isNamedSwitch) {
            if (!named && lastNamed && lastUid != null && lastUid != uid) {
                // ACC-01: named → guest arrival. RETAIN the named identity
                // (do not advance flags to the guest uid): advancing here
                // was the permanent gate-disablement the verifier proved —
                // lastNamed flipped false and no later named arrival could
                // ever be a switch again. The library stays frozen in Room
                // and the gate parks on the retained uid until the next
                // named arrival decides (same uid merges, different gates).
                // Returning true lets a guest cold start continue; guest
                // merge/push lanes are namedUid()-gated no-ops by design.
                _pendingGateUid.value = lastUid
                logW("named→guest arrival; retaining named identity pending gate (uid ${lastUid.take(4)}…)")
                return true
            }
            // Same uid, first launch, or guest→named: keep the library,
            // advance identity flags, and clear any retained pending gate
            // (same-account re-login after sign-out lands here — merge,
            // never wipe).
            prefsStore.edit()
                .putString(KEY_LAST_UID, uid)
                .putBoolean(KEY_LAST_NAMED, named)
                .apply()
            if (named) _pendingGateUid.value = null
            return true
        }

        // ACC-01: park on the OUTGOING uid for the whole named-switch
        // handling — every failure return below (decline, deferral,
        // snapshot/capture failure, wipe failure) then leaves external
        // lanes frozen for the incoming uid. Cleared only when this
        // switch passes (callers clear on ok / the non-switch path above).
        // lastUid is non-null here by construction (isNamedSwitch).
        _pendingGateUid.value = lastUid ?: uid

        // Non-empty library requires confirmation + a pre-wipe snapshot.
        // A read failure is treated as non-empty so we snapshot/confirm rather
        // than wiping blind. Cancellation rethrows via the helper.
        val nonEmpty = suspendRunCatching { backupManager.hasLocalLibraryData() }
            .getOrElse { throwable ->
                logW("hasLocalLibraryData failed, assuming non-empty (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}")
                true
            }
        if (nonEmpty) {
            val gate = onAccountSwitchRequiresConfirmation
            // E-5 persistence: record (or replay) the pending-switch marker
            // BEFORE any confirmation await, so process death while the
            // dialog is up does not lose the prompt. Publish only when a
            // UI host is armed.
            preparePendingAccountSwitchConfirmation(lastUid, uid, publish = gate != null)
            // ACC-01: park the OUTGOING uid pre-await (never the incoming
            // uid — that unblocked the incoming account's lanes over the
            // frozen previous Room while the dialog was up / after a deny).
            _pendingGateUid.value = lastUid ?: uid
            if (gate == null) {
                // ACC-09: headless deferral. No UI host can answer, so the
                // destructive wipe does NOT proceed (the old null fallback
                // snapshot+wiped immediately and cleared the marker, so no
                // prompt ever replayed). Abort before snapshot/wipe/
                // merge/push with flags unchanged and the marker persisted;
                // replayPendingAccountSwitchIfAny re-drives this gate on
                // the next interactive start through the same pending flow.
                // ACC-01: stay parked on the OUTGOING uid while deferred —
                // the incoming account's lanes must remain frozen in this
                // headless process too (worker merge/push included).
                _pendingGateUid.value = lastUid ?: uid
                logW("account-switch deferred: no UI host armed, marker persisted for replay (switch ${uid.take(4)}…)")
                telemetry.crashlyticsLog("account_switch_deferred_headless")
                return false
            }
            val confirmed = suspendRunCatching { gate() }.getOrElse { throwable ->
                logW("account-switch confirmation threw, aborting wipe (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}")
                telemetry.crashlyticsLog("account_switch_confirm_failed error=${throwable.javaClass.simpleName}")
                false
            }
            if (!confirmed) {
                // ACC-01: declined — the user remains signed in as the
                // incoming account in Auth and Room still holds the
                // previous account's frozen library. Stay parked on the
                // OUTGOING uid so every external lane for the incoming
                // uid remains gateBlocks-frozen (no upload of the frozen
                // Room into the new cloud tree) until a later launch /
                // replay passes the gate. Flags unchanged (U-09).
                _pendingGateUid.value = lastUid ?: uid
                logW("account-switch wipe declined by user, flags unchanged (switch ${uid.take(4)}…)")
                return false
            }
            val snapResult = suspendRunCatching { backupManager.exportAccountSwitchSnapshot() }
            if (snapResult.getOrNull() == null) {
                val reason = snapResult.exceptionOrNull()?.message ?: "snapshot returned null"
                logW("pre-wipe snapshot failed, aborting wipe, flags unchanged: $reason")
                telemetry.crashlyticsLog("account_switch_snapshot_failed error=$reason")
                return false
            }
        }

        // M-1b: capture the on-disk download directories BEFORE any DB
        // row is deleted — after the wipe the rows that named them are
        // gone. Capture failure aborts like a snapshot failure (flags
        // unchanged, retry next launch) rather than wiping the DB and
        // stranding the previous account's files. A null external-files
        // dir (no external volume) means no download dirs exist to capture.
        val downloadsRoot = context.getExternalFilesDir(null)?.let { File(it, "downloads") }
        // Round-3 B-F3: mangaDirectories returns null for an existing but
        // unreadable root (listFiles() == null) — that must abort here,
        // BEFORE the DB transaction, not enumerate as empty. requireNotNull
        // turns it into the same capture failure the abort branch below
        // already handles. A missing root still enumerates empty.
        val downloadDirs = suspendRunCatching {
            downloadsRoot?.let { requireNotNull(DownloadStorage.mangaDirectories(it)) { "unreadable downloads root" } }
                ?: emptyList()
        }.getOrNull()
        if (downloadDirs == null) {
            logW("download-dir capture failed, aborting wipe, flags unchanged (switch ${uid.take(4)}…)")
            telemetry.crashlyticsLog("account_switch_download_capture_failed")
            return false
        }

        // Pending-delete tracking: persist every captured directory
        // BEFORE the wipe transaction and BEFORE any delete attempt,
        // clearing each entry only after its directory is confirmed
        // gone (below). A crash anywhere in the wipe→delete window
        // then loses at worst an entry for an already-deleted
        // directory (the boot lane sees it missing and clears it),
        // never a stranded previous-account directory with no record.
        // Recording only the failures AFTER the attempts would lose
        // exactly the not-yet-attempted remainder on a mid-loop death.
        // Early recording is safe even when the transaction below
        // fails and rolls back: the boot lane's DB-reference guard
        // de-lists entries for directories the (still-current) account
        // rows reference, deleting nothing. DB-07 (A2 contract):
        // recordPendingDeletes returns false when the store could not be
        // persisted — that now ABORTS the wipe before the Room
        // transaction (flags unadvanced, gate stays parked on the
        // outgoing uid), mirroring the capture-abort ordering above:
        // without the durable pending record, a crash after the DB wipe
        // would strand previous-account directories with no boot-lane
        // tracking (the metadata-inference lane alone no longer covers
        // the empty-table case).
        val pendingStoreFile = downloadsRoot?.let {
            DownloadStorage.pendingDeleteStoreFile(context.filesDir)
        }
        if (pendingStoreFile != null && downloadsRoot != null && downloadDirs.isNotEmpty()) {
            val capturedAtMillis = System.currentTimeMillis()
            val recorded = suspendRunCatching {
                DownloadStorage.recordPendingDeletes(
                    pendingStoreFile,
                    downloadsRoot,
                    downloadDirs.map { dir ->
                        // DB-07: stamp the capture with the directory's
                        // sidecar owner when present, else the outgoing
                        // uid — the boot lane skips deletion on a positive
                        // owner mismatch (a same-session re-download
                        // restamps the directory for the new account).
                        DownloadStorage.PendingDeleteEntry(
                            capturedAtMillis,
                            dir.name,
                            // A sidecar read failure must never lose the
                            // pending record itself — fall back to lastUid.
                            runCatching { DownloadStorage.readOwnerUid(dir) }.getOrNull() ?: lastUid
                        )
                    }
                )
            }.getOrNull()
            if (recorded != true) {
                logW("pending-delete record not persisted, aborting wipe before DB transaction, flags unchanged (switch ${uid.take(4)}…)")
                telemetry.crashlyticsLog("account_switch_pending_record_failed error=not_persisted")
                return false
            }
        }

        val wipe = suspendRunCatching {
            // M-1a (C-F2): the Room half is ONE transaction — a failure
            // anywhere inside rolls every table back whole (downloads
            // included, M-1b) instead of leaving a half-wiped library
            // that the retry would then push under the new uid. The
            // DataStore/SharedPreferences stores below cannot join a
            // Room transaction; they run after the commit in this same
            // envelope, idempotent and retry-safe exactly as before, so
            // any failure still aborts before the identity flags advance.
            database.withTransaction {
                favoriteDao.clearAll()
                historyDao.clearAll()
                readerAnnotationDao.clearAll()
                readChapterDao.clearAll()
                progressDao.clearAll()
                // M-1b (B-M4): download rows (tasks + batches +
                // downloaded-manga) go with the library, in the same
                // transaction. The three abstract deletes are called
                // directly (Round-3 D-1/B-F1): the plain
                // deleteAllDownloads() helper is NOT transactional
                // standalone, and a nested @Transaction inside this
                // ambient transaction is unverified on Room 2.6.1.
                downloadTaskDao.deleteAllTasks()
                downloadTaskDao.deleteAllBatches()
                downloadTaskDao.deleteAllDownloadedManga()
            }
            // U-09 extended wipe (user-curated local state). These stores
            // have no bulk-clear API, so each is cleared per-id over its
            // snapshot — see comments for the two shapes that cannot be
            // cleared at all from this coordinator.
            collectionManager.snapshot().forEach { col ->
                collectionManager.deleteCollection(col.id)
            }
            bookmarkManager.snapshot().forEach { (mangaId, items) ->
                items.forEach { bookmarkManager.removeBookmark(mangaId, it.id) }
            }
            readingGoalsStore.clearAll()
            // ACC-08: totals + streaks + daily maps reset wholesale — the
            // old prune-only lane left the outgoing account's totals to be
            // displayed (and pushed) under the new account.
            readingStatsStore.resetAccountStats()
            // Achievement progress needs no wipe: it is server-owned per
            // uid (users/{uid}/achievements/**) and the new account's stream
            // simply reads its own (empty) tree. The old client-writable
            // docs are frozen read-only by firestore.rules.
            // M-1c (E-1): reset every account-scoped setting + sync
            // watermark (sync tombstones included — subsumes the former
            // clearSyncTombstones() call). Placed after the pre-wipe
            // snapshot above (and inside this wipe, before initialize()'s
            // first merge/push for the new uid), so the new account
            // neither inherits the old settings nor has its cloud docs
            // masked by the old watermarks (both read 0 after this).
            prefs.resetAccountScopedSettings()
            // M-1c: the in-memory push watermarks are uid-mixed too
            // (60 s debounce + fingerprint) — clear them so the first
            // push under the new uid is neither debounced nor skipped.
            syncManager.resetAccountScopedState()
            // ACC-07/16 + NET-08 (shared with the sign-out reset): the
            // stores the Room transaction cannot reach — notification
            // centre ring, suggestions, saved filters, the community
            // write outbox (pending writes for the outgoing uid),
            // muted-manga/chapter-baseline/suggestion prefs, and the
            // HTTP cache. Reading totals were reset above; prefs reset
            // includes cookie_* (ACC-06).
            NotificationCenterStore.clear(context)
            suggestionsManager.clear()
            clearSavedFilters()
            clearCommunityOutbox()
            clearAccountNotificationState()
            cacheManager.clearHttpCache()
        }
        if (wipe.isFailure) {
            val failure = wipe.exceptionOrNull()
            logW(
                "account-switch wipe failed, flags unchanged, retry next launch " +
                    "(switch ${uid.take(4)}…, error=${failure?.javaClass?.simpleName})",
                failure
            )
            telemetry.crashlyticsLog(
                "account_switch_wipe_failed error=${failure?.javaClass?.simpleName}"
            )
            return false
        }

        // M-1b files-on-disk: delete the captured manga dirs only AFTER
        // the DB wipe committed. Fail-safe by design: a file-delete
        // failure is logged + breadcrumbed but NEVER rolls the DB back
        // or blocks the flag advance. Persistence across that failure
        // is the pending-delete store recorded above: each directory is
        // deleted here and its pending entry cleared only once the
        // directory is confirmed gone, so a failed or interrupted
        // delete leaves a durable record instead of a silent orphan.
        // The DownloadOrphanSweeper boot lane (MangaWorldApp, after
        // recoverOrphanTasks() and ahead of initialize()) consumes the
        // pending list on the next process start — even while
        // downloaded_manga is empty — under a DB-reference guard that
        // keeps (and merely de-lists) any directory the new account
        // has since re-downloaded; and syncFileSystemWithDatabase
        // skips pending directories, so leftovers cannot resurrect
        // rows this session. Residual: the files themselves remain on
        // disk until that next boot, so re-downloading the same manga
        // this session would still dual-read into the leftover
        // directory (the guard then preserves it as the new account's).
        // Privacy: without this the next account downloading the same
        // manga would rediscover the previous account's pages via
        // DownloadStorage dual-read resolution.
        if (downloadsRoot != null && downloadDirs.isNotEmpty()) {
            var retainedPending = 0
            downloadDirs.forEach { dir ->
                suspendRunCatching { DownloadStorage.deleteMangaDirectories(downloadsRoot, listOf(dir)) }
                    .onFailure { throwable ->
                        logW("account-switch download-dir delete failed, orphans remain (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}")
                        telemetry.crashlyticsLog(
                            "account_switch_download_delete_failed error=${throwable.javaClass.simpleName}"
                        )
                    }
                if (!dir.exists()) {
                    // Confirmed gone — clear only this entry. A clear
                    // failure is harmless: the entry survives and the
                    // boot lane resolves it idempotently (missing dir).
                    if (pendingStoreFile != null) {
                        suspendRunCatching {
                            DownloadStorage.clearPendingDeletes(
                                pendingStoreFile, downloadsRoot, listOf(dir.name)
                            )
                        }.onFailure { throwable ->
                            logW("pending-delete clear failed, boot lane will resolve (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}")
                        }
                    }
                } else {
                    // Still on disk (deleteMangaDirectories already
                    // logged it): the pending entry recorded pre-wipe
                    // is retained for the boot lane — count-only here.
                    retainedPending++
                }
            }
            if (retainedPending > 0) {
                logW("account-switch download-dir delete incomplete, $retainedPending pending for boot lane (switch ${uid.take(4)}…)")
                telemetry.crashlyticsLog("account_switch_download_delete_failed pending=$retainedPending")
            }
        }

        // E-5: the switch has completed (wipe committed, files handled) —
        // clear any persisted pending-confirmation marker immediately
        // before the identity flags advance, so no stale prompt ever
        // replays on a later launch.
        clearPendingAccountSwitchMarker()

        prefsStore.edit()
            .putString(KEY_LAST_UID, uid)
            .putBoolean(KEY_LAST_NAMED, named)
            .apply()
        return true
    }

    /**
     * Wave-2B (SYNC-15/ACC-03): pre-restore safety snapshot seam for the
     * Cloud Sync screen. Dedicated restore exporter (own directory,
     * `restore_` prefix, last-3/30-day budget per U2) so restore snapshots
     * never evict account-switch snapshots or vice versa. Null means
     * "could not snapshot" and the caller MUST abort the restore.
     */
    suspend fun exportRestoreSnapshot(): File? =
        suspendRunCatching { backupManager.exportRestoreSnapshot() }.getOrNull()

    /**
     * Wave-2B (ACC-05): local wipe envelope for a completed self-delete.
     * Mirrors [handleAccountSwitch]'s wipe half (download-dir capture +
     * pending-delete recording BEFORE the transaction, one Room
     * transaction for library + downloads, post-commit file deletes with
     * per-entry pending clears, prefs/sync-state reset) WITHOUT the
     * snapshot, confirmation gate or identity flags — the server purge
     * has already deleted the account, so there is nothing to snapshot
     * for and no next account to protect. Returns false only when the
     * Room/prefs envelope failed (capture-unreadable counts as failure,
     * flags-style abort); file-delete failures are fail-safe and leave
     * pending entries for the boot lane, exactly as in the switch path.
     * Callers must invoke this ONLY after the server confirms deletion.
     */
    suspend fun wipeLocalAccountDataAfterDeletion(): Boolean {
        val downloadsRoot = context.getExternalFilesDir(null)?.let { File(it, "downloads") }
        val downloadDirs = suspendRunCatching {
            downloadsRoot?.let { requireNotNull(DownloadStorage.mangaDirectories(it)) { "unreadable downloads root" } }
                ?: emptyList()
        }.getOrNull() ?: run {
            logW("post-deletion download-dir capture failed, local wipe aborted")
            telemetry.crashlyticsLog("account_delete_download_capture_failed")
            return false
        }
        val pendingStoreFile = downloadsRoot?.let {
            DownloadStorage.pendingDeleteStoreFile(context.filesDir)
        }
        if (pendingStoreFile != null && downloadsRoot != null && downloadDirs.isNotEmpty()) {
            val capturedAtMillis = System.currentTimeMillis()
            // DB-07 (A2 contract): false = the pending-delete store could
            // not be persisted — abort BEFORE the Room transaction, like
            // the unreadable-capture abort above, instead of wiping with
            // untracked download dirs.
            val recorded = suspendRunCatching {
                DownloadStorage.recordPendingDeletes(
                    pendingStoreFile,
                    downloadsRoot,
                    downloadDirs.map { dir ->
                        // DB-07 (Slice C): enrich with the sidecar owner
                        // stamp exactly like the switch-site capture
                        // above — a read failure must never lose the
                        // pending record (null falls back to the boot
                        // lane's existing guards).
                        DownloadStorage.PendingDeleteEntry(
                            capturedAtMillis,
                            dir.name,
                            runCatching { DownloadStorage.readOwnerUid(dir) }.getOrNull()
                        )
                    }
                )
            }.getOrNull()
            if (recorded != true) {
                logW("post-deletion pending-delete record not persisted, local wipe aborted before DB transaction")
                telemetry.crashlyticsLog("account_delete_pending_record_failed error=not_persisted")
                return false
            }
        }
        val wipe = suspendRunCatching {
            database.withTransaction {
                favoriteDao.clearAll()
                historyDao.clearAll()
                readerAnnotationDao.clearAll()
                readChapterDao.clearAll()
                progressDao.clearAll()
                downloadTaskDao.deleteAllTasks()
                downloadTaskDao.deleteAllBatches()
                downloadTaskDao.deleteAllDownloadedManga()
            }
            collectionManager.snapshot().forEach { col ->
                collectionManager.deleteCollection(col.id)
            }
            bookmarkManager.snapshot().forEach { (mangaId, items) ->
                items.forEach { bookmarkManager.removeBookmark(mangaId, it.id) }
            }
            readingGoalsStore.clearAll()
            // ACC-05 cheap half: the shared post-commit store envelope —
            // the totals reset (ACC-08) is inside it, plus synced
            // settings/cookies (ACC-06), sync watermarks, and the
            // ACC-07/16 stores (notification centre, suggestions, saved
            // filters, community outbox, muted/baseline prefs, HTTP
            // cache) this envelope previously left to the following
            // sign-out reset. Every step is a key removal / clear, so
            // re-running it from handleSignedOut after signOut() is
            // idempotent.
            resetAccountScopedStores()
        }
        if (wipe.isFailure) {
            val failure = wipe.exceptionOrNull()
            logW(
                "post-deletion local wipe failed: ${failure?.javaClass?.simpleName}",
                failure
            )
            telemetry.crashlyticsLog(
                "account_delete_local_wipe_failed error=${failure?.javaClass?.simpleName}"
            )
            return false
        }
        if (downloadsRoot != null && downloadDirs.isNotEmpty()) {
            downloadDirs.forEach { dir ->
                suspendRunCatching { DownloadStorage.deleteMangaDirectories(downloadsRoot, listOf(dir)) }
                    .onFailure { throwable ->
                        logW("post-deletion download-dir delete failed, orphans remain: ${throwable.javaClass.simpleName}")
                        telemetry.crashlyticsLog(
                            "account_delete_download_delete_failed error=${throwable.javaClass.simpleName}"
                        )
                    }
                if (!dir.exists() && pendingStoreFile != null) {
                    suspendRunCatching {
                        DownloadStorage.clearPendingDeletes(
                            pendingStoreFile, downloadsRoot, listOf(dir.name)
                        )
                    }.onFailure { throwable ->
                        logW("post-deletion pending-delete clear failed, boot lane will resolve: ${throwable.javaClass.simpleName}")
                    }
                }
            }
        }
        return true
    }

    /**
     * Loud log that never breaks control flow: android.util.Log throws
     * "not mocked" under plain JVM unit tests, so failure logging must not
     * mask the retry/abort decision (ReadingStatsStore precedent). On
     * device this is a normal Log.w; telemetry.crashlyticsLog provides the
     * Crashlytics breadcrumb alongside.
     */
    private fun logW(message: String, throwable: Throwable? = null) {
        runCatching {
            if (throwable != null) Log.w(TAG, message, throwable) else Log.w(TAG, message)
        }
    }

    private companion object {
        const val TAG = "AccountSwitch"
        const val KEY_LAST_UID = "last_sync_uid"
        const val KEY_LAST_NAMED = "last_sync_named"

        /** Mirror of SavedFiltersManager's key prefix (its file is out of this slice). */
        const val SAVED_FILTER_PREFIX = "__pf_"
    }
}
