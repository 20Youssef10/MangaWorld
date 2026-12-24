package com.exapps.mangaworld.core.firebase

import android.util.Log
import coil3.network.HttpException
import coil3.request.ImageRequest
import com.google.firebase.perf.FirebasePerformance

private const val TAG = "CoilTracing"
private const val TRACE_NAME = "coil_image_load"

/**
 * Lightweight sampling: only trace ~10% of image loads to avoid exceeding
 * Firebase Performance custom trace limits. Uses a single shared trace
 * with counter metrics instead of creating a new trace per image.
 */
private val loadCounter = java.util.concurrent.atomic.AtomicLong(0L)

/**
 * IMG-04: pure surface mapper — no Firebase or Android types, so the JVM
 * suite can pin it (Firebase classes cannot initialise on the JVM).
 *
 * Maps the ACTUAL callers to short metric buckets BEFORE any truncation:
 * the old allow-list (`detail`, `reader`, `home`, …) matched none of the
 * real surface names (`reader_page`, `manga_cover`, …), so 100% of
 * sampled traces landed in `surface_other`, and `take(16)` truncated
 * `detail_related_cover` mid-name on top of that.
 *
 * Actual callers: `reader_page` / `prefetch_page` (ReaderImageRequest),
 * `manga_cover` (Components), `featured_cover` (HomeScreen),
 * `detail_cover` / `detail_related_cover` (MangaDetailScreen),
 * `collection_cover` (CollectionDetailScreen), `local_cover`
 * (LocalStorageScreen). Anything else is `other`.
 */
internal fun coilTraceSurface(surface: String): String = when (surface) {
    "reader_page", "prefetch_page" -> "reader"
    "manga_cover", "featured_cover" -> "home"
    "detail_cover", "detail_related_cover" -> "detail"
    "collection_cover" -> "lists"
    "local_cover" -> "downloads"
    else -> "other"
}

fun ImageRequest.Builder.withFirebaseTrace(surface: String): ImageRequest.Builder {
    // Sample 10% of image loads
    if (loadCounter.incrementAndGet() % 10 != 0L) return this

    // Each sample gets its own short trace that is always stopped, so it
    // flushes. (The old shared never-stopped trace could exceed max duration
    // and never upload.) IMG-04: the trace is NOT started here — building
    // a request (per composition) must not start a trace for a request
    // that may never execute; onStart starts it.
    val trace = runCatching {
        FirebasePerformance.getInstance().newTrace(TRACE_NAME).apply {
            putAttribute("sampling", "counter_based")
        }
    }.getOrNull() ?: return this
    val safeSurface = coilTraceSurface(surface)

    return listener(
        onStart = { _ ->
            runCatching { trace.start() }
            trace.incrementMetric("load_count", 1)
            trace.incrementMetric("surface_$safeSurface", 1)
        },
        onSuccess = { _, _ ->
            trace.incrementMetric("success_count", 1)
            runCatching { trace.stop() }
        },
        onError = { _, result ->
            trace.incrementMetric("failure_count", 1)
            // IMG-04: log the throwable's class name only (plus the HTTP
            // status for Coil HttpExceptions). The old `result.throwable`
            // toString could embed signed URLs/hosts in logcat.
            val throwable = result.throwable
            val failure = throwable.javaClass.name +
                (throwable as? HttpException)?.let { " http=${it.response.code}" }.orEmpty()
            Log.w(TAG, "Image load failed: $failure")
            runCatching { trace.stop() }
        },
        onCancel = { _ ->
            trace.incrementMetric("cancel_count", 1)
            runCatching { trace.stop() }
        }
    )
}
