package com.exapps.mangaworld.core.source.sync

import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginKillSwitch
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import com.exapps.mangaworld.core.source.plugins.PluginStore
import com.exapps.mangaworld.core.source.plugins.SourceEngine
import com.exapps.mangaworld.core.source.plugins.SourceRegistry

/**
 * Kill-switch application extracted from PluginSyncEngine (behaviour-preserving):
 * revocations, guarded status flips and engine kills, serialised by PluginStore's
 * payload lock inside `mutateRecord`. `log` is passed per call so the engine's
 * test-replaceable log sink keeps working.
 */
internal class PluginKillSwitchApplier(
    private val indexStore: PluginIndexStore,
    private val registry: SourceRegistry,
    private val pluginStore: PluginStore
) {

    // ─── Kill-switch application ────────────────────────────────────────────

    suspend fun applyKillSwitch(policy: PluginKillSwitch.Policy, log: (String) -> Unit): List<String> {
        val applied = mutableListOf<String>()
        for (rev in policy.revoked) {
            val record = indexStore.get(rev.id) ?: continue
            val active = record.activeVersion ?: continue
            if (rev.version != null && rev.version != active) continue
            // Remote/custom installs are removed from every serving map and
            // marked REVOKED; there is no per-source RC kill-switch to fall
            // back on (removed in the 10.0.0 cutover). H-1: the version check
            // is re-evaluated on the freshest row inside the payload lock, so
            // a concurrent persist cannot be resurrected by this flip (or
            // vice versa).
            registry.removeAll(rev.id)
            // Round-3 B-F5: count only a transform that actually applied —
            // mutateRecord returns the current row on decline, so an
            // already-REVOKED record must not recount as newly applied.
            var revokedApplied = false
            pluginStore.mutateRecord(rev.id) { current ->
                val freshActive = current?.activeVersion
                if (current != null && freshActive != null &&
                    (rev.version == null || rev.version == freshActive)
                ) {
                    revokedApplied = current.status != PluginStatus.REVOKED
                    current.copy(status = PluginStatus.REVOKED)
                } else {
                    null
                }
            }
            if (revokedApplied) {
                applied += rev.id
                log("kill-switch revoked ${rev.id} (was v$active)")
            }
        }
        if (policy.disableAllCustoms) {
            for (record in indexStore.getAll()) {
                if (record.origin == PluginOrigin.OFFICIAL) continue
                if (registry.unregisterRemote(record.id)) {
                    // Round-3 B-F2/F5: guarded flip — never overwrite a
                    // safety state (REVOKED/QUARANTINED) a concurrent lane
                    // landed after the snapshot above — and count only
                    // when the transform actually applied.
                    if (flipStatusGuarded(record.id, PluginStatus.DISABLED)) {
                        applied += "${record.id} (customs off)"
                    }
                }
            }
        }
        return applied
    }

    /**
     * Round-3 B-F2: guarded status flip for this engine's lanes.
     * Declines on safety states (QUARANTINED/REVOKED) evaluated on the
     * freshest row inside the payload lock — a disable/enable flip must
     * never relabel a kill-switch revocation or a health quarantine
     * landed after the caller's snapshot. Fresh pointers are preserved
     * by copy(). Returns true only when the transform applied (B-F5:
     * mutateRecord returns the current row on decline, so the return
     * value alone cannot distinguish applied from declined).
     * Health quarantine is the one exception with its own rule
     * (decline REVOKED only) and lives in SourceHealthMonitor.
     */
    internal suspend fun flipStatusGuarded(id: String, status: PluginStatus): Boolean {
        var applied = false
        pluginStore.mutateRecord(id) { current ->
            if (current != null && current.status !in SAFETY_STATUSES) {
                applied = true
                current.copy(status = status, updatedAt = System.currentTimeMillis())
            } else {
                null
            }
        }
        return applied
    }

    /**
     * Engine-level kill-switch on ACTIVES (F-review: the candidate gate in
     * `syncEntry` never sees UpToDate records). Any served remote payload whose
     * manifest engine is disabled is unregistered and marked REVOKED — the same
     * removal primitives as revocation. Payloads with no index record are
     * untouched: there is no per-source Remote Config kill-switch any more
     * (removed in the 10.0.0 cutover), so that path stays an app release.
     */
    suspend fun enforceEngineKills(policy: PluginKillSwitch.Policy, log: (String) -> Unit): List<String> {
        if (policy.disabledEngines.isEmpty()) return emptyList()
        val applied = mutableListOf<String>()
        for (record in indexStore.getAll()) {
            if (record.activeVersion == null) continue
            if (record.status != PluginStatus.ENABLED && record.status != PluginStatus.INSTALLED) continue
            val engine = record.manifestJson?.let(::parseManifestEngine) ?: continue
            if (engine !in policy.disabledEngines) continue
            registry.removeAll(record.id)
            // H-1: status + engine re-validated on the freshest row, locked.
            // B-F5: count via the transform flag, not the returned row.
            var engineKillApplied = false
            pluginStore.mutateRecord(record.id) { current ->
                val freshEngine = current?.manifestJson?.let(::parseManifestEngine)
                if (current != null &&
                    (current.status == PluginStatus.ENABLED ||
                        current.status == PluginStatus.INSTALLED) &&
                    freshEngine != null && freshEngine in policy.disabledEngines
                ) {
                    engineKillApplied = true
                    current.copy(status = PluginStatus.REVOKED)
                } else {
                    null
                }
            }
            if (engineKillApplied) {
                applied += "${record.id} (engine ${engine.serialName})"
                log("kill-switch disabled engine ${engine.serialName}: revoked ${record.id} (was v${record.activeVersion})")
            }
        }
        return applied
    }

    /** Lenient engine read for enforcement (bytes were verified at install). */
    private fun parseManifestEngine(manifestJson: String): SourceEngine? = runCatching {
        jsonMapper.readTree(manifestJson).get("engine")
            ?.takeIf { it.isTextual }?.asText()
            ?.let { SourceEngine.fromSerialName(it) }
    }.getOrNull()

    private val jsonMapper = com.fasterxml.jackson.databind.ObjectMapper()

    companion object {
        /** Round-3 B-F2: statuses flipStatusGuarded never overwrites. */
        private val SAFETY_STATUSES = setOf(PluginStatus.QUARANTINED, PluginStatus.REVOKED)
    }
}
