package com.exapps.mangaworld.scrapers

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.presentation.webview.WebViewSolverActivity
import com.exapps.mangaworld.presentation.webview.extractClearanceCookies
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-23: solver exports only clearance cookies (deny-by-default).
 */
class SolverCookieExportTest {

    @Test
    fun keepsOnlyClearance() {
        val raw = "cf_clearance=abc123; session=secret; __cf_bm=xyz; other=1"
        assertEquals("cf_clearance=abc123", extractClearanceCookies(raw))
    }

    @Test
    fun dropsWholeJarWhenNoClearance() {
        assertEquals("", extractClearanceCookies("session=secret; foo=bar"))
    }

    @Test
    fun dedupsAndTrims() {
        val raw = "  cf_clearance=a ; cf_clearance=a; cf_clearance=b"
        assertEquals("cf_clearance=a; cf_clearance=b", extractClearanceCookies(raw))
    }

    @Test
    fun blankIsEmpty() {
        assertEquals("", extractClearanceCookies(""))
        assertEquals("", extractClearanceCookies("   "))
    }

    // NET-09: solver predicate + effective-host remap to the base host.
    private fun manifest(baseUrl: String, allowedHosts: Set<String>) = PluginManifest(
        id = SourceId("testsrc"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-15T00:00:00Z",
        bridgeApi = null,
        names = mapOf("en" to "Test"),
        logo = null,
        engine = SourceEngine.MADARA,
        engineApi = 1,
        baseUrl = baseUrl,
        requiresVerification = true,
        enabledByDefault = true,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = allowedHosts,
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        signatureKeyId = "official-1"
    )

    private val descriptors = listOf(
        manifest("https://www.example.com", setOf("api.example.com", "cdn.example.net"))
    )

    @Test
    fun baseHostSolvesOnItself() {
        assertEquals(
            "www.example.com",
            WebViewSolverActivity.solverSolveDomain("www.example.com", descriptors)
        )
    }

    @Test
    fun effectiveHostRemapsToBaseHost() {
        assertEquals(
            "www.example.com",
            WebViewSolverActivity.solverSolveDomain("api.example.com", descriptors)
        )
        assertEquals(
            "www.example.com",
            WebViewSolverActivity.solverSolveDomain("cdn.example.net", descriptors)
        )
    }

    @Test
    fun offListDomainIsRejected() {
        assertNull(WebViewSolverActivity.solverSolveDomain("evil.com", descriptors))
        assertNull(WebViewSolverActivity.solverSolveDomain("sub.www.example.com", descriptors))
        assertNull(WebViewSolverActivity.solverSolveDomain("", descriptors))
    }

    @Test
    fun solverUrlRejectsUserinfoAndNon443() {
        assertTrue(WebViewSolverActivity.isSolverUrlAllowed("https://www.example.com/chapter/1"))
        assertTrue(WebViewSolverActivity.isSolverUrlAllowed("https://www.example.com:443/chapter/1"))
        assertFalse(WebViewSolverActivity.isSolverUrlAllowed("https://user:pass@www.example.com/"))
        assertFalse(WebViewSolverActivity.isSolverUrlAllowed("https://user@www.example.com/"))
        assertFalse(WebViewSolverActivity.isSolverUrlAllowed("https://www.example.com:8443/"))
        assertFalse(WebViewSolverActivity.isSolverUrlAllowed("http://www.example.com/"))
        assertFalse(WebViewSolverActivity.isSolverUrlAllowed("not a url"))
    }
}
