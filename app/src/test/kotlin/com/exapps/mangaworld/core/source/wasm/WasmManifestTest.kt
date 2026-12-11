package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.PluginTestFixtures
import com.exapps.mangaworld.core.source.plugins.ManifestInvalidReason
import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 2: manifest pairing matrix for `engine: "wasm"` (freeze
 * §3.1/§3.2), driven through the REAL signed pipeline
 * (strict parse → JCS → Ed25519 verify → compat gate → schema) using the
 * existing `PluginTestFixtures` signing helpers. The fixture host
 * (`PluginTestFixtures.HOST`) speaks wasmApi 1 and engines 1..3.
 */
class WasmManifestTest {

    private val kp = PluginTestFixtures.generateKeyPair()
    private val parser = ManifestParser(
        trustedKeys = mapOf("k1" to PluginTestFixtures.rawPublicKey(kp.public)),
        host = PluginTestFixtures.HOST
    )

    private fun verify(mutator: (ObjectNode) -> Unit): ManifestResult {
        val node = PluginTestFixtures.manifestTree(mutator)
        return parser.parseAndVerify(PluginTestFixtures.signManifest(node, "k1", kp.private))
    }

    private fun wasmTree(mutator: (ObjectNode) -> Unit = {}): (ObjectNode) -> Unit = { node ->
        node.put("engine", "wasm")
        node.put("engineApi", 1)
        node.put("wasmApi", 1)
        node.put("wasmSha256", "a".repeat(64))
        node.remove("config")
        mutator(node)
    }

    private fun expectInvalid(result: ManifestResult, reason: ManifestInvalidReason) {
        assertTrue("expected Invalid($reason), got $result", result is ManifestResult.Invalid)
        assertEquals(reason, (result as ManifestResult.Invalid).reason)
    }

    @Test
    fun wasmManifestHappyPathParsesWithLowercasedPin() {
        val result = verify(wasmTree { it.put("wasmSha256", "A".repeat(64)) }) as ManifestResult.Valid
        val manifest = result.manifest
        assertEquals(SourceEngine.WASM, manifest.engine)
        assertEquals(1, manifest.wasmApi)
        assertEquals("a".repeat(64), manifest.wasmSha256)
        assertEquals(null, manifest.bridgeApi)
        assertEquals(null, manifest.scriptSha256)
    }

    @Test
    fun wasmManifestRequiresWasmSha256Hex() {
        expectInvalid(
            verify(wasmTree { it.remove("wasmSha256") }),
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
        expectInvalid(
            verify(wasmTree { it.put("wasmSha256", "xyz") }),
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
    }

    @Test
    fun futureWasmApiDeclinesIncompatibleOnThisHost() {
        // Compat gate runs BEFORE schema (freeze §3.2): wasmApi 2 on a
        // wasmApi-1 host is INCOMPATIBLE, not a schema violation.
        expectInvalid(
            verify(wasmTree { it.put("wasmApi", 2) }),
            ManifestInvalidReason.INCOMPATIBLE
        )
        expectInvalid(
            verify(wasmTree { it.put("wasmApi", 0) }),
            ManifestInvalidReason.INCOMPATIBLE
        )
        // Missing wasmApi also fails closed at the compat gate.
        expectInvalid(
            verify(wasmTree { it.remove("wasmApi") }),
            ManifestInvalidReason.INCOMPATIBLE
        )
    }

    @Test
    fun wasmOnlyFieldsRejectedOnOtherEngines() {
        // Base fixture tree is madara: wasm fields there are schema violations.
        expectInvalid(
            verify { it.put("wasmApi", 1) },
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
        expectInvalid(
            verify { it.put("wasmSha256", "a".repeat(64)) },
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
    }

    @Test
    fun scriptFieldsRejectedOnWasm() {
        expectInvalid(
            verify(wasmTree { it.put("bridgeApi", 1) }),
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
        expectInvalid(
            verify(wasmTree { it.put("scriptSha256", "b".repeat(64)) }),
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
    }

    @Test
    fun wasmConfigMustBeEmpty() {
        expectInvalid(
            verify(wasmTree { it.withObject("/config").put("anything", "x") }),
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
        // Absent config and empty config both pass (whitelist is empty).
        assertTrue(verify(wasmTree { it.remove("config") }) is ManifestResult.Valid)
        assertTrue(verify(wasmTree { it.replace("config", PluginTestFixtures.mapper.createObjectNode()) }) is ManifestResult.Valid)
    }

    @Test
    fun unknownEngineNameStillSchemaViolationNotIncompatible() {
        // Freeze §3.2 vocabulary rule: names outside the closed set never
        // reach the compat gate (pre-WASM apps reject "wasm" itself the
        // same way — the frozen fleet behaviour).
        expectInvalid(
            verify { it.put("engine", "wasm2") },
            ManifestInvalidReason.SCHEMA_VIOLATION
        )
    }
}
