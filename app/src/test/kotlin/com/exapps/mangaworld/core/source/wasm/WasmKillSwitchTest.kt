package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.PluginKillSwitch
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 2: kill-switch coverage for the wasm engine. The switch is
 * enum-based (`SourceEngine.fromSerialName`), so adding `WASM("wasm")`
 * makes `"wasm"` engine-cuts parse and apply with no other change — this
 * suite pins that instead of assuming it.
 */
class WasmKillSwitchTest {

    @Test
    fun wasmEngineCutParsesAndApplies() {
        val result = PluginKillSwitch.parseResult("""{"disabledEngines":["wasm"]}""")
        assertTrue(result is PluginKillSwitch.ParseResult.Valid)
        val policy = (result as PluginKillSwitch.ParseResult.Valid).policy
        assertEquals(setOf(SourceEngine.WASM), policy.disabledEngines)
        assertTrue(SourceEngine.WASM in policy.disabledEngines)
    }

    @Test
    fun wasmRevocationByIdAndVersionApplies() {
        val policy = PluginKillSwitch.parse(
            """{"revoked":[{"id":"wasmpilot","version":3}]}"""
        )
        assertTrue(PluginKillSwitch.isRevoked(policy, "wasmpilot", 3))
        assertTrue(!PluginKillSwitch.isRevoked(policy, "wasmpilot", 4))
        assertTrue(!PluginKillSwitch.isRevoked(policy, "other", 3))
    }

    @Test
    fun wasmAndScriptCutsCoexist() {
        val policy = PluginKillSwitch.parse(
            """{"disabledEngines":["wasm","script"]}"""
        )
        assertEquals(
            setOf(SourceEngine.WASM, SourceEngine.SCRIPT),
            policy.disabledEngines
        )
    }
}
