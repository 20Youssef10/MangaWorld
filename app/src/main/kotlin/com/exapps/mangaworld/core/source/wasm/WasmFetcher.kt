package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.CappedBytes
import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Raw HTTP for Wasm entry points — the `mw_fetch` port (freeze §1.3/§1.7).
 *
 * Why this is not [com.exapps.mangaworld.core.source.script.ScriptFetcher]:
 * that interface is GET-only (`ScriptFetcher.fetch(url, headers, …)` builds
 * `.get()` requests), and `mw_fetch` adds POST (method + body) from
 * `wasmApi` 1. Reusing the Rhino port would mean changing the script
 * engine's seam in this slice; instead this package owns an equivalent port
 * with the same contract (per-hop validation, bounded streaming read,
 * per-fetch `callTimeout`, cookies re-resolved per hop *after* validation)
 * plus the freeze §1.7 POST/redirect rules. TODO(slice2): if the seam is
 * ever unified, both engines should share one fetcher implementation; the
 * duplication is contained to this file and flagged here deliberately.
 *
 * Tests fake this; production uses [OkHttpWasmFetcher]. No Android APIs in
 * the interface itself.
 */
interface WasmFetcher {

    data class Response(
        val status: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Response) return false
            return status == other.status && headers == other.headers && body.contentEquals(other.body)
        }

        override fun hashCode(): Int {
            var result = status
            result = 31 * result + headers.hashCode()
            result = 31 * result + body.contentHashCode()
            return result
        }
    }

    /**
     * @param method exact `"GET"` or `"POST"` (validated by the bridge session)
     * @param body request bytes for POST; null/empty for GET
     * @param allowedHosts manifest effective hosts for THIS call, re-validated per hop
     */
    suspend fun fetch(
        method: String,
        url: String,
        body: ByteArray?,
        headers: Map<String, String>,
        maxBytes: Long,
        timeoutMs: Int,
        allowedHosts: Set<String>
    ): Response
}

/**
 * Cookie port for Wasm traffic, mirroring `ScriptCookieJar`
 * (ScriptFetcher.kt): re-resolved per hop AFTER hop validation; a previous
 * hop's `Cookie` is never forwarded to a new host. The production adapter
 * over the solver-cookie store lives in [WasmModule]; like its Rhino twin,
 * `Cookie` is never guest-settable (enforced in the bridge session).
 */
fun interface WasmCookieJar {
    suspend fun cookiesFor(url: String): String?
}

/**
 * Production [WasmFetcher] over a redirect-disabled OkHttp client — the
 * POST-aware mirror of `OkHttpScriptFetcher` (same builder policy: no
 * automatic redirects, per-hop validation via [HostPolicy.resolveRedirect],
 * https at every hop, bounded streaming read via [CappedBytes], per-fetch
 * `callTimeout` coerced to 1,000–120,000 ms so a cancelled call cannot pin
 * a Wasm thread past its quota — freeze Q8).
 *
 * Redirect method/body handling is the freeze §1.7 **PROVISIONAL** rule:
 * 307/308 re-issue the same method and body; 301/302/303 turn POST into
 * GET with no body. Per-hop host validation and cookie re-attachment apply
 * identically on every hop regardless of method.
 */
