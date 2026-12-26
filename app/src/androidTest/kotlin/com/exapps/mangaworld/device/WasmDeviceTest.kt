package com.exapps.mangaworld.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.guesthost.GuestLogger
import com.exapps.mangaworld.core.source.guesthost.GuestQuotaExceededException
import com.exapps.mangaworld.core.source.plugins.HealthState
import com.exapps.mangaworld.core.source.plugins.PluginSyncReport
import com.exapps.mangaworld.core.source.plugins.PluginTelemetry
import com.exapps.mangaworld.core.source.wasm.GuestTimeoutException
import com.exapps.mangaworld.core.source.wasm.WamrGuestEngineFactory
import com.exapps.mangaworld.core.source.wasm.WasmContract
import com.exapps.mangaworld.core.source.wasm.WasmFetcher
import com.exapps.mangaworld.core.source.wasm.WasmRunner
import com.exapps.mangaworld.core.source.wasm.WasmRunnerFactory
import com.exapps.mangaworld.core.source.wasm.WasmScraper
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Train A / 9.9.0-tag device gate: WAMR guest execution on ART (freeze G1).
 *
 * HARD GATE — no assumption-skips at any API level. This suite has NOT been
 * run locally (no device/emulator in the build environment — repo rule:
 * never build locally). It runs only in CI under `firebase-test-lab`
 * (3-device fresh-install matrix: API 26 = minSdk, 30, 34) and proves:
 *
 *  1. the WAMR JNI backend loads the contract guest, runs a detail entry
 *     end-to-end (mw_fetch/mw_parse/mw_select/mw_log upcalls included), and
 *     loads+executes the real manonga guest home entry against the audited
 *     home fixture — on the minSdk device, where the previous Chicory
 *     backend could not even initialise (VarHandle resolution; run
 *     48703150136, see `tmp/plan/phase0-decision-record.md`);
 *  2. a spinning guest is terminated promptly (watchdog
 *     `wasm_runtime_terminate`, not thread interrupt) and the pool stays
 *     usable afterwards;
 *  3. the explicit guest-memory cap refuses oversize ctx allocation.
 *
 * No mocks anywhere (mockk-into-final-class is an API < 28 trap — see
 * `ReaderLoadDeviceTest`): fetchers are hand-written fakes, guest bytes
 * load from androidTest assets, and every wait is bounded.
 *
 * R8 note: Test Lab runs the DEBUG variant (no minification); release
 * behaviour remains a CI release-build gate (see decision record).
 */
@RunWith(AndroidJUnit4::class)
class WasmDeviceTest {

    private class FakeWasmFetcher(
        val bodies: MutableMap<String, ByteArray> = mutableMapOf()
    ) : WasmFetcher {
        override suspend fun fetch(
            method: String,
            url: String,
            body: ByteArray?,
            headers: Map<String, String>,
            maxBytes: Long,
            timeoutMs: Int,
            allowedHosts: Set<String>
        ): WasmFetcher.Response =
            WasmFetcher.Response(200, emptyMap(), bodies[url] ?: ByteArray(0))
    }

    private fun guestBytes(): ByteArray {
        val context = InstrumentationRegistry.getInstrumentation().context
        return context.assets.open("wasmspike/wasm-contract-guest.wasm").use { it.readBytes() }
    }

    private fun manifest() = PluginManifest(
        id = SourceId("wasmpilot"),
        version = 1,
        minAppVersion = "9.0.0",
        issuedAt = "2026-09-25T00:00:00Z",
        bridgeApi = null,
        names = mapOf("en" to "WasmPilot"),
        logo = null,
        engine = SourceEngine.WASM,
        engineApi = 1,
        baseUrl = "https://wasm.example",
        requiresVerification = false,
        enabledByDefault = false,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("wasm.example"),
        timeoutMs = 15_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        wasmApi = 1,
        wasmSha256 = "0".repeat(64),
        signatureKeyId = "device-test"
    )

