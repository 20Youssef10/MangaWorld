package com.exapps.mangaworld.device

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.plugins.HostCapabilities
import com.exapps.mangaworld.core.source.plugins.ManifestParser
import com.exapps.mangaworld.core.source.plugins.ManifestResult
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginManifest
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.source.plugins.PluginRowState
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.PluginTelemetry
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.PluginTrustKeys
import com.exapps.mangaworld.core.source.plugins.rowStateFor
import com.exapps.mangaworld.core.source.plugins.HealthState
import com.exapps.mangaworld.core.source.plugins.PluginSyncReport
import com.exapps.mangaworld.core.source.plugins.SourceDisplay
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceId
import com.exapps.mangaworld.core.source.plugins.SourcePlugin
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.exapps.mangaworld.core.source.scriptshared.ScriptLogger
import com.exapps.mangaworld.core.source.sync.EtagStore
import com.exapps.mangaworld.core.source.sync.PluginFetcher
import com.exapps.mangaworld.core.source.sync.PluginSyncEngine
import com.exapps.mangaworld.core.source.sync.PostSmoke
import com.exapps.mangaworld.core.source.wasm.WamrGuestEngineFactory
import com.exapps.mangaworld.core.source.wasm.WasmFetcher
import com.exapps.mangaworld.core.source.wasm.WasmPluginLoader
import com.exapps.mangaworld.core.source.wasm.WasmRunnerFactory
import com.exapps.mangaworld.domain.model.ChapterPage
import com.exapps.mangaworld.domain.model.HomeData
import com.exapps.mangaworld.domain.model.MangaDetail
import com.exapps.mangaworld.domain.model.MangaItem
import com.exapps.mangaworld.domain.model.MangaStatus
import com.exapps.mangaworld.domain.model.MangaType
import com.exapps.mangaworld.domain.model.SortBy
import com.exapps.mangaworld.domain.repository.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Base64
import java.util.concurrent.Executors

/**
 * Cutover drills D2/D3/D5/D7 at device level (see
 * tmp/plan/cutover-readiness-10.0.0.md §4 and the runbook in
 * tmp/review/cutover-drills-10.0.0.md). These mirror the JVM sync suites but
 * run the REAL pieces JVM fakes cannot reach: WAMR guest load/execute via
 * [WamrGuestEngineFactory], real filesystem payloads under cacheDir, and the
 * real PluginStore pointer machine. Distribution is faked at the
 * [PluginFetcher] seam only — no production RC/index is touched.
 *
 * Signed manifests are precomputed with a throwaway test key (public half
 * embedded below; signatures verify through the real ManifestParser/JCS
 * path). issuedAt 2026-12-11 — if the 90-day trust window lapses before a
 * run, regenerate this fixture set (same key ceremony, fresh issuedAt).
 *
 * Fakes are hand-written (WasmDeviceTest convention): SettingsRepository is
 * an interface mock (subclass proxy — safe on API 26), and the one
 * final-class mock (PluginTrustKeys, D5) is assumption-guarded to API 28+,
 * the same constraint ReaderLoadDeviceTest already documents.
 */
@RunWith(AndroidJUnit4::class)
class CutoverDrillDeviceTest {

    // ─── Fakes ───────────────────────────────────────────────────────────────

    private class FakeIndex : PluginIndexStore {
        // Mutex, not @Synchronized (illegal on suspend functions): the harness
        // drives the fake from both the test thread (runBlocking) and the
        // store/engine dispatcher threads, so mutual exclusion is real.
        private val mutex = Mutex()
        private val map = LinkedHashMap<String, PluginIndexRecord>()
        override suspend fun get(id: String): PluginIndexRecord? =
            mutex.withLock { map[id] }
        override suspend fun getAll(): List<PluginIndexRecord> =
            mutex.withLock { map.values.toList() }
        override suspend fun put(record: PluginIndexRecord) {
            mutex.withLock { map[record.id] = record }
        }
        override suspend fun remove(id: String): Boolean =
            mutex.withLock { map.remove(id) != null }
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

