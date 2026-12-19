package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.scriptshared.ScriptBridgeException
import com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException
import com.exapps.mangaworld.core.source.scriptshared.ScriptQuotaExceededException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Train A slice 1: `WasmBridgeSession` rules ported from the Rhino bridge.
 * Every refusal asserts the exact `ScriptException` subtype the freeze
 * §1.4 table mandates, and that no network call happened where the rule
 * fires before I/O (fetcher `seen` stays empty).
 */
class WasmBridgeSessionTest {

    @Before
    fun clear() = WasmTestSupport.clearLogs()

    private fun expectBridge(messagePart: String, block: () -> Unit) {
        try {
            block()
        } catch (e: ScriptBridgeException) {
            assertTrue(
                "expected '$messagePart' in '${e.message}'",
                (e.message ?: "").contains(messagePart)
            )
            return
        }
        fail("expected ScriptBridgeException containing '$messagePart'")
    }

    private fun expectQuota(block: () -> Unit) {
        try {
            block()
        } catch (e: ScriptQuotaExceededException) {
            return
        }
        fail("expected ScriptQuotaExceededException")
    }

    private val html = """
        <html><body>
        <div class="card"><a href="/manga/one/">One</a><img data-src="/1.jpg"></div>
        <div class="card"><a href="https://wasm.example/manga/two/">Two</a><img src="https://cdn.wasm.example/2.jpg"></div>
        </body></html>
    """.trimIndent()

    // ─── fetch: happy paths and policy ───────────────────────────────────────

    @Test
    fun fetchGetServesAllowlistedBodyAndChargesAfterSuccess() {
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf("https://wasm.example/a" to "hello".toByteArray())
        )
        val session = WasmTestSupport.session(fetcher = fetcher)

        val body = session.fetch("GET", "https://wasm.example/a", null, emptyMap())

