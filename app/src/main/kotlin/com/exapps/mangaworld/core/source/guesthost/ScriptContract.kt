package com.exapps.mangaworld.core.source.guesthost

import kotlinx.coroutines.CancellationException

/**
 * Guest-host contract types (bridge API v1 vocabulary, retained names).
 *
 * These types were extracted from the Phase 3 Rhino script sandbox, and now
 * serve the WASM guest host ONLY: Rhino execution was deleted at the 10.0.0
 * cutover, so no `source.js` script runs in-process any more. Their sole
 * consumers are the WASM bridge/runner/scraper under `core/source/wasm/`
 * (plus `PluginStore`/`PluginSyncEngine` for the `SCRIPT_MAX_BYTES` cap and
 * the characterisation tests). The [ScriptResultMapping] validator in this
 * package is the engine-owned boundary check for guest results: a guest may
 * only hand back a plain-data tree (maps/lists/strings/numbers/booleans/null),
 * result URLs must be https and confined to the manifest allow-list, and
 * credential/transport page headers are denied — a Java object can never
 * cross from guest code into the host, and a malformed result is a hard
 * [ScriptResultException], never silent coercion.
 *
 * The `Script*` class names are retained deliberately in this slice: renaming
 * the package `scriptshared` → `guesthost` already moves every import, and
 * `WasmContract` reuses both the `ScriptException` hierarchy and the entry
 * names below, so a class rename (e.g. to `Guest*`) would churn those seams
 * and their tests for no behaviour gain. It remains a follow-up option.
 *
 * Pure JVM-safe (no Android imports) so the whole guest host executes on
 * plain JVM CI.
 */
object ScriptContract {

    /** Current bridge level. Manifests declaring any other `bridgeApi` fail closed. */
    const val BRIDGE_API_V1 = 1
    // ─── Entry points (fixed; the runner calls these by name) ────────────────

    const val ENTRY_HOME = "home"
    const val ENTRY_DETAIL = "detail"
    const val ENTRY_PAGES = "pages"
    const val ENTRY_SEARCH = "search"
    const val ENTRY_BROWSE = "browse"

    /**
     * Optional extension (not in the plan's required set): `genres(ctx)` →
     * string[]. Absent → `getGenres()` succeeds with an empty list. Optional so
     * old scripts keep working when the UI gains new surfaces.
     */
    const val ENTRY_GENRES = "genres"

    // ─── Quotas (fail the single call, never the app) ────────────────────────

    /** Independent byte cap for `source.js` itself (NOT `maxResponseMb`). */
    const val SCRIPT_MAX_BYTES = 512 * 1024

    /**
     * Rhino instruction budget per call. A theme-shaped parse (fetch + select a
     * few dozen nodes) executes in the low tens of thousands; a busy loop trips
     * this within milliseconds. Calibrated generously to avoid false positives
     * on slow CI runners — wall-clock timeout remains the backstop.
     */
    const val INSTRUCTION_BUDGET = 1_000_000

    /** Observer granularity: the budget/cancellation check runs this often. */
    const val INSTRUCTION_OBSERVATION_THRESHOLD = 10_000

    /** Interpreter stack bound: deep recursion fails as a script error, not a crash. */
    const val MAX_INTERPRETER_STACK_DEPTH = 10_000

    /** Dedicated pool size: script work never borrows the shared IO pool. */
    const val SCRIPT_THREADS = 2

    // ─── Bridge input/output bounds ──────────────────────────────────────────

    /** Largest single string argument accepted (HTML docs, selectors stay far below). */
    const val MAX_STRING_ARG_CHARS = 4_000_000

    const val MAX_SELECTOR_CHARS = 500
    const val MAX_URL_CHARS = 2_048
    const val MAX_LOG_CHARS = 2_000

    /** Per-call result cap: a page never legitimately yields more nodes. */
    const val MAX_SELECT_RESULTS = 1_000

    /** Longest single returned item (outerHTML of a pathological node). */
    const val MAX_ITEM_CHARS = 64 * 1024

