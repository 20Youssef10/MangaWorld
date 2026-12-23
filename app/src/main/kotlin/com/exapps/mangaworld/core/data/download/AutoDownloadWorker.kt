package com.exapps.mangaworld.core.data.download

import android.content.Context
import android.net.ConnectivityManager
import com.exapps.mangaworld.R
import androidx.hilt.work.HiltWorker
import androidx.work.*
import com.exapps.mangaworld.core.data.local.dao.FavoriteDao
import com.exapps.mangaworld.core.data.local.dao.HomeCacheDao
import com.exapps.mangaworld.core.data.local.dao.MangaCacheDao
import com.exapps.mangaworld.core.data.local.dao.ReadChapterDao
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.ChapterNumberMilli
import com.exapps.mangaworld.domain.repository.MangaRepository
import com.exapps.mangaworld.domain.repository.SettingsRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit
import java.util.UUID

@HiltWorker
class AutoDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val favoriteDao: FavoriteDao,
    private val readChapterDao: ReadChapterDao,
    private val downloadQueueManager: DownloadQueueManager,
    private val mangaRepository: MangaRepository,
    private val settingsRepository: SettingsRepository,
    private val registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry,
    private val indexStore: com.exapps.mangaworld.core.source.plugins.PluginIndexStore,
    // DB-01 (Slice A2): detail/home cache eviction piggyback (see doWork).
    private val mangaCacheDao: MangaCacheDao,
    private val homeCacheDao: HomeCacheDao
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // DB-01 (Slice A2): piggyback the Room cache eviction on this
        // existing periodic (6 h) lane — the same TTL + row-cap calls as
        // ChapterCleanupWorker — at ENTRY, before the auto-download/wifi
        // early returns below, so the caches bound even for users who never
        // trigger a chapter cleanup. Best-effort: a GC failure must never
        // fail (or skip) the sweep.
        suspendRunCatching {
            val cutoff = System.currentTimeMillis() - ChapterCleanupWorker.CACHE_TTL_MS
            mangaCacheDao.evictOlderThan(cutoff)
            mangaCacheDao.evictBeyondCap(ChapterCleanupWorker.CACHE_CAP)
            homeCacheDao.evictOlderThan(cutoff)
        }
        val settings = settingsRepository.getAppSettings().first()
        if (!settings.autoDownloadNewChapters) return Result.success()
        if (settings.downloadOnWifiOnly && isNetworkMetered()) return Result.success()

        // NET-11 pre-flight: below the engine's 500 MB reserve floor on the
        // downloads volume, skip the whole sweep (one audit line, no
        // per-manga spam, success so the 6h cadence is preserved) instead
        // of enqueueing chapters that will fail mid-write against a full disk.
        val downloadsRoot = java.io.File(applicationContext.getExternalFilesDir(null), "downloads")
        if (!hasStorageReserve(availableBytesOn(downloadsRoot))) {
            android.util.Log.w(
                "AutoDownload",
                "skipped sweep: free space below reserve floor on downloads volume"
            )
            return Result.success()
        }

        val favorites = favoriteDao.getFavoritesList()
        // Slice 4: installed remotes are known-online for auto-download too.
        val knownIds = com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
            .knownOnlineIds(registry, indexStore)

        for (favorite in favorites) {
            // Imported/local entries live on disk — no scraper to query.
            if (com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isLocal(favorite.sourceId) || favorite.mangaId.startsWith("imported_")) continue
            try {
                if (!com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds.isKnownOnline(favorite.sourceId, knownIds)) continue
                val source = com.exapps.mangaworld.core.source.plugins.SourceId(favorite.sourceId)
                val detail = mangaRepository.getMangaDetail(favorite.slug, source).getOrNull() ?: continue
                val readChapters = readChapterDao.getReadChapters(favorite.mangaId).first().toSet()

                // Sort chapters by number descending, find the highest read chapter
                val sortedChapters = detail.chapters.sortedByDescending { it.number }
                val lastReadChapterNumber = sortedChapters
                    .firstOrNull { ChapterNumberMilli.fromFloat(it.number)?.let { milli -> milli in readChapters } == true }?.number ?: 0f

                // Get next 3 unread chapters AFTER the last read one
                val unreadChapters = sortedChapters
                    .filter {
                        it.number > lastReadChapterNumber &&
                            ChapterNumberMilli.fromFloat(it.number)?.let { milli -> milli in readChapters } != true
                    }
                    .sortedBy { it.number }
                    .take(3)

                for (chapter in unreadChapters) {
                    val alreadyDownloaded = downloadQueueManager.isChapterDownloaded(
                        favorite.mangaId, chapter.url
                    )
                    if (alreadyDownloaded) continue

                    val pages = mangaRepository.getChapterPages(
                        chapter.url, source
                    ).getOrNull() ?: continue

                    if (pages.isNotEmpty()) {
                        // Minimal metadata so auto chapters enter the offline
                        // library (row + cover + metadata.json) like manual ones.
                        val autoMetadata = com.exapps.mangaworld.core.data.local.entity.DownloadedMangaEntity(
                            mangaId = favorite.mangaId,
                            slug = favorite.slug,
                            title = favorite.title,
                            coverUrl = favorite.coverUrl,
                            sourceId = source.value
                        )
                        downloadQueueManager.enqueueAndRun(
                            taskId = "auto_${UUID.randomUUID()}",
                            mangaId = favorite.mangaId,
                            mangaTitle = favorite.title,
                            mangaMetadata = autoMetadata,
                            chapterUrl = chapter.url,
                            chapterTitle = chapter.title
                                ?: applicationContext.getString(R.string.fmt_059, chapter.displayNumber),
                            pages = pages,
                            wifiOnly = settings.downloadOnWifiOnly,
                            referer = chapter.url,
                            sourceId = source.value,
                            mangaSlug = favorite.slug
                        )
                    }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                // U-20: per-manga correlation log (was silent continue).
                val correlationId = "auto_manga_${favorite.mangaId}_${System.currentTimeMillis()}"
                android.util.Log.w(
                    "AutoDownload",
                    "[$correlationId] failed manga=${favorite.mangaId} " +
                        "cause=${exception.javaClass.simpleName}: ${exception.message?.take(160)}"
                )
                continue
            }
        }

        return Result.success()
    }

    /**
     * NET-11 seam: available bytes on [dir]'s volume — StatFs, falling back
     * to [java.io.File.usableSpace] when StatFs is unavailable (JVM stub in
     * unit tests; an unmounted Android volume reports 0 from both, which
     * fails safe into the reserve check). Mirrors the engine's provider.
     */
    internal fun availableBytesOn(dir: java.io.File): Long = availableBytesOnVolume(dir)

    private fun isNetworkMetered(): Boolean =
        applicationContext.getSystemService(ConnectivityManager::class.java)
            ?.isActiveNetworkMetered
            ?: true

    companion object {
        private const val WORK_NAME = "auto_download_periodic"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<AutoDownloadWorker>(
                6, TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}

/** NET-11 pure predicate: at/above the engine reserve floor. Top-level so the JVM suite can pin it without a Worker instance. */
internal fun hasStorageReserve(availableBytes: Long): Boolean =
    availableBytes >= ChapterDownloadEngine.MIN_FREE_BYTES
