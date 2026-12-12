package com.exapps.mangaworld.core.firebase

import com.google.firebase.auth.FirebaseUser
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fire-and-forget reporter behaviour with the HTTP poster replaced by a
 * recording fake: page events batch to the flush threshold, chapter reads
 * flush first then report, anonymous sessions report nothing, and a failed
 * flush re-queues instead of losing the batch silently. The reporter's
 * scope dispatcher is the test dispatcher, so [advanceUntilIdle] drives it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AchievementEventReporterTest {

    private data class Recorded(val event: String, val count: Int, val eventId: String)

    private fun sessionManager(anonymous: Boolean): FirebaseSessionManager {
        val sessionManager = mockk<FirebaseSessionManager>(relaxed = true)
        val user = mockk<FirebaseUser>(relaxed = true)
        every { user.isAnonymous } returns anonymous
        every { sessionManager.currentUser() } returns user
        return sessionManager
    }

    private fun reporter(
        dispatcher: CoroutineDispatcher,
        anonymous: Boolean,
        calls: MutableList<Recorded>,
        posterResult: () -> Boolean = { true },
    ): AchievementEventReporter {
        val reporter = AchievementEventReporter(sessionManager(anonymous), mockk<OkHttpClient>(relaxed = true), dispatcher)
        reporter.poster = { event, count, eventId ->
            calls += Recorded(event, count, eventId)
            posterResult()
        }
        return reporter
    }

    @Test
    fun batcher_thresholdAndRequeue() {
        val batcher = AchievementPageBatcher()
        assertEquals(0, batcher.add(4))
        assertEquals(10, batcher.add(6))
        assertEquals(10, batcher.takePending())
        assertEquals(0, batcher.takePending())
        assertEquals(3, batcher.requeue(3))
        batcher.clear()
        assertEquals(0, batcher.pendingCount())
    }

    @Test
    fun pageReads_flushAtThresholdWithBoundedCount() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val calls = mutableListOf<Recorded>()
            val reporter = reporter(dispatcher, anonymous = false, calls = calls)

            repeat(9) { reporter.recordPageRead(1) }
            advanceUntilIdle()
            assertTrue(calls.isEmpty())

            reporter.recordPageRead(1) // 10th page crosses the threshold
            advanceUntilIdle()
            assertEquals(1, calls.size)
            assertEquals("PAGE_READ", calls.single().event)
            assertEquals(10, calls.single().count)
            assertTrue(calls.single().eventId.isNotBlank())
        }
    }

    @Test
    fun chapterRead_flushesPendingPagesFirst() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val calls = mutableListOf<Recorded>()
            val reporter = reporter(dispatcher, anonymous = false, calls = calls)

            reporter.recordPageRead(3)
            reporter.recordChapterRead()
            advanceUntilIdle()
            assertEquals(
                listOf("PAGE_READ" to 3, "CHAPTER_READ" to 1),
                calls.map { it.event to it.count },
            )
        }
    }

    @Test
    fun anonymousSession_reportsNothing() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val calls = mutableListOf<Recorded>()
            val reporter = reporter(dispatcher, anonymous = true, calls = calls)

            repeat(15) { reporter.recordPageRead(1) }
            reporter.recordChapterRead()
            reporter.flushAsync()
            advanceUntilIdle()
            assertTrue(calls.isEmpty())
        }
    }

    @Test
    fun failedFlush_requeuesForNextTrigger() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val calls = mutableListOf<Recorded>()
            var failNext = true
            val reporter = reporter(dispatcher, anonymous = false, calls = calls) {
                if (failNext) { failNext = false; false } else true
            }

            reporter.recordPageRead(10)
            advanceUntilIdle()
            reporter.flushAsync() // retries the re-queued batch
            advanceUntilIdle()
            assertEquals(listOf(10, 10), calls.map { it.count })
            // Distinct eventIds per attempt (server-side dedupe is per eventId).
            assertTrue(calls[0].eventId != calls[1].eventId)
        }
    }
}
