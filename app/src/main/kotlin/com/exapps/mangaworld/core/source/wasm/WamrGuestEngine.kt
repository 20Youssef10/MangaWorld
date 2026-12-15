package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.scriptshared.ScriptCompileException
import com.exapps.mangaworld.core.source.scriptshared.ScriptQuotaExceededException
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException
import kotlinx.coroutines.CancellationException

/**
 * Native failure carrier from the JNI shim (`wasm_jni.cpp`). The `code`
 * values mirror the shim's kCode* constants; messages are already in the
 * pre-swap user-facing shape where the old Chicory path had one.
 */
class WasmNativeException(val code: Int, message: String) : RuntimeException(message) {
    companion object {
        const val CODE_PARSE = 1
        const val CODE_ILLEGAL_IMPORT = 2
        const val CODE_INITIAL_TOO_LARGE = 3
        const val CODE_NO_MEMORY = 4
        const val CODE_BAD_ALLOC = 5
        const val CODE_BAD_INVOKE = 6
        const val CODE_TRAP_GENERIC = 10
        const val CODE_TRAP_FUEL = 11
        const val CODE_ALLOC_CTX = 12
        const val CODE_NULL_RESULT = 13
        const val CODE_RESULT_TOO_LARGE = 14
        const val CODE_RESULT_OOB = 15
        const val CODE_INSTANTIATE_FAILED = 16
    }
}

/**
 * JNI entry points into `libmangaworld_wasm.so` (WAMR fast interpreter +
 * `wasm_jni.cpp`). Module handles are opaque native pointers carried as
 * Long; [destroyModule] unloads one. It is called by
 * `WamrGuestEngine.close()` only once in-flight invokes reach zero
 * (OVER-08: it was previously never called, leaking one parsed module
 * per runner swap).
 */
internal object WamrNative {
    init {
        System.loadLibrary("mangaworld_wasm")
    }

    /** Loads + shape-validates; throws [WasmNativeException] with load codes 1–6. */
    @JvmStatic
    external fun loadModule(bytes: ByteArray, maxPages: Int): Long

    /** Unloads a module handle (called refcounted on engine close — see class KDoc). */
    @JvmStatic
    external fun destroyModule(handle: Long)

    /**
     * One fresh-instance invocation. Returns raw result bytes; throws
     * [WasmNativeException] with invoke codes 10–16 on trap/failure.
     * [sessionHandle] is the [WasmBridgeDispatch] registry id and also the
     * termination token for [terminateByToken].
     */
    @JvmStatic
    external fun invoke(
        moduleHandle: Long,
        entryId: Int,
        ctx: ByteArray,
        sessionHandle: Long,
        maxPages: Int,
        instructionLimit: Int,
        maxResultBytes: Int
    ): ByteArray

    /** Terminates the in-flight invocation registered under [token] (session handle). */
    @JvmStatic
    external fun terminateByToken(token: Long)
}

/**
 * Production [GuestEngine] over WAMR via [WamrNative].
 *
 * Timeout mapping (slice 7, per-token since FE-04): `WasmRunner` keeps the
 * wall-clock `withTimeout`; on expiry it calls [onTimeout] with THAT
 * call's token, which flags only that call and invokes
 * `wasm_runtime_terminate` for its instance (token map in the shim). The
 * native call then unwinds as a trap, recognised here via
 * the call's own termination flag and converted to [CancellationException] so the
 * runner's original timeout/cancellation propagates unchanged.
 *
 * Fuel (freeze Q2): `WAMR_BUILD_INSTRUCTION_METERING=1` counts executed
 * fast-interpreter instructions; the limit below is the freeze's provisional
 * 100,000,000 — a runaway backstop sized ~100× the Rhino instruction budget
 * (different units: compiled guest glue executes many primitive ops per
 * selector result). Wall-clock remains the primary CPU bound. PROVISIONAL
 * until measured against real guests on device.
 */
