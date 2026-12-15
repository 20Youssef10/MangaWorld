package com.exapps.mangaworld.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exapps.mangaworld.core.source.plugins.BundledPluginLoader
import com.exapps.mangaworld.core.source.plugins.PluginDiagnosticsEntryPoint
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginRowState
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.SourceRegistry
import com.exapps.mangaworld.core.source.plugins.rowStateFor
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device plugin invariants (Firebase Test Lab).
 *
 * These are the checks the JVM suite CANNOT make, because they need the real
 * APK assets, the real Room index and the real boot path:
 *
 *  - the bundled pilots are installed and activated from `assets/plugins/...`;
 *  - **no enabled source lacks a runner** — that is the exact condition that
 *    made a source disappear from every list on the 9.2.3 cold start (a record
 *    with a version but no runner is filtered out of Home/Browse/Search, so
 *    the user sees nothing and no error);
 *  - re-running the bootstrap does not move a pointer backwards (v9.3.4: a
 *    bundled asset overwrote a newer synced version on every cold start);
 *  - every record maps to a VISIBLE row state — a state the user can reach
 *    must be visible with a reason, never silently absent.
 *
 * Test Lab installs the app fresh on every run, so this is the only place the
 * *first-install* path gets exercised continuously; the 9.2.3 mystery was a
 * first-install/cold-start symptom that no long-lived device reproduced.
 */
