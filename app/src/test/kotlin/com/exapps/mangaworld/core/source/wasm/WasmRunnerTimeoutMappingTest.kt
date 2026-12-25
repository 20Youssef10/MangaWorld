package com.exapps.mangaworld.core.source.wasm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave-2 timeout mapping predicate: a guest that blows its withTimeout
 * budget while the caller is still active must map to a NON-cancellation
 * failure (GuestTimeoutException → Result.failure → repository cache
 * fallback engages). Genuine caller cancellation must stay a
 * CancellationException so structured cancellation is never swallowed.
 */
class WasmRunnerTimeoutMappingTest {

    // TimeoutCancellationException's constructor is internal in coroutines
    // 1.11 — obtain a REAL instance by triggering withTimeout (CI run
    // 51863943571 compile error). Pure predicate test: runBlocking is safe.
    private fun realTimeout(): TimeoutCancellationException = runBlocking {
        try {
            withTimeout(1L) { delay(5_000L) }
            error("unreachable")
        } catch (e: TimeoutCancellationException) {
            e
        }
    }

    @Test
    fun timeoutWhileCallerActiveMapsToFailure() {
        assertTrue(isGuestTimeoutCancellation(realTimeout(), callerActive = true))
    }

    @Test
    fun timeoutAfterCallerCancelledStaysCancellation() {
        assertFalse(isGuestTimeoutCancellation(realTimeout(), callerActive = false))
    }

    @Test
    fun plainCancellationNeverMapsEvenWhenActive() {
        assertFalse(isGuestTimeoutCancellation(CancellationException("c"), callerActive = true))
        assertFalse(isGuestTimeoutCancellation(CancellationException("c"), callerActive = false))
    }

    @Test
    fun guestTimeoutExceptionIsNotACancellationException() {
        val mapped: Throwable = GuestTimeoutException("wasm guest timed out after 30000ms entry=1")
        assertFalse(mapped is CancellationException)
    }
}