    private class FakeEtag : EtagStore {
        private var value: String? = null
        private var unresolved: Set<String> = emptySet()
        override fun get(): String? = value
        override fun set(etag: String?) {
            value = etag
        }
        override fun getUnresolved(): Set<String> = unresolved
        override fun setUnresolved(ids: Set<String>) {
            unresolved = ids
        }
    }

    private class NoopWasmFetcher : WasmFetcher {
        override suspend fun fetch(
            method: String,
            url: String,
            body: ByteArray?,
            headers: Map<String, String>,
            maxBytes: Long,
            timeoutMs: Int,
            allowedHosts: Set<String>
        ): WasmFetcher.Response = WasmFetcher.Response(404, emptyMap(), ByteArray(0))
    }

    private class RecordingTelemetry : PluginTelemetry {
        val syncReports = mutableListOf<PluginSyncReport>()
        val scriptCalls = mutableListOf<Triple<String, String, Int>>()
        override fun logSync(report: PluginSyncReport) {
            syncReports += report
        }
        override fun logBootstrap(
            activatedIds: List<String>,
            skippedByReason: Map<String, Int>,
            reconciled: Int,
            appVersion: String
        ) = Unit
        override fun logHealth(id: String, from: HealthState, to: HealthState) = Unit
        override fun logScriptCall(
            id: String,
            entry: String,
            success: Boolean,
            durationMs: Long,
            failureClass: String?,
            version: Int
        ) {
            scriptCalls += Triple(id, entry, version)
        }
        override fun logTrustReject(id: String, reason: String) = Unit
    }

    private class StubScraper(override val sourceId: String) : MangaScraper {
        override suspend fun getHomeData(): Result<HomeData> = Result.success(HomeData())
        override suspend fun getMangaDetail(slug: String): Result<MangaDetail> =
            Result.failure(NotImplementedError())
        override suspend fun getChapterPages(chapterUrl: String): Result<List<ChapterPage>> =
            Result.success(emptyList())
        override suspend fun searchManga(query: String, page: Int): Result<List<MangaItem>> =
            Result.success(emptyList())
        override suspend fun getMangaByGenre(genre: String, page: Int): Result<List<MangaItem>> =
            Result.success(emptyList())
        override suspend fun getPopularManga(): Result<List<MangaItem>> =
            Result.success(emptyList())
        override suspend fun getGenres(): Result<List<String>> = Result.success(emptyList())
    }

    private fun madaraManifest(id: String, version: Int, baseUrl: String) = PluginManifest(
        id = SourceId(id),
        version = version,
        minAppVersion = "9.0.0",
        issuedAt = "2026-12-11T00:00:00Z",
        bridgeApi = null,
        names = mapOf("en" to id),
        logo = null,
        engine = SourceEngine.MADARA,
        engineApi = 1,
        baseUrl = baseUrl,
        requiresVerification = false,
        enabledByDefault = true,
        requiresPermission = false,
        config = emptyMap(),
        apiPaths = emptyMap(),
        allowedHosts = setOf("drill.example"),
        timeoutMs = 15_000,
        maxResponseMb = 10,
        scriptSha256 = null,
        signatureKeyId = "device-test"
    )

    private fun stubPlugin(id: String, manifest: PluginManifest): SourcePlugin = object : SourcePlugin {
        override val descriptor = manifest
        override val display = SourceDisplay(0, 0)
        override val scraper: MangaScraper = StubScraper(id)
    }

    // ─── Harness ─────────────────────────────────────────────────────────────

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val trust: Map<String, ByteArray> =
        mapOf("k1" to Base64.getDecoder().decode(PUBLIC_KEY_B64))
    private val host: HostCapabilities = PluginTrust.productionCapabilities("9.9.0")

    private fun guestBytes(): ByteArray {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        return ctx.assets.open("wasmspike/wasm-contract-guest.wasm").use { it.readBytes() }
    }

