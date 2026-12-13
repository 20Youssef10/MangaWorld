package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.source.scriptshared.ScriptHttpException
import com.exapps.mangaworld.core.source.wasm.WasmTestSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-22 recast (Phase 8 deletion): the detector under test is no longer
 * the deleted `BaseScraperImpl.isCloudflareChallenge` — live CF
 * detection is the bridge session's response scan
 * (`WasmBridgeSession.isCloudflareChallengeResponse`, recorded on
 * `cloudflareChallenge` for WasmRunner's typed surfacing). This table
 * pins the bridge semantics through the real session fetch path:
 *
 * - `cf-mitigated: challenge` header OR the `__cf_chl_` runtime marker
 *   fire at ANY status (strongest signals);
 * - interstitial title phrases ("Just a moment", "Attention
 *   Required") fire only on 403/503 — status alone is weak (U-22);
 * - passive Turnstile embeds (script/dns-prefetch on an ordinary 200
 *   page) NEVER record a phantom challenge.
 *
 * Documented divergences from the deleted detector, deliberate in the
 * bridge port: a 200-status interstitial TITLE alone and a bare
 * challenges.cloudflare.com host reference (iframe) no longer fire —
 * the narrowed signal set requires the header, the runtime marker,
 * or a title phrase on a 403/503.
 */
class CloudflareDetectorTest {

    private data class Case(
        val name: String,
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: String,
        val expected: Boolean
    )

    private val cases = listOf(
        Case("healthy-200", 200, body = "<html><body>chapters</body></html>", expected = false),
        Case(
            "CF-403-chl-marker", 403,
            body = "<html><head><title>Just a moment...</title></head><body>__cf_chl_abc</body></html>",
            expected = true
        ),
        Case(
            "CF-503-header", 503, headers = mapOf("Cf-Mitigated" to "challenge"),
            body = "<html></html>", expected = true
        ),
        Case(
            "CF-403-title-only", 403,
            body = "<html><head><title>Just a moment...</title></head><body>checking</body></html>",
            expected = true
        ),
        Case(
            "CF-503-attention-title", 503,
            body = "<html><head><title>Attention Required</title></head></html>",
            expected = true
        ),
        Case("nonCF-403", 403, body = "<html>Forbidden IP banned</html>", expected = false),
        Case("nonCF-503", 503, body = "<html>Service Unavailable overloaded</html>", expected = false),
        Case("nonCF-404", 404, body = "<html>Not Found</html>", expected = false),
        // Passive Turnstile embeds on ordinary pages (live 3asq.online
        // shape): script src + dns-prefetch link only — content is not
        // gated and must never record a phantom challenge.
        Case(
            "passive-turnstile-script-and-link", 200,
            body = "<html><head>" +
                "<link rel='dns-prefetch' href='//challenges.cloudflare.com' />" +
                "<script id=\"cfturnstile-js\" src=\"https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit&onload=cfturnstileOnload\"></script>" +
                "</head><body><div class=\"page-item-detail\">One Piece</div></body></html>",
            expected = false
        ),
        Case(
            "chl-marker-on-200", 200,
            body = "<html><body><script>window.__cf_chl_tk='abc123';</script><p>checking…</p></body></html>",
            expected = true
        ),
        // Bridge-semantics divergences from the deleted detector (see KDoc).
        Case(
            "interstitial-title-on-200", 200,
            body = "<html><head><title>Attention Required</title></head><body>checking</body></html>",
            expected = false
        ),
        Case(
            "cf-host-in-iframe-on-200", 200,
            body = "<html><body><iframe src=\"https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile\"></iframe></body></html>",
            expected = false
        )
    )

    @Test
    fun bridgeSessionDetectorTable() {
        val url = "https://wasm.example/browse/"
        for (c in cases) {
            val fetcher = WasmTestSupport.FakeWasmFetcher(
                bodies = mutableMapOf(url to c.body.toByteArray(Charsets.UTF_8)),
                defaultStatus = c.status,
                defaultHeaders = c.headers
            )
            val session = WasmTestSupport.session(fetcher = fetcher)

            val returned = runCatching { session.fetch("GET", url, null, emptyMap()) }
            if (c.status in 200..299) {
                // 2xx always returns the body (challenge recording, when
                // it fires via header/marker, does not refuse the fetch).
                assertTrue("case ${c.name}: 2xx fetch must succeed", returned.isSuccess)
                assertEquals("case ${c.name}", c.body, returned.getOrThrow().decodeToString())
            } else {
                assertTrue(
                    "case ${c.name}: non-2xx fetch must refuse",
                    returned.exceptionOrNull() is ScriptHttpException
                )
            }

            if (c.expected) {
                assertNotNull("case ${c.name}: challenge must be recorded", session.cloudflareChallenge)
                assertEquals("case ${c.name} domain", "wasm.example", session.cloudflareChallenge?.domain)
                assertEquals("case ${c.name} target", url, session.cloudflareChallenge?.targetUrl)
            } else {
                assertNull("case ${c.name}: no challenge may be recorded", session.cloudflareChallenge)
            }
        }
    }
}
