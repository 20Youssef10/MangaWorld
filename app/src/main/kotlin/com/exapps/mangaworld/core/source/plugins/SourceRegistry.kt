package com.exapps.mangaworld.core.source.plugins

import com.exapps.mangaworld.core.data.remote.scraper.MangaScraper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runtime registry: the source-of-truth for "what sources exist and how to
 * scrape them" (10.0.0 cutover: builtins deregistered — see below).
 *
 * One active map fed by [registerVerified]: verified OFFICIAL payloads are
 * the only serving registrations in production. The constructor's plugin
 * map seeds the active map (production: empty — `SourcePluginModule`'s
 * `@Binds` lines were removed at deregistration, so no APK builtin ever
 * seeds it; tests seed fake plugins through the same parameter). Seeded
 * entries double as the restore target for [clearOverride]/[removeAll]
 * (the former "builtin resumes" semantics, retained for test fakes and
 * structurally inert in production where nothing is seeded).
 *
 * Shadowing rules:
 * - CUSTOM/LOCAL origins can only add NEW ids (refused when an active
 *   registration already serves the id).
 * - Verified OFFICIAL payloads supersede whatever serves the id. Host-set
 *   expansion is reported for the UI notice; contraction stays silent.
 *
 * Thread-safe: readers (scraper IO threads, Coil, workers) share it freely.
 *
 * Registration is observable (v9.2.3): every membership change bumps
 * [revision]. Consumers that snapshot the source list (UI rows, badges) read
 * that flow instead of polling a mutable map, so a row can no longer depend on
 * WHEN a screen happened to build its list relative to boot resume / sync /
 * approval. Before this, a source registered after a screen's first read stayed
 * invisible until something forced a re-read (the "tap refresh N times"
 * report).
 */
/**
 * A scraper owning a releasable native/module resource (WAMR guest
 * module). The registry closes it when the registration is displaced
 * (supersede/remove/clear) so `destroyModule` actually fires on runner
 * swap (OVER-08) instead of leaking one parsed module per swap.
 */
interface RunnerCloser {
    fun closeRunner()
}

