package com.exapps.mangaworld.core.data

import android.content.Context
import android.net.ConnectivityManager
import coil3.ImageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import com.exapps.mangaworld.core.di.ApplicationScope
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.ReaderImageFilter
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * IMG-03: batch replacement is atomic and completion-tracked.
 *
 * The previous shape registered the Coil [Disposable] inside a `launch`
 * in the caller's `coroutineScope`, so two overlapping [prefetchPages]
 * calls could interleave `cancelAll()` with registration and resurrect
 * the older batch over the newer one; disposables were also retained
 * until the next batch because nothing removed them on completion.
 *
 * Now: one lock + generation counter guards cancel-and-replace, the
 * request is built and enqueued SYNCHRONOUSLY (the [Disposable] is
 * registered before any coroutine starts), and a tracker job launched
 * in the injected [ApplicationScope] awaits the disposable's deferred
 * (Coil's enqueue runs the same execute pipeline on its own scope) and
 * removes both handles in `finally`. Jobs run in this singleton's own
 * scope — not the caller's — so [prefetchPages] returns as soon as the
 * batch is registered, exactly as the enqueue-based version did, and a
 * slow page cannot hold the caller's append/preload job hostage.
 * [cancelAll] (chapter switch) disposes and cancels through the same
 * lock, so a stale batch can never outlive the call that replaced it.
 */
@Singleton
class ImagePrefetcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val imageLoader: Lazy<ImageLoader>,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val lock = Any()

    // Guarded by lock: bumped on every batch replacement and cancelAll,
    // so a registration racing a newer batch is disposed, never tracked.
    private var generation = 0L
    private val trackedJobs = mutableSetOf<Job>()
    private val trackedDisposables = mutableSetOf<Disposable>()

    /**
     * IMG-03 metered-network seam, mirroring
     * `AutoDownloadWorker.isNetworkMetered` (fail-safe metered when the
     * connectivity service is unavailable). Prefetch is speculative
     * warming only, so it never spends metered data; display loads are
     * not gated. Internal var follows the `ChapterDownloadEngine`
     * `availableBytesProvider` precedent so JVM tests can pin it.
     * `ACCESS_NETWORK_STATE` is already declared in the manifest.
     */
    internal var isActiveNetworkMeteredProvider: () -> Boolean = {
        context.getSystemService(ConnectivityManager::class.java)
            ?.isActiveNetworkMetered
            ?: true
    }

    /**
     * Request-building seam: production funnels through the shared
     * [ReaderImageRequest] builder (see below); JVM tests substitute
     * lightweight fakes instead of driving a real Coil request builder.
     */
    internal var requestBuilder: (ChapterPage, ReaderImageFilter) -> ImageRequest = { page, imageFilter ->
        ReaderImageRequest.pageRequest(
            context = context,
            page = page,
            imageFilter = imageFilter,
            trace = "prefetch_page",
        )
    }

    fun cancelAll() {
        synchronized(lock) {
            generation++
            cancelTrackedLocked()
        }
    }

    /**
     * U-26: warms the SAME loader + cache keyspace the reader renders
     * from. Screens use `ctx.imageLoader` (Coil singleton factory) and
     * this prefetcher's injected [ImageLoader] used to be a separate Hilt
     * instance — the Hilt binding now delegates to `SingletonImageLoader`,
     * so `imageLoader.get()` here IS the display loader. Requests are
     * built by the shared [ReaderImageRequest] (decode-capped size,
     * INEXACT, display-matching transformation/software gating), so a
     * prefetched page is a memory-cache hit when the reader reaches it.
     *
     * Name and parameters unchanged for the existing callers:
     * [ReaderViewModel] and `ReaderAdjacentChapters` call it exactly
     * this way (and may ignore the result).
     *
     * @return true when at least one request was queued (registration
     *   happened); false when nothing was queued — the metered gate
     *   refused, the batch was superseded before any registration, or
     *   there was nothing to queue. L-4: callers that dedup by marking
     *   a chapter "prefetched" must only do so on true, or a metered
     *   skip would suppress the retry once the network is unmetered.
     */
    suspend fun prefetchPages(
        pages: List<ChapterPage>,
        count: Int = pages.size.coerceAtMost(6),
        imageFilter: ReaderImageFilter = ReaderImageFilter.NONE,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val selected = pages.take(count)
        // Atomic replacement: the generation bump and the cancellation of
        // the previous batch happen in the same critical section, so no
        // interleaving can resurrect the older batch afterwards.
        val myGeneration: Long
        synchronized(lock) {
            myGeneration = ++generation
            cancelTrackedLocked()
        }
        // Metered gate (checked AFTER cancelling the previous batch, so a
        // batch started on an unmetered network cannot keep spending
        // metered data when this call finds the network metered). Skips
        // silently — prefetch is best-effort warming, never user intent.
        if (isActiveNetworkMeteredProvider()) return false

        val loader = imageLoader.get()
        var queuedAny = false
        selected.forEach { page ->
            // Synchronous registration: build + enqueue + track the
            // Disposable here, not inside a launched coroutine, so a
            // racing cancel/replacement can always reach it.
            val disposable = loader.enqueue(requestBuilder(page, imageFilter))
            val registered = synchronized(lock) {
                if (myGeneration == generation) {
                    trackedDisposables.add(disposable)
                    true
                } else {
                    // A newer batch replaced us while enqueuing: dispose
                    // immediately and launch nothing.
                    runCatching { disposable.dispose() }
                    false
                }
            }
            if (!registered) return@forEach
            queuedAny = true

            val job = scope.launch {
                try {
                    disposable.job.await()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort warming: a failed page is simply not
                    // prefetched; the display load retries on its own.
                } finally {
                    // Capture the job OUTSIDE the critical section:
                    // currentCoroutineContext() is a suspension point and
                    // must never run inside synchronized (compile error).
                    val completedJob = currentCoroutineContext()[Job]
                    synchronized(lock) {
                        trackedDisposables.remove(disposable)
                        completedJob?.let { trackedJobs.remove(it) }
                    }
                }
            }
            synchronized(lock) {
                if (myGeneration == generation && job.isActive) {
                    trackedJobs.add(job)
                }
            }
        }
        return queuedAny
    }

    /** Caller holds [lock]. Cancels tracker jobs and disposes Coil work. */
    private fun cancelTrackedLocked() {
        trackedJobs.forEach { it.cancel() }
        trackedJobs.clear()
        trackedDisposables.forEach { runCatching { it.dispose() } }
        trackedDisposables.clear()
    }

    /** Test visibility: in-flight tracker jobs (IMG-03 release contract). */
    internal fun trackedJobCount(): Int = synchronized(lock) { trackedJobs.size }

    /** Test visibility: retained Coil disposables (IMG-03 release contract). */
    internal fun trackedDisposableCount(): Int = synchronized(lock) { trackedDisposables.size }
}
