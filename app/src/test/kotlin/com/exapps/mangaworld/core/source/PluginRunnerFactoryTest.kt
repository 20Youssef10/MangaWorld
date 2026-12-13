package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import okhttp3.OkHttpClient
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 8 runner pairing: descriptor engines have NO runner (the
 * DescriptorScraper/theme bases were deleted once every id served a
 * WASM guest — descriptor payloads decline as NoRunner upstream in
 * PluginSyncEngine.pairCandidate), and the wasm entry fails closed
 * (null/result-failure, never an exception leaking as a crash) when
 * misconfigured. Successful wasm pairing — including the stellar
 * flavour key-store wiring through the factory — is covered by
 * WasmPluginLoaderTest/WasmScraperTest (flavourPagesFetchKeyBeforeGuestInvoke).
 */
class PluginRunnerFactoryTest {

    private val settings: SettingsRepository = mockk {
        every { getCookies(any()) } returns flowOf(null)
    }

    private fun factory(
        client: OkHttpClient = OkHttpClient(),
        stellarKeyStore: StellarKeyStore? = null
    ) = PluginRunnerFactory(
        client = client,
        settingsRepo = settings,
        stellarKeyStore = stellarKeyStore
    )

    private fun manifest(engine: SourceEngine) = ScriptTestSupport.manifest(
        id = "runner",
        engine = engine,
        bridgeApi = if (engine == SourceEngine.SCRIPT) 1 else null,
        scriptSha256 = if (engine == SourceEngine.SCRIPT) "0".repeat(64) else null
    )

    @Test
    fun descriptorEnginesHaveNoWasmRunner() {
        val f = factory()
        val payload = byteArrayOf(1, 2, 3)
        assertNull(f.createWasm(manifest(SourceEngine.MADARA), payload))
        assertNull(f.createWasm(manifest(SourceEngine.MANGAREADER), payload))
        assertNull(f.createWasm(manifest(SourceEngine.ASTRO), payload))
        assertNull(f.createWasm(manifest(SourceEngine.API), payload))
        assertNull(f.createWasm(manifest(SourceEngine.CUSTOM), payload))
        assertNull(f.createWasm(manifest(SourceEngine.SCRIPT), payload))
    }

    @Test
    fun wasmEngineFailsClosedWithoutPayloadOrLoader() {
        val f = factory()
        val wasmManifest = manifest(SourceEngine.WASM)

        // Missing payload bytes: typed failure, never an exception.
        val noPayload = f.createWasm(wasmManifest, null)
        assertNotNull(noPayload)
        assertTrue("missing payload must fail closed, got $noPayload", noPayload!!.isFailure)

        // Payload present but no WasmPluginLoader configured (factory
        // built without one): typed failure, never a crash.
        val noLoader = f.createWasm(wasmManifest, byteArrayOf(1, 2, 3))
        assertNotNull(noLoader)
        assertTrue("unconfigured loader must fail closed, got $noLoader", noLoader!!.isFailure)
    }
}
