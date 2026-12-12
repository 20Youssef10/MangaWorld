package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.CloudflareChallengeException
import com.exapps.mangaworld.core.source.plugins.HostPolicy
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import com.exapps.mangaworld.core.source.scriptshared.ScriptQuotaExceededException
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.databind.ObjectMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Host side of the seven `mw_*` imports (freeze §1.3) — the Wasm twin of
 * `ScriptBridgeSession`/`ScriptBridge` (ScriptBridge.kt), with every rule
 * ported verbatim and cited at the port site:
 *
 * - documents live in a per-call host map behind integer handles (>= 1);
 *   the DOM never crosses to the guest;
 * - per-call quotas: docs/fetch count/cumulative bytes charged exactly as
 *   Rhino charges them (fetch charged AFTER a successful body is in hand);
 * - header validation identical to `ScriptBridge.headersArg`, plus the
 *   freeze §1.3/§1.7 rule that `Content-Length` is host-managed for POST
 *   and guest-supplied values are a bridge error (any method);
 * - `Cookie` is never guest-settable (bridge-managed, per hop);
 * - select results capped host-side before JSON encoding via the shared
 *   [capItems] below; URL absolutisation ports
 *   `ScriptBridge.absolutize`/`absolutizeHref` rule-for-rule.
 *
 * Scanning stays host-side (Jsoup here), per the spike's gate-(c) caveat:
 * the guest orchestrates strings/arrays, it never walks HTML in linear
 * memory. Session methods throw the existing `ScriptException` hierarchy;
 * [WasmRunner]'s host handles translate those into freeze §1.4 error codes
 * (the guest boundary itself never sees a Java exception), and
 * [CancellationException] always rethrows untouched.
 *
 * One instance per engine call (freeze §1.1); confined to the single guest
 * thread of that call, so no synchronisation is needed or wanted.
 */
