package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.CompatibilityResult
import com.exapps.mangaworld.core.source.plugins.EngineCompatibility
import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 2: `wasmApi` compatibility clause (freeze §3.2) +
 * production capability surface. Pure logic, no Android.
 */
class WasmEngineCompatibilityTest {

    private val host = PluginTrust.productionCapabilities("9.9.0")

    private fun check(
        engine: SourceEngine = SourceEngine.WASM,
        engineApi: Int? = 1,
        bridgeApi: Int? = null,
        wasmApi: Int? = 1,
        minAppVersion: String? = "9.9.0",
        capabilities: HostCapabilities = host
    ) = EngineCompatibility.check(
        engine = engine,
        engineApi = engineApi,
        bridgeApi = bridgeApi,
        minAppVersion = minAppVersion,
        host = capabilities,
        wasmApi = wasmApi
    )

    @Test
    fun productionCapabilitiesSpeakWasmApi1() {
        assertEquals(1, host.supportedWasmApi)
        assertEquals(1..1, host.supportedEngines[SourceEngine.WASM])
        // 10.0.0 cutover: SCRIPT removed from the production engine set.
        assertEquals(null, host.supportedEngines[SourceEngine.SCRIPT])
    }

    @Test
    fun wasmApi1PassesAndFutureOrMissingDeclines() {
        assertTrue(check() is CompatibilityResult.Compatible)
        assertTrue(check(wasmApi = 2) is CompatibilityResult.Incompatible)
        assertTrue(check(wasmApi = null) is CompatibilityResult.Incompatible)
        assertTrue(check(wasmApi = 0) is CompatibilityResult.Incompatible)
    }

    @Test
    fun wasmEngineApiRangeEnforced() {
        assertTrue(check(engineApi = 2) is CompatibilityResult.Incompatible)
        assertTrue(check(engineApi = null) is CompatibilityResult.Incompatible)
    }

    @Test
    fun wasmApiIgnoredForNonWasmEngines() {
        // The clause is wasm-only, mirroring the bridge clause: theme engines
        // neither require nor consume wasmApi at the compat gate (schema
        // rejects a stray wasmApi field later — covered in WasmManifestTest).
        // SCRIPT is no longer in the production engine set at all, so it
        // declines Incompatible on engine support alone, wasmApi or not.
        assertTrue(
            check(engine = SourceEngine.SCRIPT, bridgeApi = 1, wasmApi = 99)
                is CompatibilityResult.Incompatible
        )
        assertTrue(
            check(engine = SourceEngine.MADARA, wasmApi = null)
                is CompatibilityResult.Compatible
        )
    }

    @Test
    fun hostWithoutWasmSupportDeclinesWasmApi1() {
        val legacy = host.copy(supportedWasmApi = 0)
        assertTrue(check(capabilities = legacy) is CompatibilityResult.Incompatible)
    }

    @Test
    fun minAppVersionGateAppliesToWasmToo() {
        assertTrue(check(minAppVersion = "9.10.0") is CompatibilityResult.Incompatible)
        assertTrue(check(minAppVersion = null) is CompatibilityResult.Incompatible)
    }
}
