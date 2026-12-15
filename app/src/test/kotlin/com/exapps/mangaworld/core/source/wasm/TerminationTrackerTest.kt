package com.exapps.mangaworld.core.source.wasm

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fleet termination-race regression (9.9.x Crashlytics non-fatal):
 * `ScriptResultException: wasm guest trapped (terminated by user)` escaped
 * instead of `CancellationException` when concurrent calls on one engine
 * shared a single currentToken/terminateRequested pair — call B's
 * registration reset A's flag before A's catch read it. The per-token
 * tracker (production WamrGuestEngine) must isolate each call's flag:
 * terminating A never clears or sets B's flag retroactively, and calls
 * registering after a terminate-all snapshot are unaffected.
 */
class TerminationTrackerTest {

    @Test
    fun terminatingOneCallDoesNotClearAnotherCallsFlag() {
        val tracker = TerminationTracker()
        val flagA = tracker.register(1L)
        tracker.terminateAll()
        // Call B registers AFTER A's watchdog fired (the fleet interleaving):
        // with the old shared flag this reset A's terminateRequested=false.
        val flagB = tracker.register(2L)
        assertTrue("A stays terminated across B's registration", flagA.get())
        assertFalse("B starts unterminated", flagB.get())
    }

    @Test
    fun terminateOneMarksOnlyTheNamedCall() {
        val tracker = TerminationTracker()
        val flagA = tracker.register(1L)
        val flagB = tracker.register(2L)
        assertTrue(tracker.terminateOne(1L))
        assertTrue("named call A terminated", flagA.get())
        assertFalse("concurrent call B must be unaffected (FE-04)", flagB.get())
        assertFalse("unknown token is a no-op", tracker.terminateOne(99L))
        assertFalse(flagB.get())
    }

    @Test
    fun terminateAllSnapshotsOnlyCurrentlyActiveTokens() {
        val tracker = TerminationTracker()
        val flagA = tracker.register(1L)
        val snapshot = tracker.terminateAll()
        val flagB = tracker.register(2L)
        assertEquals(listOf(1L), snapshot)
        assertTrue(flagA.get())
        assertFalse(flagB.get())
    }

    @Test
    fun unregisterDoesNotAffectOtherFlags() {
        val tracker = TerminationTracker()
        val flagA = tracker.register(1L)
        val flagB = tracker.register(2L)
        tracker.unregister(2L)
        val snapshot = tracker.terminateAll()
        assertEquals(listOf(1L), snapshot)
        assertTrue(flagA.get())
        assertFalse(
            "unregistered B is not marked by a later terminate-all",
            flagB.get()
        )
    }

    @Test
    fun concurrentRegisterTerminateUnregisterNeverLosesTermination() {
        val tracker = TerminationTracker()
        val flags = ConcurrentLinkedQueue<Pair<Long, AtomicBoolean>>()
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = (1L..64L).map { token ->
                pool.submit {
                    start.await()
                    val flag = tracker.register(token)
                    flags += token to flag
                    tracker.terminateAll()
                    // A flag observed terminated must stay terminated for
                    // this registration object (monotonic per call).
                    if (flag.get()) {
                        tracker.unregister(token)
                        check(flag.get()) { "flag $token lost termination" }
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(64, flags.size)
    }

    @Test
    fun userTerminatedDetailMatchesNarrowly() {
        assertTrue(isWasmUserTerminated("Exception: terminated by user"))
        assertTrue(isWasmUserTerminated("wasm guest trapped (Exception: Terminated By User)"))
        assertFalse(isWasmUserTerminated("wasm guest trapped (out of bounds)"))
        assertFalse(isWasmUserTerminated(null))
        assertFalse(isWasmUserTerminated(""))
    }
}