    private fun indexJson(version: Int): ByteArray {
        val url = "https://cdn.example/plugins/drillwasp/v$version/plugin.json"
        val body = """{"schemaVersion":1,"updatedAt":"2026-12-11T00:00:00Z","entries":""" +
            """[{"id":"drillwasp","version":$version,"kind":"wasm","minAppVersion":"9.0.0","manifestUrl":"$url"}]}"""
        return body.toByteArray(Charsets.UTF_8)
    }

    private inner class Harness(builtins: Map<String, SourcePlugin> = emptyMap()) {
        val index = FakeIndex()
        val store = PluginStore(index, io)
        val registry = SourceRegistry(builtins)
        val bodies = mutableMapOf<String, ByteArray>()
        val fetcher = FakeFetcher(bodies)
        val etag = FakeEtag()
        val settings: SettingsRepository = mockk(relaxed = true) {
            every { getCookies(any()) } returns flowOf(null)
            coEvery { toggleSource(any(), any()) } returns Unit
        }
        val telemetry = RecordingTelemetry()
        val runners = PluginRunnerFactory(
            client = OkHttpClient(),
            settingsRepo = settings,
            wasmLoader = WasmPluginLoader(
                WasmRunnerFactory(
                    io,
                    NoopWasmFetcher(),
                    ScriptLogger { _, _, _ -> },
                    WamrGuestEngineFactory()
                ),
                telemetry
            )
        )
        val engine = PluginSyncEngine(
            index, store, registry, fetcher, etag, runners, settings, telemetry, io
        )
        val baseDir: File = File(context.cacheDir, "cutover-drill-${System.nanoTime()}")
            .apply { mkdirs() }

        fun serve(version: Int, manifestJson: String) {
            bodies[INDEX_URL] = indexJson(version)
            bodies["https://cdn.example/plugins/drillwasp/v$version/plugin.json"] =
                manifestJson.toByteArray(Charsets.UTF_8)
            bodies["https://cdn.example/plugins/drillwasp/v$version/source.wasm"] = guestBytes()
        }

        suspend fun sync(killSwitchJson: String? = null) = withTimeout(90_000L) {
            engine.sync(
                trustedKeys = trust,
                host = host,
                indexUrl = INDEX_URL,
                killSwitchJson = killSwitchJson,
                postSmoke = PostSmoke.Custom({ true }),
                baseDir = baseDir
            )
        }

        fun close() {
            executor.shutdownNow()
            baseDir.deleteRecursively()
        }
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cutover-drill").apply { isDaemon = true }
    }
    private val io: CoroutineDispatcher = executor.asCoroutineDispatcher()

    // ─── D2 kill-switch ──────────────────────────────────────────────────────