/**
 * Per-invocation termination tracking (fleet race fix): each in-flight call
 * owns an [java.util.concurrent.atomic.AtomicBoolean] flag keyed by its
 * registration token. The previous shape — one shared `currentToken` +
 * `terminateRequested` pair on the engine — raced under concurrent calls
 * on the same engine: call B's registration reset A's flag and overwrote
 * A's token, so A's watchdog termination landed in A's catch with the flag
 * cleared and surfaced as a spurious `ScriptResultException` non-fatal
 * instead of `CancellationException` (and symmetrically a timeout could
 * terminate the wrong instance). Each call consults ONLY its own flag,
 * calls registering after a terminate-all snapshot are unaffected, and
 * since FE-04 the runner watchdog terminates one named token
 * ([terminateOne]); `terminateAll` is teardown-only (engine close).
 */
internal class TerminationTracker {
    private val active = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicBoolean>()

    fun register(token: Long): java.util.concurrent.atomic.AtomicBoolean {
        val flag = java.util.concurrent.atomic.AtomicBoolean(false)
        active[token] = flag
        return flag
    }

    fun unregister(token: Long) {
        active.remove(token)
    }

    /** Marks every currently-registered flag and returns the token snapshot. */
    fun terminateAll(): List<Long> {
        val snapshot = active.entries.toList()
        snapshot.forEach { it.value.set(true) }
        return snapshot.map { it.key }
    }

    /**
     * FE-04: marks ONLY [token]'s flag. Returns true when that call was
     * registered (its flag is now set); concurrent calls on the same
     * engine keep their own flags untouched.
     */
    fun terminateOne(token: Long): Boolean {
        val flag = active[token] ?: return false
        flag.set(true)
        return true
    }
}

/** Defence-in-depth match: WAMR's user-termination trap detail. Narrow on purpose. */
internal fun isWasmUserTerminated(message: String?): Boolean =
    message?.contains("terminated by user", ignoreCase = true) == true

