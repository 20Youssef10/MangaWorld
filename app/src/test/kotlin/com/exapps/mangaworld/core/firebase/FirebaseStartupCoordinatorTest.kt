package com.exapps.mangaworld.core.firebase

import android.content.Context
import android.content.SharedPreferences
import com.exapps.mangaworld.core.data.CacheManager
import com.exapps.mangaworld.core.data.FakeMangaDatabase
import com.exapps.mangaworld.core.data.ReadingGoalsStore
import com.exapps.mangaworld.core.data.BookmarkManager
import com.exapps.mangaworld.core.data.CollectionManager
import com.exapps.mangaworld.core.data.LocalBackupManager
import com.exapps.mangaworld.core.data.ReadingStatsStore
import com.exapps.mangaworld.core.data.SuggestionsManager
import com.exapps.mangaworld.core.firebase.work.CommunityWriteOutbox
import com.exapps.mangaworld.core.data.download.DownloadStorage
import com.exapps.mangaworld.core.data.local.AppPreferences
import com.exapps.mangaworld.core.data.local.PendingAccountSwitchConfirmation
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReaderAnnotationDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import com.google.firebase.auth.FirebaseUser
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * FS-3: account-switch isolation. The startup prefs + DAOs are mocked; no
 * Firebase backend is touched (session/sync managers are mocks).
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FirebaseStartupCoordinatorTest {

    private data class Harness(
        val coordinator: FirebaseStartupCoordinator,
        val favoriteDao: FavoriteDao,
        val historyDao: ReadingHistoryDao,
        val annotationDao: ReaderAnnotationDao,
        val readChapterDao: ReadChapterDao,
        val progressDao: ReadingProgressDao,
        val syncManager: FirebaseSyncManager,
        val sessionManager: FirebaseSessionManager,
        val editor: SharedPreferences.Editor,
        val prefsStore: SharedPreferences,
        val backupManager: LocalBackupManager,
        val readingStatsStore: ReadingStatsStore,
        val collectionManager: CollectionManager,
        val bookmarkManager: BookmarkManager,
        val goalsStore: ReadingGoalsStore,
        val prefs: AppPreferences,
        val downloadTaskDao: DownloadTaskDao,
        val database: MangaDatabase,
        val externalFilesDir: File,
        val internalFilesDir: File,
        val suggestionsManager: SuggestionsManager,
        val communityWriteOutbox: CommunityWriteOutbox,
        val cacheManager: CacheManager
    )

    private fun newHarness(
        lastUid: String? = null,
        lastNamed: Boolean = false,
        currentUid: String = "uB",
        currentAnonymous: Boolean = false,
        libraryHasData: Boolean = false,
        snapshotFile: File? = File("account_switch_20260101_000000_1234567890123.json"),
        appPreferences: AppPreferences = mockk(relaxed = true)
    ): Harness {
        val context = mockk<Context>(relaxed = true)
        val prefsStore = mockk<SharedPreferences>(relaxed = true)
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefsStore
        // M-1b: downloads root parent (real temp dir so capture/deletion
        // run against the real filesystem); empty unless a test seeds it.
        val externalParent = java.nio.file.Files.createTempDirectory("mw-coord-test").toFile()
        every { context.getExternalFilesDir(any()) } returns externalParent
        // Pending-delete store parent (real temp dir, like externalParent).
        val internalParent = java.nio.file.Files.createTempDirectory("mw-coord-internal-test").toFile()
        every { context.filesDir } returns internalParent
        every { prefsStore.edit() } returns editor
        every { prefsStore.getString(any(), any()) } returns lastUid
        // Only the account-identity flag reads lastNamed — merge/throttle keys
        // default false/0 so fresh UIDs always merge-then-push in tests.
        every { prefsStore.getBoolean(any(), any()) } answers { firstArg<String>() == "last_sync_named" && lastNamed }
        every { prefsStore.getLong(any(), any()) } returns 0L

        val sessionManager = mockk<FirebaseSessionManager>(relaxed = true)
        val user = mockk<FirebaseUser>(relaxed = true)
        every { user.uid } returns currentUid
        every { user.isAnonymous } returns currentAnonymous
        every { sessionManager.currentUser() } returns user
        coEvery { sessionManager.ensureFirebaseSession() } returns currentUid

        val favoriteDao = mockk<FavoriteDao>(relaxed = true)
        val historyDao = mockk<ReadingHistoryDao>(relaxed = true)
        val annotationDao = mockk<ReaderAnnotationDao>(relaxed = true)
        val readChapterDao = mockk<ReadChapterDao>(relaxed = true)
        val progressDao = mockk<ReadingProgressDao>(relaxed = true)
        coEvery { favoriteDao.getFavoritesList() } returns emptyList()
        val syncManager = mockk<FirebaseSyncManager>(relaxed = true)

        val backupManager = mockk<LocalBackupManager>(relaxed = true)
        coEvery { backupManager.hasLocalLibraryData() } returns libraryHasData
        coEvery { backupManager.exportAccountSwitchSnapshot(any()) } returns snapshotFile

        val readingStatsStore = mockk<ReadingStatsStore>(relaxed = true)
        val goalsStore = mockk<ReadingGoalsStore>(relaxed = true)
        val collectionManager = mockk<CollectionManager>(relaxed = true)
        coEvery { collectionManager.snapshot() } returns emptyList()
        val bookmarkManager = mockk<BookmarkManager>(relaxed = true)
        every { bookmarkManager.snapshot() } returns emptyMap()

        val prefs = appPreferences
        val downloadTaskDao = mockk<DownloadTaskDao>(relaxed = true)
        // Real-object database, not a MockK mock — see FakeMangaDatabase
        // (MockK pinning of Room 2.8.5's transaction members still hung CI
        // runs 50433899417/50439804592 at the first withTransaction test).
        // The fake's executor still resumes the wipe coroutine from a worker
        // thread, so tests pump via pumpUntilIdle() below instead of relying
        // on advanceUntilIdle() alone.
        val database: MangaDatabase = FakeMangaDatabase()

        val suggestionsManager = mockk<SuggestionsManager>(relaxed = true)
        val communityWriteOutbox = mockk<CommunityWriteOutbox>(relaxed = true)
        coEvery { communityWriteOutbox.pending() } returns emptyList()
        val cacheManager = mockk<CacheManager>(relaxed = true)
        val coordinator = FirebaseStartupCoordinator(
            context = context,
            remoteConfigManager = mockk(relaxed = true),
            sessionManager = sessionManager,
            syncManager = syncManager,
            favoriteDao = favoriteDao,
            historyDao = historyDao,
            readerAnnotationDao = annotationDao,
            readChapterDao = readChapterDao,
            progressDao = progressDao,
            database = database,
            downloadTaskDao = downloadTaskDao,
            prefs = prefs,
            topicManager = mockk(relaxed = true),
            messagingRegistrar = mockk(relaxed = true),
            userInsightsCoordinator = mockk(relaxed = true),
            notificationPolicyManager = mockk(relaxed = true),
            telemetry = mockk(relaxed = true),
            backupManager = backupManager,
            readingStatsStore = readingStatsStore,
            readingGoalsStore = goalsStore,
            collectionManager = collectionManager,
            bookmarkManager = bookmarkManager,
            suggestionsManager = suggestionsManager,
            communityWriteOutbox = communityWriteOutbox,
            cacheManager = cacheManager
        )
        return Harness(
            coordinator, favoriteDao, historyDao, annotationDao,
            readChapterDao, progressDao, syncManager, sessionManager, editor, prefsStore,
            backupManager, readingStatsStore, collectionManager, bookmarkManager, goalsStore,
            prefs, downloadTaskDao, database, externalParent, internalParent,
            suggestionsManager, communityWriteOutbox, cacheManager
        )
    }

    /**
     * advanceUntilIdle plus a short real-time grace loop: Room 2.8.5's
     * transaction executor resumes the wipe coroutine from a worker thread,
     * which advanceUntilIdle alone can miss (empty scheduler queue while
     * the worker is still running). Each round re-pumps the scheduler
     * after a brief sleep so the worker's dispatch lands and drains.
     */
    private fun TestScope.pumpUntilIdle() {
        repeat(25) {
            advanceUntilIdle()
            Thread.sleep(2)
        }
        advanceUntilIdle()
    }

    @Test
    fun namedToNamedSwitch_wipesLibraryAndMergesFirst() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false)
        h.coordinator.initialize()
        pumpUntilIdle()
        // Previous account's library must not survive into the new account.
        coVerify { h.favoriteDao.clearAll() }
        coVerify { h.historyDao.clearAll() }
        coVerify { h.annotationDao.clearAll() }
        coVerify { h.readChapterDao.clearAll() }
        coVerify { h.progressDao.clearAll() }
        // Local goal intentions are wiped with the account (achievements
        // themselves are server-owned per-uid — nothing local to clear).
        coVerify { h.goalsStore.clearAll() }
        // Fresh UID merges before pushing (per-UID flags, never inherited).
        coVerifyOrder {
            h.syncManager.mergeRemoteSnapshot()
            h.syncManager.pushLocalSnapshot(force = true)
        }
        verify { h.editor.putBoolean("initial_merge_done_uB", true) }
        verify { h.editor.putString("last_sync_uid", "uB") }
    }

    @Test
    fun sameUid_noWipe() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uB", lastNamed = true, currentUid = "uB", currentAnonymous = false)
        h.coordinator.initialize()
        pumpUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        coVerify(exactly = 0) { h.historyDao.clearAll() }
        verify { h.editor.putString("last_sync_uid", "uB") }
    }

    @Test
    fun guestToNamedLogin_keepsLibraryButMergesFirst() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "anonX", lastNamed = false, currentUid = "uB", currentAnonymous = false)
        h.coordinator.initialize()
        pumpUntilIdle()
        // Guest library migrates — no wipe on the way into a named account.
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        coVerifyOrder {
            h.syncManager.mergeRemoteSnapshot()
            h.syncManager.pushLocalSnapshot(force = true)
        }
    }

    @Test
    fun signOutToGuest_keepsLibrary() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "anonY", currentAnonymous = true)
        h.coordinator.initialize()
        pumpUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        // ACC-01: the named identity is RETAINED (never advanced to the
        // guest uid — that overwrite permanently disabled the gate), and
        // the gate parks on the retained uid.
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "anonY") }
        assertEquals("uA", h.coordinator.pendingGateUid.value)
    }

    // ─── ACC-01/D3: in-session authState transitions ───────────────────────

    // Different named uid arriving mid-session goes through the SAME gate
    // (snapshot -> wipe -> merge) before any merge/push for the new uid.
    @Test
    fun authStateDifferentNamedUid_invokesGateBeforeMerge() = runTest(StandardTestDispatcher()) {
        val h = newHarness(
            lastUid = "uA", lastNamed = true, currentUid = "uB",
            currentAnonymous = false, libraryHasData = true
        )
        var gateInvoked = false
        h.coordinator.onAccountSwitchRequiresConfirmation = { gateInvoked = true; true }
        h.coordinator.handleAuthTransition(uid = "uB", anonymous = false)
        pumpUntilIdle()
        assertTrue(gateInvoked)
        coVerifyOrder {
            h.backupManager.exportAccountSwitchSnapshot(any())
            h.favoriteDao.clearAll()
            h.syncManager.mergeRemoteSnapshot()
        }
        assertEquals(null, h.coordinator.pendingGateUid.value)
    }

    // Sign-out to null: account-scoped resets run, pushes stay suppressed
    // (no merge/push after the transition), and the Room library is
    // retained-frozen — no table is wiped until the next named arrival.
    @Test
    fun authStateSignOut_resetsStoresSuppressesPushAndRetainsRoom() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "uA", currentAnonymous = false)
        // Boot identity gates + merges once.
        h.coordinator.handleAuthTransition(uid = "uA", anonymous = false)
        pumpUntilIdle()
        coVerify(exactly = 1) { h.syncManager.mergeRemoteSnapshot() }

        h.coordinator.handleAuthTransition(uid = null, anonymous = true)
        pumpUntilIdle()

        coVerify { h.prefs.resetAccountScopedSettings() }
        coVerify { h.readingStatsStore.resetAccountStats() }
        coVerify { h.syncManager.resetAccountScopedState() }
        coVerify { h.cacheManager.clearHttpCache() }
        verify { h.suggestionsManager.clear() }
        // Retained-frozen: no Room wipe, and no merge/push after sign-out.
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        coVerify(exactly = 1) { h.syncManager.mergeRemoteSnapshot() }
        coVerify(exactly = 1) { h.syncManager.pushLocalSnapshot(force = true) }
        assertEquals("uA", h.coordinator.pendingGateUid.value)
    }

    // Same-account re-login after sign-out merges normally — the retained
    // identity makes it a non-switch, so no gate, no snapshot, no wipe.
    @Test
    fun authStateSameAccountRelogin_mergesWithoutWipe() = runTest(StandardTestDispatcher()) {
        val h = newHarness(
            lastUid = "uA", lastNamed = true, currentUid = "uA",
            currentAnonymous = false, libraryHasData = true
        )
        var gateInvoked = false
        h.coordinator.onAccountSwitchRequiresConfirmation = { gateInvoked = true; true }

        h.coordinator.handleAuthTransition(uid = "uA", anonymous = false)
        pumpUntilIdle()
        h.coordinator.handleAuthTransition(uid = null, anonymous = true)
        pumpUntilIdle()
        h.coordinator.handleAuthTransition(uid = "uA", anonymous = false)
        pumpUntilIdle()

        assertFalse(gateInvoked)
        coVerify(exactly = 0) { h.backupManager.exportAccountSwitchSnapshot(any()) }
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        // Boot merge + re-login merge.
        coVerify(exactly = 2) { h.syncManager.mergeRemoteSnapshot() }
        assertEquals(null, h.coordinator.pendingGateUid.value)
    }

    // U-09: a failed wipe must NOT advance the identity flag (otherwise the
    // old library would next be pushed into the new uid's cloud), and the
    // next initialize() call must retry the full wipe. The prefsStore stub
    // always reports the old uid (lastUid="uA"), so only the flag-write
    // itself is under test — a bug that wrote flags unconditionally would
    // still retry in the mock, which is why this asserts on the editor.
    @Test
    fun failedWipe_doesNotAdvanceFlag_andRetriesNextInitialize() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false)
        coEvery { h.favoriteDao.clearAll() } throws RuntimeException("simulated DAO failure")
        h.coordinator.initialize()
        pumpUntilIdle()
        // Wipe attempted, flag NOT written, sync aborted before merge/push.
        coVerify { h.favoriteDao.clearAll() }
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
        coVerify(exactly = 0) { h.syncManager.pushLocalSnapshot(force = true) }

        // Retry: DAO now healthy, the SAME initialize() re-runs the wipe,
        // advances flags, and only then merges.
        coEvery { h.favoriteDao.clearAll() } returns Unit
        h.coordinator.initialize()
        pumpUntilIdle()
        coVerify(exactly = 2) { h.favoriteDao.clearAll() }
        verify { h.editor.putString("last_sync_uid", "uB") }
        coVerifyOrder {
            h.favoriteDao.clearAll()
            h.syncManager.mergeRemoteSnapshot()
        }
        coVerify { h.readingStatsStore.resetAccountStats() }
    }

    @Test
    fun namedToNamedSwitch_withNonEmptyLibrary_snapshotsBeforeWipeAndWritesFlag() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true
            )
            // ACC-09: a non-empty library now DEFERS without a UI host, so
            // the wipe tests arm the gate (confirm) explicitly.
            h.coordinator.onAccountSwitchRequiresConfirmation = { true }
            h.coordinator.initialize()
            pumpUntilIdle()
            coVerifyOrder {
                h.backupManager.exportAccountSwitchSnapshot(any())
                h.favoriteDao.clearAll()
                h.syncManager.mergeRemoteSnapshot()
            }
            verify { h.editor.putString("last_sync_uid", "uB") }
            coVerify { h.readingStatsStore.resetAccountStats() }
        }

    @Test
    fun confirmationGateDeclined_abortsWipeAndKeepsFlags() = runTest(StandardTestDispatcher()) {
        val h = newHarness(
            lastUid = "uA", lastNamed = true, currentUid = "uB",
            currentAnonymous = false, libraryHasData = true
        )
        h.coordinator.onAccountSwitchRequiresConfirmation = { false }
        h.coordinator.initialize()
        pumpUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        coVerify(exactly = 0) { h.backupManager.exportAccountSwitchSnapshot(any()) }
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
        // ACC-01: a declined switch parks the gate on the OUTGOING uid
        // (uA), never the incoming one — parking uB would unblock uB's
        // push lanes over uA's retained-frozen Room.
        assertEquals("uA", h.coordinator.pendingGateUid.value)
    }

    @Test
    fun snapshotFailure_abortsWipeAndKeepsFlags() = runTest(StandardTestDispatcher()) {
        val h = newHarness(
            lastUid = "uA", lastNamed = true, currentUid = "uB",
            currentAnonymous = false, libraryHasData = true, snapshotFile = null
        )
        h.coordinator.onAccountSwitchRequiresConfirmation = { true }
        h.coordinator.initialize()
        pumpUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
    }

    // ─── Round-2 M-1: downloads + settings reset + files ──────────────────

    @Test
    fun namedToNamedSwitch_wipesDownloadsResetsSettingsAndDeletesDownloadDirs() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true
            )
            // A previous-account manga dir under the downloads root.
            val mangaDir = File(File(h.externalFilesDir, "downloads"), "manga_a")
                .apply {
                    mkdirs()
                    File(this, "1.jpg").writeText("x")
                }
            assertTrue(mangaDir.exists())

            h.coordinator.onAccountSwitchRequiresConfirmation = { true }
            h.coordinator.initialize()
            pumpUntilIdle()

            // Order contract (M-1): snapshot → Room wipe incl. downloads →
            // settings reset → in-memory sync reset → only then merge.
            // Round-3 D-1/B-F1: the coordinator calls the three abstract
            // deletes directly inside withTransaction (never the plain,
            // non-transactional deleteAllDownloads helper).
            coVerifyOrder {
                h.backupManager.exportAccountSwitchSnapshot(any())
                h.downloadTaskDao.deleteAllTasks()
                h.downloadTaskDao.deleteAllBatches()
                h.downloadTaskDao.deleteAllDownloadedManga()
                h.prefs.resetAccountScopedSettings()
                h.syncManager.resetAccountScopedState()
                h.syncManager.mergeRemoteSnapshot()
            }
            verify { h.editor.putString("last_sync_uid", "uB") }
            // Files-on-disk: captured dirs deleted after the DB wipe.
            assertFalse(mangaDir.exists())
        }

    // A failure inside the Room transaction aborts the rest of the wipe
    // block (no later tables, no settings reset) and keeps flags — the
    // JVM-visible half of the rollback contract; atomic rollback itself
    // is Room's guarantee and is only provable on device (see report).
    @Test
    fun failedTransaction_abortsRemainingWipeAndKeepsFlags() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false)
        coEvery { h.favoriteDao.clearAll() } throws RuntimeException("simulated DAO failure")
        h.coordinator.initialize()
        pumpUntilIdle()
        coVerify(exactly = 0) { h.historyDao.clearAll() }
        coVerify(exactly = 0) { h.downloadTaskDao.deleteAllTasks() }
        coVerify(exactly = 0) { h.downloadTaskDao.deleteAllBatches() }
        coVerify(exactly = 0) { h.downloadTaskDao.deleteAllDownloadedManga() }
        coVerify(exactly = 0) { h.prefs.resetAccountScopedSettings() }
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
    }

    // E-5 bridge: the production gate publishes a pending request and
    // suspends until the UI host resolves it.
    @Test
    fun accountSwitchConfirmationBridge_publishesAndResolves() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "uB")
        val answer = async { h.coordinator.awaitAccountSwitchConfirmation() }
        pumpUntilIdle()
        assertNotNull(h.coordinator.pendingAccountSwitchConfirmation.value)
        h.coordinator.resolveAccountSwitchConfirmation(false)
        pumpUntilIdle()
        assertTrue(answer.isCompleted)
        assertEquals(false, answer.await())
    }

    // E-5 persistence fake: a stateful AppPreferences stand-in for the
    // pending-switch marker, shareable across two harnesses to simulate
    // process death + restart with the same persisted store.
    private class PendingSwitchPrefsFake {
        var stored: PendingAccountSwitchConfirmation? = null
        val prefs: AppPreferences = mockk(relaxed = true)

        init {
            coEvery { prefs.persistPendingAccountSwitchConfirmation(any(), any(), any()) } answers {
                stored = PendingAccountSwitchConfirmation(firstArg(), secondArg(), thirdArg())
            }
            coEvery { prefs.getPendingAccountSwitchConfirmation() } answers { stored }
            coEvery { prefs.clearPendingAccountSwitchConfirmation() } answers { stored = null }
        }
    }

    // E-5 persistence: the marker is written BEFORE the gate suspends
    // (the pre-wipe snapshot must not have run yet), a deny spends it,
    // and flags stay unchanged so the switch is re-asked next launch.
    @Test
    fun pendingSwitchMarker_persistedBeforeAwait_andClearedOnDeny() =
        runTest(StandardTestDispatcher()) {
            val fake = PendingSwitchPrefsFake()
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true,
                appPreferences = fake.prefs
            )
            h.coordinator.onAccountSwitchRequiresConfirmation = {
                h.coordinator.awaitAccountSwitchConfirmation()
            }
            val init = async { h.coordinator.initialize() }
            pumpUntilIdle()

            val marker = fake.stored
            assertNotNull(marker)
            assertEquals("uA", marker?.fromUid)
            assertEquals("uB", marker?.toUid)
            assertTrue((marker?.requestedAtMs ?: 0L) > 0L)
            assertNotNull(h.coordinator.pendingAccountSwitchConfirmation.value)
            coVerify(exactly = 0) { h.backupManager.exportAccountSwitchSnapshot(any()) }

            h.coordinator.resolveAccountSwitchConfirmation(false)
            pumpUntilIdle()

            assertTrue(init.isCompleted)
            assertEquals(null, fake.stored)
            assertEquals(null, h.coordinator.pendingAccountSwitchConfirmation.value)
            coVerify(exactly = 0) { h.favoriteDao.clearAll() }
            verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        }

    // E-5 persistence across process death: a marker persisted by the
    // dead process is republished BEFORE the gate is invoked on the next
    // launch (so the await reuses that deferred), its original timestamp
    // survives (not re-persisted), and confirming + completing the wipe
    // clears it at wipe completion.
    @Test
    fun pendingSwitchMarker_replaysAfterRestart_andClearsOnWipeComplete() =
        runTest(StandardTestDispatcher()) {
            val fake = PendingSwitchPrefsFake().apply {
                stored = PendingAccountSwitchConfirmation("uA", "uB", 123_000L)
            }
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true,
                appPreferences = fake.prefs
            )
            var publishedAtGate: Boolean? = null
            h.coordinator.onAccountSwitchRequiresConfirmation = {
                publishedAtGate = h.coordinator.pendingAccountSwitchConfirmation.value != null
                h.coordinator.awaitAccountSwitchConfirmation()
            }
            val init = async { h.coordinator.initialize() }
            pumpUntilIdle()

            assertEquals(true, publishedAtGate)
            assertNotNull(h.coordinator.pendingAccountSwitchConfirmation.value)
            assertEquals(123_000L, fake.stored?.requestedAtMs)

            h.coordinator.resolveAccountSwitchConfirmation(true)
            pumpUntilIdle()

            assertTrue(init.isCompleted)
            coVerify { h.backupManager.exportAccountSwitchSnapshot(any()) }
            coVerify { h.favoriteDao.clearAll() }
            verify { h.editor.putString("last_sync_uid", "uB") }
            // Cleared at wipe completion (the confirm path does not clear
            // in the await continuation — that is deny-only).
            assertEquals(null, fake.stored)
            assertEquals(null, h.coordinator.pendingAccountSwitchConfirmation.value)
        }

    // ACC-09 headless semantics (INVERTED from the old null fallback): with
    // no UI host armed, initialize DEFERS — no snapshot, no wipe, no
    // merge/push, flags unchanged — and the persisted marker survives for
    // interactive replay (replayPendingAccountSwitchIfAny) instead of
    // being spent by an unanswered headless wipe.
    @Test
    fun pendingSwitchMarker_headlessDefersWipeAndKeepsMarkerForReplay() =
        runTest(StandardTestDispatcher()) {
            val fake = PendingSwitchPrefsFake().apply {
                stored = PendingAccountSwitchConfirmation("uA", "uB", 123_000L)
            }
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true,
                appPreferences = fake.prefs
            )
            // No gate installed: headless process start.
            val init = async { h.coordinator.initialize() }
            pumpUntilIdle()

            assertTrue(init.isCompleted)
            coVerify(exactly = 0) { h.backupManager.exportAccountSwitchSnapshot(any()) }
            coVerify(exactly = 0) { h.favoriteDao.clearAll() }
            coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
            coVerify(exactly = 0) { h.syncManager.pushLocalSnapshot(force = true) }
            verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
            // Marker retained (original timestamp) for the interactive
            // replay; nothing dialog-shaped was published headless.
            assertEquals(123_000L, fake.stored?.requestedAtMs)
            assertEquals(null, h.coordinator.pendingAccountSwitchConfirmation.value)
            // ACC-01: headless deferral also parks on the OUTGOING uid —
            // parking the incoming uB would unfreeze its lanes in this
            // headless process (worker merge/push included).
            assertEquals("uA", h.coordinator.pendingGateUid.value)
        }

    // ACC-09 replay: once a UI host arms the gate, the persisted marker
    // re-drives the SAME transition to the prompt (published deferred),
    // and confirming completes snapshot+wipe+merge, clearing the marker.
    @Test
    fun pendingSwitchMarker_replayAfterHeadlessDeferralCompletesWipeOnConfirm() =
        runTest(StandardTestDispatcher()) {
            val fake = PendingSwitchPrefsFake()
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true,
                appPreferences = fake.prefs
            )
            // Headless first: defers with the marker persisted.
            h.coordinator.initialize()
            pumpUntilIdle()
            assertEquals("uA", fake.stored?.fromUid)
            assertEquals("uB", fake.stored?.toUid)
            coVerify(exactly = 0) { h.favoriteDao.clearAll() }

            // Interactive start: host arms the gate, replay re-drives.
            h.coordinator.onAccountSwitchRequiresConfirmation = {
                h.coordinator.awaitAccountSwitchConfirmation()
            }
            val replay = async { h.coordinator.replayPendingAccountSwitchIfAny() }
            pumpUntilIdle()
            assertNotNull(h.coordinator.pendingAccountSwitchConfirmation.value)

            h.coordinator.resolveAccountSwitchConfirmation(true)
            pumpUntilIdle()
            assertTrue(replay.isCompleted)
            coVerify { h.backupManager.exportAccountSwitchSnapshot(any()) }
            coVerify { h.favoriteDao.clearAll() }
            coVerify { h.syncManager.mergeRemoteSnapshot() }
            assertEquals(null, fake.stored)
            assertEquals(null, h.coordinator.pendingGateUid.value)
        }

    // E-5 persistence: a marker naming a different uid pair is never
    // replayed — it is overwritten with the current switch before any
    // await, and nothing is published at gate-invocation time.
    @Test
    fun pendingSwitchMarker_mismatchedPairIsOverwrittenNotReplayed() =
        runTest(StandardTestDispatcher()) {
            val fake = PendingSwitchPrefsFake().apply {
                stored = PendingAccountSwitchConfirmation("uX", "uB", 111L)
            }
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true,
                appPreferences = fake.prefs
            )
            var publishedAtGate: Boolean? = null
            h.coordinator.onAccountSwitchRequiresConfirmation = {
                publishedAtGate = h.coordinator.pendingAccountSwitchConfirmation.value != null
                h.coordinator.awaitAccountSwitchConfirmation()
            }
            val init = async { h.coordinator.initialize() }
            pumpUntilIdle()

            // No replay for a foreign pair: gate fires with nothing
            // published (the await creates its own deferred, as before).
            assertEquals(false, publishedAtGate)
            assertEquals("uA", fake.stored?.fromUid)
            assertEquals("uB", fake.stored?.toUid)
            assertTrue((fake.stored?.requestedAtMs ?: 0L) != 111L)

            h.coordinator.resolveAccountSwitchConfirmation(false)
            pumpUntilIdle()
            assertTrue(init.isCompleted)
            assertEquals(null, fake.stored)
        }

    // Round-3 B-F3: an unreadable downloads root (mangaDirectories
    // returns null) must abort the wipe BEFORE the DB transaction —
    // no DAO clear, no settings reset, flags unchanged, no merge.
    // Object-mocked because permission-based unreadability is
    // environment-dependent (no-op for root users).
    @Test
    fun unreadableDownloadsRoot_abortsWipeBeforeTransaction() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = false
            )
            mockkObject(DownloadStorage)
            try {
                every { DownloadStorage.mangaDirectories(any()) } returns null
                h.coordinator.initialize()
                pumpUntilIdle()
            } finally {
                unmockkObject(DownloadStorage)
            }
            coVerify(exactly = 0) { h.favoriteDao.clearAll() }
            coVerify(exactly = 0) { h.downloadTaskDao.deleteAllTasks() }
            coVerify(exactly = 0) { h.prefs.resetAccountScopedSettings() }
            verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
            coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
        }

    // Pending-delete tracking: captured dirs are recorded BEFORE any
    // delete attempt; a failed delete retains the entry (boot lane
    // retries), a confirmed delete clears only that entry. Object-mocked
    // DownloadStorage so the failure is deterministic (the real helper
    // swallows per-dir failures by design).
    @Test
    fun pendingDeleteRecordedBeforeDeleteAndRetainedOnFailure() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false
            )
            val mangaDir = File(File(h.externalFilesDir, "downloads"), "manga_a")
                .apply {
                    mkdirs()
                    File(this, "1.jpg").writeText("x")
                }
            val sequence = mutableListOf<String>()
            var recorded: List<DownloadStorage.PendingDeleteEntry> = emptyList()
            val cleared = mutableListOf<String>()
            mockkObject(DownloadStorage)
            try {
                every { DownloadStorage.pendingDeleteStoreFile(any()) } returns File("pending.txt")
                every { DownloadStorage.mangaDirectories(any()) } returns listOf(mangaDir)
                every { DownloadStorage.readOwnerUid(any()) } returns null
                every { DownloadStorage.recordPendingDeletes(any(), any(), any()) } answers {
                    sequence += "record"
                    recorded = thirdArg<List<DownloadStorage.PendingDeleteEntry>>()
                    true
                }
                every { DownloadStorage.clearPendingDeletes(any(), any(), any()) } answers {
                    cleared += thirdArg<Collection<String>>()
                }
                every { DownloadStorage.deleteMangaDirectories(any(), any()) } answers {
                    sequence += "delete"
                    // Failure simulation: directory remains on disk.
                }
                h.coordinator.initialize()
                pumpUntilIdle()
            } finally {
                unmockkObject(DownloadStorage)
            }

            assertEquals(listOf(mangaDir.name), recorded.map { it.directoryName })
            assertTrue(recorded.single().capturedAtMillis > 0L)
            // Recorded before the first delete attempt (crash-window rule).
            assertEquals(listOf("record", "delete"), sequence)
            // Failed delete: entry retained, directory still present.
            assertTrue(cleared.isEmpty())
            assertTrue(mangaDir.exists())
            verify { h.editor.putString("last_sync_uid", "uB") }
        }

    @Test
    fun pendingDeleteClearedOnConfirmedDelete() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false
            )
            val mangaDir = File(File(h.externalFilesDir, "downloads"), "manga_a")
                .apply {
                    mkdirs()
                    File(this, "1.jpg").writeText("x")
                }
            val cleared = mutableListOf<String>()
            mockkObject(DownloadStorage)
            try {
                every { DownloadStorage.pendingDeleteStoreFile(any()) } returns File("pending.txt")
                every { DownloadStorage.mangaDirectories(any()) } returns listOf(mangaDir)
                every { DownloadStorage.readOwnerUid(any()) } returns null
                every { DownloadStorage.recordPendingDeletes(any(), any(), any()) } returns true
                every { DownloadStorage.clearPendingDeletes(any(), any(), any()) } answers {
                    cleared += thirdArg<Collection<String>>()
                }
                every { DownloadStorage.deleteMangaDirectories(any(), any()) } answers {
                    secondArg<List<File>>().forEach { it.deleteRecursively() }
                }
                h.coordinator.initialize()
                pumpUntilIdle()
            } finally {
                unmockkObject(DownloadStorage)
            }

            assertFalse(mangaDir.exists())
            assertEquals(listOf(mangaDir.name), cleared)
        }

    // DB-07 (A2 contract): recordPendingDeletes returns false when the
    // pending-delete store could not be persisted — the wipe must abort
    // BEFORE the Room transaction (no DAO clear, no delete attempt,
    // flags unadvanced, gate parked on the OUTGOING uid), mirroring the
    // unreadable-capture abort ordering.
    @Test
    fun pendingRecordNotPersisted_abortsWipeBeforeTransaction() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false
            )
            val mangaDir = File(File(h.externalFilesDir, "downloads"), "manga_a")
                .apply {
                    mkdirs()
                    File(this, "1.jpg").writeText("x")
                }
            mockkObject(DownloadStorage)
            try {
                every { DownloadStorage.pendingDeleteStoreFile(any()) } returns File("pending.txt")
                every { DownloadStorage.mangaDirectories(any()) } returns listOf(mangaDir)
                every { DownloadStorage.readOwnerUid(any()) } returns null
                every { DownloadStorage.recordPendingDeletes(any(), any(), any()) } returns false
                h.coordinator.initialize()
                pumpUntilIdle()
            } finally {
                unmockkObject(DownloadStorage)
            }

            coVerify(exactly = 0) { h.favoriteDao.clearAll() }
            coVerify(exactly = 0) { h.downloadTaskDao.deleteAllTasks() }
            coVerify(exactly = 0) { h.prefs.resetAccountScopedSettings() }
            coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
            verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
            // No delete was attempted and the gate stays parked outgoing.
            assertTrue(mangaDir.exists())
            assertEquals("uA", h.coordinator.pendingGateUid.value)
        }

    // ACC-05 cheap half: the post-deletion local wipe runs the shared
    // resetAccountScopedStores envelope inside the deletion transaction
    // block — the ACC-07/16 stores no longer depend on the following
    // sign-out reset racing process death.
    @Test
    fun postDeletionWipe_runsSharedStoreResetEnvelope() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness()
            val wiped = h.coordinator.wipeLocalAccountDataAfterDeletion()
            pumpUntilIdle()
            assertTrue(wiped)
            coVerify { h.favoriteDao.clearAll() }
            coVerify { h.prefs.resetAccountScopedSettings() }
            coVerify { h.readingStatsStore.resetAccountStats() }
            coVerify { h.syncManager.resetAccountScopedState() }
            verify { h.suggestionsManager.clear() }
            coVerify { h.cacheManager.clearHttpCache() }
        }
}
