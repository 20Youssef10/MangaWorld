package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptCompileException
import com.exapps.mangaworld.core.source.scriptshared.ScriptContract
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException
import com.exapps.mangaworld.core.source.scriptshared.ScriptQuotaExceededException
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException

/**
 * Train A (9.9.0 foundation) Wasm guest contract — the frozen ABI of
 * `tmp/plan/wasm-contract-freeze.md` §1–§2, narrowed to what slice 1 (this
 * package, unwired) implements. The freeze governs; where the Phase 0 spike
 * guest differed (packed-return word order, §1.2), the freeze wins and the
 * spike is recorded as superseded on that point.
 *
 * Engine coexistence: `engine: "wasm"` does not exist in the manifest
 * schema yet (slice 2). Nothing here is wired into dispatch, sync or the
 * loader; [WasmRunner] is reached only from tests in this slice.
 *
 * Quotas ported from [ScriptContract] keep the Rhino numbers verbatim
 * (docs/fetches/bytes/select/header caps) — Q5/Q6/Q9–Q14 of the freeze.
 * Genuinely new numbers are marked PROVISIONAL exactly where the freeze
 * marks them (Q2 fuel, Q15 guest memory, §1.7 POST body cap). Error codes
 * map onto the existing `ScriptException` hierarchy (ScriptContract.kt) —
 * reused, never duplicated.
 */
object WasmContract {

    /** Current Wasm contract level (`wasmApi` 1 when slice 2 wires the schema). */
    const val WASM_API_V1 = 1

    // ─── Entry ids (freeze §1.2; names mirror ScriptContract.ENTRY_*,
    // ScriptContract.kt:25-36 — the same names the Rhino runner dispatches) ──

    const val ENTRY_HOME = 0
    const val ENTRY_DETAIL = 1
    const val ENTRY_PAGES = 2
    const val ENTRY_SEARCH = 3
    const val ENTRY_BROWSE = 4

    /** Optional entry (absent/trapping guest -> empty list, freeze §1.4). */
    const val ENTRY_GENRES = 5

    /** Entry names in id order, for telemetry/logging in slice 2. */
    val ENTRY_NAMES: List<String> = listOf(
        ScriptContract.ENTRY_HOME,
        ScriptContract.ENTRY_DETAIL,
        ScriptContract.ENTRY_PAGES,
        ScriptContract.ENTRY_SEARCH,
        ScriptContract.ENTRY_BROWSE,
        ScriptContract.ENTRY_GENRES,
    )

    fun isKnownEntry(entryId: Int): Boolean = entryId in ENTRY_HOME..ENTRY_GENRES

    /**
     * Entries whose Cloudflare challenge surfaces as the typed
     * [com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException]
     * (10.0.0 CF surfacing, entry-aware revision): detail/pages/search have
     * a solver route in their ViewModels (detail cloudflareUrl, reader
     * solver, search paging-error subtitle), so a recorded challenge must
     * reach them typed. Home/browse probing empties keep their degraded
     * empty-success posture instead — Home has no solver surface, and a
     * hard failure there is strictly worse than the empty state the theme
     * path's cache fallback shows (user report: starz "fully broken" on
     * the all-entries conversion). Genres never surfaces (optional entry,
     * repository swallows to empty).
     */
    val CF_SURFACE_ENTRIES: Set<Int> = setOf(ENTRY_DETAIL, ENTRY_PAGES, ENTRY_SEARCH)

    // ─── ctx JSON keys (freeze §1.5; field-for-field the ScriptRunner ctx,
    // ScriptRunner.kt:69-139 — ARG_BASE "baseUrl" is its private companion
    // constant, ScriptRunner.kt:508; the rest are inline literals there) ────

    const val CTX_BASE_URL = "baseUrl"
    const val CTX_SLUG = "slug"
    const val CTX_CHAPTER_URL = "chapterUrl"
    const val CTX_QUERY = "query"
    const val CTX_PAGE = "page"
    const val CTX_GENRE = "genre"
    const val CTX_STATUS = "status"
    const val CTX_TYPE = "type"
    const val CTX_SORT = "sort"

    // ─── Quotas ported from ScriptContract (identical numbers, freeze §2) ────

    /** `source.wasm` byte cap (freeze Q1), same value as `SCRIPT_MAX_BYTES`. */
    const val WASM_MAX_BYTES = ScriptContract.SCRIPT_MAX_BYTES

    /** Dedicated Wasm pool size (freeze Q4; mirrors SCRIPT_THREADS). FE-22: stays 2 — owner deferred any raise pending queue-wait telemetry. */
    const val WASM_THREADS = ScriptContract.SCRIPT_THREADS

    /**
     * FE-03 bounded post-termination cleanup budget: after a timeout or
     * caller cancellation the runner terminates the one guest and waits
     * AT MOST this long for it to unwind before abandoning the detached
     * guest coroutine (the pool thread may stay wedged in native code;
     * the caller must not). Engineering constant, not a freeze number.
     */
    const val WASM_CLEANUP_TIMEOUT_MS = 5_000L

    /** Largest single decoded string argument (freeze Q5). */
    const val MAX_STRING_ARG_CHARS = ScriptContract.MAX_STRING_ARG_CHARS

    const val MAX_SELECTOR_CHARS = ScriptContract.MAX_SELECTOR_CHARS
    const val MAX_URL_CHARS = ScriptContract.MAX_URL_CHARS
    const val MAX_LOG_CHARS = ScriptContract.MAX_LOG_CHARS

    /** Select-result caps, applied host-side before JSON encoding (freeze Q6). */
    const val MAX_SELECT_RESULTS = ScriptContract.MAX_SELECT_RESULTS
    const val MAX_ITEM_CHARS = ScriptContract.MAX_ITEM_CHARS

