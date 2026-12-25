package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginTelemetry
import com.exapps.mangaworld.core.source.guesthost.GuestBridgeException
import com.exapps.mangaworld.core.source.guesthost.GuestCompileException
import com.exapps.mangaworld.core.source.guesthost.GuestException
import com.exapps.mangaworld.core.source.guesthost.GuestLogger
import com.exapps.mangaworld.core.source.guesthost.GuestResultException
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * UI sweep wave 2: a guest that blows its `withTimeout` budget surfaces as a
 * [TimeoutCancellationException] while the CALLER is still active; genuine
 * caller cancellation surfaces with an inactive context. Only the former may
 * be mapped to a non-cancellation failure result (see [GuestTimeoutException])
 * — mapping caller cancellation the same way would swallow structured
 * cancellation. Pure seam for JVM tests.
 */
internal fun isGuestTimeoutCancellation(e: CancellationException, callerActive: Boolean): Boolean =
    e is TimeoutCancellationException && callerActive

/**
 * Guest wall-clock timeout (`manifest.timeoutMs` via `withTimeout`), mapped
 * from the timeout's [TimeoutCancellationException] so callers receive an
 * ordinary failure `Result` — repository cache-fallbacks then engage instead
 * of the load coroutine dying in a latched loading state. Deliberately NOT a
 * [CancellationException]: `WasmScraper` rethrows cancellations but folds
 * every other [Exception] into `Result.failure`, which is the desired shape.
 */
internal class GuestTimeoutException(message: String) : GuestException(message)

/**
 * `WasmRunner` — execution of one signed `source.wasm` guest under the
 * frozen ABI (`tmp/plan/wasm-contract-freeze.md` §1), behind the
 * [GuestEngine] seam (slice 7).
 *
 * Production backend is [WamrGuestEngine] (JNI/WAMR — the only backend
 * that runs on API 26; Chicory cannot initialise there, see
 * `tmp/plan/phase0-decision-record.md`). The Chicory implementation lives
 * on in test sources as the JVM test engine. Everything except guest
 * execution is backend-invariant and stays here:
 *
 * - module loaded/validated ONCE per runner at [WasmRunnerFactory.create]
 *   (byte cap + sha256 pin + engine shape gate), instantiated FRESH per
 *   call by the engine — no guest state, document handles or bridge
 *   counters leak between calls (freeze §1.1; pinned by test);
 * - a fresh [WasmBridgeSession] per call handed to the engine;
 * - result copy-out bounded by [WasmContract.WASM_MAX_RESULT_BYTES],
 *   strict UTF-8 + strict JSON (duplicate keys rejected) result check;
 * - wall-clock timeout (below). DTO mapping stays in `WasmScraper` over
 *   the shared validators.
 *
 * Termination (FE-03/FE-04): the guest runs detached in a runner-owned
 * supervisor scope on the dedicated dispatcher — NOT as a `coroutineScope`
 * child, because structured concurrency would make the caller wait for a
 * wedged child however the body exits. The runner allocates a per-call
 * token before dispatch and passes it to the engine; on
 * timeout/caller-cancellation it calls [GuestEngine.onTimeout] with THAT
 * token only (WAMR: `wasm_runtime_terminate` for that instance; Chicory
 * test engine: interrupt that call's thread) AND interrupts the executing
 * thread, then waits in `NonCancellable` for at most
 * [WasmContract.WASM_CLEANUP_TIMEOUT_MS] for unwind. A guest still wedged
 * after the bound is abandoned (its coroutine cancelled, completion
 * logged when it eventually unwinds) with wedged-guest telemetry — the
 * caller always returns in bounded time; only the pool thread stays
 * occupied, never the caller. Queue-wait vs total time is sampled per
 * call (FE-22; the pool size itself stays 2 pending measurement).
 * `ExecutorService.shutdown()` alone would never do this (it never
 * interrupts/terminates a running task). The interrupt flag is cleared
 * before the pooled thread is released so it stays reusable.
 */
interface WasmEntryInvoker {
    suspend fun invoke(entryId: Int, ctxJson: String, timeoutMs: Int): String
}

