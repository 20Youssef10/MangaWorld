package com.exapps.mangaworld.core.data

import android.content.Context
import coil3.ImageLoader
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.ImageResult
import com.exapps.mangaworld.domain.model.ChapterPage
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * IMG-03: [ImagePrefetcher] batch lifecycle, verified off-device with a
 * fake loader. The fake stands in for Coil at the enqueue seam the
 * prefetcher actually drives: enqueue is synchronous and returns a
 * [Disposable] whose deferred the prefectcher's tracker job awaits.
 * Pins: overlapping batches are newest-wins (the older batch is
 * cancelled/disposed atomically), jobs + disposables are released on
 * completion (not retained until the next batch), and a metered network
 * skips prefetch entirely via the injectable seam. L-4: the Boolean
 * result reports whether registration actually happened (queued ->
 * true; metered refusal or nothing to queue -> false).
 */
class ImagePrefetcherTest {

    /** Coil disposable fake: dispose cancels the pending gate deferred. */
    private class FakeDisposable(
        override val job: Deferred<ImageResult>,
    ) : Disposable {
        var disposed: Boolean = false
            private set

        override val isDisposed: Boolean
            get() = disposed || !job.isActive

        override fun dispose() {
            disposed = true
            job.cancel()
        }
    }

    private lateinit var loader: ImageLoader
    private lateinit var enqueuedUrls: MutableList<String>
    private lateinit var disposablesByUrl: MutableMap<String, FakeDisposable>
    private lateinit var gatesByUrl: MutableMap<String, CompletableDeferred<ImageResult>>
    private lateinit var requestsByUrl: MutableMap<String, ImageRequest>
    private val result: ImageResult = mockk(relaxed = true)

    @Before
    fun setUp() {
        loader = mockk()
        enqueuedUrls = mutableListOf()
        disposablesByUrl = mutableMapOf()
        gatesByUrl = mutableMapOf()
        requestsByUrl = mutableMapOf()
        every { loader.enqueue(any()) } answers {
            val request = firstArg<ImageRequest>()
            val url = requestsByUrl.entries.first { it.value === request }.key
            enqueuedUrls += url
            val gate = CompletableDeferred<ImageResult>()
            gatesByUrl[url] = gate
            FakeDisposable(gate).also { disposablesByUrl[url] = it }
        }
    }

    private fun page(url: String) = ChapterPage(index = 0, url = url)

    private fun newPrefetcher(scope: CoroutineScope): ImagePrefetcher {
        val context = mockk<Context>(relaxed = true)
        val lazyLoader = mockk<Lazy<ImageLoader>>()
        every { lazyLoader.get() } returns loader
        return ImagePrefetcher(context, lazyLoader, scope).apply {
            // Unmetered by default; metered cases override the seam.
            isActiveNetworkMeteredProvider = { false }
            requestBuilder = { chapterPage, _ ->
                mockk<ImageRequest>(relaxed = true).also { requestsByUrl[chapterPage.url] = it }
            }
        }
    }