    @Test
    fun d2KillSwitchRevokesThenNewVersionRedrives() = runBlocking {
        // Production semantics under drill (all pre-existing, unchanged by
        // the cutover slice): enforceEngineKills REVOKES serving
        // ENABLED/INSTALLED records whose engine is cut (that is containment,
        // not candidate filtering); the candidate gate separately rejects
        // the update. Lifting either kill re-drives the install, but the
        // recovered posture is DISABLED — a revoked/engine-killed source
        // must never silently resume serving (v9.3.3).
        val h = Harness()
        try {
            // Phase 1: install v1 serving.
            h.serve(1, MANIFEST_V1)
            val installed = h.sync()
            assertTrue(
                "v1 must install, got ${installed.outcomes["drillwasp"]}",
                installed.outcomes["drillwasp"] is PluginSyncEngine.EntryOutcome.Updated
            )
            assertNotNull("v1 must be registered", h.registry.pluginFor("drillwasp"))
            assertEquals(PluginStatus.ENABLED, h.index.get("drillwasp")!!.status)

            // Phase 2 (engine cut): the v2 candidate is rejected AND the
            // serving v1 registration is revoked by enforceEngineKills in
            // the same sweep (F-review: an UpToDate short-circuit must never
            // let a killed engine keep serving).
            h.serve(2, MANIFEST_V2)
            val cut = h.sync(killSwitchJson = """{"disabledEngines":["wasm"]}""")
            val cutOutcome = cut.outcomes["drillwasp"]
            assertTrue(
                "engine-cut must reject the update, got $cutOutcome",
                cutOutcome is PluginSyncEngine.EntryOutcome.Rejected &&
                    cutOutcome.reason.contains("disabled")
            )
            assertTrue(
                "engine cut must be applied to the serving record: ${cut.revocationsApplied}",
                cut.revocationsApplied.any { it.contains("drillwasp") }
            )
            assertNull("engine-cut v1 must be unregistered", h.registry.pluginFor("drillwasp"))
            assertNull("engine-cut v1 descriptor must be gone", h.registry.descriptorFor("drillwasp"))
            val cutRecord = h.index.get("drillwasp")!!
            assertEquals(PluginStatus.REVOKED, cutRecord.status)
            assertEquals(1, cutRecord.activeVersion)
            assertEquals(
                PluginRowState.REVOKED,
                rowStateFor(cutRecord, unregistered = true)
            )

            // Phase 3 (lift the engine cut, same version): the REVOKED
            // record is revisited NOW (per-version lifted logic in
            // syncInner) and re-drives, but recovers DISABLED — never a
            // silent resume of serving.
            h.serve(1, MANIFEST_V1)
            val relifted = h.sync()
            assertTrue(
                "lifted engine cut must re-drive v1, got ${relifted.outcomes["drillwasp"]}",
                relifted.outcomes["drillwasp"] is PluginSyncEngine.EntryOutcome.Updated
            )
            assertEquals(1, h.registry.descriptorFor("drillwasp")!!.version)
            val reliftedRecord = h.index.get("drillwasp")!!
            assertEquals(PluginStatus.DISABLED, reliftedRecord.status)
            assertEquals(
                PluginRowState.HELD,
                rowStateFor(reliftedRecord, unregistered = false)
            )

            // Phase 4 (exact-version revocation of the re-registered v1):
            // applyKillSwitch removes the registration and marks REVOKED.
            val revoked = h.sync(
                killSwitchJson = """{"revoked":[{"id":"drillwasp","version":1}]}"""
            )
            assertEquals(
                PluginSyncEngine.EntryOutcome.Revoked,
                revoked.outcomes["drillwasp"]
            )
            val record = h.index.get("drillwasp")!!
            assertEquals(PluginStatus.REVOKED, record.status)
            assertNull("revoked id must not stay registered", h.registry.pluginFor("drillwasp"))
            assertEquals(
                PluginRowState.REVOKED,
                rowStateFor(record, unregistered = true)
            )

            // Phase 5 (lift via NEW version, never same-version): re-drive
            // registers v2 but the recovered posture stays DISABLED until
            // the user re-enables (revocation without a recovery path would
            // be a one-way door; silent resume would be worse).
            h.serve(2, MANIFEST_V2)
            val lifted = h.sync()
            assertTrue(
                "v2 lift must install, got ${lifted.outcomes["drillwasp"]}",
                lifted.outcomes["drillwasp"] is PluginSyncEngine.EntryOutcome.Updated
            )
            assertEquals(2, h.registry.descriptorFor("drillwasp")!!.version)
            val liftedRecord = h.index.get("drillwasp")!!
            assertEquals(PluginStatus.DISABLED, liftedRecord.status)
            assertEquals(
                PluginRowState.HELD,
                rowStateFor(liftedRecord, unregistered = false)
            )
        } finally {
            h.close()
        }
    }

    // ─── D3 index rollback ───────────────────────────────────────────────────

