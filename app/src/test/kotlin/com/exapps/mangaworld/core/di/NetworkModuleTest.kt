package com.exapps.mangaworld.core.di

import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.data.remote.scraper.StellarDecryptInterceptor
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.firebase.AchievementEventReporter
import com.exapps.mangaworld.core.firebase.FirebaseNetworkInterceptor
import com.exapps.mangaworld.core.firebase.FirebaseSessionManager
import com.exapps.mangaworld.core.source.plugins.HostGateInterceptor
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceDisplay
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.plugins.SourcePlugin
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.google.firebase.auth.FirebaseUser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * MW-NET-01/13 regression pin: the shared client keeps its U-23 scraper
 * host gate, but first-party dashboard traffic rides a dedicated
 * ungated client. The populated-registry case is the load-bearing one:
 * with an empty registry the shared gate fails open, which is exactly
 * how this shipped (fresh installs looked fine, long-lived installs
 * silently lost uploads, achievement events and revoke-sessions).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkModuleTest {

    private fun manifest(): PluginManifest = PluginManifest(
        id = SourceId("example-plugin"),
        version = 1,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-15T00:00:00Z",
        bridgeApi = null,
        names = mapOf("en" to "Example"),
        logo = null,
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = "https://example-plugin.com",
        requiresVerification = false,
        enabledByDefault = true,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("cdn.example-plugin.com"),
        timeoutMs = 30_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = "abc",
        signatureKeyId = "official-1"
    )

    private fun fakePlugin(): SourcePlugin = object : SourcePlugin {
        override val descriptor: PluginManifest = manifest()
        override val display: SourceDisplay = SourceDisplay(0, 0)
        override val scraper: MangaScraper = mockk(relaxed = true)
    }

    private fun populatedRegistry(): SourceRegistry =
        SourceRegistry(mapOf("example-plugin" to fakePlugin()))

    private fun firstPartyClient() =
        NetworkModule.provideFirstPartyClient(StellarDecryptInterceptor(StellarKeyStore()))

    @Test
    fun firstPartyClientHasNoGateCacheOrScraperRetry() {
        val client = firstPartyClient()
        assertNull("first-party client must not carry the shared 50 MB cache", client.cache)
        assertTrue(
            "first-party client must carry no network interceptors (the U-23 gate lives there)",
            client.networkInterceptors().isEmpty()
        )
        assertTrue(
            "first-party client must exclude the scraper retry interceptor",
            client.interceptors().none { it is FirebaseNetworkInterceptor }
        )
        assertTrue(
            "Stellar decryption parity is kept on the first-party client",
            client.interceptors().any { it is StellarDecryptInterceptor }
        )
        assertEquals(60_000, client.callTimeoutMillis())
        assertEquals(30_000, client.connectTimeoutMillis())
        assertEquals(30_000, client.readTimeoutMillis())
        assertEquals(15_000, client.writeTimeoutMillis())
    }

    @Test
    fun populatedRegistryGateRejectsDashboardButFirstPartyAllowsIt() {
        val registry = populatedRegistry()
        val allowed = registry.allDescriptors().flatMap { it.effectiveHosts }.toSet()
        assertTrue(allowed.contains("example-plugin.com"))
        assertTrue("dashboard host must never enter the plugin allow-list", !allowed.contains("mangaworld-admin.vercel.app"))

        val dashboardRequest = Request.Builder()
            .url("https://mangaworld-admin.vercel.app/api/achievements/events")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val gateChain = mockk<Interceptor.Chain>()
        every { gateChain.request() } returns dashboardRequest
        try {
            HostGateInterceptor(allowed).intercept(gateChain)
            fail("populated-registry gate must reject the dashboard host")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("mangaworld-admin.vercel.app"))
        }

        val seen = mutableListOf<Request>()
        val client = firstPartyClient().newBuilder()
            .addInterceptor { chain ->
                seen += chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val response = client.newCall(dashboardRequest).execute()
        assertEquals(200, response.code)
        response.close()
        assertEquals("mangaworld-admin.vercel.app", seen.single().url.host)
    }

    @Test
    fun achievementReporterReachesDashboardViaFirstPartyClient() {
        val dispatcher = StandardTestDispatcher()
        runTest(dispatcher) {
            val seen = mutableListOf<Request>()
            val client = firstPartyClient().newBuilder()
                .addInterceptor { chain ->
                    seen += chain.request()
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()
            val sessionManager = mockk<FirebaseSessionManager>()
            val user = mockk<FirebaseUser>()
            every { user.isAnonymous } returns false
            every { sessionManager.currentUser() } returns user
            coEvery { sessionManager.currentIdToken(any()) } returns "test-token"

            val reporter = AchievementEventReporter(sessionManager, client, dispatcher)
            reporter.recordChapterRead()
            advanceUntilIdle()

            val request = seen.single()
            assertEquals("POST", request.method)
            assertEquals("mangaworld-admin.vercel.app", request.url.host)
            assertEquals("/api/achievements/events", request.url.encodedPath)
            assertEquals("Bearer test-token", request.header("Authorization"))
        }
    }
}