@Singleton
class SourceRegistry @Inject constructor(
    builtins: Map<String, @JvmSuppressWildcards SourcePlugin>
) {
    /** Seeded-at-construction plugins (empty in production post-deregistration). */
    private val seededBuiltins: Map<String, SourcePlugin> = builtins.toMap()
    private val active = ConcurrentHashMap<String, SourcePlugin>().apply {
        putAll(seededBuiltins)
    }

    /** Ids whose active registration arrived via the OFFICIAL verified path
     * (the former verifiedOverrides key set, retained only so the custom/
     * local shadow rules keep their exact pre-unification semantics). */
    private val verifiedIds = ConcurrentHashMap.newKeySet<String>()

    private val _revision = MutableStateFlow(0L)

    /** Monotonic membership counter; a new value means the id set changed. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun mutated() {
        _revision.update { it + 1 }
    }

    /**
     * Releases a displaced registration's runner resources. Never closes
     * the seeded plugin for [id] — a seeded instance stays restorable via
     * [clearOverride]. Close failures are swallowed: displacement must
     * never fail because teardown hiccuped.
     */
    private fun closeDisplaced(id: String, previous: SourcePlugin?) {
        if (previous == null || previous === seededBuiltins[id]) return
        try {
            (previous.scraper as? RunnerCloser)?.closeRunner()
        } catch (_: Exception) {
            // Teardown best-effort only.
        }
    }

    sealed interface RegisterOutcome {
        /** Installed fresh (nothing served the id before). */
        data object Installed : RegisterOutcome

        /** Superseded the previous serving registration; [hostsExpanded] drives the notice. */
        data class Superseded(val hostsExpanded: Boolean) : RegisterOutcome

        /** Refused: custom/local shadowing, or verified-path collision. */
        data class Refused(val reason: String) : RegisterOutcome
    }

    /** All currently serving plugins. */
    fun all(): List<SourcePlugin> = active.values.toList()

    /** All known descriptors (UI lists, settings, diagnostics). */
    fun allDescriptors(): List<PluginManifest> = all().map { it.descriptor }

    fun pluginFor(id: String): SourcePlugin? = active[id]

    /**
     * Seeded-builtin ownership test. Production-seeded set is empty after
     * deregistration, so this is false for every id in the shipped app; test
     * fixtures that seed fake builtins keep the old semantics. (The frozen
     * legacy-known set for stored-row validity is
     * [BuiltinSourceIds.isBuiltin] — a different question, unchanged.)
     */
    fun isBuiltin(id: String): Boolean = seededBuiltins.containsKey(id)

    /**
     * Restores the seeded plugin for [id] (or removes the registration when
     * nothing is seeded). Kill/health paths must clear the serving entry —
     * leaving it registered would leak a revoked/quarantined runner.
     * Returns true when a non-seeded registration was displaced.
     */
    fun removeAll(id: String): Boolean {
        val current = active[id] ?: return false
        if (current === seededBuiltins[id]) return false
        val seeded = seededBuiltins[id]
        if (seeded != null) active[id] = seeded else active.remove(id)
        verifiedIds.remove(id)
        mutated()
        closeDisplaced(id, current)
        return true
    }

    fun descriptorFor(id: String): PluginManifest? = pluginFor(id)?.descriptor

    fun scraperFor(id: String): MangaScraper? = pluginFor(id)?.scraper

    /** Snapshot for callers that still take a plain map (paging, diagnostics). */
    fun scraperMap(): Map<String, MangaScraper> =
        all().associate { it.descriptor.id.value to it.scraper }

    fun isKnown(id: String): Boolean = pluginFor(id) != null

    /**
     * True when [id] currently serves a registration that superseded the
     * seeded builtin (in production, where nothing is seeded: any active
     * registration counts as overridden/remote-served).
     */
    fun isOverridden(id: String): Boolean {
        val current = active[id] ?: return false
        return current !== seededBuiltins[id]
    }

    /** Removes a non-seeded registration (customs-off kill path). */
    fun unregisterRemote(id: String): Boolean {
        val current = active[id] ?: return false
        if (current === seededBuiltins[id]) return false
        active.remove(id)
        verifiedIds.remove(id)
        mutated()
        closeDisplaced(id, current)
        return true
    }

    /**
     * Verified-install path: only OFFICIAL payloads may supersede a serving
     * registration; CUSTOM/LOCAL can only add *new* ids. The payload MUST
     * already be verified (signature + schema + smoke) — this moves
     * pointers, never trust.
     */
    fun registerVerified(plugin: SourcePlugin, origin: PluginOrigin): RegisterOutcome {
        val id = plugin.descriptor.id.value
        if (origin != PluginOrigin.OFFICIAL) {
            if (seededBuiltins.containsKey(id) || id in verifiedIds) {
                return RegisterOutcome.Refused("custom/local must not shadow $id")
            }
            val added = active.putIfAbsent(id, plugin) == null
            if (added) mutated()
            return RegisterOutcome.Installed
        }
        val previous = active[id]
        val expanded = previous != null && hostsExpanded(previous.descriptor, plugin.descriptor)
        active[id] = plugin
        verifiedIds += id
        mutated()
        if (previous !== plugin) closeDisplaced(id, previous)
        return if (previous == null) {
            RegisterOutcome.Installed
        } else {
            RegisterOutcome.Superseded(expanded)
        }
    }

    /**
     * Removes the override registration for [id], restoring the seeded
     * plugin when one exists (rollback-to-previous-serving semantics).
     */
    fun clearOverride(id: String): Boolean {
        val current = active[id] ?: return false
        if (current === seededBuiltins[id]) return false
        val seeded = seededBuiltins[id]
        if (seeded != null) active[id] = seeded else active.remove(id)
        verifiedIds.remove(id)
        mutated()
        closeDisplaced(id, current)
        return true
    }

    companion object {
        /** Host-set expansion (plan §8.9): growth surfaces a notice, contraction is silent. */
        fun hostsExpanded(old: PluginManifest, new: PluginManifest): Boolean =
            (new.effectiveHosts - old.effectiveHosts).isNotEmpty()

        /**
         * Consent gate (plan §8.9–10): permission-gated and non-official arrivals always
         * require explicit opt-in; official updates retain state after checks pass.
         */
        fun needsConsent(plugin: SourcePlugin, origin: PluginOrigin): Boolean =
            plugin.descriptor.requiresPermission || origin != PluginOrigin.OFFICIAL
    }
}
