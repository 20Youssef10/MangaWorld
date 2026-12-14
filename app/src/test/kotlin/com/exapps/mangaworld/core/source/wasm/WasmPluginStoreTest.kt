package com.exapps.mangaworld.core.source.wasm

import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.core.source.plugins.ManifestInvalidReason
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Train A slice 2: `PluginStore` wasm payload-kind gate (freeze §3.3 site 2)
 * — persist/read-back/immutability over `source.wasm`, exactly-one-payload
 * enforcement at the store boundary. Fake index + temp dir, Unconfined
 * dispatcher, mirroring `PluginStoreTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WasmPluginStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeIndex : PluginIndexStore {
        val map = mutableMapOf<String, PluginIndexRecord>()
        override suspend fun get(id: String) = map[id]
        override suspend fun getAll() = map.values.toList()
        override suspend fun put(record: PluginIndexRecord) {
            map[record.id] = record
        }
        override suspend fun remove(id: String) = map.remove(id) != null
    }

    private fun manifest(
        engine: SourceEngine = SourceEngine.WASM,
        version: Int = 1,
        scriptSha256: String? = null,
        wasmSha256: String? = null
    ) = PluginManifest(
        id = SourceId("wasmpilot"),
        version = version,
        minAppVersion = "9.9.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("en" to "WasmPilot"),
        logo = null,
        engine = engine,
        engineApi = 1,
        baseUrl = "https://wasm.example",
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("wasm.example"),
        timeoutMs = 15_000,
        maxResponseMb = 10,
        scriptSha256 = scriptSha256,
        wasmApi = if (engine == SourceEngine.WASM) 1 else null,
        wasmSha256 = wasmSha256,
        signatureKeyId = "test"
    )

    private fun sha(bytes: ByteArray): String = WasmRunnerFactory.sha256Hex(bytes)

    private fun store(index: FakeIndex = FakeIndex()) =
        PluginStore(index, Dispatchers.Unconfined) to index

    private val wasmBytes = byteArrayOf(0, 97, 115, 109, 1, 2, 3, 4)
    private val manifestBytes = "{}".toByteArray(Charsets.UTF_8)

    @Test
    fun wasmPersistLandsSourceWasmAndActivates() = runTest {
        val (store, index) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))

        val result = store.persistVerified(
            baseDir = tmp.root,
            id = "wasmpilot",
            manifest = manifest,
            manifestBytes = manifestBytes,
            origin = PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )

        assertTrue("expected Installed, got $result", result is PluginStore.InstallResult.Installed)
        val dir = File(tmp.root, "wasmpilot/versions/1")
        assertTrue(File(dir, "source.wasm").readBytes().contentEquals(wasmBytes))
        assertTrue(File(dir, "plugin.json").readBytes().contentEquals(manifestBytes))
        assertEquals(1, index.get("wasmpilot")?.activeVersion)
        assertEquals(PluginStatus.INSTALLED, index.get("wasmpilot")?.status)
    }

    @Test
    fun wasmMissingBytesRejected() = runTest {
        val (store, _) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))
        val result = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL
        )
        assertTrue(result is PluginStore.InstallResult.Rejected)
        assertEquals(
            "wasm payload missing",
            (result as PluginStore.InstallResult.Rejected).message
        )
    }

    @Test
    fun wasmHashMismatchRejected() = runTest {
        val (store, _) = store()
        val manifest = manifest(wasmSha256 = "0".repeat(64))
        val result = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue(result is PluginStore.InstallResult.Rejected)
        assertEquals(
            ManifestInvalidReason.SCHEMA_VIOLATION,
            (result as PluginStore.InstallResult.Rejected).reason
        )
    }

    @Test
    fun scriptBytesWithWasmManifestRejected() = runTest {
        val (store, _) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))
        val result = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            scriptBytes = "js".toByteArray(), wasmBytes = wasmBytes
        )
        assertTrue("expected Rejected, got $result", result is PluginStore.InstallResult.Rejected)
    }

    @Test
    fun wasmBytesWithScriptManifestRejected() = runTest {
        val (store, _) = store()
        val js = "function home(){}".toByteArray(Charsets.UTF_8)
        val manifest = manifest(engine = SourceEngine.SCRIPT, scriptSha256 = sha(js))
        val result = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            scriptBytes = js, wasmBytes = wasmBytes
        )
        assertTrue("expected Rejected, got $result", result is PluginStore.InstallResult.Rejected)
    }

    @Test
    fun wasmBytesWithDescriptorManifestRejected() = runTest {
        val (store, _) = store()
        val manifest = manifest(engine = SourceEngine.MADARA)
        val result = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue("expected Rejected, got $result", result is PluginStore.InstallResult.Rejected)
    }

    @Test
    fun wasmOversizeRejectedAtCap() = runTest {
        val (store, _) = store()
        val big = ByteArray(WasmContract.WASM_MAX_BYTES + 1)
        val manifest = manifest(wasmSha256 = sha(big))
        val result = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = big
        )
        assertTrue(result is PluginStore.InstallResult.Rejected)
        assertEquals(
            "source.wasm exceeds byte cap",
            (result as PluginStore.InstallResult.Rejected).message
        )
    }

    @Test
    fun sameVersionSameBytesIdempotentManifestChangeRefused() = runTest {
        val (store, _) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))
        val first = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue(first is PluginStore.InstallResult.Installed)

        // Same bytes again: idempotent success (repair/idempotency rule).
        val again = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue("expected Installed, got $again", again is PluginStore.InstallResult.Installed)

        // Same version, different manifest bytes: immutability refusal.
        val conflict = store.persistVerified(
            tmp.root, "wasmpilot", manifest, "{\"other\":1}".toByteArray(Charsets.UTF_8),
            PluginOrigin.OFFICIAL, wasmBytes = wasmBytes
        )
        assertTrue("expected Rejected, got $conflict", conflict is PluginStore.InstallResult.Rejected)
        assertTrue(
            (conflict as PluginStore.InstallResult.Rejected).message.contains("immutable")
        )
    }

    @Test
    fun truncatedWasmRepairedWhenManifestIdentical() = runTest {
        // D-2/M-6: a present-but-truncated source.wasm (disk-full mid-copy
        // or power loss) is overwritten from the staged hash-verified copy
        // when the on-disk manifest is byte-identical to the candidate —
        // the signed manifest pins the wasm hash, so repair is safe.
        val (store, index) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))
        val first = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue(first is PluginStore.InstallResult.Installed)
        val wasmFile = File(tmp.root, "wasmpilot/versions/1/source.wasm")
        wasmFile.writeBytes(byteArrayOf(0, 97)) // truncated tear
        val repaired = store.persistVerified(
            tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue("expected Installed, got $repaired", repaired is PluginStore.InstallResult.Installed)
        assertTrue(wasmFile.readBytes().contentEquals(wasmBytes))
        assertEquals(1, index.get("wasmpilot")?.activeVersion)
        assertTrue(!File(tmp.root, "wasmpilot/.staging").exists())
    }

    @Test
    fun truncatedWasmStillRefusedWhenManifestDiffers() = runTest {
        // D-2/M-6 boundary: a differing on-disk manifest refuses the repair
        // even though the wasm is torn — present-and-differing signed bytes
        // are never overwritten.
        val (store, _) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))
        assertTrue(
            store.persistVerified(
                tmp.root, "wasmpilot", manifest, manifestBytes, PluginOrigin.OFFICIAL,
                wasmBytes = wasmBytes
            ) is PluginStore.InstallResult.Installed
        )
        val wasmFile = File(tmp.root, "wasmpilot/versions/1/source.wasm")
        wasmFile.writeBytes(byteArrayOf(0, 97))
        val conflict = store.persistVerified(
            tmp.root, "wasmpilot", manifest, "{\"other\":1}".toByteArray(Charsets.UTF_8),
            PluginOrigin.OFFICIAL, wasmBytes = wasmBytes
        )
        assertTrue("expected Rejected, got $conflict", conflict is PluginStore.InstallResult.Rejected)
        assertTrue(
            (conflict as PluginStore.InstallResult.Rejected).message.contains("immutable")
        )
        // Torn bytes untouched, staging cleaned.
        assertTrue(wasmFile.readBytes().contentEquals(byteArrayOf(0, 97)))
        assertTrue(!File(tmp.root, "wasmpilot/.staging").exists())
    }

    @Test
    fun manifestIdMismatchWithPathIdRefusedAtStoreBoundary() = runTest {
        // D-6: persistVerified binds manifest.id to the id parameter; a
        // mismatch refuses and leaves no directory, index row or staging.
        val (store, index) = store()
        val manifest = manifest(wasmSha256 = sha(wasmBytes))
        val result = store.persistVerified(
            tmp.root, "otherid", manifest, manifestBytes, PluginOrigin.OFFICIAL,
            wasmBytes = wasmBytes
        )
        assertTrue("expected Rejected, got $result", result is PluginStore.InstallResult.Rejected)
        assertEquals(
            "manifest id mismatch",
            (result as PluginStore.InstallResult.Rejected).message
        )
        assertEquals(null, index.get("otherid"))
        assertEquals(null, index.get("wasmpilot"))
        assertTrue(!File(tmp.root, "otherid").exists())
        assertTrue(!File(tmp.root, "wasmpilot").exists())
    }

    @Test
    fun installAcceptsSignedWasmManifestThroughVerify() = runTest {
        // End-to-end store path: signed wasm manifest verifies (compat gate
        // speaks wasmApi 1) — install() itself carries no wasm bytes, so a
        // WASM payload is refused at persist for missing bytes, proving the
        // verify gate accepted the manifest shape first.
        val kp = com.exapps.mangaworld.core.source.PluginTestFixtures.generateKeyPair()
        val node = com.exapps.mangaworld.core.source.PluginTestFixtures.manifestTree {
            it.put("engine", "wasm")
            it.put("engineApi", 1)
            it.put("wasmApi", 1)
            it.put("wasmSha256", sha(wasmBytes))
            it.put("minAppVersion", "9.0.0")
            it.remove("config")
        }
        val signed = com.exapps.mangaworld.core.source.PluginTestFixtures.signManifest(
            node, "k1", kp.private
        )
        val host = HostCapabilities(
            appVersion = "9.9.0",
            supportedEngines = SourceEngine.entries.associateWith { 1..99 },
            supportedBridgeApi = 9,
            supportedWasmApi = 9
        )
        val (store, _) = store()
        val result = store.install(
            baseDir = tmp.root,
            manifestBytes = signed,
            origin = PluginOrigin.OFFICIAL,
            trustedKeys = mapOf(
                "k1" to com.exapps.mangaworld.core.source.PluginTestFixtures.rawPublicKey(kp.public)
            ),
            host = host,
            enforceFreshness = false
        )
        assertTrue("expected Rejected, got $result", result is PluginStore.InstallResult.Rejected)
        assertEquals(
            "wasm payload missing",
            (result as PluginStore.InstallResult.Rejected).message
        )
    }
}