    private fun newRunner(fetcher: WasmFetcher): Pair<WasmRunner, java.util.concurrent.ExecutorService> {
        val executor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "wasm-device-test").apply { isDaemon = true }
        }
        val factory = WasmRunnerFactory(
            executor.asCoroutineDispatcher(),
            fetcher,
            GuestLogger { _, _, _ -> },
            WamrGuestEngineFactory()
        )
        val bytes = guestBytes()
        // Local digest (not the runner factory's internal helper): androidTest
        // friend-module access to `internal` is not assumed here.
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val runner = factory.create(manifest(), bytes, sha)
            .getOrElse { throw AssertionError("contract guest rejected on device", it) }
        return runner to executor
    }

    @Test
    fun contractGuestRunsDetailEntryOnDevice() = runBlocking {
        val url = "https://wasm.example/manga/one"
        val fetcher = FakeWasmFetcher(
            bodies = mutableMapOf(
                url to "<html><body><h1>مانجا الناروتو Naruto</h1></body></html>"
                    .toByteArray(Charsets.UTF_8)
            )
        )
        val (runner, executor) = newRunner(fetcher)
        try {
            val ctx = "{\"baseUrl\":\"https://wasm.example\",\"slug\":\"$url\"}"
            val out = withTimeout(60_000L) {
                runner.invoke(WasmContract.ENTRY_DETAIL, ctx, 30_000)
            }
            assertEquals("{\"entry\":1,\"titles\":[\"مانجا الناروتو Naruto\"]}", out)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun infiniteLoopInterruptedOnDeviceAndPoolReusable() = runBlocking {
        val (runner, executor) = newRunner(FakeWasmFetcher())
        try {
            val started = System.nanoTime()
            try {
                withTimeout(60_000L) {
                    runner.invoke(WasmContract.ENTRY_GENRES, "{\"spin\":true}", 2_000)
                }
                fail("expected a guest timeout")
            } catch (e: GuestTimeoutException) {
                // Wave 2 contract: guest timeouts surface as
                // GuestTimeoutException by design (non-cancellation failure
                // so repository cache fallback engages) — the runner's own
                // 2s bound interrupted the guest.
            } catch (e: CancellationException) {
                fail("outer 60s timeout fired before runner bound")
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("spin took ${elapsedMs}ms to die", elapsedMs < 45_000)

            // Pooled thread reusable after interruption (flag cleared).
            val out = withTimeout(60_000L) {
                runner.invoke(WasmContract.ENTRY_BROWSE, "{\"page\":1}", 30_000)
            }
            assertTrue(out.contains("\"entry\":4"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun guestMemoryCapRefusesOversizeCtxOnDevice() = runBlocking {
        val (runner, executor) = newRunner(FakeWasmFetcher())
        try {
            val ctx = "{\"data\":\"" + "x".repeat(6_000_000) + "\"}"
            withTimeout(60_000L) {
                runner.invoke(WasmContract.ENTRY_BROWSE, ctx, 30_000)
            }
            fail("expected GuestQuotaExceededException")
        } catch (e: GuestQuotaExceededException) {
            assertTrue((e.message ?: "").contains("memory cap"))
        } finally {
            executor.shutdownNow()
        }
    }

    private object NoopTelemetry : PluginTelemetry {
        override fun logSync(report: PluginSyncReport) {}
        override fun logBootstrap(
            activatedIds: List<String>,
            skippedByReason: Map<String, Int>,
            reconciled: Int,
            appVersion: String
        ) {}
        override fun logHealth(id: String, from: HealthState, to: HealthState) {}
        override fun logScriptCall(
            id: String, entry: String, success: Boolean, durationMs: Long,
            failureClass: String?, version: Int
        ) {}
        override fun logTrustReject(id: String, reason: String) {}
    }

    private fun assetBytes(path: String): ByteArray {
        val context = InstrumentationRegistry.getInstrumentation().context
        return context.assets.open(path).use { it.readBytes() }
    }

    @Test
    fun manongaGuestHomeSmokeOnDevice() = runBlocking {
        val guest = assetBytes("wasm/manonga.wasm")
        val homeHtml = assetBytes("wasm/home.html")
        val fetcher = FakeWasmFetcher(
            bodies = mutableMapOf("https://manonga.online/" to homeHtml)
        )
        val executor = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "wasm-device-test").apply { isDaemon = true }
        }
        try {
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(guest)
                .joinToString("") { "%02x".format(it) }
            val manongaManifest = manifest().copy(
                id = SourceId("manonga"),
                engine = SourceEngine.WASM,
                wasmApi = 1,
                wasmSha256 = sha,
                baseUrl = "https://manonga.online",
                allowedHosts = setOf("manonga.online", "www.onma.me", "www.onma.top")
            )
            val factory = WasmRunnerFactory(
                executor.asCoroutineDispatcher(),
                fetcher,
                GuestLogger { _, _, _ -> },
                WamrGuestEngineFactory()
            )
            val runner = factory.create(manongaManifest, guest, sha)
                .getOrElse { throw AssertionError("manonga guest rejected on device", it) }
            val scraper = WasmScraper(
                sourceId = "manonga",
                pluginDescriptor = manongaManifest,
                invoker = runner,
                telemetry = NoopTelemetry
            )
            val home = withTimeout(60_000L) { scraper.getHomeData() }.getOrThrow()
            assertTrue("featured must be non-empty", home.featured.isNotEmpty())
            assertEquals("one-piece-", home.featured.first().slug)
            assertTrue(home.latestChapters.isNotEmpty())
        } finally {
            executor.shutdownNow()
        }
    }
}