class WasmRunner internal constructor(
    val manifest: PluginManifest,
    private val engine: GuestEngine,
    private val dispatcher: CoroutineDispatcher,
    private val fetcher: WasmFetcher,
    private val logger: GuestLogger,
    private val telemetry: PluginTelemetry? = null,
    private val cleanupTimeoutMs: Long = WasmContract.WASM_CLEANUP_TIMEOUT_MS
) : WasmEntryInvoker {

    /** Detached guest scope (FE-03): caller cancellation/timeout never structurally waits on a guest child. */
    private val guestScope = CoroutineScope(SupervisorJob() + dispatcher)

    private val logTag: String get() = "wasm:${manifest.id.value}"

    /**
     * Releases the loaded guest module (OVER-08) via the engine (WAMR:
     * refcounted `destroyModule`; Chicory: flag + interrupt). Called when
     * this runner is displaced in the registry. Idempotent.
     */
    fun close() {
        try {
            engine.close()
        } catch (_: Exception) {
            // Teardown must never break a runner swap.
        }
        guestScope.cancel()
    }

    /**
     * Runs one entry: fresh guest instance, `ctxJson` laid out via the
     * guest's own `mw_alloc` (engine-side), result copied out and
     * JSON-checked.
     *
     * @param entryId freeze §1.2 id (0–5); anything else is a bridge error.
     * @param timeoutMs wall-clock budget (freeze Q7; slice 2 passes
     *   `manifest.timeoutMs`).
     * @return the guest's result JSON text. The optional `genres` entry
     *   trapping with no recorded import error returns `"[]"` (freeze
     *   §1.4) via the engine's trap mapping.
     * @throws CancellationException on caller cancellation or timeout —
     *   propagated, never wrapped (freeze §1.4).
     */
    override suspend fun invoke(entryId: Int, ctxJson: String, timeoutMs: Int): String {
        if (!WasmContract.isKnownEntry(entryId)) {
            throw GuestBridgeException("unknown wasm entry id $entryId")
        }
        if (timeoutMs <= 0) {
            throw GuestBridgeException("wasm timeoutMs must be positive")
        }
        val ctxBytes = ctxJson.toByteArray(Charsets.UTF_8)
        // FE-04: the runner owns token allocation; the engine registers
        // the session under it and its watchdog names only this call.
        val token = WasmBridgeDispatch.allocateToken()
        val submittedNanos = System.nanoTime()
        val guestStartedNanos = AtomicLong(0L)
        val guestThread = AtomicReference<Thread?>(null)
        val abandoned = AtomicBoolean(false)
        val deferred = guestScope.async {
            guestStartedNanos.set(System.nanoTime())
            guestThread.set(Thread.currentThread())
            try {
                executeGuest(entryId, ctxBytes, token)
            } finally {
                guestThread.set(null)
                // Clear a delivered interrupt so the pooled thread is
                // reusable (the Chicory test engine leaves it set).
                Thread.interrupted()
            }
        }
        deferred.invokeOnCompletion { cause ->
            if (abandoned.get()) {
                logger.log(
                    "warn", logTag,
                    "wedged guest finished after abandon token=$token " +
                        "cause=${cause?.javaClass?.simpleName ?: "none"}"
                )
            }
        }
        val entryName = WasmContract.ENTRY_NAMES.getOrNull(entryId) ?: entryId.toString()
        try {
            return withTimeout(timeoutMs.toLong()) { deferred.await() }
        } catch (e: CancellationException) {
            // Wave 2: captured BEFORE the NonCancellable cleanup below (the
            // caller's context is restored afterwards, but sampling first
            // keeps the predicate honest regardless of block shape).
            val guestTimedOut = isGuestTimeoutCancellation(e, currentCoroutineContext().isActive)
            engine.onTimeout(token)
            guestThread.get()?.interrupt()
            val cleanupStart = System.nanoTime()
            // FE-03 bounded cleanup: a cooperating guest unwinds here in
            // milliseconds; a wedged one is abandoned at the bound rather
            // than pinning the caller forever. NonCancellable keeps a
            // caller cancellation from aborting the cleanup wait itself.
            val completed = withContext(NonCancellable) {
                withTimeoutOrNull(cleanupTimeoutMs) {
                    try {
                        deferred.await()
                    } catch (ce: CancellationException) {
                        // Guest unwound AS cancellation (terminated) counts
                        // as completed; the cleanup timeout itself throws
                        // while the guest is still running — rethrow so
                        // withTimeoutOrNull reports the bound. The
                        // abandoned-check is deferred.isCompleted.
                        if (!deferred.isCompleted) throw ce
                    } catch (_: Exception) {
                        // The terminated guest failure unwinding: completed.
                    }
                    true
                }
            } ?: false
            val cleanupMs = (System.nanoTime() - cleanupStart) / 1_000_000
            if (!completed) {
                abandoned.set(true)
                deferred.cancel()
                try {
                    telemetry?.logWasmWedged(
                        manifest.id.value, entryName, manifest.version,
                        timeoutMs.toLong(), cleanupMs
                    )
                } catch (_: Exception) {
                    // Telemetry must never mask the original cancellation.
                }
                logger.log(
                    "warn", logTag,
                    "wedged guest abandoned token=$token entry=$entryName " +
                        "timeoutMs=$timeoutMs cleanupMs=$cleanupMs"
                )
            }
            // Guest stall (caller still active): ordinary failure result for
            // the caller. Genuine caller cancellation keeps propagating CE.
            if (guestTimedOut) {
                throw GuestTimeoutException(
                    "wasm guest timed out after ${timeoutMs}ms entry=$entryName"
                )
            }
            throw e
        } finally {
            val totalMs = (System.nanoTime() - submittedNanos) / 1_000_000
            val started = guestStartedNanos.get()
            // Never-started (queued past the timeout) reads as fully queued.
            val queueWaitMs = if (started > 0L) {
                (started - submittedNanos) / 1_000_000
            } else {
                totalMs
            }
            try {
                telemetry?.logWasmQueueWait(
                    manifest.id.value, entryName, manifest.version,
                    queueWaitMs.coerceAtLeast(0L), totalMs.coerceAtLeast(0L)
                )
            } catch (_: Exception) {
                // Telemetry must never mask the call outcome.
            }
        }
    }

    private fun executeGuest(entryId: Int, ctxBytes: ByteArray, token: Long): String {
        val session = WasmBridgeSession(manifest, fetcher, logger)
        val bytes = try {
            engine.invokeGuest(entryId, ctxBytes, session, token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // CF surfacing (10.0.0, entry-aware revision): on solver-routed
            // entries (detail/pages/search) a trapping guest whose fetch
            // hit a Cloudflare challenge surfaces the typed challenge the
            // theme path throws from fetchDocument, not the generic script
            // HTTP failure — ViewModels route CloudflareChallengeException
            // to the WebView solver and the health monitor excludes it
            // from drift counting. Home/browse keep their original failure
            // (their guests probe and degrade; Home has no solver surface).
            // Cancellation above always wins.
            if (entryId in WasmContract.CF_SURFACE_ENTRIES) {
                session.cloudflareChallenge?.let { throw it }
            }
            throw e
        }
        val text = decodeGuestUtf8(bytes)
            ?: throw GuestResultException("wasm result is not valid UTF-8")
        val node = validateJson(text)
        // Probing guests recover from a refused fetch by returning an empty
        // primary result (areascans/starz try_fetch sites). On
        // solver-routed entries (detail/pages/search) that empty success,
        // when a CF challenge was recorded during the call, is the
        // challenge wearing a success shape: surface it typed instead of
        // letting it count as empty-pages drift. Home/browse empties are
        // deliberately NOT converted (entry-aware revision, user report:
        // starz "fully broken" when home hard-failed with no solver route
        // on Home — probing empties there keep the degraded empty state).
        // A NON-empty result always stands — a later probe succeeded
        // within the same call (e.g. solver cookies were attached per
        // hop), so the challenge record is probe noise.
        if (entryId in WasmContract.CF_SURFACE_ENTRIES) {
            session.cloudflareChallenge?.let { cf ->
                if (isEmptyPrimaryResult(node)) throw cf
            }
        }
        return text
    }

    /**
     * Empty-primary shape of a guest result: an empty array (search/browse/
     * pages/genres entries), or a home object whose featured/latest/trending
     * arrays are all empty/absent. Detail objects never match (they trap on
     * fetch failure instead), and neither do diagnostic payloads.
     */
    private fun isEmptyPrimaryResult(node: JsonNode): Boolean = when {
        node.isArray -> node.size() == 0
        node.isObject -> {
            val keys = listOf("featured", "latest", "trending")
            keys.any { node.has(it) } && keys.all { k ->
                val v = node.get(k)
                v == null || (v.isArray && v.size() == 0)
            }
        }
        else -> false
    }

    /**
     * Slice-1 result check: strict JSON parse with duplicate keys rejected
     * (freeze §1.6 decoder rules). DTO mapping/validators are slice 2.
     */
    private fun validateJson(text: String): JsonNode {
        try {
            val factory = JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            val node = ObjectMapper(factory).readTree(text)
            // Jackson returns MissingNode (not an exception) for empty input;
            // an empty/whitespace result is not valid JSON either (freeze §1.6).
            if (node == null || node.isMissingNode) {
                throw GuestResultException("wasm result is not valid JSON")
            }
            return node
        } catch (e: GuestResultException) {
            throw e
        } catch (e: Exception) {
            throw GuestResultException("wasm result is not valid JSON")
        }
    }
}

/**
 * Builds [WasmRunner]s: byte cap + sha256 pin (engine-agnostic, fail fast
 * at create — the install/load gate, freeze §1.4), then delegates module
 * load/shape validation to the injected [GuestEngineFactory] (production:
 * WAMR native gate; tests: Chicory parse gate). Hash pinning here is
 * defence in depth beside the loader (which owns the manifest's
 * `wasmSha256` field); the runner accepts the expected hash as a parameter.
 */
@Singleton
class WasmRunnerFactory @Inject constructor(
    @WasmDispatcher private val dispatcher: CoroutineDispatcher,
    private val fetcher: WasmFetcher,
    private val logger: GuestLogger,
    private val guestEngineFactory: GuestEngineFactory,
    // Nullable-with-default so existing manual (test) constructions keep
    // compiling; Hilt supplies the real PluginTelemetry binding.
    private val telemetry: PluginTelemetry? = null
) {

    fun create(
        manifest: PluginManifest,
        wasmBytes: ByteArray,
        expectedSha256: String
    ): Result<WasmRunner> {
        if (wasmBytes.isEmpty()) {
            return Result.failure(GuestException("source.wasm is empty"))
        }
        if (wasmBytes.size > WasmContract.WASM_MAX_BYTES) {
            return Result.failure(
                GuestException("source.wasm exceeds ${WasmContract.WASM_MAX_BYTES} bytes")
            )
        }
        val actual = sha256Hex(wasmBytes)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            return Result.failure(GuestException("wasm hash mismatch"))
        }
        val engine = try {
            guestEngineFactory.load(manifest, wasmBytes)
        } catch (e: GuestCompileException) {
            return Result.failure(e)
        } catch (e: LinkageError) {
            // Native library unavailable (UnsatisfiedLinkError from
            // System.loadLibrary / failed WamrNative <clinit> surfacing as
            // ExceptionInInitializerError/NoClassDefFoundError): a typed
            // load-gate failure, never an escaping Error (slice 7 follow-up).
            return Result.failure(
                GuestCompileException(
                    "wasm native library unavailable: ${e.message?.take(160)}"
                )
            )
        } catch (e: Exception) {
            return Result.failure(
                GuestCompileException(
                    "wasm module failed to load (${e.javaClass.simpleName}: ${e.message?.take(160)})"
                )
            )
        }
        return Result.success(WasmRunner(manifest, engine, dispatcher, fetcher, logger, telemetry))
    }

    companion object {
        /**
         * OVER-07: delegates to the single-sourced `core.util.sha256Hex`;
         * kept as the factory's pin-helper API for existing callers
         * (`WasmPluginLoader`, tests).
         */
        internal fun sha256Hex(bytes: ByteArray): String =
            com.exapps.mangaworld.core.util.sha256Hex(bytes)
    }
}