@RunWith(AndroidJUnit4::class)
class PluginLifecycleDeviceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val entry: PluginDiagnosticsEntryPoint by lazy {
        EntryPointAccessors.fromApplication(context, PluginDiagnosticsEntryPoint::class.java)
    }

    private val index: PluginIndexStore get() = entry.pluginIndexStore()
    private val registry: SourceRegistry get() = entry.sourceRegistry()
    private val loader: BundledPluginLoader get() = entry.bundledPluginLoader()

    /**
     * One SharedPreferences file (`plugin_sync`), written BY the same
     * scheduler instance the app uses at boot. The boot lane fires a one-shot
     * `PluginSyncWorker` when `last_sync_ms` is older than 12h — with a fresh
     * `last_sync_ms=0` (true pre-Stage-0 behaviour, and the default under
     * instrumented runners), the worker upgrades bundled pilots to the
     * published v2 within ~1s of boot, and the bootstrap assertions below
     * then depend on whichever side of that race they landed. Seeding the
     * timestamp to "now" stops any *later* staleness check from re-firing.
     *
     * Product impact is NONE — the boot-sync is the feature (12h-stale
     * upgrade path) and it works as designed; only the *test* was standing
     * in the race. Setting it unblocks Stage-0's `ZZMigrationDeviceTest`
     * from needing its ZZ ordering for this reason.
     *
     * LIMIT (found 2026-12-15, CI run 49527351227): seeding in `@Before`
     * cannot recall work the app already enqueued in `onCreate` — the
     * boot worker starts ~1s after process start, inevitably before the
     * first `@Before` of any test class. The in-flight sweep is handled
     * by the quiescence wait in [waitForBoot] instead; do not "fix" a
     * recurrence by assuming this seed made the suite hermetic.
     */
    @Before
    fun markSyncFresh() {
        context.getSharedPreferences("plugin_sync", Context.MODE_PRIVATE)
            .edit().putLong("last_sync_ms", System.currentTimeMillis()).apply()
    }

    @Before
    fun waitForBoot() = runBlocking {
        // The app boots the pilots in its own coroutine (v9.3.5 moved it ahead
        // of the network-bound startup). Wait for it instead of racing it.
        withTimeout(BOOT_TIMEOUT_MS) {
            while (index.getAll().isEmpty()) {
                kotlinx.coroutines.delay(200)
            }
        }
        // Bootstrap COMPLETION, not just first write: bootstrap() returns
        // only after the floor, resume and missed-record lanes finish, and
        // the resume lanes register any INSTALLED record a concurrent boot
        // sweep has already persisted. (manonga has no floor asset and is
        // not in BuiltinSourceIds.LEGACY_ALL, so on a fresh install the
        // sweep lane below — not this one — is normally what first
        // persists it; this lane is what closes the record if the sweep
        // beat the assertion to it.)
        loader.bootstrap()
        // Boot-sweep quiescence, on the app's own flows: the sync worker
        // enqueued at app start installs manonga (the only non-legacy id
        // in the live index) through the designed INSTALLED-but-
        // unregistered transient — persistVerified writes INSTALLED, a
        // network smoke runs, then register + status flip. A snapshot
        // inside that window (CI run 49527351227, API 26: persisted
        // 03:49:13.328, asserted 03:49:14.013) is a test artefact, not
        // the 9.2.3 wedge. Subscribe BEFORE each snapshot so no committed
        // write's wake-up is lost, then suspend on the next write — no
        // polling sleeps. A genuinely wedged record (stuck INSTALLED with
        // no runner, no further writes) never clears this loop and fails
        // on timeout, so the invariant asserted by
        // noEnabledSourceIsMissingItsRunner is preserved, not relaxed.
        withTimeout(BOOT_TIMEOUT_MS) {
            while (true) {
                val nextChange = async { index.changes.first() }
                val orphans = index.getAll()
                    .filter { it.status == PluginStatus.ENABLED || it.status == PluginStatus.INSTALLED }
                    .filter { registry.pluginFor(it.id) == null }
                if (orphans.isEmpty()) {
                    nextChange.cancel()
                    break
                }
                nextChange.await()
            }
        }
    }

    @Test
    fun bundledPilotsAreActivatedOnDevice() = runBlocking {
        val records = index.getAll()
        assertTrue(
            "the bundled pilots must leave activation records, got $records",
            records.isNotEmpty()
        )
        val activated = records.filter { it.status == PluginStatus.ENABLED }
        assertTrue(
            "at least one pilot must be ENABLED, got ${records.map { it.id to it.status }}",
            activated.isNotEmpty()
        )
    }

    @Test
    fun noEnabledSourceIsMissingItsRunner() = runBlocking {
        // The 9.2.3 symptom: a record with a version but no runner is filtered
        // out of every list, so the source silently vanishes. A runner must
        // exist for every source that claims to be serving.
        val orphans = index.getAll()
            .filter { it.status == PluginStatus.ENABLED || it.status == PluginStatus.INSTALLED }
            .filter { registry.pluginFor(it.id) == null }
        assertTrue(
            "ENABLED sources without a runner (they vanish from every list): $orphans",
            orphans.isEmpty()
        )
    }

    @Test
    fun everyRecordMapsToAVisibleRowState() = runBlocking {
        for (record in index.getAll()) {
            val unregistered = registry.pluginFor(record.id) == null
            val state = rowStateFor(record, unregistered)
            assertNotNull("row state for ${record.id} must resolve", state)
            // No state may be "hidden": SERVING and every badge state render a row.
            assertTrue(
                "${record.id} (${record.status}) must render a visible row, got $state",
                state in VISIBLE_STATES
            )
        }
    }

    @Test
    fun bootstrapIsIdempotentAndNeverMovesAPointerBackwards() = runBlocking {
        val before = index.getAll().associate { it.id to it.activeVersion }
        val outcomes = loader.bootstrap()
        assertTrue("bootstrap must return outcomes", outcomes.isNotEmpty())
        val after = index.getAll().associate { it.id to it.activeVersion }
        for ((id, versionBefore) in before) {
            val versionAfter = after[id]
            if (versionBefore == null || versionAfter == null) continue
            assertTrue(
                "$id moved backwards: v$versionBefore -> v$versionAfter (a bundled asset must " +
                    "never overwrite a newer synced version)",
                versionAfter >= versionBefore
            )
        }
    }

    private companion object {
        const val BOOT_TIMEOUT_MS = 60_000L
        val VISIBLE_STATES = setOf(
            PluginRowState.SERVING,
            PluginRowState.UNRESOLVED,
            PluginRowState.HELD,
            PluginRowState.QUARANTINED,
            PluginRowState.INCOMPATIBLE,
            PluginRowState.AVAILABLE,
            PluginRowState.REVOKED
        )
    }
}
