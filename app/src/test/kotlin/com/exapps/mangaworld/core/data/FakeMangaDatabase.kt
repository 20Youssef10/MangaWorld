package com.exapps.mangaworld.core.data

import androidx.room.InvalidationTracker
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.dao.DownloadBatchDao
import com.exapps.mangaworld.core.data.local.dao.DownloadTaskDao
import com.exapps.mangaworld.core.data.local.dao.DownloadedMangaDao
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.HomeCacheDao
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.core.data.local.dao.PluginDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.data.local.dao.ReaderAnnotationDao
import com.exapps.mangaworld.core.data.local.dao.ReadingHistoryDao
import com.exapps.mangaworld.core.data.local.dao.ReadingProgressDao
import io.mockk.mockk
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Real-object [MangaDatabase] for JVM harnesses that drive Room's
 * `withTransaction` (LocalBackupManager.importFrom, DownloadQueueManager,
 * the FirebaseStartupCoordinator account-switch wipe) against mocked or
 * fake DAOs.
 *
 * Why not `mockk<MangaDatabase>(relaxed = true)`: Room 2.8.5's
 * `withTransaction` (androidx.room.RoomDatabase.android.kt,
 * `startTransactionCoroutine`) hands the block to `transactionExecutor`
 * and resumes the caller from a nested `runBlocking` on that executor
 * thread, in a context built from `suspendingTransactionContext` — a
 * FINAL `ThreadLocal<CoroutineContext>` getter whose field Room itself
 * initialises as plain `ThreadLocal<CoroutineContext>()` in the
 * RoomDatabase constructor — plus `beginTransaction` /
 * `setTransactionSuccessful` / `endTransaction`. Pinning those members
 * through MockK (including stubbing the final getter) still hung CI at
 * the first `withTransaction` test (runs 50433899417, 50439804592), so
 * the harness uses a real subclass instead: the constructor-initialised
 * ThreadLocal is Room's own, and the OPEN members it touches are
 * overridden with deterministic behaviour.
 *
 * The DAO getters are never exercised through the database in these
 * harnesses (DAOs are injected separately); they return relaxed mocks
 * defensively. `init(configuration)` is never called, so members backed
 * by lateinit configuration (`openHelper`, `inCompatibilityMode`, …)
 * must stay untouched — none of the production paths under test call
 * them (verified by grep over LocalBackupManager /
 * DownloadQueueManager / FirebaseStartupCoordinator).
 */
@Suppress("DEPRECATION")
class FakeMangaDatabase : MangaDatabase() {

    private val executor: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task).apply {
            isDaemon = true
            name = "fake-manga-db"
        }
    }

    // Room's transaction hand-off (startTransactionCoroutine) runs on this
    // executor from a worker thread — a direct/same-thread executor
    // deadlocks that hand-off under an outer runBlocking.
    override val transactionExecutor: Executor get() = executor
    override val queryExecutor: Executor get() = executor

    override fun beginTransaction() = Unit

    override fun setTransactionSuccessful() = Unit

    override fun endTransaction() = Unit

    override fun inTransaction(): Boolean = false

    // Real implementations would touch Looper/openHelper; never reached
    // on the overridden paths above, pinned no-op for safety.
    override fun assertNotMainThread() = Unit

    override fun assertNotSuspendingTransaction() = Unit

    override val isOpen: Boolean get() = false

    override fun createInvalidationTracker(): InvalidationTracker =
        throw UnsupportedOperationException("FakeMangaDatabase: no invalidation tracker")

    override fun clearAllTables() = Unit

    override fun favoriteDao(): FavoriteDao = mockk(relaxed = true)

    override fun readingHistoryDao(): ReadingHistoryDao = mockk(relaxed = true)

    override fun readChapterDao(): ReadChapterDao = mockk(relaxed = true)

    override fun readingProgressDao(): ReadingProgressDao = mockk(relaxed = true)

    override fun readerAnnotationDao(): ReaderAnnotationDao = mockk(relaxed = true)

    override fun mangaCacheDao(): MangaCacheDao = mockk(relaxed = true)

    override fun downloadTaskDao(): DownloadTaskDao = mockk(relaxed = true)

    override fun downloadBatchDao(): DownloadBatchDao = mockk(relaxed = true)

    override fun downloadedMangaDao(): DownloadedMangaDao = mockk(relaxed = true)

    override fun homeCacheDao(): HomeCacheDao = mockk(relaxed = true)

    override fun pluginDao(): PluginDao = mockk(relaxed = true)
}
