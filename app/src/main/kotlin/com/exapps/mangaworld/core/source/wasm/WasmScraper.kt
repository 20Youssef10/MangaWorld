package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarFlavourKeyFetcher
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.plugins.PluginConfigKeys
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginTelemetry
import com.exapps.mangaworld.core.source.plugins.RunnerCloser
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultException
import com.exapps.mangaworld.core.source.scriptshared.ScriptResultMapping
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

/**
 * `MangaScraper` over a Wasm guest (Train A slice 2) — the Wasm twin of
 * `ScriptScraper` (ScriptRunner.kt), sharing its behaviour by construction:
 *
 * - Per entry, the SAME ctx shape `ScriptScraper` builds (freeze §1.5:
 *   `baseUrl` always; entry fields only when present — optional fields are
 *   absent, never null; enum values are Kotlin `.name` spellings), encoded
 *   as the ctx JSON document the guest ABI expects. Phase 8 adds ONE
 *   additive key: `"config"` with the manifest's `config` string map,
 *   present only when non-empty (config-carrying generic guests read
 *   their deviation axes from it; other guests ignore it).
 * - Execution goes through [WasmEntryInvoker] (production: [WasmRunner],
 *   which owns the wall-clock timeout/interruption and the guest-memory
 *   cap) with `manifest.timeoutMs` (freeze Q7).
 * - The result JSON is decoded strict (duplicate keys rejected, freeze
 *   §1.6), converted to the plain-data tree under the same pre-validation
 *   caps `toKotlin` enforces on the Rhino path (depth/nodes/string/array/
 *   key budgets from [ScriptResultMapping], same exception messages), then
 *   mapped by the ONE shared validator implementation
 *   ([ScriptResultMapping]) — no Wasm-specific DTO logic exists here.
 * - Cancellation propagates as cancellation, never a `Result.failure`
 *   (mirrors `ScriptScraper.invoke` catch order); every other failure is a
 *   typed `Result.failure`. One telemetry sample per entry call, mirroring
 *   the script path's Gate-0 shape.
 *
 * Genres: the Rhino adapter probes for the optional entry and degrades to
 * an empty list when absent. The Wasm probe mechanism is freeze U-09
 * (UNCONFIRMED); slice 2 instead relies on the frozen mapping — a trapping
 * genres entry with no recorded import error returns `"[]"` from the
 * runner, and a [ScriptResultException] reaching this adapter is the
 * absent-entry shape, so it degrades identically. Caller cancellation
 * still escapes (catch order below).
 *
 * Stellar flavour hook (stellarsaber WASM route): a flavour guest emits
 * `.bin` slot URLs but must never see key material — decryption is
 * app-side. When the signed manifest enables `stellarFlavourReader` and
 * the app-side wiring below is present, [getChapterPages] fetches the
 * chapter document app-side and stores the per-chapter key via
 * [StellarFlavourKeyFetcher] BEFORE invoking the guest (see
 * [fetchStellarFlavourKeyIfNeeded]). The wiring params are
 * nullable-with-default so existing manual (test) constructions keep
 * compiling unchanged; production wiring is
 * `PluginRunnerFactory.createWasm` → `WasmPluginLoader.load` → here.
 * When any of store/fetcher/client is absent the hook is skipped
 * entirely — the guest serves its slots keyless, exactly the
 * descriptor route's unwired-store posture.
 */
