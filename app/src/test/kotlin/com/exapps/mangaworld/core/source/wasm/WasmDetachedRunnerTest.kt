package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wave-1F FE-03/FE-04/FE-22 over a fake [GuestEngine]:
 * - a guest wedged in (simulated) native code — ignoring both interrupt
 *   and termination — must not pin the caller: `invoke` returns within
 *   timeout + bounded cleanup, records wedged telemetry, and a second
 *   call completes on the remaining pool thread;
 * - timing out ONE of two concurrent calls terminates only that token;
 *   the innocent call still returns its bytes (no terminate-all);
 * - every call emits a queue-wait sample.
 */
class WasmDetachedRunnerTest {

    private class FakeEngine : GuestEngine {
        val terminated = ConcurrentHashMap.newKeySet<Long>()
        val started = ConcurrentHashMap.newKeySet<Long>()
        val wedgeLatch = CountDownLatch(1)
        val slowLatch = CountDownLatch(1)

        override fun invokeGuest(
            entryId: Int,
            ctxBytes: ByteArray,
            session: WasmBridgeSession,
            token: Long
        ): ByteArray {
            started.add(token)
            val ctx = String(ctxBytes, Charsets.UTF_8)
            return when {
                ctx.contains("wedge") -> {
                    // Wedged: ignores interrupt AND termination until the
                    // test releases the latch.
                    while (wedgeLatch.count > 0) {
                        try {
                            wedgeLatch.await(20, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            // Deliberately swallowed — a wedged native loop.
                        }
                    }
                    okBytes()
                }
                ctx.contains("slow") -> {
                    while (true) {
                        if (token in terminated) throw CancellationException("terminated")
                        val released = try {
                            slowLatch.await(20, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            false
                        }
                        if (released) break
                    }
                    if (token in terminated) throw CancellationException("terminated")
                    okBytes()
                }
                else -> okBytes()
            }
        }

        override fun onTimeout(token: Long) {
            terminated.add(token)
        }

        override fun terminateAll() {
            terminated.addAll(started)
        }

        override fun close() {}

        private fun okBytes(): ByteArray = "{\"ok\":true}".toByteArray(Charsets.UTF_8)
    }

    private fun runner(
        engine: FakeEngine,
        telemetry: RecordingPluginTelemetry,
        cleanupTimeoutMs: Long = 400L
    ): WasmRunner = WasmRunner(
        WasmTestSupport.manifest(),
        engine,
        WasmTestSupport.newDispatcher(),
        WasmTestSupport.FakeWasmFetcher(),
        WasmTestSupport.logger,
        telemetry,
        cleanupTimeoutMs
    )

    @Test
    fun wedgedGuestReturnsBoundedAndSecondCallCompletes() = runBlocking {
        val engine = FakeEngine()
        val telemetry = RecordingPluginTelemetry()
        val runner = runner(engine, telemetry)
        try {
            val startedNanos = System.nanoTime()
            try {
                runner.invoke(WasmContract.ENTRY_BROWSE, """{"mode":"wedge"}""", 300)
                fail("expected a guest timeout")
            } catch (e: GuestTimeoutException) {
                // Wave 2 contract: guest timeouts surface as
                // GuestTimeoutException by design (non-cancellation failure
                // so repository cache fallback engages) — see
                // isGuestTimeoutCancellation in WasmRunner.
            }
            val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000
            assertTrue(
                "wedged invoke took ${elapsedMs}ms (timeout 300 + cleanup bound 400 + slack)",
                elapsedMs < 4_000
            )
            assertEquals(1, telemetry.wasmWedged.size)
            assertEquals("wasmpilot", telemetry.wasmWedged.single().pluginId)
            assertTrue(telemetry.wasmQueueWaits.isNotEmpty())

            // The wedged guest still occupies one pool thread; the other
            // thread must serve a fresh call while it is latched.
            val out = runner.invoke(WasmContract.ENTRY_BROWSE, """{"mode":"fast"}""", 5_000)
            assertTrue(out, out.contains("\"ok\":true"))
        } finally {
            engine.wedgeLatch.countDown()
        }
    }

    @Test
    fun timingOutOneCallDoesNotKillConcurrentCall() = runBlocking {
        val engine = FakeEngine()
        val telemetry = RecordingPluginTelemetry()
        val runner = runner(engine, telemetry, cleanupTimeoutMs = 2_000L)
        try {
            // Wave 2: supervisorScope isolates the two invoke() children.
            // A guest timeout now surfaces as GuestTimeoutException (non-CE,
            // by design for cache fallback); a non-CE async-child failure
            // cancels a plain parent job, which would kill the innocent call
            // at the COROUTINE level — before wave 2 the timeout was a
            // CancellationException, exempt from parent cancellation, so the
            // FE-04 invariant (only the timed-out TOKEN is terminated) passed
            // incidentally. Supervisor scope restores the intended isolation:
            // the engine-level assertions below are unchanged.
          supervisorScope {
            val innocent = async {
                runner.invoke(WasmContract.ENTRY_BROWSE, """{"mode":"slow","call":"b"}""", 15_000)
            }
            // Wait until the innocent call is actually inside the guest.
            // delay(), not Thread.sleep: runBlocking is single-threaded, so a
            // blocking poll starves the innocent async coroutine's first
            // segment (it can never dispatch to the guest pool) and the
            // guest never starts.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (engine.started.isEmpty() && System.nanoTime() < deadline) {
                delay(10)
            }
            assertEquals(1, engine.started.size)

            val timedOut = async {
                runner.invoke(WasmContract.ENTRY_BROWSE, """{"mode":"slow","call":"a"}""", 400)
            }
            try {
                timedOut.await()
                fail("expected the short call to time out")
            } catch (e: GuestTimeoutException) {
                // Wave 2 contract: guest timeout → GuestTimeoutException
                // (non-cancellation failure, cache-fallback-engaging).
            }
            assertEquals(
                "exactly one token (the timed-out call) must be terminated",
                1, engine.terminated.size
            )

            engine.slowLatch.countDown()
            val out = innocent.await()
            assertTrue(out, out.contains("\"ok\":true"))
          }
        } finally {
            engine.slowLatch.countDown()
            engine.wedgeLatch.countDown()
        }
    }
}
