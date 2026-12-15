package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MW-NET-02: the scraper retry interceptor must only retry idempotent
 * methods. The decision is pinned through the pure seam because
 * `intercept()` itself touches FirebasePerformance (Android-backed on
 * the JVM).
 */
class FirebaseNetworkInterceptorTest {

    @Test
    fun getAndHeadAreIdempotent() {
        assertTrue(isIdempotentMethod("GET"))
        assertTrue(isIdempotentMethod("HEAD"))
        assertTrue(isIdempotentMethod("get"))
        assertTrue(isIdempotentMethod("head"))
    }

    @Test
    fun postPutPatchAndDeleteAreNotRetried() {
        assertFalse(isIdempotentMethod("POST"))
        assertFalse(isIdempotentMethod("PUT"))
        assertFalse(isIdempotentMethod("PATCH"))
        assertFalse(isIdempotentMethod("DELETE"))
        assertFalse(isIdempotentMethod(""))
    }

    // NET-10: attribution matches effectiveHosts, not just the base host.
    private fun descriptor(baseUrl: String, allowedHosts: Set<String>) = PluginManifest(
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
        requiresVerification = false,
        enabledByDefault = true,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = allowedHosts,
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        signatureKeyId = "official-1"
    )

    @Test
    fun baseAndSubdomainAttribute() {
        val d = descriptor("https://www.example.com", setOf("api.example.com"))
        assertTrue(hostMatchesDescriptor("www.example.com", d))
        assertTrue(hostMatchesDescriptor("cdn.www.example.com", d))
        assertTrue(hostMatchesDescriptor("WWW.EXAMPLE.COM.", d))
    }

    @Test
    fun declaredEffectiveHostAttributesUndeclaredDoesNot() {
        val d = descriptor("https://example.com", setOf("apps.example.net", "i.ibb.co"))
        assertTrue(hostMatchesDescriptor("apps.example.net", d))
        assertTrue(hostMatchesDescriptor("i.ibb.co", d))
        assertFalse(hostMatchesDescriptor("other.example.net", d))
        assertFalse(hostMatchesDescriptor("example.com.evil.com", d))
        assertFalse(hostMatchesDescriptor("", d))
    }
}
