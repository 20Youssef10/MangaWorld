package com.exapps.mangaworld.core.source

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import com.exapps.mangaworld.BuildConfig
import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.BundledPluginLoader
import com.exapps.mangaworld.core.source.sync.EtagStore
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.PluginTrust
import com.exapps.mangaworld.core.source.plugins.PluginTrustKeys
import com.exapps.mangaworld.core.source.plugins.PluginUpgradeReconciler
import com.exapps.mangaworld.core.source.plugins.PluginRunnerFactory
import com.exapps.mangaworld.core.source.wasm.WasmPluginLoader
import okhttp3.OkHttpClient
import com.exapps.mangaworld.core.source.plugins.PrefsAppVersionStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Gate 0 boot path: `BundledPluginLoader.bootstrap()` emits one aggregate
 * telemetry event per boot (activated ids bounded, skips collapsed by reason,
 * reconciler count) instead of logcat-only lines.
 *
 * Pilots verify against the REAL pinned key and on-disk pilot assets (same
 * proof as `BundledPilotTest`). Slice 4 semantics: the floor loader attempts
 * every LEGACY_ALL id. The floor is now complete — all 17 ids ship an asset
 * (hijala/lavascans at v4 bytes in the v1 path, the other fifteen at v1,
 * mangalionz included at its revived lionzmanga.com manifest) — so on a
 * fresh index every id verifies, persists, smoke-builds and ACTIVATES via
 * runner-build (no builtin-engine comparison anymore); the bounded
 * `asset missing` skip count is 0.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PluginBootstrapTelemetryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeEtag : EtagStore {
        private var value: String? = null
        private var unresolved: Set<String> = emptySet()
        override fun get(): String? = value
        override fun set(etag: String?) { value = etag }
        override fun getUnresolved(): Set<String> = unresolved
        override fun setUnresolved(ids: Set<String>) { unresolved = ids }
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

    private fun assetBytes(path: String): ByteArray {
        // Unit-test workdir is the :app module dir (BundledPilotTest precedent).
        val candidates = listOf(
            File("src/main/assets/$path"),
            File(System.getProperty("user.dir"), "src/main/assets/$path")
        )
        return candidates.firstOrNull { it.isFile }?.readBytes()
            ?: error("asset missing: $path")
    }

    private fun loader(
        telemetry: RecordingPluginTelemetry,
        index: FakeIndex = FakeIndex(),
        keys: Map<String, ByteArray>? = null,
        indexStore: PluginIndexStore = index,
        registry: SourceRegistry = SourceUiTestFixtures.registry("hijala", "lavascans")
    ): BundledPluginLoader {
        val assetManager: AssetManager = mockk()
        every { assetManager.open(any()) } answers {
            assetBytes(firstArg<String>()).inputStream()
        }
        val editor: SharedPreferences.Editor = mockk(relaxed = true)
        val prefs: SharedPreferences = mockk {
            every { getString(any(), any()) } returns null
            every { edit() } returns editor
        }
        val context: Context = mockk()
        every { context.filesDir } returns tmp.root
        every { context.assets } returns assetManager
        every { context.getSharedPreferences(any(), any()) } returns prefs
        val trustKeys: PluginTrustKeys = mockk {
            every { current() } returns (keys ?: PluginTrust.pinnedKeys())
        }
        // Wasm floor ids smoke through createWasm — a REAL factory over a
        // stubbed loader, not a MockK stub of createWasm itself: MockK
        // 1.14.x unboxes nullable `Result<T>?` stub answers before the
        // caller casts back to kotlin.Result (mockk/mockk#1696; upstream
        // fix PR #1697 merged 2026-12-18 but is unreleased — 1.14.13 is
        // still the latest). The loader's non-null Result stubs
        // correctly and the real factory boxes it, so every id's outcome
        // hinges on loader logic, not MockK Result internals.
        val wasmLoader = mockk<WasmPluginLoader> {
            every { load(any(), any(), any(), any(), any()) } returns
                Result.success(mockk<MangaScraper>(relaxed = true))
        }
        val runnerFactory = PluginRunnerFactory(
            client = OkHttpClient(),
            settingsRepo = mockk(relaxed = true),
            wasmLoader = wasmLoader
        )
        return BundledPluginLoader(
            context = context,
            registry = registry,
            store = PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined),
            index = indexStore,
            trustKeys = trustKeys,
            runnerFactory = runnerFactory,
            reconciler = PluginUpgradeReconciler(
                index,
                PluginStore(index, kotlinx.coroutines.Dispatchers.Unconfined),
                trustKeys,
                kotlinx.coroutines.Dispatchers.Unconfined
            ),
            appVersionStore = PrefsAppVersionStore(context),
            telemetry = telemetry,
            etagStore = FakeEtag(),
            settingsRepo = mockk(relaxed = true),
            io = kotlinx.coroutines.Dispatchers.Unconfined
        )
        // v9.2.4: boot emits per-record lines through a replaceable sink;
        // raw android.util.Log throws on plain JVM.
        .also { it.log = {} }
    }

    /**
     * Index whose boot snapshot ([getAll]) predates a live status change that the
     * guard read ([get]) sees — exactly the race where a sweep quarantines or
     * revokes an id while boot resume is verifying its bytes. Deterministic,
     * no threads. The pilot-asset path blocks first, so this drives the resume
     * of a NON-pilot id with a real on-disk payload.
     */
    private class FlippingIndex(
        private val bootSnapshot: MutableMap<String, PluginIndexRecord>,
        private val live: MutableMap<String, PluginIndexRecord>
    ) : PluginIndexStore {
        override suspend fun get(id: String) = live[id]
        override suspend fun getAll() = bootSnapshot.values.toList()
        override suspend fun put(record: PluginIndexRecord) {
            bootSnapshot[record.id] = record
            live[record.id] = record
        }

        override suspend fun remove(id: String): Boolean = live.remove(id) != null
    }

    @Test
    fun resumeDoesNotResurrectOrRelabelSafetyStates() = runTest {
        // v9.2.5 (audit B1, the one P0): quarantine and revocation KEEP
        // `activeVersion`, so the old pointer-only re-read guard passed and the
        // resume then re-registered the isolated payload and rewrote its status
        // to ENABLED — erasing the safety marker the app had just set.
        val isolatedStatuses = listOf(
            com.exapps.mangaworld.core.source.plugins.PluginStatus.QUARANTINED,
            com.exapps.mangaworld.core.source.plugins.PluginStatus.REVOKED
        )
        for (isolated in isolatedStatuses) {
            val kp = PluginTestFixtures.generateKeyPair()
            val keys = mapOf("k1" to PluginTestFixtures.rawPublicKey(kp.public))
            val node = PluginTestFixtures.manifestTree {
                it.put("id", "newbie")
                it.put("version", 1)
                it.put("engineApi", 1)
                it.put("minAppVersion", "8.9.0")
                it.put("issuedAt", "2026-10-01T00:00:00Z")
                it.put("baseUrl", "https://newbie.example")
            }
            val bytes = PluginTestFixtures.signManifest(node, "k1", kp.private)
            // payload layout mirrors production: <filesDir>/plugins/<id>/versions/<n>
            val dir = File(tmp.root, "plugins/newbie/versions/1")
            dir.mkdirs()
            File(dir, "plugin.json").writeBytes(bytes)

            val bootRecord = PluginIndexRecord(
                "newbie", 1, null,
                com.exapps.mangaworld.core.source.plugins.PluginOrigin.OFFICIAL,
                com.exapps.mangaworld.core.source.plugins.PluginStatus.ENABLED,
                bytes.toString(Charsets.UTF_8)
            )
            val index = FlippingIndex(
                mutableMapOf("newbie" to bootRecord),
                mutableMapOf("newbie" to bootRecord.copy(status = isolated))
            )
            val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
            val outcomes = loader(
                RecordingPluginTelemetry(), FakeIndex(), keys, index, registry
            ).bootstrap()

            assertTrue(
                "resume must skip the isolated id ($isolated): $outcomes",
                outcomes.any {
                    it is BundledPluginLoader.Outcome.Skipped &&
                        it.id == "newbie" && it.reason.startsWith("posture")
                }
            )
            assertEquals(
                "safety marker must survive boot resume ($isolated)",
                isolated,
                index.get("newbie")!!.status
            )
            assertTrue(
                "an isolated payload must not be registered ($isolated)",
                !registry.isKnown("newbie")
            )
        }
    }

    @Test
    fun bootstrapSkipsSafetyControlledPilotRecords() = runTest {
        // F4: a kill-switch REVOKED, quarantined, or explicitly DISABLED
        // pilot must not be re-activated (and re-enabled) by the APK asset
        // on every process start.
        for (status in listOf(
            com.exapps.mangaworld.core.source.plugins.PluginStatus.REVOKED,
            com.exapps.mangaworld.core.source.plugins.PluginStatus.QUARANTINED,
            com.exapps.mangaworld.core.source.plugins.PluginStatus.DISABLED
        )) {
            val telemetry = RecordingPluginTelemetry()
            val index = FakeIndex()
            index.put(
                PluginIndexRecord(
                    "hijala", 1, null,
                    com.exapps.mangaworld.core.source.plugins.PluginOrigin.OFFICIAL,
                    status, null
                )
            )
            val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
            val outcomes = loader(telemetry, index).bootstrap()
            assertTrue(
                "expected skip for $status: $outcomes",
                outcomes.any {
                    it is BundledPluginLoader.Outcome.Skipped &&
                        it.id == "hijala" && it.reason.startsWith("blocked:")
                }
            )
            assertEquals(status, index.get("hijala")!!.status)
        }
    }

    @Test
    fun staleButInstalledPayloadResumes() = runTest {
        // F6a: trust age gates acquisition, not re-verification of stored
        // immutable bytes — a stale-but-installed payload still resumes.
        val kp = PluginTestFixtures.generateKeyPair()
        val keys = mapOf("k1" to PluginTestFixtures.rawPublicKey(kp.public))
        val node = PluginTestFixtures.manifestTree {
            it.put("id", "hijala")
            it.put("version", 1)
            it.put("engineApi", 1)
            it.put("minAppVersion", "8.9.0")
            it.put("issuedAt", "2020-01-01T00:00:00Z")
            it.put("baseUrl", "https://hijala.example")
        }
        val bytes = PluginTestFixtures.signManifest(node, "k1", kp.private)
        val dir = File(tmp.root, "plugins/hijala/versions/1")
        assertTrue(dir.mkdirs())
        File(dir, "plugin.json").writeBytes(bytes)
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "hijala", 1, null,
                com.exapps.mangaworld.core.source.plugins.PluginOrigin.OFFICIAL,
                com.exapps.mangaworld.core.source.plugins.PluginStatus.ENABLED,
                bytes.toString(Charsets.UTF_8)
            )
        )
        val telemetry = RecordingPluginTelemetry()
        val outcomes = loader(telemetry, index, keys).bootstrap()
        assertTrue(
            "expected hijala activation, got: $outcomes",
            outcomes.any {
                it is BundledPluginLoader.Outcome.Activated && it.id == "hijala"
            }
        )
        assertEquals(
            com.exapps.mangaworld.core.source.plugins.PluginStatus.ENABLED,
            index.get("hijala")!!.status
        )
    }

    @Test
    fun bootstrapEmitsAggregateReport() = runTest {
        val telemetry = RecordingPluginTelemetry()
        val outcomes = loader(telemetry).bootstrap()
        // Complete floor: one outcome per legacy id, and every id activates
        // on a fresh fake index — each asset verifies against the REAL pin,
        // persists (wasm pin-checked), smoke-builds via the fake factory
        // (descriptor relaxed child; wasm stubbed success — see loader())
        // and registers OFFICIAL (Installed for new ids, Superseded for the
        // two fixture builtins). No consent gates: no copied manifest
        // carries requiresPermission. Mangalionz included: its revived
        // lionzmanga.com manifest is signed and copied like the rest.
        assertEquals(BuiltinSourceIds.LEGACY_ALL.size, outcomes.size)
        val report = telemetry.bootstraps.single()
        assertEquals(BuiltinSourceIds.LEGACY_ALL, report.activatedIds.toSet())
        assertEquals(0, report.skippedByReason["asset missing"] ?: 0)
        assertTrue(report.skippedByReason.isEmpty())
        assertEquals(0, report.reconciled)
        assertEquals(BuildConfig.VERSION_NAME, report.appVersion)
    }

    /**
     * A bundled APK pilot must never move a synced pointer BACKWARDS
     * (2026-10-19, found on a 2-device cohort). The safety-status guard only
     * covered QUARANTINED/REVOKED/DISABLED, so an ENABLED record at a newer
     * version was overwritten by the bundled asset on every cold start: the
     * sync engine reported `Updated`, and the next boot reverted it.
     *
     * The hijala floor asset is now the signed wasm v6 manifest (version
     * field 6, shipped at the fixed `v1/` asset path), so the "synced newer
     * record" premise is seeded at v7: any record at or below the bundled
     * version legitimately upgrades and would no longer exercise the
     * never-backwards guard at all (CI runs 48827680822 group 3, 49123748125).
     */
    @Test
    fun bootstrapKeepsPointerNewerThanBundledAsset() = runTest {
        val telemetry = RecordingPluginTelemetry()
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "hijala", 8, 6,
                com.exapps.mangaworld.core.source.plugins.PluginOrigin.OFFICIAL,
                com.exapps.mangaworld.core.source.plugins.PluginStatus.ENABLED, null
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val outcomes = loader(telemetry, index).bootstrap()
        assertTrue(
            "bundled v7 must not overwrite a synced v8: $outcomes",
            outcomes.any {
                it is BundledPluginLoader.Outcome.Skipped &&
                    it.id == "hijala" && it.reason.contains("newer than bundled")
            }
        )
        // JUnit takes the message FIRST (there is no (Object, Object, String) overload),
        // and Kotlin will not implicitly widen Int to the (long, long, String) form.
        assertEquals(
            "pointer must stay at the synced version",
            8L, (index.get("hijala")!!.activeVersion ?: -1).toLong()
        )
    }

    /**
     * Mangaleknet floor bump (addendum): a v1-serving record (the fleet
     * strand shape — a newer candidate smoke-failed/rolled back, pointer
     * at v1, candidate facts retained) must activate the bundled v6 asset
     * on cold start: the loader reads the manifest version field (6) from
     * the fixed `v1/` asset path, the never-backwards guard compares
     * 1 < 6 (upgrade, not downgrade), and persist lands the v6 wasm
     * manifest + guest payload. This is the deterministic un-strand for
     * devices whose newer smoke keeps failing.
     */
    @Test
    fun bootstrapActivatesBumpedMangalekoV6FloorOverV1Record() = runTest {
        val telemetry = RecordingPluginTelemetry()
        val index = FakeIndex()
        index.put(
            PluginIndexRecord(
                "mangaleko", 1, null,
                com.exapps.mangaworld.core.source.plugins.PluginOrigin.OFFICIAL,
                com.exapps.mangaworld.core.source.plugins.PluginStatus.ENABLED,
                // Candidate facts shape left by a rolled-back newer attempt.
                assetBytes("plugins/mangaleko/v1/plugin.json").decodeToString()
            )
        )
        val registry = SourceUiTestFixtures.registry("hijala", "lavascans")
        val outcomes = loader(telemetry, index, registry = registry).bootstrap()
        assertTrue(
            "bundled mangaleko v6 must activate over the v1 record: $outcomes",
            outcomes.any {
                it is BundledPluginLoader.Outcome.Activated && it.id == "mangaleko"
            }
        )
        val record = index.get("mangaleko")!!
        assertEquals(6, record.activeVersion)
        assertEquals(1, record.previousVersion)
        assertTrue(
            java.io.File(tmp.root, "plugins/mangaleko/versions/6/source.wasm").isFile
        )
        assertEquals(
            "https://mangaleknet.com",
            registry.descriptorFor("mangaleko")!!.baseUrl
        )
        assertEquals(
            com.exapps.mangaworld.core.source.plugins.SourceEngine.WASM,
            registry.descriptorFor("mangaleko")!!.engine
        )
    }

}
