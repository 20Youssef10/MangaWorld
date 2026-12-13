package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Phase 2A pilot gate: the APK-bundled signed descriptors verify against the pinned
 * trust root and describe exactly the source their builtin serves. A packaging slip
 * (wrong engine/host, stale signature, drifted hosts) fails here — in CI, not on
 * a user's device at startup.
 */
class BundledPilotTest {

    private data class PilotExpectation(
        val id: String,
        val baseHost: String,
        val allowedHosts: Set<String>,
        val listPath: String,
        val arName: String
    )

    private val pilots = listOf(
        PilotExpectation(
            id = "hijala",
            baseHost = "hijala.com",
            allowedHosts = setOf("hijala.com", "blogger.googleusercontent.com"),
            listPath = "/manga/",
            arName = "حجالة مانجا"
        ),
        PilotExpectation(
            id = "lavascans",
            baseHost = "lavascans.com",
            allowedHosts = setOf("lavascans.com"),
            listPath = "/browse-manga/",
            arName = "لاڤا سكانز"
        )
    )

    private fun pilotBytes(id: String): ByteArray {
        // Unit-test workdir is the :app module dir; fall back to classpath if run elsewhere.
        val candidates = listOf(
            File("src/main/assets/plugins/$id/v1/plugin.json"),
            File(System.getProperty("user.dir"), "src/main/assets/plugins/$id/v1/plugin.json")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("bundled pilot asset missing for $id (tried ${candidates.map { it.path }})")
        return file.readBytes()
    }

    // Wave 2: the hijala floor asset is now the signed v4 manifest (minAppVersion
    // 9.9.0, carries chapterOwnershipPrefix); the host must speak for the app
    // version that ships it or the compat gate returns INCOMPATIBLE here.
    private val host: HostCapabilities = PluginTrust.productionCapabilities("9.9.0")

    @Test
    fun pilotsVerifyAgainstPinnedTrust() {
        for (pilot in pilots) {
            val parser = ManifestParser(
                trustedKeys = PluginTrust.pinnedKeys(),
                host = host
            )
            val result = parser.parseAndVerify(pilotBytes(pilot.id))
            assertTrue(
                "pilot ${pilot.id} must verify (got $result)",
                result is ManifestResult.Valid
            )
        }
    }

    @Test
    fun pilotDescriptorsMatchBuiltinFacts() {
        // Wasm-era facts (hijala/lavascans floor assets are wasm v5 since
        // the Phase 8 conversion): engine wasm at contract 1, the manifest
        // wasmSha256 pins the bundled source.wasm bytes exactly, and the
        // descriptor facts that still matter (base, hosts, guest config
        // listPath, names, signing key) are unchanged.
        for (pilot in pilots) {
            val parser = ManifestParser(trustedKeys = PluginTrust.pinnedKeys(), host = host)
            val result = parser.parseAndVerify(pilotBytes(pilot.id))
            val manifest = (result as ManifestResult.Valid).manifest
            assertEquals(pilot.id, manifest.id.value)
            assertEquals(SourceEngine.WASM, manifest.engine)
            assertEquals(1, manifest.engineApi)
            assertEquals(1, manifest.wasmApi)
            assertEquals("https://${pilot.baseHost}", manifest.baseUrl)
            assertEquals(pilot.allowedHosts, manifest.allowedHosts)
            assertEquals(pilot.listPath, manifest.config["listPath"])
            assertEquals(pilot.arName, manifest.names["ar"])
            assertEquals(PluginTrust.OFFICIAL_KEY_ID, manifest.signatureKeyId)
            // Base host always implied in effective matching.
            assertTrue(manifest.effectiveHosts.contains(pilot.baseHost))
            // The pin binds the bundled guest payload bytes exactly.
            val wasmBytes = pilotFile(pilot.id, "source.wasm").readBytes()
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(wasmBytes)
                .joinToString("") { "%02x".format(it) }
            assertEquals(digest, manifest.wasmSha256)
        }
    }

    private fun pilotFile(id: String, name: String): File {
        val candidates = listOf(
            File("src/main/assets/plugins/$id/v1/$name"),
            File(System.getProperty("user.dir"), "src/main/assets/plugins/$id/v1/$name")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("bundled pilot asset missing for $id/$name (tried ${candidates.map { it.path }})")
    }
}
