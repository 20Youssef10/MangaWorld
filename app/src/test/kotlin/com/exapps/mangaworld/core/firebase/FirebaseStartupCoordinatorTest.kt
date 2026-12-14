package com.exapps.mangaworld.core.firebase

import android.content.Context
import android.content.SharedPreferences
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
        val externalFilesDir: File
    )

    private fun newHarness(
        lastUid: String? = null,
        lastNamed: Boolean = false,
        currentUid: String = "uB",
        currentAnonymous: Boolean = false,
        libraryHasData: Boolean = false,
        snapshotFile: File? = File("account_switch_20260101_000000_1234567890123.json")
    ): Harness {
        val context = mockk<Context>(relaxed = true)
        val prefsStore = mockk<SharedPreferences>(relaxed = true)
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefsStore
        // M-1b: downloads root parent (real temp dir so capture/deletion
        // run against the real filesystem); empty unless a test seeds it.
        val externalParent = java.nio.file.Files.createTempDirectory("mw-coord-test").toFile()
        every { context.getExternalFilesDir(any()) } returns externalParent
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

        val prefs = mockk<AppPreferences>(relaxed = true)
        val downloadTaskDao = mockk<DownloadTaskDao>(relaxed = true)
        // M-1a: Room 2.6.1 withTransaction dispatches on transactionExecutor
        // (LocalBackupManagerImportTest/DownloadEngineTest pattern) — a
        // direct executor runs the wipe block inline.
        val database = mockk<MangaDatabase>(relaxed = true)
        every { database.transactionExecutor } returns java.util.concurrent.Executor { it.run() }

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
            bookmarkManager = bookmarkManager
        )
        return Harness(
            coordinator, favoriteDao, historyDao, annotationDao,
            readChapterDao, progressDao, syncManager, sessionManager, editor, prefsStore,
            backupManager, readingStatsStore, collectionManager, bookmarkManager, goalsStore,
            prefs, downloadTaskDao, database, externalParent
        )
    }

    @Test
    fun namedToNamedSwitch_wipesLibraryAndMergesFirst() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "uA", lastNamed = true, currentUid = "uB", currentAnonymous = false)
        h.coordinator.initialize()
        advanceUntilIdle()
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
        advanceUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        coVerify(exactly = 0) { h.historyDao.clearAll() }
        verify { h.editor.putString("last_sync_uid", "uB") }
    }

    @Test
    fun guestToNamedLogin_keepsLibraryButMergesFirst() = runTest(StandardTestDispatcher()) {
        val h = newHarness(lastUid = "anonX", lastNamed = false, currentUid = "uB", currentAnonymous = false)
        h.coordinator.initialize()
        advanceUntilIdle()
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
        advanceUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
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
        advanceUntilIdle()
        // Wipe attempted, flag NOT written, sync aborted before merge/push.
        coVerify { h.favoriteDao.clearAll() }
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
        coVerify(exactly = 0) { h.syncManager.pushLocalSnapshot(force = true) }

        // Retry: DAO now healthy, the SAME initialize() re-runs the wipe,
        // advances flags, and only then merges.
        coEvery { h.favoriteDao.clearAll() } returns Unit
        h.coordinator.initialize()
        advanceUntilIdle()
        coVerify(exactly = 2) { h.favoriteDao.clearAll() }
        verify { h.editor.putString("last_sync_uid", "uB") }
        coVerifyOrder {
            h.favoriteDao.clearAll()
            h.syncManager.mergeRemoteSnapshot()
        }
        coVerify { h.readingStatsStore.pruneOldStats(0) }
    }

    @Test
    fun namedToNamedSwitch_withNonEmptyLibrary_snapshotsBeforeWipeAndWritesFlag() =
        runTest(StandardTestDispatcher()) {
            val h = newHarness(
                lastUid = "uA", lastNamed = true, currentUid = "uB",
                currentAnonymous = false, libraryHasData = true
            )
            h.coordinator.initialize()
            advanceUntilIdle()
            coVerifyOrder {
                h.backupManager.exportAccountSwitchSnapshot(any())
                h.favoriteDao.clearAll()
                h.syncManager.mergeRemoteSnapshot()
            }
            verify { h.editor.putString("last_sync_uid", "uB") }
            coVerify { h.readingStatsStore.pruneOldStats(0) }
        }

    @Test
    fun confirmationGateDeclined_abortsWipeAndKeepsFlags() = runTest(StandardTestDispatcher()) {
        val h = newHarness(
            lastUid = "uA", lastNamed = true, currentUid = "uB",
            currentAnonymous = false, libraryHasData = true
        )
        h.coordinator.onAccountSwitchRequiresConfirmation = { false }
        h.coordinator.initialize()
        advanceUntilIdle()
        coVerify(exactly = 0) { h.favoriteDao.clearAll() }
        coVerify(exactly = 0) { h.backupManager.exportAccountSwitchSnapshot(any()) }
        verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
        coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
    }

    @Test
    fun snapshotFailure_abortsWipeAndKeepsFlags() = runTest(StandardTestDispatcher()) {
        val h = newHarness(
            lastUid = "uA", lastNamed = true, currentUid = "uB",
            currentAnonymous = false, libraryHasData = true, snapshotFile = null
        )
        h.coordinator.initialize()
        advanceUntilIdle()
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

            h.coordinator.initialize()
            advanceUntilIdle()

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
        advanceUntilIdle()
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
        advanceUntilIdle()
        assertNotNull(h.coordinator.pendingAccountSwitchConfirmation.value)
        h.coordinator.resolveAccountSwitchConfirmation(false)
        advanceUntilIdle()
        assertTrue(answer.isCompleted)
        assertEquals(false, answer.await())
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
                advanceUntilIdle()
            } finally {
                unmockkObject(DownloadStorage)
            }
            coVerify(exactly = 0) { h.favoriteDao.clearAll() }
            coVerify(exactly = 0) { h.downloadTaskDao.deleteAllTasks() }
            coVerify(exactly = 0) { h.prefs.resetAccountScopedSettings() }
            verify(exactly = 0) { h.editor.putString("last_sync_uid", "uB") }
            coVerify(exactly = 0) { h.syncManager.mergeRemoteSnapshot() }
        }
}