    /** Per-call host quotas (freeze Q9–Q11), charged after success only. */
    const val MAX_DOCS_PER_CALL = ScriptContract.MAX_DOCS_PER_CALL
    const val MAX_FETCHES_PER_CALL = ScriptContract.MAX_FETCHES_PER_CALL
    const val MAX_CALL_BYTES = ScriptContract.MAX_CALL_BYTES

    /**
     * Header-argument caps (freeze Q14). The numbers live as private
     * constants in the Rhino bridge (`ScriptBridge.kt:193-196`); they are
     * restated here because private constants cannot be reused across files.
     */
    const val MAX_HEADER_ENTRIES = 32
    const val MAX_HEADER_KEY_CHARS = 256
    const val MAX_HEADER_VALUE_CHARS = 4 * 1024

    /**
     * Fuel (freeze Q2): **PROVISIONAL, enforced by WAMR instruction metering
     * since slice 7** (`WAMR_BUILD_INSTRUCTION_METERING=1`;
     * `wasm_runtime_set_instruction_count_limit` per call). The count unit is
     * executed fast-interpreter instructions — not Rhino instructions: the
     * Rhino budget (1M) counts JS-level operations, while compiled guest
     * glue (JSON encode/decode, string copying) executes many primitive ops
     * per selector result. The freeze's provisional 100M was recalibrated
     * in the slice-7 follow-up: at device fast-interp speeds a tight loop
     * reaches 100M instructions inside a normal manifest timeout, which
     * would make FUEL (quota) race the wall-clock watchdog nondeterministically
     * on timing-out calls. The limit is therefore the int32 backstop
     * (2,147,483,647 ≈ several seconds of pure spinning at device speeds):
     * wall-clock (Q7) is the primary CPU bound per the freeze; fuel only
     * trips as a runaway guard on very long timeouts. The JVM Chicory test
     * engine does not enforce fuel.
     */
    const val WASM_FUEL_BUDGET_PROVISIONAL = 2_147_483_647L

    /**
     * Guest linear-memory cap in pages (freeze Q15): 2,048 pages = 128 MiB.
     * **PROVISIONAL** — the freeze's starting point, sized in §2.2 of the
     * freeze document for a 50 MiB fetch body + 16 MiB worst-case parse
     * argument + guest-side copies. The runner always passes this explicitly
     * to Chicory; the Chicory module-default ceiling (32,767 pages) must
     * never reach a guest.
     */
    const val WASM_MAX_GUEST_MEMORY_PAGES = 2048

    /**
     * Largest result document the runner will copy out of guest memory
     * (bytes). **PROVISIONAL** slice-1 transport backstop: freeze §1.6 caps
     * are field-level and belong to the slice-2 shared validator; this byte
     * cap only bounds the copy. 16 MiB admits a worst-case 1M-char result
     * string (~4 MiB UTF-8) plus JSON overhead with headroom.
     */
    const val WASM_MAX_RESULT_BYTES = 16 * 1024 * 1024

    /**
     * Per-request POST body cap, enforced before any network I/O
     * (freeze §1.7, U-05). **PROVISIONAL** — no Rhino analogue exists.
     */
    const val WASM_MAX_REQUEST_BODY_BYTES = 1024 * 1024

    // ─── Host imports (freeze §1.3) ──────────────────────────────────────────

    const val IMPORT_MODULE = "mw"
    const val IMPORT_FETCH = "mw_fetch"
    const val IMPORT_PARSE = "mw_parse"
    const val IMPORT_SELECT_TEXT = "mw_select_text"
    const val IMPORT_SELECT_ATTR = "mw_select_attr"
    const val IMPORT_SELECT_HTML = "mw_select_html"
    const val IMPORT_RESOLVE_URL = "mw_resolve_url"
    const val IMPORT_LOG = "mw_log"

    /** The complete import allow-list (freeze §1.1: anything else fails load). */
    val ALLOWED_IMPORTS: Set<String> = setOf(
        IMPORT_FETCH,
        IMPORT_PARSE,
        IMPORT_SELECT_TEXT,
        IMPORT_SELECT_ATTR,
        IMPORT_SELECT_HTML,
        IMPORT_RESOLVE_URL,
        IMPORT_LOG,
    )

    // ─── Error codes (freeze §1.4) ───────────────────────────────────────────
    // Carried host→guest in the len half of an error sentinel (packed returns)
    // or as the absolute value of a negative i32 return. Mapped back onto the
    // existing hierarchy by [exceptionForCode] when a call fails with a
    // recorded code.

    const val MW_ERR_BRIDGE = 1
    const val MW_ERR_HTTP = 2
    const val MW_ERR_QUOTA = 3
    const val MW_ERR_RESULT = 4
    const val MW_ERR_LOAD = 5

    /** Maps a recorded import error code to its exception (freeze §1.4 table). */
    fun exceptionForCode(code: Int, message: String): ScriptException = when (code) {
        MW_ERR_HTTP -> ScriptHttpException(message)
        MW_ERR_QUOTA -> ScriptQuotaExceededException(message)
        MW_ERR_RESULT -> ScriptResultException(message)
        MW_ERR_LOAD -> ScriptCompileException(message)
        else -> ScriptBridgeException(message)
    }

    /** Inverse mapping used when a host import refuses a call. */
    fun codeForException(e: Throwable): Int = when (e) {
        is ScriptHttpException -> MW_ERR_HTTP
        is ScriptQuotaExceededException -> MW_ERR_QUOTA
        is ScriptResultException -> MW_ERR_RESULT
        is ScriptCompileException -> MW_ERR_LOAD
        else -> MW_ERR_BRIDGE
    }
}