class WasmBridgeSession(
    val manifest: PluginManifest,
    val fetcher: WasmFetcher,
    val logger: ScriptLogger
) {
    /** Log tag for this session's `mw_log` lines (twin of `ScriptBridgeSession.tag`). */
    val tag = "wasm:${manifest.id.value}"
    val effectiveHosts: Set<String> = manifest.effectiveHosts
    val maxResponseBytes: Long =
        manifest.maxResponseMb.coerceIn(1, 50) * 1024L * 1024L
    val timeoutMs: Int = manifest.timeoutMs

    private val documents = HashMap<Int, org.jsoup.nodes.Document>()
    private var nextHandle = 1

    // Per-call consumption quotas — verbatim ScriptBridgeSession semantics
    // (ScriptBridge.kt:60-90): instruction counting cannot see RAM/network
    // accumulation, so these bound what it cannot.
    private var fetchCount = 0
    private var fetchedBytes = 0L

    /**
     * Last import error code recorded for this call (freeze §1.4): set by
     * the runner's host handles whenever an import refuses, read when the
     * guest then traps so the mapped exception matches the recorded code.
     * Last-write-wins: the refusal immediately before a trap is the cause.
     */
    var lastImportErrorCode: Int = 0
        private set

    /**
     * First Cloudflare challenge observed on this call (10.0.0 CF surfacing).
     * Recorded host-side in [fetch] because guests only ever see the generic
     * import-refusal sentinel: a probing guest (`try_fetch_*`) recovers from
     * a refused fetch by returning an EMPTY result, which hid the challenge
     * from the ViewModels' solver routing and counted it as source drift
     * (empty-primary anomalies) in the health monitor instead. [WasmRunner]
     * converts the record into the typed [CloudflareChallengeException] the
     * theme path throws from `fetchDocument`. Guest-visible behaviour is
     * unchanged: non-2xx still refuses with [ScriptHttpException] exactly as
     * before, and a 2xx interstitial body still crosses to the guest.
     */
    var cloudflareChallenge: CloudflareChallengeException? = null
        private set

    fun recordImportError(code: Int) {
        lastImportErrorCode = code
    }

    fun store(doc: org.jsoup.nodes.Document): Int {
        if (documents.size >= WasmContract.MAX_DOCS_PER_CALL) {
            throw ScriptQuotaExceededException(
                "too many parsed documents (${WasmContract.MAX_DOCS_PER_CALL})"
            )
        }
        val h = nextHandle++
        documents[h] = doc
        return h
    }

    fun lookup(handle: Int): org.jsoup.nodes.Document =
        documents[handle] ?: throw ScriptBridgeException("unknown document handle")

    /** Charges one fetch + its bytes against the per-call quotas. */
    fun chargeFetch(bytes: Int) {
        if (++fetchCount > WasmContract.MAX_FETCHES_PER_CALL) {
            throw ScriptQuotaExceededException(
                "too many fetches (${WasmContract.MAX_FETCHES_PER_CALL})"
            )
        }
        fetchedBytes += bytes
        if (fetchedBytes > WasmContract.MAX_CALL_BYTES) {
            throw ScriptQuotaExceededException("fetch volume exceeds per-call budget")
        }
    }

    // ─── mw_fetch ────────────────────────────────────────────────────────────

    /**
     * `mw_fetch` semantics over already-decoded strings (freeze §1.3/§1.7).
     * [headersJson] is validated by [parseHeadersJson] by the caller when it
     * arrives as JSON text; the map itself is re-validated here so no caller
     * path can smuggle a `Cookie`/`Content-Length` past the rules.
     */
    fun fetch(method: String, urlRaw: String, body: ByteArray?, headers: Map<String, String>): ByteArray {
        if (method != "GET" && method != "POST") {
            throw ScriptBridgeException("fetch method must be GET or POST")
        }
        if (method == "GET" && body != null && body.isNotEmpty()) {
            throw ScriptBridgeException("GET fetch carries no body")
        }
        if (method == "POST" && body != null && body.size > WasmContract.WASM_MAX_REQUEST_BODY_BYTES) {
            // Freeze §1.7 PROVISIONAL cap — enforced before any network I/O.
            throw ScriptBridgeException(
                "fetch body exceeds ${WasmContract.WASM_MAX_REQUEST_BODY_BYTES} bytes"
            )
        }
        headers.forEach { (k, v) -> validateHeader(k, v) }
        val url = requiredString(urlRaw, "url", WasmContract.MAX_URL_CHARS)
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull()
            ?: throw ScriptBridgeException("unparseable url")
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw ScriptBridgeException("fetch requires https")
        }
        if (uri.userInfo != null) throw ScriptBridgeException("userinfo urls rejected")
        val host = uri.host?.lowercase()?.trimEnd('.').orEmpty()
        if (!HostPolicy.isHostAllowed(host, effectiveHosts)) {
            throw ScriptBridgeException("host not allowed")
        }
        val res = try {
            runBlocking {
                fetcher.fetch(
                    method = method,
                    url = url,
                    body = body,
                    headers = headers,
                    maxBytes = maxResponseBytes,
                    timeoutMs = timeoutMs,
                    allowedHosts = effectiveHosts
                )
            }
        } catch (e: CancellationException) {
            // Structured concurrency passes through (ScriptBridge.FetchFn).
            throw e
        } catch (e: ScriptException) {
            throw e
        } catch (e: Exception) {
            throw ScriptHttpException("fetch failed (${e.message?.take(120)})")
        }
        recordCloudflareChallenge(url, host, res)
        if (res.status !in 200..299) {
            throw ScriptHttpException("HTTP ${res.status}")
        }
        // Charged after success only — verbatim FetchFn order (ScriptBridge.kt:237).
        chargeFetch(res.body.size)
        return res.body
    }

    /** Records the first CF challenge of the call (see [cloudflareChallenge]). */
    private fun recordCloudflareChallenge(url: String, host: String, res: WasmFetcher.Response) {
        if (cloudflareChallenge != null) return
        if (!isCloudflareChallengeResponse(res.status, res.headers, res.body)) return
        cloudflareChallenge = CloudflareChallengeException(host, url.trim())
    }

    /**
     * Parses `headers_json` under the `ScriptBridge.headersArg` rules
     * (ScriptBridge.kt:161-182), plus freeze §1.3: guest-supplied
     * `Content-Length` is a bridge error on any method. Entry-count
     * behaviour mirrors Rhino exactly: iteration stops once 32 entries are
     * collected (ScriptBridge.kt:167 `break`), rather than erroring.
     */
    fun parseHeadersJson(json: String): Map<String, String> {
        val root = try {
            strictObjectMapper().readTree(json)
        } catch (e: Exception) {
            throw ScriptBridgeException("bad headers json")
        }
        if (root == null || !root.isObject) {
            throw ScriptBridgeException("headers must be an object")
        }
        val out = LinkedHashMap<String, String>()
        val fields = root.fields()
        while (fields.hasNext()) {
            if (out.size >= WasmContract.MAX_HEADER_ENTRIES) break
            val entry = fields.next()
            val key = entry.key
            val valueNode = entry.value
            if (!valueNode.isTextual) throw ScriptBridgeException("header value must be a string")
            val value = valueNode.asText()
            validateHeader(key, value)
            out[key] = value
        }
        return out
    }

    private fun validateHeader(key: String, value: String) {
        if (key.equals("Cookie", ignoreCase = true)) {
            throw ScriptBridgeException("Cookie header is managed by the bridge")
        }
        if (key.equals("Content-Length", ignoreCase = true)) {
            throw ScriptBridgeException("Content-Length is host-managed")
        }
        if (key.length > WasmContract.MAX_HEADER_KEY_CHARS) {
            throw ScriptBridgeException("header name too long")
        }
        if (!HEADER_NAME_REGEX.matches(key)) throw ScriptBridgeException("bad header name")
        if (value.length > WasmContract.MAX_HEADER_VALUE_CHARS) {
            throw ScriptBridgeException("header value too long")
        }
        if ('\r' in value || '\n' in value || '\r' in key || '\n' in key) {
            throw ScriptBridgeException("header CR/LF rejected")
        }
    }

    // ─── mw_parse / mw_select_* / mw_resolve_url / mw_log ────────────────────

    fun parse(htmlRaw: String, baseRaw: String?): Int {
        val html = requiredString(htmlRaw, "html", WasmContract.MAX_STRING_ARG_CHARS)
        // Null base (guest passed length 0) defaults to the manifest base;
        // a supplied base is truncated to MAX_URL_CHARS, mirroring ParseFn
        // (ScriptBridge.kt:245-246), then https + allow-list validated.
        val base = baseRaw?.take(WasmContract.MAX_URL_CHARS) ?: manifest.baseUrl
        val baseUri = runCatching { java.net.URI(base.trim()) }.getOrNull()
            ?: throw ScriptBridgeException("unparseable baseUrl")
        if (!baseUri.scheme.equals("https", ignoreCase = true)) {
            throw ScriptBridgeException("baseUrl requires https")
        }
        val baseHost = baseUri.host?.lowercase()?.trimEnd('.').orEmpty()
        if (!HostPolicy.isHostAllowed(baseHost, effectiveHosts)) {
            throw ScriptBridgeException("baseUrl host not allowed")
        }
        val doc = org.jsoup.Jsoup.parse(html, base)
        return store(doc)
    }

    fun selectText(handle: Int, selectorRaw: String): List<String> {
        val (doc, selector) = target(handle, selectorRaw)
        return capItems(select(doc, selector).map { it.text() })
    }

    fun selectAttr(handle: Int, selectorRaw: String, attrRaw: String): List<String> {
        val (doc, selector) = target(handle, selectorRaw)
        val attr = requiredString(attrRaw, "attr", 64)
        if (!ATTR_NAME_REGEX.matches(attr)) throw ScriptBridgeException("bad attr name")
        return capItems(select(doc, selector).map { absolutize(it, attr) })
    }

    fun selectHtml(handle: Int, selectorRaw: String): List<String> {
        val (doc, selector) = target(handle, selectorRaw)
        return capItems(select(doc, selector).map { it.outerHtml() })
    }

    fun resolveUrl(handle: Int, hrefRaw: String): String {
        val doc = lookup(handle)
        // F3 blank-tolerant rule (ScriptBridge.kt:301-316): blank input
        // yields "" so one missing image attribute never fails a whole call.
        if (hrefRaw.length > WasmContract.MAX_URL_CHARS) {
            throw ScriptBridgeException("href exceeds ${WasmContract.MAX_URL_CHARS} chars")
        }
        return absolutizeHref(doc, hrefRaw)
    }

    fun log(levelRaw: String?, msgRaw: String) {
        // Level handling mirrors LogFn (ScriptBridge.kt:318-328): lower-cased
        // and truncated to 16 chars, absent defaults to "info", anything
        // outside debug|info|warn|error is a bridge error.
        val level = levelRaw?.lowercase()?.take(16) ?: "info"
        if (level !in LOG_LEVELS) throw ScriptBridgeException("bad log level")
        logger.log(level, tag, msgRaw.take(WasmContract.MAX_LOG_CHARS))
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private fun target(handle: Int, selectorRaw: String): Pair<org.jsoup.nodes.Document, String> {
        val doc = lookup(handle)
        val selector = requiredString(selectorRaw, "selector", WasmContract.MAX_SELECTOR_CHARS)
        return doc to selector
    }

    private fun select(doc: org.jsoup.nodes.Document, selector: String): List<org.jsoup.nodes.Element> =
        try {
            doc.select(selector)
        } catch (e: Exception) {
            throw ScriptBridgeException("bad selector (${e.message?.take(120)})")
        }

    /** `requiredString` semantics (ScriptBridge.kt:140-150) over decoded text. */
    private fun requiredString(s: String, what: String, maxChars: Int): String {
        if (s.isBlank()) throw ScriptBridgeException("$what must not be blank")
        if (s.length > maxChars) throw ScriptBridgeException("$what exceeds $maxChars chars")
        return s
    }

    /** JSON array-of-strings encoding for `mw_select_*` packed returns. */
    fun encodeStringArray(items: List<String>): String =
        strictObjectMapper().writeValueAsString(items)

    private fun strictObjectMapper(): ObjectMapper {
        val factory = JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        return ObjectMapper(factory)
    }

    private companion object {
        /** Verbatim port of `ScriptBridge.capItems` (ScriptBridge.kt:184-185). */
        fun capItems(items: List<String>): List<String> =
            items.take(WasmContract.MAX_SELECT_RESULTS).map { it.take(WasmContract.MAX_ITEM_CHARS) }

        /**
         * CF detection over a fetch response — the narrowed signal set of
         * `BaseScraperImpl.isCloudflareChallenge` (BaseScraper.kt) adapted to
         * raw bytes (no Jsoup title extraction; the interstitial title
         * phrases are searched in the body, which is where the `<title>`
         * lives): the `cf-mitigated: challenge` header (strongest) or the
         * live challenge-runtime marker `__cf_chl_` fire at ANY status;
         * interstitial TITLE phrases ("Just a moment", "Attention Required")
         * fire only on 403/503 — status alone is a weak signal (U-22) and
         * passive Turnstile embeds on ordinary 200 pages never match these
         * markers, so normal pages cannot record a phantom challenge.
         */
        internal fun isCloudflareChallengeResponse(
            status: Int,
            headers: Map<String, String>,
            body: ByteArray
        ): Boolean {
            val mitigated = headers.entries
                .firstOrNull { it.key.equals("cf-mitigated", ignoreCase = true) }?.value
            if (mitigated?.lowercase() == "challenge") return true
            if (containsCiAscii(body, "__cf_chl_")) return true
            if (status == 403 || status == 503) {
                return containsCiAscii(body, "just a moment") ||
                    containsCiAscii(body, "attention required")
            }
            return false
        }

        /** Case-insensitive (ASCII) substring scan over raw bytes; needle is lowercase ASCII. */
        private fun containsCiAscii(haystack: ByteArray, needleLowerAscii: String): Boolean {
            val needle = needleLowerAscii.toByteArray(Charsets.US_ASCII)
            if (needle.isEmpty() || haystack.size < needle.size) return false
            var i = 0
            while (i + needle.size <= haystack.size) {
                var ok = true
                var k = 0
                while (k < needle.size) {
                    val b = haystack[i + k].toInt() and 0xFF
                    val lb = if (b in 65..90) b + 32 else b
                    if (lb != needle[k].toInt()) {
                        ok = false
                        break
                    }
                    k++
                }
                if (ok) return true
                i++
            }
            return false
        }

        // URL_ATTRS + absolutize/absolutizeHref: verbatim ports of
        // ScriptBridge.kt:335-360 (see the class KDoc TODO for slice 2).
        private val URL_ATTRS = setOf("href", "src", "data-src", "data-lazy-src", "action")

        fun absolutize(el: org.jsoup.nodes.Element, attr: String): String {
            val raw = el.attr(attr)
            if (raw.isBlank()) return ""
            if (attr.lowercase() !in URL_ATTRS) return raw
            return absolutizeHref(el.ownerDocument() ?: return raw, raw)
        }

        fun absolutizeHref(doc: org.jsoup.nodes.Document, href: String): String {
            val t = href.trim()
            if (t.isEmpty()) return ""
            val lower = t.lowercase()
            // Non-navigable schemes pass through untouched (ScriptBridge.kt:350-354).
            if (lower.startsWith("data:") || lower.startsWith("javascript:") ||
                lower.startsWith("mailto:") || lower.startsWith("blob:")
            ) {
                return t
            }
            return runCatching {
                val base = doc.baseUri().takeIf { it.isNotBlank() }
                    ?: return t
                java.net.URI(base).resolve(t).toASCIIString()
            }.getOrDefault(t)
        }

        // Restated from ScriptBridge.kt:193-196, 332-333 (private there).
        val HEADER_NAME_REGEX = Regex("^[A-Za-z0-9-]+$")
        val ATTR_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_:.-]{0,63}$")
        val LOG_LEVELS = setOf("debug", "info", "warn", "error")
    }
}
