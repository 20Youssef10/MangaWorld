package com.exapps.mangaworld.core.source.script

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.util.suspendRunCatching
import com.exapps.mangaworld.domain.model.Chapter
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.LatestChapterItem
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.mozilla.javascript.Context
import org.mozilla.javascript.Function
import org.mozilla.javascript.NativeArray
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.Script
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import javax.inject.Inject
import javax.inject.Singleton

/**
 * `MangaScraper` over a sandboxed `source.js` (plan §5).
 *
 * Execution shape per call (all inside [withTimeout] on the dedicated script
 * dispatcher — never the main thread, never the shared IO pool):
 * 1. Fresh scope (`initStandardObjects`) + per-call [ScriptBridgeSession].
 * 2. Host-object names deleted, bridge globals installed, cached compiled
 *    script executed, entry function invoked with a plain-data `ctx`.
 * 3. The return value is converted to Kotlin structures ([toKotlin]) and then
 *    validated field-by-field into domain models. Scripts can NEVER emit a
 *    malformed model downstream: wrong shapes, non-https page URLs, CRLF-bearing
 *    headers, NaN numbers, or leaked host objects all fail the call with
 *    [ScriptResultException] (per-call quarantine upstream).
 *
 * Entry mapping: `home` → home/popular, `detail` → detail, `pages` → chapter
 * pages, `search` → search, `browse` → browse/genre, optional `genres` →
 * genres (absent = empty list, still success).
 *
 * Constructed only via [ScriptRunnerFactory.create] (compiles once, fails fast
 * on syntax errors). Pure JVM-safe apart from the injected dispatcher/fetcher.
 */
