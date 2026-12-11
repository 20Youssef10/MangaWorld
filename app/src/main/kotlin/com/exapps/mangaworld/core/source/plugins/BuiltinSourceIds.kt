package com.exapps.mangaworld.core.source.plugins

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onStart

/**
 * Phase 2-remaining: the shipped source set as pure data.
 *
 * Replaces `MangaSource.entries` for every non-UI need (defaults, guards, sync
 * filters). UI display (names/logos) goes through [SourceUiMapper]; networking
 * through descriptors + [com.exapps.mangaworld.domain.model.SourceDomainOverrides].
 * Remote Phase-2B sources extend the *registry*, never this list.
 *
 * Train A slice 4: [ALL] is FROZEN FOREVER as the legacy-known set — the ids
 * that shipped in the APK at the Wave-0 cut. It is no longer "the set shipped
 * in the APK"; after cutover the APK builtins go away but these literals stay,
 * because stored rows (favourites/history/downloads/cache) written under them
 * must keep resolving as known-online (see [isKnownOnline]). Defaults seeding
 * (`enabledSources` unset fallback = [ALL]) also stays: a fresh install's
 * stored set must name the legacy ids its rows will carry. Never add/remove/
 * rename a literal here; new sources arrive via registry/index only.
 */
object BuiltinSourceIds {

    val ALL: Set<String> = setOf(
        "olympus", "azora", "starz", "mangasid", "meshmanga",
        "asq3", "lekmanga", "lekmangaonline", "likemanga", "linkmanga",
        "mangaleko", "mangalionz", "areascans", "hijala", "lavascans",
        "stellarsaber", "procomic"
    )

    /** The frozen legacy-known set ([ALL] under its slice-4 name). */
    val LEGACY_ALL: Set<String> get() = ALL

    /** Sources from the v4.0.0 wave (shown on the Sources grid; originals above them are not). */
    val NEW: Set<String> = setOf(
        "asq3", "lekmanga", "lekmangaonline", "likemanga", "linkmanga",
        "mangaleko", "mangalionz", "areascans", "hijala", "lavascans",
        "stellarsaber", "procomic"
    )

    /** Local/imported rows are not online sources (navigation, workers, solver guards). */
    fun isLocal(id: String): Boolean = id == "imported" || id == "local"

    /** Shipped online source (dead/removed ids like rockmanga return false). */
    fun isBuiltin(id: String): Boolean = id in ALL

    /** Selectable online source id (builtin set; registry is authoritative at runtime). */
    fun isKnown(id: String): Boolean = isBuiltin(id)

    /**
     * Stored-row validity (slice 4): a row's source is known-online when it is
     * in the frozen legacy set — even with no runner right now (mid-cutover a
     * legacy row must not vanish because its builtin was deleted) — or in the
     * caller-supplied live set (registry ∪ index snapshot, see
     * [knownOnlineIds]). Removed ids (rockmanga) are in neither and stay
     * hidden, exactly as before. Local/imported ids are never online-known
     * unless a caller deliberately includes them (none do).
     */
    fun isKnownOnline(id: String, knownIds: Set<String>): Boolean =
        id in ALL || id in knownIds

    /** One-shot known-online snapshot: legacy ∪ registry ∪ index (slice 4). */
    suspend fun knownOnlineIds(registry: SourceRegistry, index: PluginIndexStore): Set<String> =
        ALL + registry.allDescriptors().map { it.id.value } + index.getAll().map { it.id }

    /**
     * Live known-online stream for `Flow` validity filters: re-snapshots on
     * registry revision changes and on every committed index write (the same
     * two triggers [SourceUiMapper] observes). Initial emission always fires
     * (index `changes` is `emptyFlow()` on fakes, hence `onStart`).
     */
    fun knownOnlineIdsFlow(registry: SourceRegistry, index: PluginIndexStore): Flow<Set<String>> =
        combine(registry.revision, index.changes.onStart { emit(Unit) }) { _, _ ->
            knownOnlineIds(registry, index)
        }.distinctUntilChanged()
}