        assertEquals("hello", body.toString(Charsets.UTF_8))
        assertEquals("GET", fetcher.seen.single().method)
        assertEquals(
            setOf("wasm.example", "cdn.wasm.example"),
            fetcher.seen.single().allowedHosts
        )
    }

    @Test
    fun fetchPostPassesBodyAndHeadersThrough() {
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf("https://wasm.example/post" to "ok".toByteArray())
        )
        val session = WasmTestSupport.session(fetcher = fetcher)
        val payload = "{\"q\":\"Naruto\"}".toByteArray(Charsets.UTF_8)

        session.fetch("POST", "https://wasm.example/post", payload, mapOf("Content-Type" to "application/json"))

        val seen = fetcher.seen.single()
        assertEquals("POST", seen.method)
        assertTrue(payload.contentEquals(seen.body ?: ByteArray(0)))
        assertEquals("application/json", seen.headers["Content-Type"])
    }

    @Test
    fun fetchRejectsBadMethodGetWithBodyAndOversizePostBeforeNetwork() {
        val fetcher = WasmTestSupport.FakeWasmFetcher()
        val session = WasmTestSupport.session(fetcher = fetcher)

        expectBridge("method") { session.fetch("PUT", "https://wasm.example/a", null, emptyMap()) }
        expectBridge("method") { session.fetch("get", "https://wasm.example/a", null, emptyMap()) }
        expectBridge("no body") {
            session.fetch("GET", "https://wasm.example/a", "x".toByteArray(), emptyMap())
        }
        expectBridge("exceeds") {
            session.fetch(
                "POST",
                "https://wasm.example/a",
                ByteArray(WasmContract.WASM_MAX_REQUEST_BODY_BYTES + 1),
                emptyMap()
            )
        }
        assertTrue("no rule above may reach the network", fetcher.seen.isEmpty())
    }

    @Test
    fun fetchRejectsHttpUserinfoAndOffAllowlistHosts() {
        val fetcher = WasmTestSupport.FakeWasmFetcher()
        val session = WasmTestSupport.session(fetcher = fetcher)

        expectBridge("https") { session.fetch("GET", "http://wasm.example/a", null, emptyMap()) }
        expectBridge("userinfo") {
            session.fetch("GET", "https://user@wasm.example/a", null, emptyMap())
        }
        expectBridge("host not allowed") {
            session.fetch("GET", "https://evil.example/a", null, emptyMap())
        }
        expectBridge("host not allowed") {
            session.fetch("GET", "https://sub.wasm.example/a", null, emptyMap())
        }
        assertTrue(fetcher.seen.isEmpty())
    }

    // ─── Cloudflare challenge recording (10.0.0 CF surfacing) ───────────────
    // The guest-visible refusal is unchanged (ScriptHttpException); the
    // session additionally records the typed challenge for WasmRunner.

    @Test
    fun fetch403InterstitialRecordsCloudflareChallenge() {
        val url = "https://wasm.example/browse/"
        val cfBody: ByteArray = ("<html><head><title>Just a moment...</title></head>" +
            "<body>__cf_chl_abc</body></html>").toByteArray(Charsets.UTF_8)
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf<String, ByteArray>(url to cfBody), defaultStatus = 403
        )
        val session = WasmTestSupport.session(fetcher = fetcher)

        try {
            session.fetch("GET", url, null, emptyMap())
            fail("expected ScriptHttpException")
        } catch (e: ScriptHttpException) {
            assertEquals("HTTP 403", e.message)
        }
        assertEquals("wasm.example", session.cloudflareChallenge?.domain)
        assertEquals(url, session.cloudflareChallenge?.targetUrl)
    }

    @Test
    fun fetchPlain403RecordsNoChallenge() {
        val url = "https://wasm.example/browse/"
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf<String, ByteArray>(url to "Forbidden".toByteArray(Charsets.UTF_8)),
            defaultStatus = 403
        )
        val session = WasmTestSupport.session(fetcher = fetcher)

        try {
            session.fetch("GET", url, null, emptyMap())
            fail("expected ScriptHttpException")
        } catch (e: ScriptHttpException) {
            assertEquals("HTTP 403", e.message)
        }
        assertEquals(null, session.cloudflareChallenge)
    }

    @Test
    fun fetch200WithCfMitigatedHeaderRecordsChallengeAndReturnsBody() {
        val url = "https://wasm.example/browse/"
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf<String, ByteArray>(url to "interstitial".toByteArray(Charsets.UTF_8)),
            defaultHeaders = mapOf("Cf-Mitigated" to "challenge")
        )
        val session = WasmTestSupport.session(fetcher = fetcher)

        val body = session.fetch("GET", url, null, emptyMap())

        assertEquals("interstitial", body.toString(Charsets.UTF_8))
        assertEquals("wasm.example", session.cloudflareChallenge?.domain)
        assertEquals(url, session.cloudflareChallenge?.targetUrl)
    }

    @Test
    fun fetch404IsHttpExceptionWithStatus() {
        val fetcher = WasmTestSupport.FakeWasmFetcher(defaultStatus = 404)
        val session = WasmTestSupport.session(fetcher = fetcher)
        try {
            session.fetch("GET", "https://wasm.example/missing", null, emptyMap())
            fail("expected ScriptHttpException")
        } catch (e: ScriptHttpException) {
            assertEquals("HTTP 404", e.message)
        }
    }

    // ─── headers_json rules (ScriptBridge.headersArg port) ───────────────────

    @Test
    fun headersJsonValidatesCookieContentLengthNamesValuesAndCrlf() {
        val session = WasmTestSupport.session()

        assertEquals(
            mapOf("X-Test" to "1"),
            session.parseHeadersJson("{\"X-Test\":\"1\"}")
        )
        expectBridge("Cookie") { session.parseHeadersJson("{\"Cookie\":\"a=b\"}") }
        expectBridge("Cookie") { session.parseHeadersJson("{\"cookie\":\"a=b\"}") }
        expectBridge("Content-Length") { session.parseHeadersJson("{\"Content-Length\":\"5\"}") }
        expectBridge("bad header name") { session.parseHeadersJson("{\"X_Bad\":\"1\"}") }
        expectBridge("header name too long") {
            session.parseHeadersJson("{\"" + "X".repeat(257) + "\":\"1\"}")
        }
        expectBridge("header value too long") {
            session.parseHeadersJson("{\"X-Test\":\"" + "v".repeat(4097) + "\"}")
        }
        expectBridge("CR/LF") { session.parseHeadersJson("{\"X-Test\":\"a\\nb\"}") }
        expectBridge("bad headers json") { session.parseHeadersJson("not json") }
        expectBridge("headers must be an object") { session.parseHeadersJson("[1]") }
        expectBridge("header value must be a string") { session.parseHeadersJson("{\"X-Test\":1}") }
    }

    @Test
    fun headersJsonStopsAt32EntriesMirroringRhino() {
        val session = WasmTestSupport.session()
        val json = (1..40).joinToString(prefix = "{", postfix = "}", separator = ",") {
            "\"X-$it\":\"v$it\""
        }
        // ScriptBridge.headersArg breaks at MAX_HEADER_ENTRIES rather than
        // erroring (ScriptBridge.kt:167); the port keeps that behaviour.
        assertEquals(WasmContract.MAX_HEADER_ENTRIES, session.parseHeadersJson(json).size)
    }

    @Test
    fun fetchMapRevalidatesCookieEvenWhenCallerSuppliesItDirectly() {
        val fetcher = WasmTestSupport.FakeWasmFetcher()
        val session = WasmTestSupport.session(fetcher = fetcher)
        expectBridge("Cookie") {
            session.fetch("GET", "https://wasm.example/a", null, mapOf("Cookie" to "x=1"))
        }
        assertTrue(fetcher.seen.isEmpty())
    }

    // ─── per-call quotas (charge-after-success semantics) ────────────────────

    @Test
    fun fetchQuotaAllowsFortyFetchesAndFiresOn101st() {
        val fetcher = WasmTestSupport.FakeWasmFetcher(
            bodies = mutableMapOf("https://wasm.example/a" to "x".toByteArray())
        )
        val session = WasmTestSupport.session(fetcher = fetcher)
        // Regression (2026-12-19): the old cap of 25 truncated guests that
        // paginate a detail chapter list (olympus martial-peak needs 97
        // fetches: 3,858 chapters over 97 pages at 40/page). 40 fetches —
        // past the old cap — must succeed; the cap now aligns with the
        // 100-document quota and the 101st fetch trips it.
        repeat(40) {
            session.fetch("GET", "https://wasm.example/a", null, emptyMap())
        }
        repeat(WasmContract.MAX_FETCHES_PER_CALL - 40) {
            session.fetch("GET", "https://wasm.example/a", null, emptyMap())
        }
        expectQuota { session.fetch("GET", "https://wasm.example/a", null, emptyMap()) }
        // Charge happens after the body is in hand (freeze §1.3 order), so
        // the fetcher DID serve the 101st body before the refusal.
        assertEquals(WasmContract.MAX_FETCHES_PER_CALL + 1, fetcher.seen.size)
    }

    @Test
    fun fetchedBytesQuotaFiresAcrossCalls() {
        val session = WasmTestSupport.session()
        session.chargeFetch(WasmContract.MAX_CALL_BYTES.toInt())
        expectQuota { session.chargeFetch(1) }
    }

    @Test
    fun docsQuotaFiresOn101stParse() {
        val session = WasmTestSupport.session()
        repeat(WasmContract.MAX_DOCS_PER_CALL) {
            session.parse("<p>x</p>", null)
        }
        expectQuota { session.parse("<p>x</p>", null) }
    }

    // ─── parse / select / resolve over the session handle map ────────────────

    @Test
    fun parseDefaultsBaseAndSelectsTextAttrHtml() {
        val session = WasmTestSupport.session()
        val handle = session.parse(html, null)
        assertEquals(1, handle)

        assertEquals(listOf("One", "Two"), session.selectText(handle, ".card a"))
        // data-src is a URL attr: absolutised against the manifest base.
        // The second card's img has no data-src: absolutize yields ""
        // for a blank attribute (ScriptBridge.absolutize), kept in the list.
        assertEquals(
            listOf("https://wasm.example/1.jpg", ""),
            session.selectAttr(handle, ".card img", "data-src")
        )
        assertTrue(session.selectHtml(handle, ".card a").first().contains("/manga/one/"))
    }

    @Test
    fun parseRejectsOffAllowlistAndNonHttpsBasesAndBlankHtml() {
        val session = WasmTestSupport.session()
        expectBridge("baseUrl host not allowed") {
            session.parse(html, "https://evil.example/")
        }
        expectBridge("baseUrl requires https") {
            session.parse(html, "http://wasm.example/")
        }
        expectBridge("html must not be blank") { session.parse("  ", null) }
        expectBridge("exceeds") {
            session.parse("x".repeat(WasmContract.MAX_STRING_ARG_CHARS + 1), null)
        }
    }

    @Test
    fun selectRejectsUnknownHandleBadSelectorAndBadAttr() {
        val session = WasmTestSupport.session()
        val handle = session.parse(html, null)

        expectBridge("unknown document handle") { session.selectText(999, "a") }
        expectBridge("bad selector") { session.selectText(handle, "[") }
        expectBridge("bad attr name") { session.selectAttr(handle, "a", "9bad") }
        expectBridge("exceeds") { session.selectText(handle, "x".repeat(501)) }
    }

    @Test
    fun selectCapsResultsAt1000AndTruncatesItems() {
        val session = WasmTestSupport.session()
        val many = session.parse("<p>i</p>".repeat(1005), null)
        assertEquals(WasmContract.MAX_SELECT_RESULTS, session.selectText(many, "p").size)

        val big = session.parse("<p>" + "x".repeat(70_000) + "</p>", null)
        val items = session.selectText(big, "p")
        assertEquals(1, items.size)
        assertEquals(WasmContract.MAX_ITEM_CHARS, items.single().length)
    }

    @Test
    fun resolveUrlMatchesRhinoBlankAndPassthroughRules() {
        val session = WasmTestSupport.session()
        val handle = session.parse(html, "https://wasm.example/dir/page")

        assertEquals("https://wasm.example/next", session.resolveUrl(handle, "/next"))
        assertEquals("", session.resolveUrl(handle, ""))
        assertEquals("data:text/plain,x", session.resolveUrl(handle, "data:text/plain,x"))
        expectBridge("exceeds") { session.resolveUrl(handle, "x".repeat(2049)) }
    }

    // ─── log ─────────────────────────────────────────────────────────────────

    @Test
    fun logNormalisesLevelTruncatesAndRoutesWithWasmTag() {
        val session = WasmTestSupport.session()
        session.log("INFO", "hello")
        session.log(null, "x".repeat(3_000))

        assertEquals(Triple("info", "wasm:wasmpilot", "hello"), WasmTestSupport.logs[0])
        assertEquals(WasmContract.MAX_LOG_CHARS, WasmTestSupport.logs[1].third.length)
        expectBridge("bad log level") { session.log("chatty", "hi") }
    }

    // ─── error-code recording (freeze §1.4 trap mapping input) ───────────────

    @Test
    fun refusalsRecordImportErrorCodesForTrapMapping() {
        val session = WasmTestSupport.session()
        assertEquals(0, session.lastImportErrorCode)
        session.recordImportError(WasmContract.MW_ERR_HTTP)
        assertEquals(WasmContract.MW_ERR_HTTP, session.lastImportErrorCode)
    }
}