    @Test
    fun d3IndexRepointDeclinesThenExplicitRollbackRestoresV1() = runBlocking {
        val h = Harness()
        try {
            h.serve(1, MANIFEST_V1)
            assertTrue(h.sync().outcomes["drillwasp"] is PluginSyncEngine.EntryOutcome.Updated)
            h.serve(2, MANIFEST_V2)
            assertTrue(h.sync().outcomes["drillwasp"] is PluginSyncEngine.EntryOutcome.Updated)
            assertEquals(2, h.registry.descriptorFor("drillwasp")!!.version)

            // Index re-points to v1: forward sync refuses the downgrade and
            // v2 keeps serving untouched.
            h.serve(1, MANIFEST_V1)
            val declined = h.sync()
            assertEquals(
                PluginSyncEngine.EntryOutcome.DowngradeRefused,
                declined.outcomes["drillwasp"]
            )
            assertEquals(2, h.registry.descriptorFor("drillwasp")!!.version)

            // The operator rollback primitive restores the v1 pointer; the
            // already-downloaded v2 bytes stay on disk, readable, unharmed.
            val rolled = h.store.rollback("drillwasp")
            assertEquals(1, rolled!!.activeVersion)
            val v2File = File(
                com.exapps.mangaworld.core.source.plugins.PluginStorage
                    .versionDir(h.baseDir.path, "drillwasp", 2),
                "plugin.json"
            )
            assertTrue("v2 bytes must survive rollback on disk", v2File.isFile)
            assertEquals(MANIFEST_V2, v2File.readText(Charsets.UTF_8))

            // Rebuild + re-register the v1 runner from disk bytes.
            val v1File = File(
                com.exapps.mangaworld.core.source.plugins.PluginStorage
                    .versionDir(h.baseDir.path, "drillwasp", 1),
                "plugin.json"
            )
            val parsed = ManifestParser(trustedKeys = trust, host = host).parseAndVerify(v1File.readBytes())
            assertTrue("v1 bytes must re-verify, got $parsed", parsed is ManifestResult.Valid)
            val manifestV1 = (parsed as ManifestResult.Valid).manifest
            // createWasm returns Result<MangaScraper>? (null = wrong-engine
            // deferral) — assert pairing explicitly before unwrapping.
            val paired = h.runners.createWasm(manifestV1, guestBytes())
            assertNotNull("wasm runner must pair for the v1 manifest", paired)
            val scraper = paired!!.getOrThrow()
            val plugin = object : SourcePlugin {
                override val descriptor = manifestV1
                override val display = SourceDisplay(0, 0)
                override val scraper = scraper
            }
            val outcome = h.registry.registerVerified(plugin, PluginOrigin.OFFICIAL)
            assertTrue(outcome is SourceRegistry.RegisterOutcome.Superseded)
            assertEquals(1, h.registry.descriptorFor("drillwasp")!!.version)
            assertNotNull(h.registry.scraperFor("drillwasp"))
        } finally {
            h.close()
        }
    }

    // ─── D5 upgrade-reconcile ────────────────────────────────────────────────

    @Test
    fun d5IncompatibleRecordRevivesOnNewerApp() = runBlocking {
        // PluginTrustKeys is a final class; mocking it needs JVMTI (API 28+),
        // the same constraint ReaderLoadDeviceTest already assumption-guards.
        Assume.assumeTrue(
            "final-class mockk requires API 28+",
            Build.VERSION.SDK_INT >= 28
        )
        val h = Harness()
        try {
            h.index.put(
                PluginIndexRecord(
                    "drillwasp", 1, null, PluginOrigin.OFFICIAL,
                    PluginStatus.INCOMPATIBLE, MANIFEST_FUTURE
                )
            )
            val trustKeys: PluginTrustKeys = mockk {
                every { current() } returns trust
            }
            val reconciler = com.exapps.mangaworld.core.source.plugins.PluginUpgradeReconciler(
                h.index, h.store, trustKeys, io
            )
            // Boot force-sync lane marks the id unresolved for the next sweep.
            h.etag.setUnresolved(setOf("drillwasp"))
            assertTrue(h.etag.getUnresolved().contains("drillwasp"))

            // Still too old: no revival.
            assertEquals(0, reconciler.reconcile("9.9.0"))
            assertEquals(PluginStatus.INCOMPATIBLE, h.index.get("drillwasp")!!.status)

            // New enough (manifest minAppVersion 10.0.0): revived to AVAILABLE.
            assertEquals(1, reconciler.reconcile("10.0.0"))
            val record = h.index.get("drillwasp")!!
            assertEquals(PluginStatus.AVAILABLE, record.status)
            assertEquals(PluginRowState.AVAILABLE, rowStateFor(record, unregistered = true))
        } finally {
            h.close()
        }
    }

