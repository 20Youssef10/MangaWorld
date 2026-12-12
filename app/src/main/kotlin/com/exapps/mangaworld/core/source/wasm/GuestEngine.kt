package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.scriptshared.ScriptCompileException

/**
 * Train A slice 7: the execution-backend seam behind [WasmRunner].
 *
 * Production is [WamrGuestEngine] (JNI/WAMR — the only backend that runs on
 * API 26; see `tmp/plan/phase0-decision-record.md`). Chicory survives only
 * as the JVM test engine (`ChicoryGuestEngine` in test sources): it cannot
 * initialise on API 26 (`java.lang.invoke.VarHandle` resolution fails in
 * three Chicory classes), but on the JVM it exercises the identical
 * [WasmBridgeSession] semantics, so the slice-1/2 suites keep their value.
 *
 * Contract shared by both backends (freeze §1): byte cap + sha pin are
 * checked by [WasmRunnerFactory] before [load]; shape failures surface as
 * [ScriptCompileException] with the pre-swap user-facing messages;
 * [invokeGuest] returns the raw result bytes (strict-UTF8/JSON checks stay
 * in `WasmRunner.executeGuest`) and maps traps through [trapResultOrThrow].
 */
interface GuestEngine {

    /**
     * Runs one entry on a FRESH guest instance. Blocking: callers run this
     * on the dedicated Wasm dispatcher. Throws the existing
     * `ScriptException` hierarchy (see [trapResultOrThrow]); timeouts are
     * signalled via [onTimeout] from another thread.
     */
    fun invokeGuest(entryId: Int, ctxBytes: ByteArray, session: WasmBridgeSession): ByteArray

    /** Best-effort termination of the currently executing guest, if any. */
    fun onTimeout() {}
}

/** Loads (validates + compiles) one guest module into a per-runner engine. */
fun interface GuestEngineFactory {
    /** @throws ScriptCompileException on any load-gate/shape failure. */
    fun load(manifest: PluginManifest, wasmBytes: ByteArray): GuestEngine
}

/**
 * Shared trap mapping (freeze §1.4): a recorded import error code decides
 * the exception; a trap with no recorded code on the optional genres entry
 * degrades to the empty list; anything else is a result failure.
 * Only the genres branch returns.
 */
fun trapResultOrThrow(session: WasmBridgeSession, entryId: Int, detail: String): ByteArray {
    // CF precedence (Crashlytics A, 10.0.0): on solver-routed entries a
    // recorded Cloudflare challenge outranks the generic fetch import
    // code — otherwise every CF-gated trap surfaces (and records) as an
    // opaque ScriptHttpException "import error 2" and the solver routing
    // in the ViewModels never fires. WasmRunner applies the same
    // entry-aware conversion to engine paths that bypass this mapper
    // (WAMR null-result branch) and to empty-primary recoveries.
    if (entryId in WasmContract.CF_SURFACE_ENTRIES) {
        session.cloudflareChallenge?.let { throw it }
    }
    val code = session.lastImportErrorCode
    if (code != 0) {
        throw WasmContract.exceptionForCode(code, "wasm guest trapped after import error $code")
    }
    if (entryId == WasmContract.ENTRY_GENRES) {
        return "[]".toByteArray(Charsets.UTF_8)
    }
    throw com.exapps.mangaworld.core.source.scriptshared.ScriptResultException(detail)
}
