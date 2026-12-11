package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.ScriptPluginLoader
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.script.ScriptContextFactory
import com.exapps.mangaworld.core.source.script.ScriptLogger
import com.exapps.mangaworld.core.source.script.ScriptRunnerFactory
import com.exapps.mangaworld.core.source.sync.EtagStore
import com.exapps.mangaworld.core.source.sync.OkHttpPluginFetcher
import com.exapps.mangaworld.core.source.sync.PluginFetcher
import com.exapps.mangaworld.core.source.sync.PluginSyncEngine
import com.exapps.mangaworld.core.source.sync.PostSmoke
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Device repro (v9.1.4 fleet diagnosis): the promoted `manonga` script
 * payload failed the REAL sync install path on-device
 * (`sync manonga failed: null`) while the [ScriptCanaryTest] fixture-
 * execution gate stayed green. This test drives the exact production
 * pieces the canary skips — real [PluginStore.verify] together with the
 * real sync engine's fetch/persist/register flow, [ScriptPluginLoader.load]
 * via [PluginRunnerFactory.createScript], real persist +
 * [registerVerified] — with byte-identical payload bytes, so a JVM failure
 * prints the full (unminified) stack CI-side.
 *
 * Retargeted by the manonga v12 WASM promotion (7cdd92a): the promoted
 * public payload is now a WASM guest, but this repro's named subject is
 * the SCRIPT sync-install path (`createScript` + `ScriptPluginLoader`),
 * so it now drives the ARCHIVED v11 payload
 * (`dashboard/plugins/_archive/manonga/v11/`) — the formerly promoted
 * stock the Rhino engine still serves to pre-9.9.0 apps, byte-identical
 * to the `_incoming` staging copy. Every production piece and the
 * `Updated` outcome assertion are unchanged; only the bytes' provenance
 * label moved (archive ≠ silently different mechanics). The promoted
 * v12 WASM payload's own execution is gated by `ManongaWasmTest` /
 * `WasmDeviceTest`, and its loader gate by `WasmPluginLoaderTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ManongaSyncReproTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dashboardFile(vararg parts: String): File {
        val anchored = System.getProperty("canary.dashboard.dir")
            ?.takeIf { it.isNotBlank() }
            ?.let { File(it, parts.joinToString("/")) }
        if (anchored != null) {
            if (anchored.isFile) return anchored
            error("canary file missing: ${anchored.path}")
        }
        val start = runCatching { File(System.getProperty("user.dir")).canonicalFile }
            .getOrElse { File(".").absoluteFile }
        val chain = generateSequence(start) { it.parentFile }.take(6).toList()
        val rel = "dashboard/" + parts.joinToString("/")
        return (chain.map { File(it, rel) } + File(rel)).firstOrNull { it.isFile }
            ?: error("canary file missing: $rel (start=$start)")
    }

    private class FakeIndex : PluginIndexStore {
        val map = mutableMapOf<String, PluginIndexRecord>()
        override suspend fun get(id: String) = map[id]
        override suspend fun getAll() = map.values.toList()
        override suspend fun put(record: PluginIndexRecord) {
            map[record.id] = record
        }
        override suspend fun remove(id: String) = map.remove(id) != null
    }

    private class FakeFetcher(val bodies: Map<String, ByteArray>) : PluginFetcher {
        val requests = mutableListOf<String>()
        override suspend fun get(
            url: String,
            allowedHosts: Set<String>,
            maxBytes: Long,
            headers: Map<String, String>
        ): PluginFetcher.FetchResult {
            requests += url
            return PluginFetcher.FetchResult(
                bodies[url] ?: throw PluginFetcher.FetchFailure.Http(404, url),
                url, null
            )
        }
    }

    /**
     * Last Rhino-served manonga stock, pinned deliberately (mirrors
     * ScriptCanaryTest): the public promotion now follows `index.json` to
     * the v12 WASM guest, which the script sync path must never be driven
     * with. Bump only when the Rhino-served stock itself is superseded.
     */
    private val archivedVersion = 11

    @Test
    fun archivedManongaScriptInstallsThroughRealSyncPath() = runTest {
        val v = archivedVersion
        val manifestBytes = dashboardFile("plugins", "_archive", "manonga", "v$v", "plugin.json").readBytes()
        val scriptBytes = dashboardFile("plugins", "_archive", "manonga", "v$v", "source.js").readBytes()
        // Fake distribution URLs stay fixed-host; the entry version tracks
        // the archived manifest (authorizeInstall binds id+version).
        val manifestUrl = "https://cdn.example/plugins/manonga/v$v/plugin.json"
        val indexUrl = "https://cdn.example/plugins/index.json"
        val bodies = mapOf(
            indexUrl to
                ("{\"schemaVersion\":1,\"updatedAt\":\"2026-09-27T13:59:34Z\",\"entries\"" +
                    ":[{\"id\":\"manonga\",\"version\":$v,\"kind\":\"script\"," +
                    "\"minAppVersion\":\"9.1.0\",\"manifestUrl\":\"$manifestUrl\"}]}")
                    .toByteArray(Charsets.UTF_8),
            manifestUrl to manifestBytes,
            "https://cdn.example/plugins/manonga/v$v/source.js" to scriptBytes
        )
        val index = FakeIndex()
        val store = PluginStore(index, Dispatchers.Unconfined)
        val registry = SourceUiTestFixtures.registry()
        val scriptRunnerFactory = ScriptRunnerFactory(
            ScriptContextFactory(),
            ScriptTestSupport.FakeFetcher(mutableMapOf()),
            ScriptLogger { _, _, _ -> },
            RecordingPluginTelemetry(),
            Dispatchers.Unconfined
        )
        val runnerFactory = PluginRunnerFactory(
            OkHttpClient(),
            mockk<SettingsRepository>(relaxed = true),
            ScriptPluginLoader(scriptRunnerFactory)
        )
        val engine = PluginSyncEngine(
            index, store, registry, FakeFetcher(bodies), object : EtagStore {
                override fun get(): String? = null
                override fun set(etag: String?) = Unit
            },
            runnerFactory, mockk(relaxed = true), RecordingPluginTelemetry(), Dispatchers.Unconfined
        )
        engine.log = { println("ENGINE-LOG: $it") }
        val result = engine.sync(
            trustedKeys = PluginTrust.pinnedKeys(),
            host = PluginTrust.productionCapabilities("9.1.4"),
            indexUrl = indexUrl,
            postSmoke = PostSmoke.Custom({ true }),
            baseDir = tmp.root
        )
        println("OUTCOMES: ${result.outcomes}")
        val outcome = result.outcomes["manonga"]
        assertTrue(
            "archived manonga v$v script payload must install, got: $outcome",
            outcome is PluginSyncEngine.EntryOutcome.Updated
        )
    }
}
