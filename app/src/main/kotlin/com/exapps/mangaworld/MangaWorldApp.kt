package com.exapps.mangaworld

import com.exapps.mangaworld.R
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Constraints
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.BackoffPolicy
import androidx.work.NetworkType
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.ImageLoader
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import coil3.SingletonImageLoader
import com.google.firebase.appcheck.FirebaseAppCheck
import com.exapps.mangaworld.core.firebase.FirebaseStartupCoordinator
import com.exapps.mangaworld.core.firebase.FirebaseSyncWorker
import com.exapps.mangaworld.core.firebase.ReminderCheckWorker
import com.exapps.mangaworld.core.firebase.SuggestionNotificationWorker
import com.exapps.mangaworld.core.firebase.FavoriteDigestScheduler
import com.exapps.mangaworld.core.firebase.installAppCheckProvider
import com.exapps.mangaworld.core.widget.AppShortcutManager
import com.exapps.mangaworld.core.widget.WidgetRefreshScheduler
import com.exapps.mangaworld.core.util.suspendRunCatching
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class MangaWorldApp : Application(), Configuration.Provider, SingletonImageLoader.Factory {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var widgetRefreshScheduler: WidgetRefreshScheduler
    @Inject lateinit var appShortcutManager: AppShortcutManager
    @Inject lateinit var stellarDecryptInterceptor: com.exapps.mangaworld.core.data.remote.scraper.StellarDecryptInterceptor
    @Inject lateinit var firebaseStartupCoordinator: FirebaseStartupCoordinator
    @Inject lateinit var downloadQueueManager: com.exapps.mangaworld.core.data.download.DownloadQueueManager
    @Inject lateinit var downloadOrphanSweeper: com.exapps.mangaworld.core.data.download.DownloadOrphanSweeper
    @Inject lateinit var readingStatsStore: com.exapps.mangaworld.core.data.ReadingStatsStore
    @Inject lateinit var favoriteDigestScheduler: FavoriteDigestScheduler
    @Inject lateinit var pluginSyncScheduler: com.exapps.mangaworld.core.source.sync.PluginSyncScheduler
    @Inject lateinit var bundledPluginLoader: com.exapps.mangaworld.core.source.plugins.BundledPluginLoader
    @Inject lateinit var sourceUiMapper: com.exapps.mangaworld.core.source.plugins.SourceUiMapper

    // IO: every long-lived lane here (plugin bootstrap, download recovery,
    // orphan sweep, Firebase startup, the ACC-01 authState collector) is
    // Room/DataStore/file work — Default starved them behind CPU pools.
    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    /**
     * U-26 single ImageLoader. `newImageLoader()` below is the ONLY
     * Coil builder; injected consumers (Hilt `provideImageLoader` in
     * Modules.kt) resolve to this same instance via [sharedImageLoader],
     * so prefetch/widget/save paths share the browser — and the cache —
     * of Compose screens. Coil 3 replaced Coil 2's `ImageLoaderFactory`
     * with `SingletonImageLoader.Factory`: implementing it on the
     * Application makes Coil's singleton (`context.imageLoader`) resolve
     * to this same memoized instance — memoization stays ours on
     * purpose, so there is exactly one builder and one cache.
     */
    val sharedImageLoader: ImageLoader by lazy { buildSharedImageLoader() }

    override fun newImageLoader(context: Context): ImageLoader = sharedImageLoader

    private fun buildSharedImageLoader(): ImageLoader {
        // U-26 (single ImageLoader): this factory is the ONLY ImageLoader
        // builder. The deleted Hilt duplicate carried the Stellar CDN
        // decryption interceptor, so its absence here would silently break
        // StellarSaber `.bin` images for prefetch/widget/save paths.
        // The interceptor is host-scoped to
        // `cdn-stellarsaber.com` (pass-through for everything else) and is
        // NOT the U-23 host gate — it never rejects traffic, so display
        // images that already load through this client keep loading.
        val imageClient = okhttp3.OkHttpClient.Builder()
            // IMG-01: whole-call deadline + write timeout mirror the shared
            // scraper client (Modules.kt), so a hung image stream cannot pin
            // a Coil worker thread forever.
            .callTimeout(60, TimeUnit.SECONDS)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            // IMG-01: NETWORK guard mirroring the scraper gate's https /
            // userinfo / port / cross-host Cookie-strip discipline — but
            // WITHOUT the registry allow-list (U-23: Coil display traffic
            // must never be host-gated; that gating is what blanked every
            // image in v9.6.0). Network placement re-runs it per redirect hop.
            .addNetworkInterceptor(com.exapps.mangaworld.core.source.plugins.ImageFetchGateInterceptor())
            .apply {
                if (::stellarDecryptInterceptor.isInitialized) {
                    addInterceptor(stellarDecryptInterceptor)
                }
            }
            // Browser UA + language on every Coil load (10.0.0 fix): the
            // plain image client previously sent NO User-Agent, and some
            // image CDNs reject UA-less/non-browser requests outright
            // (img.mangasid.com: 403 without a browser UA, 200 with the app
            // UA — live-verified; mangasid "chapter images broken" despite
            // a working unlock POST). Mirrors the scraper client's UA
            // interceptor (Modules.kt) WITHOUT its host gate — the plain
            // client stays ungated by the U-23 decision, this only adds
            // the headers a browser would send.
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", com.exapps.mangaworld.core.data.remote.scraper.SCRAPER_USER_AGENT)
                    .header("Accept-Language", "ar,en;q=0.9")
                    .build()
                chain.proceed(req)
            }
            .build()
        return ImageLoader.Builder(this)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = imageClient))
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil_image_cache"))
                    // U-36: wired to the imageCacheLimitMb setting (mirrored
                    // synchronously in ImageCacheLimitStore — the DataStore
                    // value cannot be read here). Takes effect on next
                    // process start, when the ImageLoader is rebuilt.
                    .maxSizeBytes(com.exapps.mangaworld.core.data.ImageCacheLimitStore.readMb(this@MangaWorldApp).toLong() * 1024L * 1024L)
                    .build()
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(this@MangaWorldApp, 0.30) // Use 30% of app memory for image cache
                    .build()
            }
            .crossfade(true)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        // U-15 tripwire, Stage-1: penaltyLog only (not penaltyDeath). The
        // StrictMode walk in stage-1 surfaced residual Main-thread disk IO in
        // the debug build (the tripwire worked — it just can't be a death).
        // penaltyDeath crashed every debug start on devices still on old IO
        // paths; log-only keeps the tripwire alive while Stage 2 finishes
        // the remaining call-site catalogue.
        if (com.exapps.mangaworld.BuildConfig.DEBUG) {
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().detectNetwork()
                    .penaltyLog()
                    .build()
            )
        }
        com.facebook.FacebookSdk.sdkInitialize(this)
        initializeAppCheck()
        createNotificationChannels()
        // ACC-01/D3: drive the account-switch gate from live auth changes
        // for the whole process (the cold-start initialize() below covers
        // only the boot identity). Serialized inside the coordinator
        // against initialize(), so a sign-in can never merge/push ahead
        // of its gate; sign-out parks the gate on the retained named uid.
        applicationScope.launch { firebaseStartupCoordinator.collectAuthState() }
        // ACC-09: a headless-deferred switch (marker persisted, no UI host)
        // replays on the next interactive start. Activity.onCreate arms
        // the confirmation gate synchronously before onStart, so by the
        // first start the replay can publish through the same pending
        // flow MainActivity renders; the coordinator no-ops when no
        // marker is pending.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                applicationScope.launch { firebaseStartupCoordinator.replayPendingAccountSwitchIfAny() }
            }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        // Record app start time for inactivity reminder suppression
        getSharedPreferences("notification_prefs", MODE_PRIVATE)
            .edit().putLong("app_start_time", System.currentTimeMillis()).apply()
        widgetRefreshScheduler.schedule()
        scheduleFirebaseSync()
        scheduleAutoDownload()
        // The signed-pilot bootstrap is LOCAL work (APK assets + Room + prefs, no
        // network) and it gates every plugin override the app serves. It used to
        // run AFTER firebaseStartupCoordinator.initialize(), so a stalled
        // Firebase session left the app with NO plugin overrides for the whole
        // session -- and no diagnostic, because the coordinator never returned.
        // Observed on the 2-device cohort: boot logs appeared after ~50s, then
        // not at all for 150s+, while Firebase Auth was still in flight.
        // Independent launch + first in its own coroutine: the plugin subsystem
        // must never wait on the network.
        applicationScope.launch {
            // U-13: every call below is suspend. A bare `runCatching` swallowed
            // the CancellationException of a torn-down scope, so the work
            // looked "failed" in the log and the post-cancel side effects kept
            // running. `suspendRunCatching` rethrows it.
            suspendRunCatching { bundledPluginLoader.bootstrap() }
                .onFailure { android.util.Log.w("MangaWorldApp", "Pilot bootstrap failed: ${it.message}") }
            suspendRunCatching { sourceUiMapper.refresh() }
                .onFailure { android.util.Log.w("MangaWorldApp", "Plugin snapshot refresh failed: ${it.message}") }
        }
        applicationScope.launch {
            appShortcutManager.refreshDynamicShortcuts()
            // M-7 (B-M3/A): orphan recovery is pure local work (Room +
            // WorkManager) — run it AHEAD of the network-bound Firebase
            // startup so a stalled session/RC fetch cannot strand durable
            // download rows for the whole session (same defect class as
            // the v9.3.5 plugin bootstrap above). It stays sequential in
            // this coroutine rather than racing in its own: the
            // account-switch wipe now deletes download rows inside
            // initialize(), and recovery's upserts could resurrect a
            // wiped row if the two ran concurrently.
            // Re-enqueue durable download rows stranded by a crash between the Room write and
            // the WorkManager enqueue; without this they sit "pending" forever.
            suspendRunCatching { downloadQueueManager.recoverOrphanTasks() }
                .onFailure { android.util.Log.w("MangaWorldApp", "Download recovery failed: ${it.message}") }
            // B-F3 boot orphan sweep (local only, fail-safe): delete download
            // dirs whose metadata identifies a manga that no downloaded_manga
            // row and no non-cancelled task references — leftovers of a
            // failed account-switch file delete that LocalStorage's
            // syncFileSystemWithDatabase() would otherwise resurrect under
            // the new account. Sequential after recovery (its re-queued
            // rows are exactly what the sweep's task-status snapshot must
            // see) and ahead of the network-bound initialize(), so it can
            // never queue behind a stalled Firebase session and always
            // runs before any filesystem sync in this process. The sweep
            // first consumes the persisted pending-delete list (dirs the
            // account-switch coordinator captured pre-wipe whose post-commit
            // deletion failed) — even beside an empty downloaded_manga
            // table — under a DB-reference guard that keeps any directory
            // the new account has since re-downloaded.
            suspendRunCatching {
                downloadOrphanSweeper.sweep(
                    downloadsRoot = getExternalFilesDir(null)?.let { File(it, "downloads") },
                    pendingStoreFile = com.exapps.mangaworld.core.data.download.DownloadStorage
                        .pendingDeleteStoreFile(filesDir)
                )
            }.onFailure { android.util.Log.w("MangaWorldApp", "Download orphan sweep failed: ${it.message}") }
            firebaseStartupCoordinator.initialize()
            // Bound daily reading-stat maps (no-op when nothing to prune).
            suspendRunCatching { readingStatsStore.pruneOldStats() }
            // The pilot bootstrap and the mapper snapshot moved to their own
            // coroutine above: they are local work and must not queue behind
            // the network-bound Firebase startup.
        }
    }

    private fun initializeAppCheck() {
        try {
            val firebaseAppCheck = FirebaseAppCheck.getInstance()
            installAppCheckProvider(firebaseAppCheck)
            firebaseAppCheck.setTokenAutoRefreshEnabled(true)
        } catch (e: Exception) {
            android.util.Log.e("MangaWorldApp", "App Check initialization failed: ${e.message}")
        }
    }

    private fun scheduleFirebaseSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        // Use UPDATE policy so existing work gets updated with new constraints/backoff
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "firebase_sync_periodic",
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<FirebaseSyncWorker>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
                .addTag("firebase_sync")
                .build()
        )

        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "suggestion_notification_periodic",
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<SuggestionNotificationWorker>(12, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
                .addTag("suggestion_notification")
                .build()
        )

        // Favorite digest (sole chapter-update sweep) — scheduled via its own
        // Scheduler: 6h, settings/wifi-aware constraints, UPDATE policy (#9).
        applicationScope.launch { favoriteDigestScheduler.schedule() }
        // Phase 2B distribution poll (24h ETag-conditional; fail-closed, background).
        applicationScope.launch {
            suspendRunCatching { pluginSyncScheduler.schedule() }
                .onFailure { android.util.Log.w("MangaWorldApp", "Plugin sync schedule failed: ${it.message}") }
            // v9.1.1 bootstrap: the periodic worker alone never fires promptly
            // on fresh installs (first run is at the OS's discretion), which
            // left new sources undistributed for days with no user recourse.
            // A stale boot triggers one on-demand sweep; steady state stays quiet.
            suspendRunCatching { pluginSyncScheduler.requestNowIfStale() }
                .onFailure { android.util.Log.w("MangaWorldApp", "Plugin sync bootstrap failed: ${it.message}") }
        }

        // Inactivity reminders: the startup-time check is always suppressed by
        // the just-opened guard, so a daily background worker owns the check.
        // No network constraint — the check is a local history read.
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "reminder_check_periodic",
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<ReminderCheckWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.MINUTES)
                .addTag("reminder_check")
                .build()
        )
    }

    private fun scheduleAutoDownload() {
        com.exapps.mangaworld.core.data.download.AutoDownloadWorker.schedule(this)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)

            // Progress channel — silent / low importance so it doesn't spam
            manager.createNotificationChannel(
                NotificationChannel(
                    DOWNLOAD_CHANNEL_ID,
                    getString(R.string.channel_downloads),
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = getString(R.string.channel_downloads_desc) }
            )

            // Completion/failure channel — normal importance so user sees it
            manager.createNotificationChannel(
                NotificationChannel(
                    COMPLETE_CHANNEL_ID,
                    getString(R.string.channel_downloads_notif),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = getString(R.string.channel_downloads_notif_desc) }
            )

            manager.createNotificationChannel(
                NotificationChannel(
                    CLOUD_CHANNEL_ID,
                    getString(R.string.channel_cloud_sources),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { description = getString(R.string.channel_cloud_sources_desc) }
            )
        }
    }

    companion object {
        const val DOWNLOAD_CHANNEL_ID = "download_channel"
        const val COMPLETE_CHANNEL_ID = "complete_channel"
        const val CLOUD_CHANNEL_ID = "cloud_channel"
    }
}
