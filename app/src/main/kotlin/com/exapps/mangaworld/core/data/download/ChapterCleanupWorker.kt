package com.exapps.mangaworld.core.data.download

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.exapps.mangaworld.core.data.local.dao.HomeCacheDao
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.core.util.ActiveChapterRegistry
import com.exapps.mangaworld.core.util.suspendRunCatching
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class ChapterCleanupWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val downloadQueueManager: DownloadQueueManager,
    // DB-01: the detail/home caches evict from this existing cleanup lane
    // (no new worker/schedule). Both DAOs are Hilt-provided singletons.
    private val mangaCacheDao: MangaCacheDao,
    private val homeCacheDao: HomeCacheDao
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mangaId = inputData.getString(KEY_MANGA_ID) ?: return Result.failure()
        val chapterUrl = inputData.getString(KEY_CHAPTER_URL) ?: return Result.failure()
        // IMG-08: never delete files under a chapter that is open in the
        // reader right now (live file:// loads). Defer via WorkManager
        // backoff retry instead; the reader unregisters on chapter switch
        // / clear, so a later attempt proceeds. Registry is in-memory, so
        // a process death (reader gone with it) never defers forever.
        if (ActiveChapterRegistry.isActive(mangaId, chapterUrl)) return Result.retry()
        return suspendRunCatching {
            downloadQueueManager.deleteDownloadedChapterDir(mangaId, chapterUrl)
            // U-36: piggyback the terminal download_batches GC on this cleanup
            // run (no new worker/schedule). Best-effort — a GC failure must
            // never fail the chapter cleanup.
            suspendRunCatching { downloadQueueManager.gcTerminalBatches() }
            // DB-01: piggyback cache eviction on the same lane. TTL first
            // (30 days), then the row cap (newest 1000 detail rows); home
            // cache rows are per-source snapshots, so TTL alone bounds them.
            // Best-effort like the GC above — never fails the chapter cleanup.
            suspendRunCatching {
                val now = System.currentTimeMillis()
                val cutoff = now - CACHE_TTL_MS
                mangaCacheDao.evictOlderThan(cutoff)
                mangaCacheDao.evictBeyondCap(CACHE_CAP)
                homeCacheDao.evictOlderThan(cutoff)
            }
            Result.success()
        }.getOrElse {
            // deleteDownloadedChapterDir swallows its own errors, so reaching here
            // is already unexpected — fail closed after 3 attempts, don't loop forever.
            if (runAttemptCount >= 3) Result.failure() else Result.retry()
        }
    }

    companion object {
        const val KEY_MANGA_ID = "cleanup_manga_id"
        const val KEY_CHAPTER_URL = "cleanup_chapter_url"

        /** DB-01: detail/home cache TTL — rows older than this are evicted. */
        const val CACHE_TTL_MS = 30L * 24L * 60L * 60L * 1000L

        /** DB-01: newest detail-cache rows kept after the TTL pass. */
        const val CACHE_CAP = 1000
    }
}
