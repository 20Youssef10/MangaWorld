package com.exapps.mangaworld.core.source.plugins

import android.content.Context
import android.util.Log
import com.exapps.mangaworld.BuildConfig
import com.exapps.mangaworld.core.source.sync.EtagStore
import com.exapps.mangaworld.core.util.guarded
import com.exapps.mangaworld.domain.repository.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 2A pilot bootstrap (+ Phase 2B installed-active resume): verifies APK-bundled
 * signed descriptors (hijala, lavascans) and registers them as verified official
 * overrides, then re-verifies and resumes index-recorded active versions from
 * previous syncs (overrides are in-memory; without this a restart would silently
 * drop a synced update and serve the builtin while the index claims vN).
 *
 * Each pilot pairs a signed manifest (identity, hosts, policy from JSON) with the
 * existing Kotlin scraper + display bindings — behavior is identical to the builtin,
 * but the metadata path (parse → canonicalize → verify → activate → supersede) is
 * the production signed pipeline. This isolates architecture bugs before any
 * network distribution (Phase 2B).
 *
 * Idempotent: same-version reinstall is a no-op success (immutable versions);
 * failures fail closed to the builtin (log + continue, never crash startup).
 *
 * Phase 3 additions: index-recorded NEW ids (no builtin) resume through the
 * runner factory (descriptor/script runners rebuilt from on-disk payloads);
 * app upgrades re-evaluate `INCOMPATIBLE` records via [PluginUpgradeReconciler].
 */
