package com.exapps.mangaworld.core.firebase

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.exapps.mangaworld.core.data.ReadingGoalsStore
import com.exapps.mangaworld.core.data.BookmarkManager
import com.exapps.mangaworld.core.data.CollectionManager
import com.exapps.mangaworld.core.data.LocalBackupManager
import com.exapps.mangaworld.core.data.ReadingStatsStore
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
    private val bookmarkManager: BookmarkManager
) {
    /**
     * U-09/E-5: confirmation gate for a named→named switch when the local
     * library is non-empty. The callback must return true to proceed with
     * the wipe. Production wiring (Round-2 M-1): MainActivity installs
     * [awaitAccountSwitchConfirmation] in onCreate, which publishes
     * [pendingAccountSwitchConfirmation] for its Compose dialog and
     * suspends until the user answers; the bridge lives here so Activity
     * recreation re-renders the same pending request. Null (fallback)
     * proceeds immediately — the pre-wipe snapshot + retry remains the
     * safety core, and a headless process start (no Activity ever
     * created) has no UI to ask. When a UI host is armed, the pending
     * request is additionally persisted via [AppPreferences] before
     * awaiting, so process death mid-dialog replays the prompt on the
     * next interactive start (see
     * [preparePendingAccountSwitchConfirmation]); the headless null
     * fallback is unchanged and clears the marker at wipe completion.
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
     * Publishing is gated on a UI host being armed: on the headless
     * null-fallback path nobody could answer, so no dialog-shaped state is
     * published — the marker is still persisted (covering death between
     * here and wipe completion) and is cleared at wipe completion.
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
            // FS-3: isolate accounts — a named→named switch wipes the previous
            // account's library before anything can push it into the new tree.
            // A failed/aborted wipe (U-09) aborts initialize before merge/push —
            // merging or pushing a stale library would contaminate the new uid.
            // The next launch retries (flags stay on the old uid/bytes).
            if (!handleAccountSwitch(uid)) return
        }

        // FS-3: all sync flags are per-UID — a new account gets its own first
        // merge and its own push throttle instead of inheriting the old one.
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
        val mergeJustSucceeded = uid != null && !prefsStore.getBoolean(mergeKey, false) &&
            suspendRunCatching { syncManager.mergeRemoteSnapshot() }.isSuccess
        if (mergeJustSucceeded) {
            prefsStore.edit().putBoolean(mergeKey, true).apply()
        }
        val merged = prefsStore.getBoolean(mergeKey, false) || mergeJustSucceeded

        // Throttle full sync to once per hour to avoid redundant Firestore writes on every app launch
        val lastSync = prefsStore.getLong(pushKey, 0L)
        val now = System.currentTimeMillis()
        if (uid != null && merged && now - lastSync > 3_600_000L) { // 1 hour
            // Stamp only on success (#26): stamping a failed push would
            // suppress the retry until the next hour window.
            // U-13: cancellation-aware — a cancelled push must abort startup
            // instead of being reported as "push failed" and letting the
            // coordinator continue into the topic/reminder lanes.
            if (suspendRunCatching { syncManager.pushLocalSnapshot(force = true) }.isSuccess) {
                prefsStore.edit().putLong(pushKey, now).apply()
            }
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
     * FS-3: detect account switches. Only a named→different-named transition
     * wipes the local library — guest→named migrates the guest library
     * (merge + push), and named→anonymous sign-out must not flip to a null/
     * anonymous new-UID wipe: sign-out pairing is a legal identity migration
     * that keeps the library (see [isNamedSwitch] branch below).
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
            // Same uid, first launch, guest→named, or named→anonymous sign-out:
            // keep the library, just advance identity flags.
            prefsStore.edit()
                .putString(KEY_LAST_UID, uid)
                .putBoolean(KEY_LAST_NAMED, named)
                .apply()
            return true
        }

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
            // UI host is armed; the null-gate headless path keeps its
            // existing immediate snapshot+wipe semantics (marker cleared
            // at wipe completion below).
            preparePendingAccountSwitchConfirmation(lastUid, uid, publish = gate != null)
            if (gate != null) {
                val confirmed = suspendRunCatching { gate() }.getOrElse { throwable ->
                    logW("account-switch confirmation threw, aborting wipe (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}")
                    telemetry.crashlyticsLog("account_switch_confirm_failed error=${throwable.javaClass.simpleName}")
                    false
                }
                if (!confirmed) {
                    logW("account-switch wipe declined by user, flags unchanged (switch ${uid.take(4)}…)")
                    return false
                }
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
        // rows reference, deleting nothing. Fail-safe like the capture:
        // a recording failure is logged + breadcrumbed and the wipe
        // proceeds — the metadata-inference boot lane remains as cover.
        val pendingStoreFile = downloadsRoot?.let {
            DownloadStorage.pendingDeleteStoreFile(context.filesDir)
        }
        if (pendingStoreFile != null && downloadsRoot != null && downloadDirs.isNotEmpty()) {
            val capturedAtMillis = System.currentTimeMillis()
            suspendRunCatching {
                DownloadStorage.recordPendingDeletes(
                    pendingStoreFile,
                    downloadsRoot,
                    downloadDirs.map { dir ->
                        DownloadStorage.PendingDeleteEntry(capturedAtMillis, dir.name)
                    }
                )
            }.onFailure { throwable ->
                logW("pending-delete record failed, proceeding without tracking (switch ${uid.take(4)}…): ${throwable.javaClass.simpleName}")
                telemetry.crashlyticsLog(
                    "account_switch_pending_record_failed error=${throwable.javaClass.simpleName}"
                )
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
            // ReadingStatsStore: no bulk-clear/reset API for totals — restore()
            // merges with max(), so totals survive the switch. Best effort is
            // pruning old daily buckets (keep today only). The totals remain
            // as accepted residue until a reset API lands in
            // ReadingStatsStore.kt (outside this change's file list).
            readingStatsStore.pruneOldStats(keepDays = 0)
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
        // clear any persisted pending-confirmation marker (including one
        // surviving via the headless null fallback, which never awaited)
        // immediately before the identity flags advance, so no stale
        // prompt ever replays on a later launch.
        clearPendingAccountSwitchMarker()

        prefsStore.edit()
            .putString(KEY_LAST_UID, uid)
            .putBoolean(KEY_LAST_NAMED, named)
            .apply()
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
    }
}