class ScriptScraper internal constructor(
    override val sourceId: String,
    override val pluginDescriptor: PluginManifest,
    private val script: Script,
    private val sandbox: ScriptContextFactory,
    private val fetcher: ScriptFetcher,
    private val logger: ScriptLogger,
    private val telemetry: com.exapps.mangaworld.core.source.plugins.PluginTelemetry,
    private val dispatcher: kotlinx.coroutines.CoroutineDispatcher
) : MangaScraper {

    private val manifest: PluginManifest get() = pluginDescriptor
    private val source get() = manifest.id

    // ─── MangaScraper surface ────────────────────────────────────────────────

    override suspend fun getHomeData(): Result<HomeData> =
        invoke(ScriptContract.ENTRY_HOME, mapOf(ARG_BASE to manifest.baseUrl), ::mapHome)

    override suspend fun getMangaDetail(slug: String): Result<MangaDetail> =
        invoke(
            ScriptContract.ENTRY_DETAIL,
            mapOf(ARG_BASE to manifest.baseUrl, "slug" to slug),
            ::mapDetail
        )

    override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> =
        invoke(
            ScriptContract.ENTRY_PAGES,
            mapOf(ARG_BASE to manifest.baseUrl, "chapterUrl" to chapterUrl),
            ::mapPages
        )

    override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> =
        invoke(
            ScriptContract.ENTRY_SEARCH,
            mapOf(ARG_BASE to manifest.baseUrl, "query" to query, "page" to page),
            ::mapMangaList
        )

    override suspend fun browseManga(
        page: Int,
        genre: String?,
        status: MangaStatus?,
        type: MangaType?,
        sortBy: SortBy
    ): Result<List<MangaItem>> = invoke(
        ScriptContract.ENTRY_BROWSE,
        buildMap {
            put(ARG_BASE, manifest.baseUrl)
            put("page", page)
            genre?.let { put("genre", it) }
            status?.let { put("status", it.name) }
            type?.let { put("type", it.name) }
            put("sort", sortBy.name)
        },
        ::mapMangaList
    )

    override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> =
        browseManga(page = page, genre = genre, status = null, type = null, sortBy = SortBy.LATEST)

    override suspend fun getPopularManga(): Result<List<MangaItem>> =
        invoke(ScriptContract.ENTRY_HOME, mapOf(ARG_BASE to manifest.baseUrl)) { raw ->
            mapHome(raw).featured
        }

    override suspend fun getGenres(): Result<List<String>> {
        // Optional extension: scripts without `genres` simply have no genre index.
        //
        // U-13: `hasEntry` is suspend, so the probe used a bare `runCatching`
        // — a CANCELLED probe was indistinguishable from "no genres
        // extension" and rendered as an empty index. The cancellation-aware
        // form rethrows a real cancellation.
        //
        // The probe's OWN timeout (`withTimeout` inside [hasEntry]) is a
        // different condition: it is not the caller's work being cancelled,
        // so it keeps degrading to "no genre index" exactly as before. Only
        // the outer job cancellation escapes.
        val probe = try {
            suspendRunCatching { hasEntry(ScriptContract.ENTRY_GENRES) }.getOrDefault(false)
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            false
        }
        if (!probe) return Result.success(emptyList())
        return invoke(ScriptContract.ENTRY_GENRES, mapOf(ARG_BASE to manifest.baseUrl), ::mapGenres)
    }

    // ─── Execution core ──────────────────────────────────────────────────────

    private suspend fun hasEntry(entry: String): Boolean {
        val job = currentCoroutineContext()[Job]
        val cancelled = { job?.isCancelled == true }
        return withTimeout(manifest.timeoutMs.toLong()) {
            withContext(dispatcher) {
                sandbox.run(ScriptContract.INSTRUCTION_BUDGET, cancelled) { cx ->
                    // Sandboxed like any call: top-level script code executes at
                    // exec time, so the bridge MUST be installed here too —
                    // an uninstalled probe scope would run page-level code with
                    // full host roots (S-review blocker).
                    val (scope, _) = freshScope(cx)
                    script.exec(cx, scope)
                    val fn = scope.get(entry, scope)
                    fn !== Scriptable.NOT_FOUND && fn is Function
                }
            }
        }
    }

    private suspend fun <T> invoke(
        entry: String,
        ctx: Map<String, Any?>,
        map: (Any?) -> T
    ): Result<T> {
        val job = currentCoroutineContext()[Job]
        val cancelled = { job?.isCancelled == true }
        // Gate 0: every entry execution emits one duration sample (success or
        // failure-class only) so script performance is fleet-observable.
        val start = System.currentTimeMillis()
        return try {
            val raw = withTimeout(manifest.timeoutMs.toLong()) {
                withContext(dispatcher) {
                    sandbox.run(ScriptContract.INSTRUCTION_BUDGET, cancelled) { cx ->
                        execute(cx, entry, ctx)
                    }
                }
            }
            // Engine-owned validation runs outside the sandbox on plain data.
            val result = Result.success(map(raw))
            telemetry.logScriptCall(
                sourceId, entry, success = true,
                System.currentTimeMillis() - start, failureClass = null,
                version = manifest.version
            )
            result
        } catch (e: CancellationException) {
            // Timeouts/cancellation stay cancellations (retry/backoff upstream),
            // never silent Result.failures. TimeoutCancellationException is a
            // CancellationException — rethrow before the generic catch.
            telemetry.logScriptCall(
                sourceId, entry, success = false,
                System.currentTimeMillis() - start,
                failureClass = e.javaClass.simpleName,
                version = manifest.version
            )
            throw e
        } catch (e: Exception) {
            telemetry.logScriptCall(
                sourceId, entry, success = false,
                System.currentTimeMillis() - start,
                failureClass = e.javaClass.simpleName,
                version = manifest.version
            )
            Result.failure(e)
        }
    }

    private fun execute(cx: Context, entry: String, ctx: Map<String, Any?>): Any? {
        val (scope, _) = freshScope(cx)
        script.exec(cx, scope)
        val fn = scope.get(entry, scope)
        if (fn === Scriptable.NOT_FOUND || fn !is Function) {
            throw ScriptResultException("missing entry '$entry'")
        }
        val ctxObj = cx.newObject(scope)
        ctx.forEach { (k, v) -> ScriptableObject.putProperty(ctxObj, k, v) }
        return toKotlin(fn.call(cx, scope, scope, arrayOf(ctxObj)), depth = 0, budget = intArrayOf(ScriptResultMapping.MAX_RESULT_NODES))
    }

    /**
     * Fresh scope + per-call bridge session. The ONLY scope-construction path:
     * both entry dispatch and entry probing funnel here so top-level script
     * code can never execute outside the sandbox.
     */
    private fun freshScope(cx: Context): Pair<Scriptable, ScriptBridgeSession> {
        val scope = cx.initStandardObjects()
        val session = ScriptBridgeSession(manifest, fetcher, logger)
        ScriptBridge.install(cx, scope, session)
        return scope to session
    }

    // ─── JS → Kotlin conversion (plain data only) ────────────────────────────

    internal fun toKotlin(value: Any?, depth: Int, budget: IntArray = intArrayOf(ScriptResultMapping.MAX_RESULT_NODES)): Any? {
        if (depth > ScriptResultMapping.MAX_DEPTH) throw ScriptResultException("result too deep")
        // Breadth the depth cap misses: every node spends from one budget.
        budget[0]--
        if (budget[0] < 0) throw ScriptResultException("result too large")
        if (value is CharSequence && value.length > ScriptContract.MAX_RESULT_STRING_CHARS) {
            throw ScriptResultException("result string too large")
        }
        return when {
            value == null || value === Undefined.instance || value === Scriptable.NOT_FOUND -> null
            value is String -> value
            value is CharSequence -> value.toString() // ConsString & friends
            value is Boolean -> value
            value is Number -> value
            value is NativeArray -> {
                val n = value.length
                if (n > ScriptResultMapping.MAX_ARRAY) throw ScriptResultException("result array too large")
                (0 until n).map { toKotlin(value.get(it.toInt(), value), depth + 1, budget) }
            }
            value is NativeObject -> {
                value.ids.associate { id ->
                    val key = id.toString()
                    if (key.length > ScriptResultMapping.MAX_KEY_CHARS) throw ScriptResultException("result key too long")
                    @Suppress("UNCHECKED_CAST")
                    val prop: Any? = when (id) {
                        is Int -> value.get(id, value)
                        else -> value.get(key, value)
                    }
                    key to toKotlin(prop, depth + 1, budget)
                }
            }
            // Anything else (functions, host objects, Map/Set, Dates) must never
            // cross back: fail loudly so a leak can never become silent coercion.
            else -> throw ScriptResultException(
                "unsupported script value (${value.javaClass.simpleName})"
            )
        }
    }

    // ─── Result validators (engine-owned mapping) ────────────────────────────
    // Moved verbatim to ScriptResultMapping (Train A slice 2, freeze §1.6):
    // one shared implementation serves this Rhino adapter (toKotlin output)
    // and WasmScraper (JSON-decoded tree). These delegations keep every
    // adapter call site below byte-identical to the pre-extraction code.

    private fun mapHome(raw: Any?): HomeData = ScriptResultMapping.mapHome(raw, manifest)

    private fun mapDetail(raw: Any?): MangaDetail = ScriptResultMapping.mapDetail(raw, manifest)

    private fun mapPages(raw: Any?): List<ChapterPage> = ScriptResultMapping.mapPages(raw, manifest)

    private fun mapMangaList(raw: Any?): List<MangaItem> = ScriptResultMapping.mapMangaList(raw, manifest)

    private fun mapGenres(raw: Any?): List<String> = ScriptResultMapping.mapGenres(raw)

    companion object {
        private const val ARG_BASE = "baseUrl"
        // Validation budgets/constants moved with the mappers to
        // ScriptResultMapping (Train A slice 2); the converter below
        // references them qualified so there is exactly one definition.

        /** Local mirror of the loader's pin helper (see create()). */
        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Builds [ScriptScraper]s: compiles `source.js` once (syntax errors fail here,
 * before any scope exists) and wires the sandbox + fetcher + dispatcher.
 */
@Singleton
class ScriptRunnerFactory @Inject constructor(
    private val sandbox: ScriptContextFactory,
    private val fetcher: ScriptFetcher,
    private val logger: ScriptLogger,
    private val telemetry: com.exapps.mangaworld.core.source.plugins.PluginTelemetry,
    @ScriptDispatcher private val dispatcher: kotlinx.coroutines.CoroutineDispatcher
) {

    fun create(manifest: PluginManifest, scriptBytes: ByteArray): Result<MangaScraper> {
        if (manifest.engine != com.exapps.mangaworld.core.source.plugins.SourceEngine.SCRIPT) {
            return Result.failure(IllegalArgumentException("not a script manifest"))
        }
        if (scriptBytes.size > ScriptContract.SCRIPT_MAX_BYTES) {
            return Result.failure(ScriptException("source.js exceeds ${ScriptContract.SCRIPT_MAX_BYTES} bytes"))
        }
        // Hash pin, checked here AND in ScriptPluginLoader (the install gate):
        // factory-level callers must not be able to bypass the pin by skipping
        // the loader (S-review). Mirrors the loader's canonical hex helper.
        val expected = manifest.scriptSha256
            ?: return Result.failure(ScriptException("manifest pins no script hash"))
        if (!ScriptScraper.sha256Hex(scriptBytes).equals(expected, ignoreCase = true)) {
            return Result.failure(ScriptException("script hash mismatch"))
        }
        val source = try {
            scriptBytes.toString(Charsets.UTF_8)
        } catch (e: Exception) {
            return Result.failure(ScriptCompileException("source.js is not UTF-8"))
        }
        // Compile once, execute per call with a fresh scope (stateless scripts
        // stay safe across mid-session swaps). Rhino compiles scope-free; the
        // scope binds at exec time inside each call.
        val compiled = try {
            sandbox.run { cx ->
                cx.compileString(source, "<source.js>", 1, null)
            }
        } catch (e: ScriptException) {
            return Result.failure(e)
        } catch (e: Exception) {
            return Result.failure(ScriptCompileException(e.message?.take(200) ?: "compile failed"))
        }
        return Result.success(
            ScriptScraper(
                sourceId = manifest.id.value,
                pluginDescriptor = manifest,
                script = compiled,
                sandbox = sandbox,
                fetcher = fetcher,
                logger = logger,
                telemetry = telemetry,
                dispatcher = dispatcher
            )
        )
    }
}