class OkHttpWasmFetcher(
    private val client: OkHttpClient,
    private val cookieJar: WasmCookieJar,
    private val io: CoroutineDispatcher
) : WasmFetcher {

    override suspend fun fetch(
        method: String,
        url: String,
        body: ByteArray?,
        headers: Map<String, String>,
        maxBytes: Long,
        timeoutMs: Int,
        allowedHosts: Set<String>
    ): WasmFetcher.Response = withContext(io) {
        val first = runCatching { java.net.URI(url.trim()) }.getOrNull()
            ?: throw ScriptBridgeException("bad url")
        if (!first.scheme.equals("https", ignoreCase = true)) {
            throw ScriptBridgeException("fetch requires https")
        }
        val scoped = client.newBuilder()
            .callTimeout(timeoutMs.coerceIn(1_000, 120_000).toLong(), TimeUnit.MILLISECONDS)
            .build()
        var current = first.toASCIIString()
        var currentMethod = method
        var currentBody = body
        var hops = 0
        while (true) {
            val builder = okhttp3.Request.Builder().url(current)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            headers.forEach { (k, v) ->
                // Cookie is bridge-managed (solver store, per hop, below);
                // Content-Length is host-managed from the actual body.
                if (!k.equals("Cookie", ignoreCase = true) &&
                    !k.equals("Content-Length", ignoreCase = true)
                ) {
                    builder.header(k, v)
                }
            }
            cookieJar.cookiesFor(current)?.takeIf { it.isNotBlank() }?.let {
                builder.header("Cookie", it)
            }
            if (currentMethod == "POST") {
                builder.post((currentBody ?: ByteArray(0)).toRequestBody())
            } else {
                builder.get()
            }
            val request = builder.build()
            val call: Call = scoped.newCall(request)
            val raw = runCatching { call.execute() }.getOrElse { e ->
                throw ScriptHttpException("fetch failed (${e.message?.take(120)})")
            }
            var next: String? = null
            var response: WasmFetcher.Response? = null
            var redirectCode = -1
            // Bodiless control responses must not be closed (OkHttp throws) —
            // same discipline as OkHttpScriptFetcher.
            val code = raw.code
            if (code in 301..308 && code != 304) {
                redirectCode = code
                next = raw.header("Location")
                runCatching { raw.close() }
            } else {
                val respBody = raw.body
                if (respBody == null) {
                    runCatching { raw.close() }
                    throw ScriptHttpException("empty body (HTTP $code)")
                }
                val declared = respBody.contentLength()
                if (declared > maxBytes) {
                    runCatching { raw.close() }
                    throw ScriptHttpException("response exceeds budget")
                }
                val bytes = runCatching {
                    respBody.byteStream().use { stream ->
                        CappedBytes.read(stream, maxBytes)
                    }
                }.getOrElse { e ->
                    runCatching { raw.close() }
                    throw ScriptHttpException("read failed (${e.message?.take(120)})")
                }
                val respHeaders = raw.headers.toMultimap().mapValues { it.value.firstOrNull().orEmpty() }
                runCatching { raw.close() }
                response = WasmFetcher.Response(status = code, headers = respHeaders, body = bytes)
            }
            if (response != null) return@withContext response
            // Redirect hop: validated against the manifest set BEFORE the
            // next request is issued; cookies attach only after it passes.
            val decision = HostPolicy.resolveRedirect(
                currentUrl = current,
                location = next,
                allowedHosts = allowedHosts,
                hopsUsed = hops
            )
            when (decision) {
                is HostPolicy.RedirectDecision.Follow -> {
                    current = decision.url
                    hops++
                    // Freeze §1.7 PROVISIONAL: 301/302/303 downgrade POST to
                    // GET with no body; 307/308 preserve method and body.
                    if (currentMethod == "POST" &&
                        (redirectCode == 301 || redirectCode == 302 || redirectCode == 303)
                    ) {
                        currentMethod = "GET"
                        currentBody = null
                    }
                    continue
                }
                is HostPolicy.RedirectDecision.NoRedirect ->
                    throw ScriptHttpException("redirect without location (HTTP $redirectCode)")
                is HostPolicy.RedirectDecision.Reject ->
                    throw ScriptHttpException("redirect refused (${decision.reason.name})")
            }
        }
        // Unreachable: every non-Follow hop throws or returns above
        // (mirrors OkHttpScriptFetcher's loop exit).
        throw IllegalStateException("wasm fetch escaped its redirect loop")
    }

    companion object {
        // Same UA literal as OkHttpScriptFetcher.USER_AGENT
        // (ScriptFetcher.kt) — restated here so this package does not depend
        // on the script fetcher's internals; keep the two in step.
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"
    }
}