    // ─── D7 consent (held lane: previous serving is an override) ─────────────
    //
    // §4's D7 was written before the 9.9.x managed migration: a LEGACY_ALL
    // id still served by its APK builtin now AUTO-PAIRS a WASM payload
    // (Part 2a), so it no longer arrives HELD. The consent lane that remains
    // drillable is previous-serving = an official override registration —
    // engine change still holds there. These two tests drive that lane.

    private fun heldSetup(h: Harness) {
        // Callers construct Harness(builtins) with the fake MADARA builtin;
        // here we register the official override on top of it.
        val override = stubPlugin(
            "drillwasp",
            madaraManifest("drillwasp", 1, "https://drill.example")
        )
        val reg = h.registry.registerVerified(override, PluginOrigin.OFFICIAL)
        assertTrue(reg is SourceRegistry.RegisterOutcome.Superseded)
        check(h.registry.isOverridden("drillwasp"))
        h.serve(2, MANIFEST_V2)
    }

    @Test
    fun d7HeldWasmApprovesAndServes() = runBlocking {
        val builtin = stubPlugin(
            "drillwasp",
            madaraManifest("drillwasp", 1, "https://drill.example")
        )
        val h = Harness(mapOf("drillwasp" to builtin))
        try {
            heldSetup(h)
            h.index.put(
                PluginIndexRecord(
                    "drillwasp", 1, null, PluginOrigin.OFFICIAL,
                    PluginStatus.ENABLED, MANIFEST_V1
                )
            )
            val held = withTimeout(90_000L) {
                h.engine.sync(
                    trustedKeys = trust, host = host, indexUrl = INDEX_URL,
                    postSmoke = PostSmoke.Custom({ true }), baseDir = h.baseDir
                )
            }
            assertEquals(
                PluginSyncEngine.EntryOutcome.HeldForConsent,
                held.outcomes["drillwasp"]
            )
            assertEquals(
                SourceEngine.MADARA,
                h.registry.descriptorFor("drillwasp")!!.engine
            )

            val approved = withTimeout(90_000L) {
                h.engine.approveHeld(
                    id = "drillwasp",
                    baseDir = h.baseDir,
                    trustedKeys = trust,
                    host = host,
                    postSmoke = PostSmoke.Custom({ true })
                )
            }
            assertEquals(
                com.exapps.mangaworld.core.source.sync.PluginSyncEngine.ApproveOutcome.Approved,
                approved
            )
            assertEquals(SourceEngine.WASM, h.registry.descriptorFor("drillwasp")!!.engine)
            assertEquals(2, h.registry.descriptorFor("drillwasp")!!.version)
            assertEquals(
                "WasmScraper",
                h.registry.scraperFor("drillwasp")!!::class.simpleName
            )
            assertEquals(PluginStatus.ENABLED, h.index.get("drillwasp")!!.status)
            coVerify { h.settings.toggleSource("drillwasp", true) }
        } finally {
            h.close()
        }
    }

    @Test
    fun d7HeldWasmApprovalSmokeFailureSurfacesTypedReason() = runBlocking {
        val builtin = stubPlugin(
            "drillwasp",
            madaraManifest("drillwasp", 1, "https://drill.example")
        )
        val h = Harness(mapOf("drillwasp" to builtin))
        try {
            heldSetup(h)
            h.index.put(
                PluginIndexRecord(
                    "drillwasp", 1, null, PluginOrigin.OFFICIAL,
                    PluginStatus.ENABLED, MANIFEST_V1
                )
            )
            val held = withTimeout(90_000L) {
                h.engine.sync(
                    trustedKeys = trust, host = host, indexUrl = INDEX_URL,
                    postSmoke = PostSmoke.Custom({ true }), baseDir = h.baseDir
                )
            }
            assertEquals(
                PluginSyncEngine.EntryOutcome.HeldForConsent,
                held.outcomes["drillwasp"]
            )

            val failed = withTimeout(90_000L) {
                h.engine.approveHeld(
                    id = "drillwasp",
                    baseDir = h.baseDir,
                    trustedKeys = trust,
                    host = host,
                    postSmoke = PostSmoke.Custom({ false })
                )
            }
            assertTrue(
                "smoke failure must surface a typed reason, got $failed",
                failed is com.exapps.mangaworld.core.source.sync.PluginSyncEngine.ApproveOutcome.Failed &&
                    failed.reason.contains("post-activation smoke failed")
            )
            // Previous (override) registration kept serving throughout; the
            // index record is restored to the held state (v2 payload held,
            // DISABLED) exactly as approveHeld found it.
            assertEquals(
                SourceEngine.MADARA,
                h.registry.descriptorFor("drillwasp")!!.engine
            )
            val record = h.index.get("drillwasp")!!
            assertEquals(2, record.activeVersion)
            assertEquals(PluginStatus.DISABLED, record.status)
        } finally {
            h.close()
        }
    }