    @Test
    fun overlappingBatchesAreNewestWins() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)
        val urlA = "https://img.example/a.png"
        val urlB = "https://img.example/b.png"

        // L-4: a queued batch reports true.
        assertTrue(prefetcher.prefetchPages(listOf(page(urlA))))
        // Synchronous registration: tracked before any coroutine runs.
        assertEquals(1, prefetcher.trackedDisposableCount())
        assertEquals(1, prefetcher.trackedJobCount())

        // Batch B replaces A atomically: A's disposable is disposed and
        // its gate cancelled before B's tracker even starts.
        assertTrue(prefetcher.prefetchPages(listOf(page(urlB))))
        assertTrue("stale batch disposable must be disposed", disposablesByUrl[urlA]!!.disposed)
        assertTrue(gatesByUrl[urlA]!!.isCancelled)
        assertEquals(listOf(urlA, urlB), enqueuedUrls)

        dispatcher.advanceUntilIdle()
        assertEquals(1, prefetcher.trackedDisposableCount())
        assertEquals(1, prefetcher.trackedJobCount())

        // Completing the newest batch releases its tracking handles.
        gatesByUrl[urlB]!!.complete(result)
        dispatcher.advanceUntilIdle()
        assertEquals(0, prefetcher.trackedDisposableCount())
        assertEquals(0, prefetcher.trackedJobCount())
        assertFalse("a completed disposable is untracked, not disposed", disposablesByUrl[urlB]!!.disposed)
        scope.cancel()
    }

    @Test
    fun completionReleasesJobAndDisposableTracking() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)
        val url = "https://img.example/only.png"

        assertTrue(prefetcher.prefetchPages(listOf(page(url))))
        dispatcher.advanceUntilIdle()
        assertEquals(1, prefetcher.trackedDisposableCount())

        gatesByUrl[url]!!.complete(result)
        dispatcher.advanceUntilIdle()

        assertEquals(0, prefetcher.trackedDisposableCount())
        assertEquals(0, prefetcher.trackedJobCount())
        scope.cancel()
    }

    @Test
    fun cancelAllDisposesAndReleasesEverything() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)
        val url = "https://img.example/cancel-me.png"

        assertTrue(prefetcher.prefetchPages(listOf(page(url))))
        dispatcher.advanceUntilIdle()
        prefetcher.cancelAll()
        dispatcher.advanceUntilIdle()

        assertTrue(disposablesByUrl[url]!!.disposed)
        assertEquals(0, prefetcher.trackedDisposableCount())
        assertEquals(0, prefetcher.trackedJobCount())
        scope.cancel()
    }

    @Test
    fun meteredNetworkSkipsPrefetchSilently() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)
        prefetcher.isActiveNetworkMeteredProvider = { true }

        // L-4: the metered gate refuses before registration -> false, so
        // a caller dedup guard must not mark the chapter as prefetched.
        assertFalse(prefetcher.prefetchPages(listOf(page("https://img.example/metered.png"))))
        dispatcher.advanceUntilIdle()

        verify(exactly = 0) { loader.enqueue(any()) }
        assertEquals(0, prefetcher.trackedDisposableCount())
        assertEquals(0, prefetcher.trackedJobCount())
        scope.cancel()
    }

    @Test
    fun meteredCallCancelsPreviousUnmeteredBatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)
        val urlA = "https://img.example/started-unmetered.png"

        assertTrue(prefetcher.prefetchPages(listOf(page(urlA))))
        dispatcher.advanceUntilIdle()
        assertEquals(1, prefetcher.trackedDisposableCount())

        prefetcher.isActiveNetworkMeteredProvider = { true }
        // L-4: the metered replacement queues nothing -> false.
        assertFalse(prefetcher.prefetchPages(listOf(page("https://img.example/never.png"))))
        dispatcher.advanceUntilIdle()

        // The in-flight batch must not keep spending metered data.
        assertTrue(disposablesByUrl[urlA]!!.disposed)
        assertEquals(listOf(urlA), enqueuedUrls)
        assertEquals(0, prefetcher.trackedDisposableCount())
        scope.cancel()
    }

    @Test
    fun emptyBatchQueuesNothingAndReportsFalse() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)

        // L-4: no registration happened, so the result must be false —
        // a dedup guard marking "prefetched" on this would be wrong.
        assertFalse(prefetcher.prefetchPages(emptyList()))
        assertFalse(prefetcher.prefetchPages(listOf(page("https://img.example/x.png")), count = 0))
        dispatcher.advanceUntilIdle()

        verify(exactly = 0) { loader.enqueue(any()) }
        assertEquals(0, prefetcher.trackedDisposableCount())
        scope.cancel()
    }

    @Test
    fun countLimitsTheBatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val prefetcher = newPrefetcher(scope)
        val pages = (1..4).map { page("https://img.example/p$it.png") }

        assertTrue(prefetcher.prefetchPages(pages, count = 2))
        dispatcher.advanceUntilIdle()

        assertEquals(listOf(pages[0].url, pages[1].url), enqueuedUrls)
        scope.cancel()
    }
}
