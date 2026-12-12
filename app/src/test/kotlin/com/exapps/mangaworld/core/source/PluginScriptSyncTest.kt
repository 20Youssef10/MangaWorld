package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.data.remote.scraper.DescriptorScraper
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.plugins.rowStateFor
import com.exapps.mangaworld.core.source.plugins.PluginRowState
import com.exapps.mangaworld.core.source.plugins.SourceDisplay
import com.exapps.mangaworld.core.source.plugins.SourcePlugin
import com.exapps.mangaworld.core.source.wasm.ChicoryGuestEngineFactory
import com.exapps.mangaworld.core.source.wasm.WasmPluginLoader
import com.exapps.mangaworld.core.source.wasm.WasmRunnerFactory
import com.exapps.mangaworld.core.source.wasm.WasmTestSupport
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.exapps.mangaworld.core.source.plugins.ScriptPluginLoader
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.script.ScriptRunnerFactory
import com.exapps.mangaworld.core.source.sync.EtagStore
import com.exapps.mangaworld.core.source.sync.PluginFetcher
import com.exapps.mangaworld.core.source.sync.PluginSyncEngine
import com.exapps.mangaworld.core.source.sync.PostSmoke
import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.domain.repository.SettingsRepository
import com.fasterxml.jackson.databind.node.ObjectNode
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * Phase 3 sync pairing: script payloads download beside their manifest, pin to
 * `scriptSha256`, and serve through the sandbox; descriptor engines pair
 * generic runners; engine changes and runner-less engines hold/defer.
 *
 * Mirrors the `PluginSyncEngineTest` harness (fakes, signing) with a REAL
 * runner factory — the pairing itself is what's under test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PluginScriptSyncTest {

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

    private class FakeEtag(var value: String? = null) : EtagStore {
        override fun get(): String? = value
        override fun set(etag: String?) {
            value = etag
        }
    }

    private class FakeFetcher(val bodies: MutableMap<String, ByteArray>) : PluginFetcher {
        override suspend fun get(
            url: String,
            allowedHosts: Set<String>,
            maxBytes: Long,
            headers: Map<String, String>
        ): PluginFetcher.FetchResult {
            val body = bodies[url] ?: throw PluginFetcher.FetchFailure.Http(404, url)
            if (body.size > maxBytes) throw PluginFetcher.FetchFailure.TooLarge(body.size.toLong())
            return PluginFetcher.FetchResult(body, url, null)
        }
    }

    private val kp = PluginTestFixtures.generateKeyPair()
    private val trust = mapOf("k1" to PluginTestFixtures.rawPublicKey(kp.public))
    private val host = HostCapabilities(
        appVersion = "8.10.0",
        supportedEngines = SourceEngine.entries.associateWith { 1..99 },
        supportedBridgeApi = 9
    )
    private val settings: SettingsRepository = mockk(relaxed = true)

    private fun manifestBytes(id: String, version: Int, mutate: (ObjectNode) -> Unit = {}): ByteArray {
        val node = PluginTestFixtures.manifestTree {
            it.put("id", id)
            it.put("version", version)
            it.put("engineApi", 1)
            it.put("issuedAt", Instant.now().toString())
            mutate(it)
        }
        return PluginTestFixtures.signManifest(node, "k1", kp.private)
    }

    private fun indexJson(vararg entries: Triple<String, Int, String>): ByteArray {
        val body = entries.joinToString(",") { (id, version, url) ->
            """{"id":"$id","version":$version,"kind":"descriptor","minAppVersion":"8.9.0","manifestUrl":"$url"}"""
        }
        return """{"schemaVersion":1,"updatedAt":"${Instant.now()}","entries":[$body]}"""
            .toByteArray(Charsets.UTF_8)
    }

    private val scriptSource =
        "function home(ctx){ return {featured: [], latest: [], trending: []}; }" +
            "function detail(ctx){ return {id:'a', slug:'a', title:'A'}; }" +
            "function pages(ctx){ return []; }" +
            "function search(ctx){ return []; }" +
            "function browse(ctx){ return []; }"
    private val scriptBytes = scriptSource.toByteArray(Charsets.UTF_8)

    private fun engine(
        bodies: MutableMap<String, ByteArray>,
        index: FakeIndex = FakeIndex()
    ): Triple<PluginSyncEngine, FakeIndex, SettingsRepository> {
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val runners = PluginRunnerFactory(
            client = OkHttpClient(),
            settingsRepo = settings,
            scriptLoader = ScriptPluginLoader(
                ScriptRunnerFactory(
                    ScriptTestSupport.sandbox,
                    ScriptTestSupport.FakeFetcher(),
                    ScriptTestSupport.logger,
                    RecordingPluginTelemetry(),
                    kotlinx.coroutines.Dispatchers.Unconfined
                )
            )
        )
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            runners, settings, RecordingPluginTelemetry(), kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        return Triple(e, index, settings)
    }

    private suspend fun Triple<PluginSyncEngine, FakeIndex, SettingsRepository>.sync(): PluginSyncEngine.SyncResult =
        first.sync(
            trustedKeys = trust,
            host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }),
            baseDir = tmp.root
        )

    @Test
    fun scriptNewSourceRegistersAndServes() = runTest {
        val manifestUrl = "https://cdn.example/plugins/scriptnew/v1/plugin.json"
        val scriptUrl = "https://cdn.example/plugins/scriptnew/v1/source.js"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("scriptnew", 1, manifestUrl)),
            manifestUrl to manifestBytes("scriptnew", 1) {
                it.put("engine", "script")
                it.put("bridgeApi", 1)
                it.put("scriptSha256", ScriptPluginLoader.sha256Hex(scriptBytes))
                it.put("baseUrl", "https://scriptnew.example")
                it.remove("config")
            },
            scriptUrl to scriptBytes
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val runners = PluginRunnerFactory(
            OkHttpClient(), settings,
            ScriptPluginLoader(
                ScriptRunnerFactory(
                    ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                    ScriptTestSupport.logger, RecordingPluginTelemetry(),
                    kotlinx.coroutines.Dispatchers.Unconfined
                )
            )
        )
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            runners, settings, RecordingPluginTelemetry(), kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
        )
        assertTrue(result.outcomes["scriptnew"] is PluginSyncEngine.EntryOutcome.Updated)
        val scraper = registry.scraperFor("scriptnew")
        assertTrue(
            "expected ScriptScraper, got ${scraper?.javaClass?.simpleName}",
            scraper is com.exapps.mangaworld.core.source.script.ScriptScraper
        )
        assertEquals("https://scriptnew.example", registry.descriptorFor("scriptnew")!!.baseUrl)
        assertEquals(PluginStatus.ENABLED, index.get("scriptnew")!!.status)
        assertTrue(java.io.File(tmp.root, "scriptnew/versions/1/source.js").isFile)
        coVerify { settings.toggleSource("scriptnew", true) }
    }

    @Test
    fun scriptHashMismatchRejected() = runTest {
        val manifestUrl = "https://cdn.example/plugins/scriptnew/v1/plugin.json"
        val scriptUrl = "https://cdn.example/plugins/scriptnew/v1/source.js"
        val tampered = scriptBytes.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("scriptnew", 1, manifestUrl)),
            manifestUrl to manifestBytes("scriptnew", 1) {
                it.put("engine", "script")
                it.put("bridgeApi", 1)
                it.put("scriptSha256", ScriptPluginLoader.sha256Hex(scriptBytes))
                it.put("baseUrl", "https://scriptnew.example")
                it.remove("config")
            },
            scriptUrl to tampered
        )
        val h = engine(bodies)
        val result = h.sync()
        val outcome = result.outcomes["scriptnew"]!!
        assertTrue(outcome is PluginSyncEngine.EntryOutcome.Rejected)
        assertTrue((outcome as PluginSyncEngine.EntryOutcome.Rejected).reason.contains("hash mismatch"))
        assertTrue(h.second.get("scriptnew") == null)
    }

    @Test
    fun descriptorNewSourceRegistersRunner() = runTest {
        val manifestUrl = "https://cdn.example/plugins/brandnew/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("brandnew", 1, manifestUrl)),
            manifestUrl to manifestBytes("brandnew", 1) {
                it.put("engine", "mangareader")
                it.put("baseUrl", "https://brandnew.example")
            }
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val runners = PluginRunnerFactory(
            OkHttpClient(), settings,
            ScriptPluginLoader(
                ScriptRunnerFactory(
                    ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                    ScriptTestSupport.logger, RecordingPluginTelemetry(),
                    kotlinx.coroutines.Dispatchers.Unconfined
                )
            )
        )
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            runners, settings, RecordingPluginTelemetry(), kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
        )
        assertTrue(result.outcomes["brandnew"] is PluginSyncEngine.EntryOutcome.Updated)
        assertTrue(registry.scraperFor("brandnew") is DescriptorScraper)
        assertEquals("https://brandnew.example", registry.descriptorFor("brandnew")!!.baseUrl)
    }

    @Test
    fun optOutFreshInstallStaysDisabled() = runTest {
        val manifestUrl = "https://cdn.example/plugins/quieter/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("quieter", 1, manifestUrl)),
            manifestUrl to manifestBytes("quieter", 1) {
                it.put("engine", "madara")
                it.put("baseUrl", "https://quieter.example")
                it.put("enabledByDefault", false)
            }
        )
        val h = engine(bodies)
        val result = h.sync()
        assertTrue(result.outcomes["quieter"] is PluginSyncEngine.EntryOutcome.Updated)
        // Served (registered) but opted out: index DISABLED, settings untouched.
        assertEquals(PluginStatus.DISABLED, h.second.get("quieter")!!.status)
        coVerify(exactly = 0) { settings.toggleSource("quieter", any()) }
    }

    @Test
    fun astroNewSourceStillDeferred() = runTest {
        val manifestUrl = "https://cdn.example/plugins/astronew/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("astronew", 1, manifestUrl)),
            manifestUrl to manifestBytes("astronew", 1) {
                it.put("engine", "astro")
                it.put("baseUrl", "https://astronew.example")
            }
        )
        val h = engine(bodies)
        val result = h.sync()
        // No generic ASTRO runner: retained DISABLED, never registered.
        assertEquals(PluginSyncEngine.EntryOutcome.NewSourceDeferred, result.outcomes["astronew"])
        assertEquals(PluginStatus.DISABLED, h.second.get("astronew")!!.status)
    }

    @Test
    fun oversizedScriptDownloadFails() = runTest {
        val manifestUrl = "https://cdn.example/plugins/bigscript/v1/plugin.json"
        val scriptUrl = "https://cdn.example/plugins/bigscript/v1/source.js"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("bigscript", 1, manifestUrl)),
            manifestUrl to manifestBytes("bigscript", 1) {
                it.put("engine", "script")
                it.put("bridgeApi", 1)
                it.put("scriptSha256", "0".repeat(64))
                it.put("baseUrl", "https://bigscript.example")
                it.remove("config")
            },
            // Over the 512 KB script cap: the download gate refuses first.
            scriptUrl to ByteArray(600 * 1024) { 'x'.code.toByte() }
        )
        val h = engine(bodies)
        val result = h.sync()
        val outcome = result.outcomes["bigscript"]!!
        assertTrue(outcome is PluginSyncEngine.EntryOutcome.Failed)
        assertTrue((outcome as PluginSyncEngine.EntryOutcome.Failed).reason.contains("script fetch"))
        assertTrue(h.second.get("bigscript") == null)
    }

    @Test
    fun explicitOptOutSurvivesFlagFlip() = runTest {
        // F-review regression: a DISABLED record (fresh opt-out) updated with
        // enabledByDefault=true must NOT re-enable — first-install honors the
        // flag exactly once, updates retain state.
        val manifestUrl = "https://cdn.example/plugins/quieter/v2/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("quieter", 2, manifestUrl)),
            manifestUrl to manifestBytes("quieter", 2) {
                it.put("engine", "madara")
                it.put("baseUrl", "https://quieter.example")
                it.put("enabledByDefault", true)
            }
        )
        val index = FakeIndex()
        // v1 installed fresh with the flag off → DISABLED by policy.
        index.put(PluginIndexRecord("quieter", 1, null, PluginOrigin.OFFICIAL, PluginStatus.DISABLED, null))
        val h = engine(bodies, index)
        val result = h.sync()
        assertTrue(result.outcomes["quieter"] is PluginSyncEngine.EntryOutcome.Updated)
        assertEquals(PluginStatus.DISABLED, h.second.get("quieter")!!.status)
        coVerify(exactly = 0) { settings.toggleSource("quieter", any()) }
    }

    @Test
    fun newIdSmokeFailureRetainsDisabledRecord() = runTest {
        // New ids have no previous version to roll back TO. Slice 4
        // retention: the record is kept as DISABLED (visible row with its
        // re-sync action) while registration is cleared, so the next sweep
        // re-drives the install via the UNRESOLVED path (record claims a
        // version, registry has no plugin) instead of wedging on UpToDate.
        val manifestUrl = "https://cdn.example/plugins/fragile/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("fragile", 1, manifestUrl)),
            manifestUrl to manifestBytes("fragile", 1) {
                it.put("engine", "madara")
                it.put("baseUrl", "https://fragile.example")
            }
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val runners = PluginRunnerFactory(
            OkHttpClient(), settings,
            ScriptPluginLoader(
                ScriptRunnerFactory(
                    ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                    ScriptTestSupport.logger, RecordingPluginTelemetry(),
                    kotlinx.coroutines.Dispatchers.Unconfined
                )
            )
        )
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            runners, settings, RecordingPluginTelemetry(), kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ false }), baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.RolledBack, result.outcomes["fragile"])
        assertTrue(registry.scraperFor("fragile") == null)
        // Slice 4 retention: the record is RETAINED as DISABLED (row renders
        // with its re-sync action) instead of being removed — while the
        // registration is still cleared so nothing serves traffic.
        assertEquals(PluginStatus.DISABLED, index.get("fragile")?.status)
        assertEquals(1, index.get("fragile")?.activeVersion)
    }

    @Test
    fun engineChangeOnOverrideHeldForConsent() = runTest {
        val manifestUrl = "https://cdn.example/plugins/hijala/v2/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("hijala", 2, manifestUrl)),
            manifestUrl to manifestBytes("hijala", 2) {
                // Fixture hijala is MADARA; v2 claims MANGAREADER (as the real
                // hijala is) — an engine change on override.
                it.put("engine", "mangareader")
                it.put("baseUrl", "https://hijala.example")
            }
        )
        val index = FakeIndex()
        index.put(PluginIndexRecord("hijala", 1, null, PluginOrigin.OFFICIAL, PluginStatus.ENABLED, null))
        val h = engine(bodies, index)
        val result = h.sync()
        assertEquals(PluginSyncEngine.EntryOutcome.HeldForConsent, result.outcomes["hijala"])
        // Pointer advances to the verified bytes (retained for review) while the
        // registry keeps serving v1 — status DISABLED marks the hold.
        assertEquals(2, h.second.get("hijala")!!.activeVersion)
        assertEquals(PluginStatus.DISABLED, h.second.get("hijala")!!.status)
    }

    // ─── 9.9.x managed migration: legacy builtin → WASM auto-pair ───────────

    private fun wasmRunners() = PluginRunnerFactory(
        client = OkHttpClient(),
        settingsRepo = settings,
        scriptLoader = ScriptPluginLoader(
            ScriptRunnerFactory(
                ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                ScriptTestSupport.logger, RecordingPluginTelemetry(),
                kotlinx.coroutines.Dispatchers.Unconfined
            )
        ),
        wasmLoader = WasmPluginLoader(
            WasmRunnerFactory(
                kotlinx.coroutines.Dispatchers.Unconfined,
                WasmTestSupport.FakeWasmFetcher(),
                WasmTestSupport.logger,
                ChicoryGuestEngineFactory()
            ),
            RecordingPluginTelemetry()
        )
    )

    private fun wasmManifestBytes(id: String, version: Int): ByteArray =
        manifestBytes(id, version) {
            it.put("engine", "wasm")
            it.put("wasmApi", 1)
            it.put("wasmSha256", WasmTestSupport.guestSha256())
            it.put("baseUrl", "https://$id.example")
            it.remove("config")
            it.remove("bridgeApi")
            it.remove("scriptSha256")
        }

    @Test
    fun legacyBuiltinWasmAutoPairsAndServes() = runTest {
        // Fixture hijala is a MADARA builtin; a v2 OFFICIAL wasm payload for
        // this LEGACY_ALL id (previous serving = the builtin, nothing
        // overridden yet) auto-pairs instead of HeldForConsent (Part 2a).
        val manifestUrl = "https://cdn.example/plugins/hijala/v2/plugin.json"
        val wasmUrl = "https://cdn.example/plugins/hijala/v2/source.wasm"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("hijala", 2, manifestUrl)),
            manifestUrl to wasmManifestBytes("hijala", 2),
            wasmUrl to WasmTestSupport.guestBytes()
        )
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "hijala", 1, null, PluginOrigin.OFFICIAL, PluginStatus.INSTALLED, null
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val logs = mutableListOf<String>()
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            wasmRunners(), settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { logs += it }
        val result = e.sync(
            trustedKeys = trust,
            host = host.copy(supportedWasmApi = 1),
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }),
            baseDir = tmp.root
        )
        val outcome = result.outcomes["hijala"]
        assertTrue("expected Updated (auto-pair), got $outcome", outcome is PluginSyncEngine.EntryOutcome.Updated)
        assertTrue(
            "distinct managed-migration log line required, got: $logs",
            logs.any { it.contains("managed migration") }
        )
        assertEquals(SourceEngine.WASM, registry.descriptorFor("hijala")!!.engine)
        assertEquals("WasmScraper", registry.scraperFor("hijala")!!::class.simpleName)
        val record = index.get("hijala")!!
        assertEquals(2, record.activeVersion)
        assertEquals(PluginStatus.ENABLED, record.status)
        coVerify { settings.toggleSource("hijala", true) }
    }

    @Test
    fun alreadyOverriddenWasmEngineChangeStillHeld() = runTest {
        // Guard: auto-pair applies ONLY while previous serving is the APK
        // builtin. Once an override registration serves the id, a WASM
        // engine change keeps today's consent hold exactly.
        val manifestUrl = "https://cdn.example/plugins/hijala/v2/plugin.json"
        val wasmUrl = "https://cdn.example/plugins/hijala/v2/source.wasm"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("hijala", 2, manifestUrl)),
            manifestUrl to wasmManifestBytes("hijala", 2),
            wasmUrl to WasmTestSupport.guestBytes()
        )
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "hijala", 1, null, PluginOrigin.OFFICIAL, PluginStatus.ENABLED, null
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val overridePlugin = object : SourcePlugin {
            override val descriptor = ScriptTestSupport.manifest(
                id = "hijala",
                engine = SourceEngine.MADARA,
                baseUrl = "https://hijala.example",
                allowedHosts = setOf("hijala.example"),
                bridgeApi = null,
                scriptSha256 = null
            )
            override val display = SourceDisplay(0, 0)
            override val scraper: MangaScraper = mockk(relaxed = true)
        }
        val reg = registry.registerVerified(overridePlugin, PluginOrigin.OFFICIAL)
        assertTrue(reg is SourceRegistry.RegisterOutcome.Superseded)
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            wasmRunners(), settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust,
            host = host.copy(supportedWasmApi = 1),
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }),
            baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.HeldForConsent, result.outcomes["hijala"])
        // Previous (override) registration untouched: still MADARA-serving.
        assertEquals(SourceEngine.MADARA, registry.descriptorFor("hijala")!!.engine)
        assertEquals(PluginStatus.DISABLED, index.get("hijala")!!.status)
    }

    @Test
    fun customIdWasmStillHeldForConsent() = runTest {
        // Non-legacy new id: the managed migration never applies; a
        // permission-gated WASM arrival keeps today's exact hold.
        val manifestUrl = "https://cdn.example/plugins/customwasm/v1/plugin.json"
        val wasmUrl = "https://cdn.example/plugins/customwasm/v1/source.wasm"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("customwasm", 1, manifestUrl)),
            manifestUrl to manifestBytes("customwasm", 1) {
                it.put("engine", "wasm")
                it.put("wasmApi", 1)
                it.put("wasmSha256", WasmTestSupport.guestSha256())
                it.put("baseUrl", "https://customwasm.example")
                it.put("requiresPermission", true)
                it.remove("config")
                it.remove("bridgeApi")
                it.remove("scriptSha256")
            },
            wasmUrl to WasmTestSupport.guestBytes()
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            wasmRunners(), settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust,
            host = host.copy(supportedWasmApi = 1),
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }),
            baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.HeldForConsent, result.outcomes["customwasm"])
        assertTrue(registry.scraperFor("customwasm") == null)
    }

    @Test
    fun heldLegacyWasmRecordAutoPairsOnSweepWithoutManualApprove() = runTest {
        // Issue 5: a payload HELD under the old build (record DISABLED at the
        // held version, builtin still serving) must re-drive through the
        // managed migration on the first post-upgrade sweep — the
        // version-equal UpToDate short-circuit must not strand it.
        val manifestUrl = "https://cdn.example/plugins/hijala/v2/plugin.json"
        val wasmUrl = "https://cdn.example/plugins/hijala/v2/source.wasm"
        val wasmManifest = wasmManifestBytes("hijala", 2)
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("hijala", 2, manifestUrl)),
            manifestUrl to wasmManifest,
            wasmUrl to WasmTestSupport.guestBytes()
        )
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "hijala", 2, 1, PluginOrigin.OFFICIAL,
                PluginStatus.DISABLED, wasmManifest.toString(Charsets.UTF_8)
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        // Fixture builtin serving (MADARA), nothing overridden yet.
        assertEquals(SourceEngine.MADARA, registry.descriptorFor("hijala")!!.engine)
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            wasmRunners(), settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust,
            host = host.copy(supportedWasmApi = 1),
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }),
            baseDir = tmp.root
        )
        val outcome = result.outcomes["hijala"]
        assertTrue(
            "held legacy wasm record must auto-pair on sweep, got $outcome",
            outcome is PluginSyncEngine.EntryOutcome.Updated
        )
        assertEquals(SourceEngine.WASM, registry.descriptorFor("hijala")!!.engine)
        assertEquals("WasmScraper", registry.scraperFor("hijala")!!::class.simpleName)
    }

    @Test
    fun overrideSmokeFailureRetainsCandidateFactsAndServingRow() = runTest {
        // Issue 6: a same-engine descriptor override whose smoke fails rolls
        // back to the builtin WITHOUT displacing it, and the record retains
        // the candidate manifest facts (sheet-visible) while the row state
        // stays SERVING for the still-serving builtin.
        val manifestUrl = "https://cdn.example/plugins/hijala/v2/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("hijala", 2, manifestUrl)),
            manifestUrl to manifestBytes("hijala", 2) {
                it.put("engine", "madara")
                it.put("baseUrl", "https://hijala-moved.example")
                it.putArray("allowedHosts")
                    .add("starzmanga.com").add("cdn.starzmanga.com").add("hijala-moved.example")
            }
        )
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "hijala", 1, null, PluginOrigin.OFFICIAL, PluginStatus.ENABLED, null
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            wasmRunners(), settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        val result = e.sync(
            trustedKeys = trust,
            host = host.copy(supportedWasmApi = 1),
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ false }),
            baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.RolledBack, result.outcomes["hijala"])
        // Builtin still serving, untouched descriptor.
        assertEquals(SourceEngine.MADARA, registry.descriptorFor("hijala")!!.engine)
        assertEquals("https://hijala.example", registry.descriptorFor("hijala")!!.baseUrl)
        val record = index.get("hijala")!!
        assertEquals(1, record.activeVersion)
        assertEquals(PluginStatus.ENABLED, record.status)
        assertTrue(
            "candidate facts retained for the sheet, got ${record.manifestJson}",
            record.manifestJson!!.contains("hijala-moved.example")
        )
        assertEquals(
            PluginRowState.SERVING,
            rowStateFor(record, unregistered = false)
        )
    }

    // ─── Explicit approval (v9.1.0 consent surface, local until 9.0.1 tags) ──

    private fun realRunners() = PluginRunnerFactory(
        OkHttpClient(), settings,
        ScriptPluginLoader(
            ScriptRunnerFactory(
                ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                ScriptTestSupport.logger, RecordingPluginTelemetry(),
                kotlinx.coroutines.Dispatchers.Unconfined
            )
        )
    )

    private fun approvalEngine(
        bodies: MutableMap<String, ByteArray>,
        index: FakeIndex,
        registry: com.exapps.mangaworld.core.source.plugins.SourceRegistry
    ): PluginSyncEngine {
        val store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined)
        val e = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), FakeEtag(),
            realRunners(), settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        return e
    }

    @Test
    fun approveStaleStoredPayloadStillWorks() = runTest {
        // v9.2.5 (audit B7): freshness gates ACQUISITION. A payload held while it
        // was fresh must remain approvable past the 90-day window — otherwise the
        // sweep keeps calling that version `UpToDate` (so nothing re-drives it)
        // and the consent hold becomes permanent. Bytes are placed exactly as an
        // earlier-accepted hold sits on disk, with a fresh-enough-at-acquisition
        // date that is now old.
        val staleIso = Instant.now().minusSeconds(120L * 24 * 60 * 60).toString()
        val staleBytes = manifestBytes("gated", 1) {
            it.put("engine", "mangareader")
            it.put("baseUrl", "https://gated.example")
            it.put("requiresPermission", true)
            it.put("issuedAt", staleIso)
        }
        val dir = File(
            com.exapps.mangaworld.core.source.plugins.PluginStorage
                .versionDir(tmp.root.path, "gated", 1)
        )
        dir.mkdirs()
        File(dir, "plugin.json").writeBytes(staleBytes)
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "gated", 1, null, PluginOrigin.OFFICIAL, PluginStatus.DISABLED,
                staleBytes.toString(Charsets.UTF_8)
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val e = approvalEngine(mutableMapOf(), index, registry)
        val outcome = e.approveHeld(
            id = "gated",
            baseDir = tmp.root,
            trustedKeys = trust,
            host = host,
            postSmoke = PostSmoke.Custom({ true })
        )
        assertEquals(PluginSyncEngine.ApproveOutcome.Approved, outcome)
        assertEquals(PluginStatus.ENABLED, index.get("gated")!!.status)
    }

    @Test
    fun approveDescriptorHoldRegistersAndEnables() = runTest {
        val manifestUrl = "https://cdn.example/plugins/gated/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("gated", 1, manifestUrl)),
            manifestUrl to manifestBytes("gated", 1) {
                it.put("engine", "mangareader")
                it.put("baseUrl", "https://gated.example")
                it.put("requiresPermission", true)
            }
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val e = approvalEngine(bodies, index, registry)
        val syncResult = e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.HeldForConsent, syncResult.outcomes["gated"])
        assertEquals(PluginStatus.DISABLED, index.get("gated")!!.status)
        // User approves from the Sources sheet: re-verified against current
        // keys, registered, enabled, smoked.
        val outcome = e.approveHeld(
            id = "gated",
            baseDir = tmp.root,
            trustedKeys = trust,
            host = host,
            postSmoke = PostSmoke.Custom({ true })
        )
        assertEquals(PluginSyncEngine.ApproveOutcome.Approved, outcome)
        assertTrue(registry.scraperFor("gated") is DescriptorScraper)
        assertEquals(PluginStatus.ENABLED, index.get("gated")!!.status)
        coVerify { settings.toggleSource("gated", true) }
    }

    @Test
    fun approveTamperedHoldFails() = runTest {
        val manifestUrl = "https://cdn.example/plugins/gated/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("gated", 1, manifestUrl)),
            manifestUrl to manifestBytes("gated", 1) {
                it.put("engine", "mangareader")
                it.put("baseUrl", "https://gated.example")
                it.put("requiresPermission", true)
            }
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val e = approvalEngine(bodies, index, registry)
        e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
        )
        // Tamper the staged bytes after the hold: approval re-verifies.
        val staged = java.io.File(tmp.root, "gated/versions/1/plugin.json")
        assertTrue(staged.isFile)
        val tampered = staged.readBytes().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0xFF).toByte() }
        staged.writeBytes(tampered)
        val outcome = e.approveHeld(
            id = "gated", baseDir = tmp.root, trustedKeys = trust, host = host,
            postSmoke = PostSmoke.Custom({ true })
        )
        assertTrue(outcome is PluginSyncEngine.ApproveOutcome.Failed)
        assertTrue(!registry.isKnown("gated"))
    }

    @Test
    fun approveRunnerlessHoldStaysHeld() = runTest {
        val manifestUrl = "https://cdn.example/plugins/gatedapi/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("gatedapi", 1, manifestUrl)),
            manifestUrl to manifestBytes("gatedapi", 1) {
                it.put("engine", "api")
                it.put("baseUrl", "https://gatedapi.example")
                it.put("requiresPermission", true)
                it.remove("config")
                val paths = PluginTestFixtures.mapper.createObjectNode().put("list", "data")
                it.replace("paths", paths)
            }
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val e = approvalEngine(bodies, index, registry)
        val syncResult = e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.HeldForConsent, syncResult.outcomes["gatedapi"])
        // No generic API runner: approval holds instead of failing.
        val outcome = e.approveHeld(
            id = "gatedapi", baseDir = tmp.root, trustedKeys = trust, host = host,
            postSmoke = PostSmoke.Custom({ true })
        )
        assertTrue(outcome is PluginSyncEngine.ApproveOutcome.Held)
        assertTrue(!registry.isKnown("gatedapi"))
    }

    @Test
    fun approveRevokedMeanwhileHolds() = runTest {
        val manifestUrl = "https://cdn.example/plugins/gated/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("gated", 1, manifestUrl)),
            manifestUrl to manifestBytes("gated", 1) {
                it.put("engine", "mangareader")
                it.put("baseUrl", "https://gated.example")
                it.put("requiresPermission", true)
            }
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val e = approvalEngine(bodies, index, registry)
        e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
        )
        // Kill arrives between hold and approval: approval refuses + revokes.
        val outcome = e.approveHeld(
            id = "gated", baseDir = tmp.root, trustedKeys = trust, host = host,
            killSwitchJson = """{"revoked":[{"id":"gated","version":1}]}""",
            postSmoke = PostSmoke.Custom({ true })
        )
        assertTrue(outcome is PluginSyncEngine.ApproveOutcome.Held)
        assertEquals(PluginStatus.REVOKED, index.get("gated")!!.status)
    }

    // ─── F2: installed REMOTE ids update through rebuilt runners ───

    private fun scriptManifest(id: String, version: Int, js: ByteArray, base: String) =
        manifestBytes(id, version) {
            it.put("engine", "script")
            it.put("bridgeApi", 1)
            it.put("scriptSha256", ScriptPluginLoader.sha256Hex(js))
            it.put("baseUrl", base)
            it.remove("config")
        }

    private fun scriptV(tag: String) = (
        "function home(ctx){ return {featured: [{id:'m', slug:'m', title:'$tag'}], latest: [], trending: []}; }" +
            "function detail(ctx){ return {id:'a', slug:'a', title:'A'}; }" +
            "function pages(ctx){ return []; }" +
            "function search(ctx){ return []; }" +
            "function browse(ctx){ return []; }"
        ).toByteArray(Charsets.UTF_8)

    private fun updateEngine(bodies: MutableMap<String, ByteArray>): Triple<
        PluginSyncEngine,
        FakeIndex,
        com.exapps.mangaworld.core.source.plugins.SourceRegistry
        > {
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val runners = PluginRunnerFactory(
            OkHttpClient(), settings,
            ScriptPluginLoader(
                ScriptRunnerFactory(
                    ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                    ScriptTestSupport.logger, RecordingPluginTelemetry(),
                    kotlinx.coroutines.Dispatchers.Unconfined
                )
            )
        )
        val e = PluginSyncEngine(
            index, PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined),
            registry, FakeFetcher(bodies), FakeEtag(),
            runners, settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        // android.util.Log throws on JVM: neutralize unless the test captures.
        e.log = { }
        return Triple(e, index, registry)
    }

    // Distinct name: Triple generics erase, so a second `sync()` extension
    // would clash with the existing one at JVM-signature level.
    private suspend fun Triple<
        PluginSyncEngine,
        FakeIndex,
        com.exapps.mangaworld.core.source.plugins.SourceRegistry
        >.syncUpdate(): PluginSyncEngine.SyncResult = first.sync(
        trustedKeys = trust, host = host,
        indexUrl = "https://cdn.example/plugins/index.json",
        postSmoke = PostSmoke.Custom({ true }), baseDir = tmp.root
    )

    @Test
    fun remoteScriptUpdateReplacesRunner() = runTest {
        // F2/C-1: a v2 SCRIPT candidate for an installed remote id must
        // rebuild + persist + serve the new bytes — never route through the
        // builtin override path (which drops scriptBytes and rejects).
        val manifestUrl = "https://cdn.example/plugins/scriptnew/v1/plugin.json"
        val scriptUrl = "https://cdn.example/plugins/scriptnew/v1/source.js"
        val js1 = scriptV("A")
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("scriptnew", 1, manifestUrl)),
            manifestUrl to scriptManifest("scriptnew", 1, js1, "https://scriptnew.example"),
            scriptUrl to js1
        )
        val t = updateEngine(bodies)
        val (e, index, registry) = t
        val first = t.syncUpdate()
        assertTrue(first.outcomes["scriptnew"] is PluginSyncEngine.EntryOutcome.Updated)
        val v2manifestUrl = "https://cdn.example/plugins/scriptnew/v2/plugin.json"
        val v2scriptUrl = "https://cdn.example/plugins/scriptnew/v2/source.js"
        val js2 = scriptV("B")
        bodies["https://cdn.example/plugins/index.json"] =
            indexJson(Triple("scriptnew", 2, v2manifestUrl))
        bodies[v2manifestUrl] = scriptManifest("scriptnew", 2, js2, "https://scriptnew.example")
        bodies[v2scriptUrl] = js2
        val second = t.syncUpdate()
        assertTrue(second.outcomes["scriptnew"] is PluginSyncEngine.EntryOutcome.Updated)
        val rec = index.get("scriptnew")!!
        assertEquals(2, rec.activeVersion)
        assertEquals(PluginStatus.ENABLED, rec.status)
        assertTrue(java.io.File(tmp.root, "scriptnew/versions/2/source.js").isFile)
        // The serving runner is the v2 build, not the retained v1 object.
        val home = registry.scraperFor("scriptnew")!!
            .getHomeData().getOrThrow()
        assertEquals("B", home.featured.first().title)
    }

    @Test
    fun remoteDescriptorUpdateRebuildsRunner() = runTest {
        // F2/C-3: a descriptor update must serve the NEW metadata (baseUrl,
        // listPath, selectors) — reusing the v1 runner reports Updated while
        // silently serving stale behavior.
        val manifestUrl = "https://cdn.example/plugins/descnew/v1/plugin.json"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("descnew", 1, manifestUrl)),
            manifestUrl to manifestBytes("descnew", 1) {
                it.put("baseUrl", "https://descnew.example")
            }
        )
        val t = updateEngine(bodies)
        val (e, index, registry) = t
        val first = t.syncUpdate()
        assertTrue(first.outcomes["descnew"] is PluginSyncEngine.EntryOutcome.Updated)
        val before = registry.scraperFor("descnew")!!
        val v2manifestUrl = "https://cdn.example/plugins/descnew/v2/plugin.json"
        bodies["https://cdn.example/plugins/index.json"] =
            indexJson(Triple("descnew", 2, v2manifestUrl))
        bodies[v2manifestUrl] = manifestBytes("descnew", 2) {
            it.put("baseUrl", "https://descnew-moved.example")
        }
        val second = t.syncUpdate()
        assertTrue(second.outcomes["descnew"] is PluginSyncEngine.EntryOutcome.Updated)
        assertEquals("https://descnew-moved.example", registry.descriptorFor("descnew")!!.baseUrl)
        assertTrue(registry.scraperFor("descnew")!! !== before)
        assertEquals(2, index.get("descnew")!!.activeVersion)
        assertEquals(PluginStatus.ENABLED, index.get("descnew")!!.status)
    }

    @Test
    fun emptyHomeNetworkSmokeRollsBack() = runTest {
        // Smoke predicate: an empty-but-wellformed home must NOT install.
        val manifestUrl = "https://cdn.example/plugins/emptyhome/v1/plugin.json"
        val scriptUrl = "https://cdn.example/plugins/emptyhome/v1/source.js"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("emptyhome", 1, manifestUrl)),
            manifestUrl to scriptManifest("emptyhome", 1, scriptBytes, "https://emptyhome.example"),
            scriptUrl to scriptBytes
        )
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val runners = PluginRunnerFactory(
            OkHttpClient(), settings,
            ScriptPluginLoader(
                ScriptRunnerFactory(
                    ScriptTestSupport.sandbox, ScriptTestSupport.FakeFetcher(),
                    ScriptTestSupport.logger, RecordingPluginTelemetry(),
                    kotlinx.coroutines.Dispatchers.Unconfined
                )
            )
        )
        val e = PluginSyncEngine(
            index, PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined),
            registry, FakeFetcher(bodies), FakeEtag(),
            runners, settings, RecordingPluginTelemetry(),
            kotlinx.coroutines.Dispatchers.Unconfined
        )
        e.log = { }
        // NOTE: PostSmoke.Network here performs no sockets — the fixture
        // script returns its (empty) home without fetching.
        val result = e.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Network(),
            baseDir = tmp.root
        )
        assertEquals(PluginSyncEngine.EntryOutcome.RolledBack, result.outcomes["emptyhome"])
        // Slice 4 retention (same story as newIdSmokeFailureRetainsDisabledRecord
        // above): a new-id smoke failure keeps the record DISABLED so the row
        // stays visible with its re-sync action, registration is cleared so
        // nothing serves traffic, and the settings flip this attempt made is
        // undone so the id is not phantom-enabled.
        assertEquals(PluginStatus.DISABLED, index.get("emptyhome")?.status)
        assertEquals(1, index.get("emptyhome")?.activeVersion)
        assertTrue(registry.scraperFor("emptyhome") == null)
        coVerify { settings.toggleSource("emptyhome", false) }
    }

    @Test
    fun smokeTimeoutIsTypedNotSilent() = runTest {
        // D10: a wall-clock timeout must surface as a timeout (diagnosable,
        // manifest timeoutMs is tunable), never a bare silent failure.
        val manifestUrl = "https://cdn.example/plugins/slowpoke/v1/plugin.json"
        val scriptUrl = "https://cdn.example/plugins/slowpoke/v1/source.js"
        val bodies = mutableMapOf(
            "https://cdn.example/plugins/index.json" to
                indexJson(Triple("slowpoke", 1, manifestUrl)),
            manifestUrl to scriptManifest("slowpoke", 1, scriptBytes, "https://slowpoke.example"),
            scriptUrl to scriptBytes
        )
        val logs = mutableListOf<String>()
        val (engine, _, _) = updateEngine(bodies)
        engine.log = { logs += it }
        val result = engine.sync(
            trustedKeys = trust, host = host,
            indexUrl = "https://cdn.example/plugins/index.json",
            postSmoke = PostSmoke.Custom({
                kotlinx.coroutines.withTimeout(1) {
                    kotlinx.coroutines.delay(1_000)
                }
                true
            }),
            baseDir = tmp.root
        )
        assertTrue(result.outcomes["slowpoke"] is PluginSyncEngine.EntryOutcome.RolledBack)
        assertTrue(logs.any { it.contains("timed out") })
    }

    @Test
    fun approveUnknownId() = runTest {
        val index = FakeIndex()
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val e = approvalEngine(mutableMapOf(), index, registry)
        assertEquals(
            PluginSyncEngine.ApproveOutcome.Unknown,
            e.approveHeld(
                id = "nope", baseDir = tmp.root, trustedKeys = trust, host = host,
                postSmoke = PostSmoke.Custom({ true })
            )
        )
    }
}