@Singleton
class BundledPluginLoader @Inject constructor(
    @ApplicationContext private val context: Context,
    private val registry: SourceRegistry,
    private val store: PluginStore,
    private val index: PluginIndexStore,
    private val trustKeys: PluginTrustKeys,
    private val runnerFactory: PluginRunnerFactory,
    private val reconciler: PluginUpgradeReconciler,
    private val appVersionStore: PrefsAppVersionStore,
    private val telemetry: PluginTelemetry,
    private val etagStore: EtagStore,
    private val settingsRepo: SettingsRepository,
    @com.exapps.mangaworld.core.di.IoDispatcher private val io: kotlinx.coroutines.CoroutineDispatcher
) {

    sealed interface Outcome {
        data class Activated(val id: String, val hostsExpanded: Boolean) : Outcome
        data class Skipped(val id: String, val reason: String) : Outcome
    }

    private val _bootstrapSettled = MutableStateFlow(false)

    /**
     * Wave 2: true once the (single, app-start) [bootstrap] run has finished —
     * every floor activation/resume attempt is done, so "no registration for
     * this id" is a settled fact rather than a race with boot resume. Route
     * guards collect this to render honest loading instead of blanking while
     * registration is still in flight. Set in `finally`: a failed/cancelled
     * boot still settles (the guard must never latch on a dead boot).
     */
    val bootstrapSettled: StateFlow<Boolean> = _bootstrapSettled.asStateFlow()

    /**
     * Log sink — raw `android.util.Log` throws on plain JVM (same reason as
     * `PluginSyncEngine.log` / `PluginUpgradeReconciler.log`). Boot now emits
     * per-record lines on EVERY start, so an uninjectable sink would break
     * every JVM test of this class.
     */
    internal var log: (String) -> Unit = { line -> runCatching { Log.i(TAG, line) } }

    suspend fun bootstrap(): List<Outcome> {
        try {
            return withContext(io) {
        // U-13 + U-24: the three boot envelopes below are the same shape
        // ("fail closed, log it, keep booting") and used to be hand-written
        // with a bare `runCatching`, which swallowed the cancellation of a
        // cancelled boot and turned it into a skipped record. `guarded`
        // rethrows CancellationException and logs every other failure.
        // Snapshot the pre-existing OFFICIAL records BEFORE the floor loop:
        // bootstrapOne persists a record for every activated legacy id, so
        // re-reading the index afterwards would resume (and double-count in
        // telemetry) ids this same boot has just activated. Only records
        // that pre-date this boot are resumed below; the D10 missed loop
        // still catches anything a concurrent sweep persisted meanwhile.
        val preExisting = index.getAll()
            .filter { it.origin == PluginOrigin.OFFICIAL && it.activeVersion != null }
        // Slice 4 floor loader: attempt EVERY legacy id asset. Missing
        // assets are the norm until the waves land theirs (15 of 17 today)
        // and collapse to one bounded diagnostic below — never per-id spam.
        val pilots = BuiltinSourceIds.LEGACY_ALL.map { id ->
            guarded("floor $id", log) { bootstrapOne(id) }
                .getOrElse { Outcome.Skipped(id, "exception") }
        }
        val installed = preExisting
            .map { record ->
                guarded("resume ${record.id}", log) { resumeInstalled(record) }
                    .getOrElse { Outcome.Skipped(record.id, "exception") }
            }
        // D10: a concurrent sweep may have persisted records after the
        // snapshot above — resume anything serving-nothing that this boot has
        // not already handled, instead of leaving it dark until next boot.
        // (Anything the sweep registered concurrently is skipped: the fresh
        // state wins by construction.)
        val handled = pilots.mapNotNull {
            (it as? Outcome.Activated)?.id
        }.toSet() + installed.mapNotNull { (it as? Outcome.Activated)?.id }.toSet()
        val missed = index.getAll()
            .filter {
                it.origin == PluginOrigin.OFFICIAL && it.activeVersion != null &&
                    it.id !in handled && registry.pluginFor(it.id) == null
            }
            .map { record ->
                guarded("resume ${record.id}", log) { resumeInstalled(record) }
                    .getOrElse { Outcome.Skipped(record.id, "exception") }
            }
        val revived = guarded("upgrade reconciliation", log) { reconcileUpgrades() }
            .getOrElse { 0 }
        // Gate 0 fleet telemetry: one aggregate line per boot (activated ids
        // bounded; skips collapsed by reason) instead of per-id logcat only.
        val outcomes = pilots + installed + missed
        // v9.2.4: the aggregate hid WHICH record stopped where — a boot resume
        // that skips leaves the source simply absent (no row, no badge, no
        // reason anywhere on device), which is exactly how the 9.2.3 fleet
        // report was undiagnosable. Per-record lines with the payload probe
        // make "record present / dir missing / no runner" distinguishable from
        // logcat alone. Bounded, R8-stable ids, no user data.
        index.getAll().take(20).forEach { rec ->
            log(
                "index ${rec.id}: status=${rec.status} active=${rec.activeVersion} " +
                    "prev=${rec.previousVersion} manifest=${rec.manifestJson != null}"
            )
        }
        val missingAssets = outcomes.filterIsInstance<Outcome.Skipped>()
            .count { it.reason == "asset missing" }
        if (missingAssets > 0) {
            log("boot floor assets: $missingAssets legacy ids have no bundled asset (quiet skip)")
        }
        outcomes.forEach { outcome ->
            when (outcome) {
                is Outcome.Activated -> log(
                    "boot ${outcome.id}: activated hostsExpanded=${outcome.hostsExpanded}"
                )
                is Outcome.Skipped ->
                    if (outcome.reason != "asset missing") {
                        log(
                            "boot ${outcome.id}: skipped (${outcome.reason}) ${payloadProbe(outcome.id)}"
                        )
                    }
            }
        }
        telemetry.logBootstrap(
            activatedIds = outcomes
                .filterIsInstance<Outcome.Activated>()
                .map { it.id }.take(20),
            skippedByReason = outcomes
                .filterIsInstance<Outcome.Skipped>()
                .groupingBy { it.reason }
                .eachCount(),
            reconciled = revived,
            appVersion = BuildConfig.VERSION_NAME
        )
        outcomes
            }
        } finally {
            _bootstrapSettled.value = true
        }
    }

    /**
     * App-upgrade hook (§11A): first boot on a new version re-evaluates
     * `INCOMPATIBLE` records instead of leaving them declined forever.
     */
    private suspend fun reconcileUpgrades(): Int {
        val current = BuildConfig.VERSION_NAME
        val versionChanged = appVersionStore.get() != current
        var revived = 0
        if (versionChanged) {
            revived = reconciler.reconcile(current)
            if (revived > 0) log("upgrade to $current revived $revived incompatible plugin(s)")
            appVersionStore.set(current)
        }
        // Slice 4 force-sync: on version change (or on an empty index while
        // stored enabled sources exist — a device whose first sweep never
        // landed), seed every legacy id unresolved so the next sweep
        // bypasses the ETag 304 short-circuit and re-reads the index.
        // Reconciliation itself above stays version-change-only.
        val forceSync = versionChanged ||
            (index.getAll().isEmpty() && settingsRepo.getStoredEnabledSources().isNotEmpty())
        if (forceSync) {
            etagStore.setUnresolved(BuiltinSourceIds.LEGACY_ALL)
        }
        return revived
    }

    /**
     * Floor bootstrap for one legacy id (slice 4 generalization of the pilot
     * path): asset manifest → verify → payload asset by engine → persist →
     * runner-build smoke via [buildResumeRunner]. A missing asset is the
     * quiet norm for ids whose wave has not landed yet (see [bootstrap]).
     * The safety guards below are preserved EXACTLY from the pilot path:
     * QUARANTINED/REVOKED/DISABLED records are never re-activated, and a
     * record pointing at a NEWER version than the bundled floor is never
     * moved backwards.
     */
    private suspend fun bootstrapOne(id: String): Outcome {
        val bytes = readAsset("plugins/$id/v1/plugin.json")
            ?: return Outcome.Skipped(id, "asset missing")
        // F4: safety/user-controlled states win over the APK asset — a
        // kill-switch REVOKED, quarantined, or explicitly DISABLED pilot must
        // not be re-activated (and re-enabled) by every process start.
        // No record (first install) still bootstraps.
        index.get(id)?.let { rec ->
            if (rec.status == PluginStatus.QUARANTINED ||
                rec.status == PluginStatus.REVOKED ||
                rec.status == PluginStatus.DISABLED
            ) {
                return Outcome.Skipped(id, "blocked: ${rec.status}")
            }
            // The APK asset is the FLOOR, not the ceiling (found on a 2-device
            // cohort, 2026-10-19): the guard above protects safety states, but an
            // ENABLED record pointing at a NEWER synced version was still
            // overwritten by the bundled v1 on every cold start -- so a remote
            // update silently reverted, and the device churned v2 -> v1 -> v2.
            // Observed as `active=1 prev=2` right after `sync hijala -> Updated`.
            val bundledVersion = bundledAssetVersion(bytes)
            if (bundledVersion != null && rec.activeVersion != null &&
                rec.activeVersion > bundledVersion
            ) {
                return Outcome.Skipped(
                    id,
                    "record v${rec.activeVersion} is newer than bundled v$bundledVersion"
                )
            }
        }
        val baseDir = File(context.filesDir, "plugins")
        // Verify first (signature + compat + schema), then persistVerified
        // with any payload bytes — the same two-step the sync engine uses,
        // so pointer activation only ever follows landed, hash-pinned bytes.
        val valid = when (
            val v = store.verify(
                manifestBytes = bytes,
                trustedKeys = PluginTrust.pinnedKeys(),
                host = PluginTrust.productionCapabilities(BuildConfig.VERSION_NAME),
                // Bundled payloads trust via the APK signature, not trust age.
                enforceFreshness = false
            )
        ) {
            is ManifestResult.Invalid -> return Outcome.Skipped(id, "${v.reason}: ${v.message.take(80)}")
            is ManifestResult.Valid -> v
        }
        val manifest = valid.manifest
        val scriptBytes = if (manifest.engine == SourceEngine.SCRIPT) {
            readAsset("plugins/$id/v1/source.js")
        } else {
            null
        }
        val wasmBytes = if (manifest.engine == SourceEngine.WASM) {
            readAsset("plugins/$id/v1/source.wasm")
        } else {
            null
        }
        val result = store.persistVerified(
            baseDir = baseDir,
            id = id,
            manifest = manifest,
            manifestBytes = bytes,
            origin = PluginOrigin.OFFICIAL,
            scriptBytes = scriptBytes,
            wasmBytes = wasmBytes
        )
        return when (result) {
            is PluginStore.InstallResult.Rejected ->
                Outcome.Skipped(id, "${result.reason}: ${result.message.take(80)}")
            is PluginStore.InstallResult.Installed -> {
                // Smoke = the runner actually builds from the landed payload
                // (descriptor/script/wasm via the factory). No builtin
                // comparison: the floor IS the runner now (slice 4) — note
                // the hijala asset predates the ownership config key, so
                // its descriptor resume does not filter cross-series rows
                // until the asset is re-signed with it (decision record).
                val versionDir = File(
                    PluginStorage.versionDir(baseDir.path, id, manifest.version)
                )
                val runner = buildResumeRunner(manifest, versionDir)
                val scraper = runner.scraperOrNull
                    ?: return Outcome.Skipped(id, "no runner (${runner.failure("runner unavailable")})")
                val plugin = object : SourcePlugin {
                    override val descriptor = result.manifest
                    override val display = registry.pluginFor(id)?.display ?: runnerFactory.remoteDisplay()
                    override val scraper = scraper
                }
                when (val reg = registry.registerVerified(plugin, PluginOrigin.OFFICIAL)) {
                    is SourceRegistry.RegisterOutcome.Refused -> {
                        // Consent-gated (requiresPermission) pilots must never auto-enable:
                        // keep the verified payload staged, keep serving the builtin.
                        // H-1 + Round-3 B-F2: locked flip on the freshest row,
                        // guarded like markEnabled — a safety state
                        // (QUARANTINED/REVOKED) landed by a concurrent sync/
                        // kill lane between persist and this flip is never
                        // overwritten with DISABLED (that would relabel a
                        // revocation as an ordinary consent hold). Fresh
                        // pointers are preserved by copy().
                        store.mutateRecord(id) { current ->
                            if (current == null || current.status in SAFETY_STATUSES) {
                                null
                            } else {
                                current.copy(
                                    status = PluginStatus.DISABLED,
                                    updatedAt = System.currentTimeMillis()
                                )
                            }
                        }
                        Outcome.Skipped(id, reg.reason)
                    }
                    SourceRegistry.RegisterOutcome.Installed -> {
                        markEnabled(id)
                        Outcome.Activated(id, hostsExpanded = false)
                    }
                    is SourceRegistry.RegisterOutcome.Superseded -> {
                        markEnabled(id)
                        Outcome.Activated(id, reg.hostsExpanded)
                    }
                }
            }
        }
    }

    /**
     * Boot payload probe (v9.2.4): what the disk actually holds for a record,
     * so "skipped" is actionable without root/adb file access. Sizes only.
     */
    /** Lenient version read from APK asset bytes (packaging metadata, not trust). */
    private fun bundledAssetVersion(bytes: ByteArray): Int? = runCatching {
        com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(bytes)["version"]?.takeIf { it.isIntegralNumber }?.asInt()
    }.getOrNull()

    private suspend fun payloadProbe(id: String): String {
        val record = index.get(id) ?: return "probe: no-record"
        val version = record.activeVersion
            ?: return "probe: no-active-version status=${record.status}"
        val dir = File(
            PluginStorage.versionDir(File(context.filesDir, "plugins").path, id, version)
        )
        if (!dir.isDirectory) return "probe: v$version dir-missing status=${record.status}"
        val manifest = File(dir, "plugin.json").takeIf { it.isFile }?.length() ?: -1L
        val script = File(dir, "source.js").takeIf { it.isFile }?.length() ?: -1L
        return "probe: v$version status=${record.status} manifest=$manifest script=$script"
    }

    private suspend fun markEnabled(id: String) {
        // v9.2.5 (audit B1): belt-and-braces. Even if a caller reaches here
        // with stale intent, a safety state is never overwritten — losing
        // QUARANTINED/REVOKED would re-admit a payload the app deliberately
        // isolated. H-1: the safety check and the put are now ONE locked step
        // (mutateRecord evaluates the transform on the freshest row under
        // payloadLock), so a quarantine/revocation landing between a caller's
        // read and this flip can no longer be clobbered.
        store.mutateRecord(id) { current ->
            if (current == null || current.status in SAFETY_STATUSES) null
            else current.copy(status = PluginStatus.ENABLED)
        }
    }

    /**
     * Disk-rebuild result: the shared core of boot resume and quarantine
     * reverify. Both re-verify retained bytes (signature + immutability;
     * freshness applies at acquisition, never to stored bytes) and re-pair
     * the runner — neither path writes registry/index here; callers decide
     * registration and status.
     */
    internal sealed interface DiskBuild {
        data class Ready(val plugin: SourcePlugin, val isOverride: Boolean) : DiskBuild
        data object NoRecord : DiskBuild
        data object NoPayload : DiskBuild
        data class Unverified(val reason: String) : DiskBuild
        data class Gated(val reason: String) : DiskBuild

        /** v9.2.4: carries the builder's reason — compile/hash failures were invisible. */
        data class NoRunner(val reason: String) : DiskBuild
    }

    internal suspend fun buildPluginFromDisk(id: String): DiskBuild {
        val record = index.get(id) ?: return DiskBuild.NoRecord
        val version = record.activeVersion ?: return DiskBuild.NoPayload
        val dir = File(
            PluginStorage.versionDir(File(context.filesDir, "plugins").path, id, version)
        )
        // D-10: bounded stored-file read (length pre-check + CappedBytes) —
        // an oversize planted manifest is NoPayload, never buffered whole.
        val bytes = readBoundedOrNull(
            File(dir, "plugin.json"), ManifestParser.MAX_MANIFEST_BYTES.toLong()
        ) ?: return DiskBuild.NoPayload
        val valid = when (
            val v = store.verify(
                manifestBytes = bytes,
                trustedKeys = trustKeys.current(),
                host = PluginTrust.productionCapabilities(BuildConfig.VERSION_NAME),
                enforceFreshness = false
            )
        ) {
            is ManifestResult.Invalid -> return DiskBuild.Unverified("${v.reason}")
            is ManifestResult.Valid -> v
        }
        // D-6: the descriptor must name the record/directory it was read from;
        // the registry keys by descriptor.id, so a mismatch is split-brain.
        if (valid.manifest.id.value != id) {
            return DiskBuild.Unverified("manifest id mismatch")
        }
        // Slice 4: no builtin branch — every engine (descriptor/script/wasm)
        // rebuilds its runner from the verified on-disk payload. Engine
        // changes vs a builtin are consent-holds at SYNC time (syncRemoteUpdate),
        // not a boot-time gate; resume only serves what verification passed.
        // isOverride is now always false: resumeInstalled's DISABLED handling
        // keys off the record-status guard above, not this flag.
        val runner = buildResumeRunner(valid.manifest, dir)
        val scraper = runner.scraperOrNull
            ?: return DiskBuild.NoRunner(runner.failure("runner unavailable"))
        return DiskBuild.Ready(
            object : SourcePlugin {
                override val descriptor = valid.manifest
                // Display only: a builtin's APK bindings still beat the
                // generic remote fallback when one claims the id.
                override val display = registry.pluginFor(id)?.display ?: runnerFactory.remoteDisplay()
                override val scraper = scraper
            },
            isOverride = false
        )
    }

    /**
     * Phase 2B resume (+ Phase 3 new-id runners): re-verify the on-disk active
     * version and re-register it.
     *
     * - Overrides (a builtin claims the id): the resumed runner rebuilds from
     *   the verified payload (slice 4 — no builtin-scraper branch anymore);
     *   QUARANTINED/REVOKED/DISABLED records are never resurrected —
     *   only INSTALLED/ENABLED actives resume (the builtin keeps serving
     *   while a DISABLED override stays opted out).
     * - New ids (no builtin): the registry would otherwise be empty until the
     *   next sync, so INSTALLED/ENABLED/DISABLED records all resume through the
     *   runner factory, preserving the recorded status (a fresh DISABLED stays
     *   DISABLED — visible but opted out).
     */
    private suspend fun resumeInstalled(record: PluginIndexRecord): Outcome {
        val id = record.id
        if (record.status != PluginStatus.INSTALLED &&
            record.status != PluginStatus.ENABLED &&
            record.status != PluginStatus.DISABLED
        ) {
            return Outcome.Skipped(id, "status ${record.status}")
        }
        if (record.activeVersion == null) return Outcome.Skipped(id, "no active")
        if (registry.pluginFor(id) != null && record.status == PluginStatus.DISABLED) {
            // Override path: disabled stays with the builtin (never resurrected).
            return Outcome.Skipped(id, "disabled override")
        }
        // Pre-build posture re-read (guard-order hardening): the snapshot
        // record may already be stale — a sweep can isolate this payload
        // after the boot snapshot (the B1 race). Evaluating the fresh
        // pointer/posture BEFORE any payload handling keeps the safety
        // verdict independent of whether the runner can even build: since
        // the Phase 8 deletion a descriptor-era payload fails closed in
        // buildResumeRunner, and that build failure must never mask the
        // posture skip (previously the only guard sat after the build).
        // The post-build re-read below still covers flips landing DURING
        // the build.
        val freshPre = index.get(id) ?: return Outcome.Skipped(id, "record gone mid-resume")
        if (freshPre.activeVersion != record.activeVersion) {
            return Outcome.Skipped(id, "superseded mid-resume")
        }
        if (freshPre.status !in RESUMABLE_STATUSES) {
            log("boot $id: posture changed to ${freshPre.status} mid-resume — not registering")
            return Outcome.Skipped(id, "posture ${freshPre.status}")
        }
        val built = buildPluginFromDisk(id)
        val plugin: SourcePlugin
        val preserveDisabled: Boolean
        when (built) {
            is DiskBuild.Ready -> {
                plugin = built.plugin
                preserveDisabled = !built.isOverride && record.status == PluginStatus.DISABLED
            }
            is DiskBuild.NoRecord -> return Outcome.Skipped(id, "record gone")
            is DiskBuild.NoPayload -> return Outcome.Skipped(id, "payload missing")
            is DiskBuild.Unverified -> return Outcome.Skipped(id, built.reason)
            is DiskBuild.Gated -> return Outcome.Skipped(id, built.reason)
            is DiskBuild.NoRunner -> return Outcome.Skipped(id, "no runner (${built.reason})")
        }
        // D10: the sweep may have moved this id while we verified — re-read
        // and back off instead of registering stale metadata over fresh state.
        // v9.2.5 (audit B1): the guard checks the POINTER *and* the posture.
        // A pointer-only guard is not enough: quarantine and kill-switch
        // revocation deliberately keep `activeVersion`, so a sweep that
        // isolated this payload mid-resume passed the old check — and the
        // resume then re-registered it and marked it ENABLED, erasing the
        // safety marker. Resume acts only on the statuses it may act on.
        val fresh = index.get(id) ?: return Outcome.Skipped(id, "record gone mid-resume")
        if (fresh.activeVersion != record.activeVersion) {
            return Outcome.Skipped(id, "superseded mid-resume")
        }
        if (fresh.status !in RESUMABLE_STATUSES) {
            log("boot $id: posture changed to ${fresh.status} mid-resume — not registering")
            return Outcome.Skipped(id, "posture ${fresh.status}")
        }
        return when (val reg = registry.registerVerified(plugin, PluginOrigin.OFFICIAL)) {
            is SourceRegistry.RegisterOutcome.Refused -> Outcome.Skipped(id, reg.reason)
            SourceRegistry.RegisterOutcome.Installed -> {
                if (!preserveDisabled) markEnabled(id)
                Outcome.Activated(id, hostsExpanded = false)
            }
            is SourceRegistry.RegisterOutcome.Superseded -> {
                if (!preserveDisabled) markEnabled(id)
                Outcome.Activated(id, reg.hostsExpanded)
            }
        }
    }

    /** Runner rebuild for new ids: descriptor engines pair directly; scripts
     * re-verify their hash against the manifest pin before loading.
     *
     * v9.2.4: returns a typed outcome carrying the failure reason (hash
     * mismatch, compile error, unsupported engine) instead of a bare null —
     * "no runner" used to collapse every cause into the same invisible skip. */
    private sealed interface RunnerBuild {
        data class Ok(val scraper: com.exapps.mangaworld.core.data.remote.scraper.MangaScraper) : RunnerBuild
        data class Failed(val reason: String) : RunnerBuild

        /** Null-safe accessor used at the call sites. */
        val scraperOrNull: com.exapps.mangaworld.core.data.remote.scraper.MangaScraper?
            get() = (this as? Ok)?.scraper

        fun failure(fallback: String): String = (this as? Failed)?.reason ?: fallback
    }

    private fun buildResumeRunner(
        manifest: PluginManifest,
        dir: File
    ): RunnerBuild = when (manifest.engine) {
        // Descriptor engines deleted at Phase 8 (all ids serve wasm guests);
        // a stored descriptor payload fails closed here and the row stays
        // visible via its index record until sync installs the wasm version.
        SourceEngine.MADARA, SourceEngine.MANGAREADER ->
            RunnerBuild.Failed("descriptor engine removed ${manifest.engine.serialName}")
        // SCRIPT declined at 10.0.0 (Rhino removed): a stored script payload
        // on a downgraded-then-upgraded device fails closed here; the row
        // stays visible via its index record and sync will not re-drive it
        // (capability gate rejects script manifests on verify).
        SourceEngine.SCRIPT -> RunnerBuild.Failed("script engine removed")
        // Train A slice 2: wasm resume mirrors the script branch over
        // `source.wasm` (hash re-verified against the manifest pin at load).
        SourceEngine.WASM -> {
            // D-10: bounded read at the wasm cap before the hash pin applies.
            val wasm = readBoundedOrNull(
                File(dir, "source.wasm"),
                com.exapps.mangaworld.core.source.wasm.WasmContract.WASM_MAX_BYTES.toLong()
            ) ?: return RunnerBuild.Failed("source.wasm missing")
            when (val built = runnerFactory.createWasm(manifest, wasm)) {
                null -> RunnerBuild.Failed("wrong engine ${manifest.engine.serialName}")
                else -> built.fold(
                    onSuccess = { RunnerBuild.Ok(it) },
                    onFailure = { RunnerBuild.Failed("wasm build: ${it.message?.take(100)}") }
                )
            }
        }
        else -> RunnerBuild.Failed("no runner for ${manifest.engine.serialName}")
    }

    private fun readAsset(path: String): ByteArray? = runCatching {
        // D-10: APK assets are developer-trusted, but still stream through
        // the bounded reader at the largest legitimate payload cap (script /
        // wasm 512 KiB; manifests are far smaller) instead of buffering whole.
        context.assets.open(path).use {
            CappedBytes.read(
                it,
                com.exapps.mangaworld.core.source.wasm.WasmContract.WASM_MAX_BYTES.toLong()
            )
        }
    }.getOrNull().also {
        if (it == null) log("bundled asset missing: $path")
    }

    /** Length pre-check + streaming capped read; null on absent/oversize/error. */
    private fun readBoundedOrNull(file: File, capBytes: Long): ByteArray? {
        if (!file.isFile || file.length() > capBytes) return null
        return runCatching {
            file.inputStream().use { CappedBytes.read(it, capBytes) }
        }.getOrNull()
    }

    companion object {
        private const val TAG = "BundledPlugins"
        val PILOT_IDS = listOf("hijala", "lavascans")

        /** Statuses boot resume may register + re-label (v9.2.5 audit B1). */
        private val RESUMABLE_STATUSES = setOf(
            PluginStatus.INSTALLED, PluginStatus.ENABLED, PluginStatus.DISABLED
        )

        /** Never rewritten by resume; a payload isolated here stays isolated. */
        private val SAFETY_STATUSES = setOf(
            PluginStatus.QUARANTINED, PluginStatus.REVOKED
        )
    }
}
