package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptCompileException
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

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
 * Termination: the guest runs as a sibling async child on the dedicated
 * dispatcher. `withTimeout` cancels only the await, never blocking guest
 * code, so on timeout/caller-cancellation the runner calls
 * [GuestEngine.onTimeout] (WAMR: `wasm_runtime_terminate` from this
 * thread; Chicory test engine: thread interrupt) AND interrupts the
 * executing thread, then waits in `NonCancellable` for unwind.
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
    private val logger: ScriptLogger
) : WasmEntryInvoker {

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
    override suspend fun invoke(entryId: Int, ctxJson: String, timeoutMs: Int): String = coroutineScope {
        if (!WasmContract.isKnownEntry(entryId)) {
            throw ScriptBridgeException("unknown wasm entry id $entryId")
        }
        if (timeoutMs <= 0) {
            throw ScriptBridgeException("wasm timeoutMs must be positive")
        }
        val ctxBytes = ctxJson.toByteArray(Charsets.UTF_8)
        val guestThread = AtomicReference<Thread?>(null)
        val deferred = async(dispatcher) {
            guestThread.set(Thread.currentThread())
            try {
                executeGuest(entryId, ctxBytes)
            } finally {
                guestThread.set(null)
                // Clear a delivered interrupt so the pooled thread is
                // reusable (the Chicory test engine leaves it set).
                Thread.interrupted()
            }
        }
        try {
            withTimeout(timeoutMs.toLong()) { deferred.await() }
        } catch (e: CancellationException) {
            engine.onTimeout()
            guestThread.get()?.interrupt()
            try {
                withContext(NonCancellable) { deferred.await() }
            } catch (cleanup: Exception) {
                // The terminated guest unwinding or a simultaneous script
                // failure: either way the original cancellation propagates.
            }
            throw e
        } finally {
            if (deferred.isActive) {
                engine.onTimeout()
                guestThread.get()?.interrupt()
                deferred.cancel()
            }
        }
    }

    private fun executeGuest(entryId: Int, ctxBytes: ByteArray): String {
        val session = WasmBridgeSession(manifest, fetcher, logger)
        val bytes = try {
            engine.invokeGuest(entryId, ctxBytes, session)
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
            ?: throw ScriptResultException("wasm result is not valid UTF-8")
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
                throw ScriptResultException("wasm result is not valid JSON")
            }
            return node
        } catch (e: ScriptResultException) {
            throw e
        } catch (e: Exception) {
            throw ScriptResultException("wasm result is not valid JSON")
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
    private val logger: ScriptLogger,
    private val guestEngineFactory: GuestEngineFactory
) {

    fun create(
        manifest: PluginManifest,
        wasmBytes: ByteArray,
        expectedSha256: String
    ): Result<WasmRunner> {
        if (wasmBytes.isEmpty()) {
            return Result.failure(ScriptException("source.wasm is empty"))
        }
        if (wasmBytes.size > WasmContract.WASM_MAX_BYTES) {
            return Result.failure(
                ScriptException("source.wasm exceeds ${WasmContract.WASM_MAX_BYTES} bytes")
            )
        }
        val actual = sha256Hex(wasmBytes)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            return Result.failure(ScriptException("wasm hash mismatch"))
        }
        val engine = try {
            guestEngineFactory.load(manifest, wasmBytes)
        } catch (e: ScriptCompileException) {
            return Result.failure(e)
        } catch (e: LinkageError) {
            // Native library unavailable (UnsatisfiedLinkError from
            // System.loadLibrary / failed WamrNative <clinit> surfacing as
            // ExceptionInInitializerError/NoClassDefFoundError): a typed
            // load-gate failure, never an escaping Error (slice 7 follow-up).
            return Result.failure(
                ScriptCompileException(
                    "wasm native library unavailable: ${e.message?.take(160)}"
                )
            )
        } catch (e: Exception) {
            return Result.failure(
                ScriptCompileException(
                    "wasm module failed to load (${e.javaClass.simpleName}: ${e.message?.take(160)})"
                )
            )
        }
        return Result.success(WasmRunner(manifest, engine, dispatcher, fetcher, logger))
    }

    companion object {
        /**
         * Local mirror of `ScriptPluginLoader.sha256Hex` (plugins) — the same
         * duplication `ScriptScraper` already carries (ScriptRunner.kt:532):
         * the loader's pin helper is the canonical one; this copy keeps the
         * runner free of a loader dependency in slice 1. Slice 2 should
         * unify on one helper when the loader gains its Wasm twin.
         */
        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