internal class WamrGuestEngine(
    private val moduleHandle: Long,
    private val maxPages: Int
) : GuestEngine {

    private val terminations = TerminationTracker()

    // OVER-08 unload discipline: close() marks closed and terminates
    // in-flight calls; destroyModule runs exactly once, and only when
    // the in-flight count reaches zero (unloading under a live instance
    // would be a native use-after-free). New invokes after close fail
    // as cancellation before touching the handle.
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val destroyed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val activeCalls = java.util.concurrent.atomic.AtomicInteger(0)

    override fun invokeGuest(entryId: Int, ctxBytes: ByteArray, session: WasmBridgeSession, token: Long): ByteArray {
        activeCalls.incrementAndGet()
        if (closed.get()) {
            activeCalls.decrementAndGet()
            maybeDestroy()
            throw CancellationException("wasm engine closed")
        }
        WasmBridgeDispatch.register(session, token)
        val terminateRequested = terminations.register(token)
        try {
            return WamrNative.invoke(
                moduleHandle = moduleHandle,
                entryId = entryId,
                ctx = ctxBytes,
                sessionHandle = token,
                maxPages = maxPages,
                instructionLimit = WasmContract.WASM_FUEL_BUDGET_PROVISIONAL.toInt(),
                maxResultBytes = WasmContract.WASM_MAX_RESULT_BYTES
            )
        } catch (e: LinkageError) {
            // Defensive: a failed <clinit> cannot recur after a successful
            // loadModule, but map it typed rather than escaping if it does.
            throw ScriptCompileException(
                "wasm native library unavailable: ${e.message?.take(160)}"
            )
        } catch (e: WasmNativeException) {
            return when (e.code) {
                WasmNativeException.CODE_TRAP_FUEL ->
                    if (terminateRequested.get() || isWasmUserTerminated(e.message)) {
                        // Watchdog fired concurrently with the fuel trap: the
                        // caller's timeout/cancellation is the outcome.
                        throw CancellationException("wasm terminated")
                    } else {
                        throw ScriptQuotaExceededException(
                            e.message ?: "wasm instruction limit exceeded"
                        )
                    }
                WasmNativeException.CODE_ALLOC_CTX -> throw ScriptQuotaExceededException(
                    "wasm guest memory cap reached allocating ctx (${ctxBytes.size} bytes)"
                )
                WasmNativeException.CODE_NULL_RESULT -> {
                    val code = session.lastImportErrorCode
                    if (code != 0) {
                        throw WasmContract.exceptionForCode(code, "wasm guest failed in import $code")
                    }
                    throw ScriptResultException("wasm returned a null result")
                }
                WasmNativeException.CODE_RESULT_TOO_LARGE ->
                    throw ScriptResultException("wasm result too large")
                WasmNativeException.CODE_RESULT_OOB ->
                    throw ScriptResultException("wasm result out of bounds")
                WasmNativeException.CODE_INSTANTIATE_FAILED ->
                    throw ScriptCompileException(e.message ?: "wasm instantiate failed")
                WasmNativeException.CODE_TRAP_GENERIC -> {
                    // Defence in depth: user-termination detail maps to
                    // CancellationException even if this call's flag was
                    // never marked (registration/termination race windows).
                    if (terminateRequested.get() || isWasmUserTerminated(e.message)) {
                        throw CancellationException("wasm terminated")
                    }
                    trapResultOrThrow(session, entryId, "wasm guest trapped (${e.message})")
                }
                else -> throw ScriptResultException(e.message ?: "wasm native failure ${e.code}")
            }
        } finally {
            terminations.unregister(token)
            WasmBridgeDispatch.unregister(token)
            activeCalls.decrementAndGet()
            maybeDestroy()
        }
    }

    /** FE-04: terminates ONLY the call named by [token]. */
    override fun onTimeout(token: Long) {
        terminations.terminateOne(token)
        try {
            WamrNative.terminateByToken(token)
        } catch (_: LinkageError) {
            // Native library never initialised (load would already have
            // failed typed): termination is best-effort, never fatal here.
        }
    }

    /** Teardown only (engine close): terminates every in-flight call. */
    override fun terminateAll() {
        // Snapshot first, then terminate each: calls registering after the
        // snapshot are unaffected (their own flag starts false).
        terminations.terminateAll().forEach { token ->
            try {
                WamrNative.terminateByToken(token)
            } catch (_: LinkageError) {
                // Native library never initialised: best-effort, never fatal.
            }
        }
    }

    /**
     * Marks the engine closed, terminates in-flight calls, and unloads
     * the module once the last invoke unwinds (see [maybeDestroy]).
     * Idempotent.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        terminateAll()
        maybeDestroy()
    }

    private fun maybeDestroy() {
        if (!closed.get() || activeCalls.get() > 0) return
        if (!destroyed.compareAndSet(false, true)) return
        try {
            WamrNative.destroyModule(moduleHandle)
        } catch (_: LinkageError) {
            // Native unavailable: the handle is process-lifetime anyway,
            // and unload failure must never break a runner swap.
        }
    }

}

/**
 * Production [GuestEngineFactory]: loads via the shim's shape gate and maps
 * its codes onto the pre-swap `ScriptCompileException` messages (the
 * Chicory validator's strings, kept so sync/loader surfaces don't change).
 * Two messages necessarily differ in detail, flagged here:
 * - illegal import: the native resolver doesn't name the offending import;
 * - initial-pages: the native gate can't report the declared page count.
 */
class WamrGuestEngineFactory : GuestEngineFactory {
    override fun load(manifest: PluginManifest, wasmBytes: ByteArray): GuestEngine {
        val handle = try {
            WamrNative.loadModule(wasmBytes, WasmContract.WASM_MAX_GUEST_MEMORY_PAGES)
        } catch (e: WasmNativeException) {
            throw ScriptCompileException(
                when (e.code) {
                    WasmNativeException.CODE_PARSE ->
                        "wasm module failed to parse (WamrNativeException: ${e.message?.take(160)})"
                    WasmNativeException.CODE_ILLEGAL_IMPORT ->
                        "wasm import not in contract"
                    WasmNativeException.CODE_INITIAL_TOO_LARGE ->
                        "wasm module initial memory exceeds cap " +
                            "${WasmContract.WASM_MAX_GUEST_MEMORY_PAGES} pages"
                    else -> e.message ?: "wasm module failed to load"
                }
            )
        }
        return WamrGuestEngine(handle, WasmContract.WASM_MAX_GUEST_MEMORY_PAGES)
    }
}