    private companion object {
        const val INDEX_URL = "https://cdn.example/plugins/index.json"
        const val PUBLIC_KEY_B64 = "mSGuMjON7lF+geCgvwVAz9PNMeb3GZ2PlYVrJU2GFsQ="

        // Signed with a throwaway test key at authoring time (2026-12-11);
        // the private half was never stored. Guest pin = sha256 of the
        // androidTest asset wasmspike/wasm-contract-guest.wasm.
        const val MANIFEST_V1 =
            """{"allowedHosts": ["drill.example"], "baseUrl": "https://drill.example", "config": {}, "enabledByDefault": true, "engine": "wasm", "engineApi": 1, "id": "drillwasp", "issuedAt": "2026-12-11T23:37:29Z", "logo": null, "maxResponseMb": 10, "minAppVersion": "9.0.0", "names": {"en": "DrillWasp"}, "requiresVerification": false, "signature": "ed25519:k1:jwq3JmNeciMkzT9XqeFEa8vCFEcF1u9E3mjO4ovWYBPx1m9/LzUlHXWgAinBiSPhe7jv/yd21/4wFbiyGgcNBw==", "timeoutMs": 15000, "version": 1, "wasmApi": 1, "wasmSha256": "d70fcdd51908e3c5704363f41b24b21896907d0ebb9db65b312c176d76e343cb"}"""
        const val MANIFEST_V2 =
            """{"allowedHosts": ["drill.example"], "baseUrl": "https://drill.example", "config": {}, "enabledByDefault": true, "engine": "wasm", "engineApi": 1, "id": "drillwasp", "issuedAt": "2026-12-11T23:37:29Z", "logo": null, "maxResponseMb": 10, "minAppVersion": "9.0.0", "names": {"en": "DrillWasp"}, "requiresVerification": false, "signature": "ed25519:k1:+iFWMf5kn5wuN6P+7Y3UScFRBl1sZdOpOXKMsErDLcAUhkwyUu/J1SN7QjE7h2s9kuipBblKvTrze3ljGcJZBg==", "timeoutMs": 15000, "version": 2, "wasmApi": 1, "wasmSha256": "d70fcdd51908e3c5704363f41b24b21896907d0ebb9db65b312c176d76e343cb"}"""
        const val MANIFEST_FUTURE =
            """{"allowedHosts": ["drill.example"], "baseUrl": "https://drill.example", "config": {}, "enabledByDefault": true, "engine": "wasm", "engineApi": 1, "id": "drillwasp", "issuedAt": "2026-12-11T23:37:29Z", "logo": null, "maxResponseMb": 10, "minAppVersion": "10.0.0", "names": {"en": "DrillWasp"}, "requiresVerification": false, "signature": "ed25519:k1:czuQc70nLPaiLMIFygNy7HxRojleCK2rSy8dGZ+Q3v8IZnezfUHEloE+j0VcLoWuNIZwxjEsnJ+2DdQXjhS3Cg==", "timeoutMs": 15000, "version": 1, "wasmApi": 1, "wasmSha256": "d70fcdd51908e3c5704363f41b24b21896907d0ebb9db65b312c176d76e343cb"}"""
    }
}
