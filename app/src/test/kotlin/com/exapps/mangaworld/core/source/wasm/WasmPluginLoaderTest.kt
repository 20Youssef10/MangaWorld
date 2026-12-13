package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.data.remote.scraper.StellarFlavourKeyFetcher
import com.exapps.mangaworld.core.data.remote.scraper.StellarKeyStore
import com.exapps.mangaworld.core.source.RecordingPluginTelemetry
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.scriptshared.ScriptException
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 2: `WasmPluginLoader` install gate (mirror of
 * `ScriptPluginLoaderTest`): engine check, byte cap, hash pin, then runner
 * build. Uses the real contract guest fixture bytes.
 */
class WasmPluginLoaderTest {

    private fun loader(): WasmPluginLoader = WasmPluginLoader(
        WasmRunnerFactory(
            Dispatchers.Unconfined,
            WasmTestSupport.FakeWasmFetcher(),
            WasmTestSupport.logger,
            ChicoryGuestEngineFactory()
        ),
        RecordingPluginTelemetry()
    )

    private fun wasmManifest(sha: String) =
        WasmTestSupport.manifest().copy(
            engine = SourceEngine.WASM,
            wasmApi = 1,
            wasmSha256 = sha,
            bridgeApi = null,
            scriptSha256 = null
        )

    @Test
    fun acceptsContractGuestWithPinnedHash() {
        val bytes = WasmTestSupport.guestBytes()
        val result = loader().load(wasmManifest(WasmTestSupport.guestSha256()), bytes)
        assertTrue("expected success, got $result", result.isSuccess)
        assertTrue(result.getOrThrow() is WasmScraper)
    }

    @Test
    fun loadForwardsFlavourHookWiringToWasmScraper() {
        // PluginRunnerFactory.createWasm supplies store + fetcher +
        // host-gated client per manifest; load must forward them into
        // the built WasmScraper (its getChapterPages flavour hook is
        // exercised in WasmScraperTest). This pins the loader seam.
        val settings: SettingsRepository = mockk {
            every { getCookies(any()) } returns flowOf(null)
        }
        val manifest = wasmManifest(WasmTestSupport.guestSha256()).copy(
            config = mapOf("stellarFlavourReader" to "true")
        )
        val result = loader().load(
            manifest,
            WasmTestSupport.guestBytes(),
            stellarKeyStore = StellarKeyStore(),
            stellarKeyFetcher = StellarFlavourKeyFetcher(manifest.baseUrl, settings),
            chapterDocumentClient = OkHttpClient()
        )
        assertTrue("expected success, got $result", result.isSuccess)
        assertTrue(result.getOrThrow() is WasmScraper)
    }

    @Test
    fun rejectsNonWasmManifest() {
        val result = loader().load(WasmTestSupport.manifest(), WasmTestSupport.guestBytes())
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun rejectsHashMismatchAndMissingPin() {
        val bytes = WasmTestSupport.guestBytes()
        val mismatch = loader().load(wasmManifest("0".repeat(64)), bytes)
        assertTrue(mismatch.isFailure)
        assertTrue(mismatch.exceptionOrNull() is ScriptException)
        assertEquals("wasm hash mismatch", mismatch.exceptionOrNull()?.message)

        val noPin = loader().load(wasmManifest("").copy(wasmSha256 = null), bytes)
        assertTrue(noPin.isFailure)
        assertEquals("manifest pins no wasm hash", noPin.exceptionOrNull()?.message)
    }

    @Test
    fun rejectsOversizePayload() {
        val big = ByteArray(WasmContract.WASM_MAX_BYTES + 1)
        val result = loader().load(wasmManifest(WasmRunnerFactory.sha256Hex(big)), big)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ScriptException)
    }

    @Test
    fun siblingWasmUrlMirrorsScriptRule() {
        assertEquals(
            "https://example.com/plugins/x/source.wasm",
            WasmPluginLoader.siblingWasmUrl("https://example.com/plugins/x/plugin.json")
        )
        // Same rule as siblingScriptUrl: a manifest at the host root still
        // has a same-host sibling (the distribution check gates the host).
        assertEquals(
            "https://example.com/source.wasm",
            WasmPluginLoader.siblingWasmUrl("https://example.com/plugin.json")
        )
        assertEquals(null, WasmPluginLoader.siblingWasmUrl("https://example.com"))
    }
}