    /**
     * C-8 bound: per-string cap at the JS→Kotlin boundary. Node counting
     * cannot see a single giant string (`'x'.repeat(50M)` in one field
     * allocates tens of MB transiently on the 2-thread script pool before
     * validators truncate). Length is checked BEFORE materializing ropes.
     */
    const val MAX_RESULT_STRING_CHARS = 1_000_000

    // ─── Bridge globals installed per call ───────────────────────────────────

    const val FN_FETCH = "fetch"
    const val FN_PARSE = "parse"
    const val FN_SELECT_TEXT = "selectText"
    const val FN_SELECT_ATTR = "selectAttr"
    const val FN_SELECT_HTML = "selectHtml"
    const val FN_RESOLVE_URL = "resolveUrl"
    const val FN_LOG = "log"

    /** Host-object names deleted from every scope before the script runs. */
    val REMOVED_HOST_NAMES = listOf(
        "Packages", "java", "javax", "org", "com", "edu", "net",
        "JavaAdapter", "JavaImporter", "JavaArray"
    )

    // ─── Per-call quotas (fail the single call, never the app) ───────────────

    /**
     * Parsed documents retained per call. A script parsing in a loop cannot
     * accumulate Jsoup DOMs past this (RAM bound the instruction budget cannot
     * see — node counting is not instruction counting).
     */
    const val MAX_DOCS_PER_CALL = 100

    /**
     * Bridge `fetch` calls per script call, charged after a successful body
     * only. Raised 25 → 100 (2026-12-19): live sizing evidence is olympus
     * `martial-peak`, whose detail chapter list paginates over 97 pages
     * (3,858 chapters at 40/page) — the old cap cut the guest off at 25
     * pages and probing guests silently emitted a truncated list. 100
     * aligns with [MAX_DOCS_PER_CALL] (paginated guests parse one document
     * per fetched page, so the two quotas now bind together rather than
     * the fetch cap binding four times earlier). Guests are signed
     * official payloads, so this quota is defence-in-depth, not the
     * primary bound: each response stays capped by the manifest's
     * `maxResponseMb` (coerced to ≤ 50 MiB host-side), cumulative fetched
     * bytes stay capped by [MAX_CALL_BYTES], and the per-call wall-clock
     * timeout still bounds total work.
     */
    const val MAX_FETCHES_PER_CALL = 100

    /** Cumulative fetched bytes per script call across all fetches. */
    const val MAX_CALL_BYTES = 100L * 1024 * 1024

    /** Total converted result nodes per call (breadth the depth cap misses). */
    const val MAX_RESULT_NODES = 200_000
}

/** Base for every script failure: per-call quarantine, full message, no app crash. */
open class ScriptException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

/** Wall-clock or instruction budget exhausted. */
class ScriptQuotaExceededException(message: String) : ScriptException(message)

/**
 * The awaiting coroutine was cancelled (timeout): abort promptly.
 * Extends [CancellationException] (not [ScriptException]) so aborts cooperate
 * with structured concurrency instead of being swallowed into results.
 */
internal class ScriptCancelledException : CancellationException("cancelled")

/** Bridge misuse or policy refusal (bad args, off-allowlist host, oversize). */
class ScriptBridgeException(message: String) : ScriptException(message)

/** Script-side HTTP failure (non-2xx, transport error, redirect escape). */
class ScriptHttpException(message: String) : ScriptException(message)

/** Entry-point result failed engine-owned validation (malformed models downstream). */
class ScriptResultException(message: String) : ScriptException(message)

/** `source.js` failed to compile: fail the install/call before any execution. */
class ScriptCompileException(message: String) : ScriptException(message)

/**
 * Bridge log sink (extracted from the deleted Rhino ScriptBridge at the
 * 10.0.0 cutover): the WASM engine logs through the same port. Implementations
 * must never throw.
 */
fun interface ScriptLogger {
    fun log(level: String, tag: String, msg: String)
}