class WasmScraper(
    override val sourceId: String,
    override val pluginDescriptor: PluginManifest,
    private val invoker: WasmEntryInvoker,
    private val telemetry: PluginTelemetry,
    /**
     * App-side Stellar key store for the flavour hook — the SAME
     * singleton the Coil decrypt interceptor reads. Nullable-with-default
     * (see class KDoc).
     */
    private val stellarKeyStore: StellarKeyStore? = null,
    /**
     * Shared flavour key fetcher (nonce extraction + key POST). The
     * production instance carries the manifest base URL + settings repo;
     * [chapterDocumentClient] is passed per call so the chapter-document
     * fetch and the key POST ride the same host-gated client.
     * Nullable-with-default (see class KDoc).
     */
    private val stellarKeyFetcher: StellarFlavourKeyFetcher? = null,
    /**
     * Host-gated app-side client for the chapter-document fetch (and the
     * key POST): `HostGateInterceptor(manifest.effectiveHosts)` over the
     * shared client, built by the factory per manifest.
     * Nullable-with-default (see class KDoc).
     */
    private val chapterDocumentClient: OkHttpClient? = null,
    /**
     * Wasm log sink for the hook's swallowed-failure log line (the
     * `wasm:<id>` tag twin of the bridge session's). Nullable-with-default
     * so manual constructions keep compiling; the loader supplies the
     * shared `ScriptLogger` singleton in production.
     */
    private val logger: ScriptLogger? = null
) : MangaScraper, RunnerCloser {

    /** Registry displacement hook (OVER-08): releases the guest module. */
    override fun closeRunner() {
        (invoker as? WasmRunner)?.close()
    }

    private val manifest: PluginManifest get() = pluginDescriptor

    // ─── MangaScraper surface (mirrors ScriptScraper entry-for-entry) ───────

    override suspend fun getHomeData(): Result<HomeData> =
        invoke(WasmContract.ENTRY_HOME, mapOf(WasmContract.CTX_BASE_URL to manifest.baseUrl)) { raw ->
            ScriptResultMapping.mapHome(raw, manifest)
        }

    override suspend fun getMangaDetail(slug: String): Result<MangaDetail> =
        invoke(
            WasmContract.ENTRY_DETAIL,
            mapOf(WasmContract.CTX_BASE_URL to manifest.baseUrl, WasmContract.CTX_SLUG to slug)
        ) { raw -> ScriptResultMapping.mapDetail(raw, manifest) }

    override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> {
        // Stellar flavour hook: store the per-chapter key BEFORE the
        // guest runs / pages return (store-before-return is the
        // contract — Coil reads the store at image load). No-op unless
        // the manifest is flavour-flagged AND fully wired.
        fetchStellarFlavourKeyIfNeeded(chapterUrl)
        return invoke(
            WasmContract.ENTRY_PAGES,
            mapOf(WasmContract.CTX_BASE_URL to manifest.baseUrl, WasmContract.CTX_CHAPTER_URL to chapterUrl)
        ) { raw -> ScriptResultMapping.mapPages(raw, manifest) }
    }

    /**
     * Stellar flavour key trigger for the WASM route — the app-side
     * successor of the deleted `MangaReaderBaseScraper.flavourChapterPages`
     * key fetch:
     *
     * - Gate: `manifest.config["stellarFlavourReader"] == "true"` — the
     *   exact predicate the deleted descriptor runner applied — plus
     *   full app-side wiring (store + fetcher +
     *   host-gated client). Any absence is a silent no-op: non-flavour
     *   manifests never touch the network here, and an unwired flavour
     *   scraper keeps today's keyless posture.
     * - Body: fetch the chapter document app-side via the host-gated
     *   client (`HostGateInterceptor(manifest.effectiveHosts)` over the
     *   shared client),
     *   extract the nonce inputs the same way `flavourChapterPages`
     *   does, and run the shared key fetch into [stellarKeyStore].
     * - Failure posture mirrors the deleted descriptor base exactly: any
     *   non-cancellation failure (document fetch, nonce extraction, key
     *   POST) is logged via [logger] and swallowed — the guest is still
     *   invoked below and its pages return (their images simply cannot
     *   decrypt: the fail-open surface). Cancellation propagates: a
     *   cancelled pages call never invokes the guest.
     *
     * Cost: one extra chapter-document fetch per flavour pages call
     * (the guest fetches the same document over the bridge). The
     * descriptor base parses its nonces from the document it already
     * fetched; on the WASM route the guest owns that fetch, so the
     * app-side copy is the unavoidable price of keeping keys off the
     * bridge — stellarsaber-only, accepted in the guest's design note.
     */
    private suspend fun fetchStellarFlavourKeyIfNeeded(chapterUrl: String) {
        if (manifest.config[PluginConfigKeys.STELLAR_FLAVOUR_READER] != "true") return
        val store = stellarKeyStore ?: return
        val fetcher = stellarKeyFetcher ?: return
        val client = chapterDocumentClient ?: return
        try {
            val doc = fetcher.fetchChapterDocument(client, chapterUrl)
            fetcher.fetchKeyIntoStore(client, store, chapterUrl, doc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger?.log(
                "warn", "wasm:$sourceId",
                "stellar flavour key fetch failed; invoking guest without a stored key: ${e.message}"
            )
        }
    }

    override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> =
        invoke(
            WasmContract.ENTRY_SEARCH,
            mapOf(
                WasmContract.CTX_BASE_URL to manifest.baseUrl,
                WasmContract.CTX_QUERY to query,
                WasmContract.CTX_PAGE to page
            )
        ) { raw -> ScriptResultMapping.mapMangaList(raw, manifest) }

    override suspend fun browseManga(
        page: Int,
        genre: String?,
        status: MangaStatus?,
        type: MangaType?,
        sortBy: SortBy
    ): Result<List<MangaItem>> = invoke(
        WasmContract.ENTRY_BROWSE,
        buildMap {
            put(WasmContract.CTX_BASE_URL, manifest.baseUrl)
            put(WasmContract.CTX_PAGE, page)
            genre?.let { put(WasmContract.CTX_GENRE, it) }
            status?.let { put(WasmContract.CTX_STATUS, it.name) }
            type?.let { put(WasmContract.CTX_TYPE, it.name) }
            put(WasmContract.CTX_SORT, sortBy.name)
        }
    ) { raw -> ScriptResultMapping.mapMangaList(raw, manifest) }

    override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> =
        browseManga(page = page, genre = genre, status = null, type = null, sortBy = SortBy.LATEST)

    override suspend fun getPopularManga(): Result<List<MangaItem>> =
        invoke(WasmContract.ENTRY_HOME, mapOf(WasmContract.CTX_BASE_URL to manifest.baseUrl)) { raw ->
            ScriptResultMapping.mapHome(raw, manifest).featured
        }

    override suspend fun getGenres(): Result<List<String>> {
        // Freeze §1.4: absent/trapping optional entry -> empty list, success.
        // (The runner already converts a no-recorded-error genres trap to
        // "[]"; a ScriptResultException RESULT here is the same absent shape
        // arriving via the seam, so it degrades identically. Cancellation is
        // thrown by invoke() before any Result exists and still escapes,
        // exactly as in ScriptScraper.)
        val result = invoke(
            WasmContract.ENTRY_GENRES,
            mapOf(WasmContract.CTX_BASE_URL to manifest.baseUrl)
        ) { raw -> ScriptResultMapping.mapGenres(raw) }
        return if (result.exceptionOrNull() is ScriptResultException) {
            Result.success(emptyList())
        } else {
            result
        }
    }

    // ─── Execution core ──────────────────────────────────────────────────────

    private suspend fun <T> invoke(
        entryId: Int,
        ctx: Map<String, Any?>,
        map: (Any?) -> T
    ): Result<T> {
        // Gate 0 parity with ScriptScraper.invoke: one duration sample per
        // entry execution (success or failure-class only).
        val start = System.currentTimeMillis()
        val entryName = WasmContract.ENTRY_NAMES.getOrElse(entryId) { "entry-$entryId" }
        // Phase 8 additive ctx key: the signed manifest's `config` string
        // map (PluginConfigKeys literals), omitted when empty so existing
        // guests' ctx shape is unchanged. Config-carrying guests (the
        // generic Madara/MangaReader guests) read their deviation axes
        // from it with the deleted descriptor runner's validation; every
        // other guest ignores the unknown key (their ctx parsers skip
        // unknown keys/values — verified in the areascans guest).
        val effectiveCtx =
            if (manifest.config.isNotEmpty() && CTX_CONFIG !in ctx) {
                ctx + (CTX_CONFIG to manifest.config)
            } else {
                ctx
            }
        return try {
            val resultJson = invoker.invoke(entryId, ctxToJson(effectiveCtx), manifest.timeoutMs)
            val tree = decodeResultTree(resultJson)
            val result = Result.success(map(tree))
            telemetry.logScriptCall(
                sourceId, entryName, success = true,
                System.currentTimeMillis() - start, failureClass = null,
                version = manifest.version
            )
            result
        } catch (e: CancellationException) {
            telemetry.logScriptCall(
                sourceId, entryName, success = false,
                System.currentTimeMillis() - start,
                failureClass = e.javaClass.simpleName,
                version = manifest.version
            )
            throw e
        } catch (e: Exception) {
            telemetry.logScriptCall(
                sourceId, entryName, success = false,
                System.currentTimeMillis() - start,
                failureClass = e.javaClass.simpleName,
                version = manifest.version
            )
            Result.failure(e)
        }
    }

    private fun ctxToJson(ctx: Map<String, Any?>): String =
        strictMapper().writeValueAsString(ctx)

    /**
     * Strict JSON decode + plain-data conversion under the freeze §1.6
     * pre-validation caps — the Wasm twin of `ScriptScraper.toKotlin`'s
     * budget enforcement (same constants, same messages): depth ≤
     * [ScriptResultMapping.MAX_DEPTH], nodes ≤ MAX_RESULT_NODES, single
     * string ≤ MAX_RESULT_STRING_CHARS (checked before materialisation),
     * array ≤ MAX_ARRAY, object key ≤ MAX_KEY_CHARS.
     */
    private fun decodeResultTree(resultJson: String): Any? {
        val root = try {
            strictMapper().readTree(resultJson)
        } catch (e: Exception) {
            throw ScriptResultException("wasm result is not valid JSON")
        }
        return convertNode(root, depth = 0, budget = intArrayOf(ScriptResultMapping.MAX_RESULT_NODES))
    }

    private fun convertNode(node: JsonNode?, depth: Int, budget: IntArray): Any? {
        if (depth > ScriptResultMapping.MAX_DEPTH) throw ScriptResultException("result too deep")
        budget[0]--
        if (budget[0] < 0) throw ScriptResultException("result too large")
        if (node == null || node.isNull) return null
        return when {
            node.isTextual -> {
                val text = node.asText()
                if (text.length > com.exapps.mangaworld.core.source.scriptshared.ScriptContract.MAX_RESULT_STRING_CHARS) {
                    throw ScriptResultException("result string too large")
                }
                text
            }
            node.isBoolean -> node.booleanValue()
            node.isNumber -> node.numberValue()
            node.isArray -> {
                if (node.size() > ScriptResultMapping.MAX_ARRAY) {
                    throw ScriptResultException("result array too large")
                }
                node.map { convertNode(it, depth + 1, budget) }
            }
            node.isObject -> {
                val out = LinkedHashMap<String, Any?>()
                val fields = node.fields()
                while (fields.hasNext()) {
                    val entry = fields.next()
                    if (entry.key.length > ScriptResultMapping.MAX_KEY_CHARS) {
                        throw ScriptResultException("result key too long")
                    }
                    out[entry.key] = convertNode(entry.value, depth + 1, budget)
                }
                out
            }
            else -> throw ScriptResultException("unsupported wasm result value (${node.nodeType})")
        }
    }

    private fun strictMapper(): ObjectMapper {
        val factory = JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        return ObjectMapper(factory)
    }

    private companion object {
        /** Additive ctx key carrying `manifest.config` (Phase 8; omitted when empty). */
        const val CTX_CONFIG = "config"
    }
}
