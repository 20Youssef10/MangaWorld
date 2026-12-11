package com.exapps.mangaworld.core.source

import com.exapps.mangaworld.core.source.plugins.BuiltinSourceIds
import com.exapps.mangaworld.core.source.plugins.PluginIndexRecord
import com.exapps.mangaworld.core.source.plugins.PluginIndexStore
import com.exapps.mangaworld.core.source.plugins.PluginOrigin
import com.exapps.mangaworld.core.source.plugins.PluginStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Train A slice 4 (Wave-0): known-online semantics for stored-row validity.
 * A row's source is known when it is in the frozen legacy set (even with no
 * runner right now — rows must survive runner absence, e.g. mid-cutover),
 * or when the live registry/index knows it (installed remote). Removed ids
 * (rockmanga) stay unknown everywhere.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BuiltinKnownIdsTest {

    private class FakeIndex(
        val records: MutableList<PluginIndexRecord> = mutableListOf()
    ) : PluginIndexStore {
        override suspend fun get(id: String) = records.firstOrNull { it.id == id }
        override suspend fun getAll() = records.toList()
        override suspend fun put(record: PluginIndexRecord) {
            records.removeAll { it.id == record.id }
            records += record
        }
        override suspend fun remove(id: String): Boolean = records.removeAll { it.id == id }
    }

    private fun record(id: String, status: PluginStatus = PluginStatus.ENABLED) =
        PluginIndexRecord(
            id = id,
            activeVersion = 1,
            previousVersion = null,
            origin = PluginOrigin.OFFICIAL,
            status = status,
            manifestJson = "{}"
        )

    @Test
    fun legacyIdIsKnownWithNoRunnerAndNoExtras() {
        assertTrue(BuiltinSourceIds.isKnownOnline("hijala", emptySet()))
        assertTrue(BuiltinSourceIds.isKnownOnline("azora", emptySet()))
        assertTrue(BuiltinSourceIds.isKnownOnline("stellarsaber", emptySet()))
    }

    @Test
    fun installedRemoteIdIsKnownViaExtras() {
        assertTrue(BuiltinSourceIds.isKnownOnline("manonga", setOf("manonga")))
        assertFalse(BuiltinSourceIds.isKnownOnline("manonga", emptySet()))
    }

    @Test
    fun removedIdStaysUnknown() {
        assertFalse(BuiltinSourceIds.isKnownOnline("rockmanga", emptySet()))
        assertFalse(BuiltinSourceIds.isKnownOnline("rockmanga", setOf("manonga")))
        assertFalse(BuiltinSourceIds.isKnownOnline("never-existed", BuiltinSourceIds.ALL))
    }

    @Test
    fun knownOnlineIdsUnionsLegacyRegistryAndIndex() = runTest {
        val registry = SourceUiTestFixtures.registry("hijala", "manonga")
        val index = FakeIndex(mutableListOf(record("heldone"), record("manonga")))
        val known = BuiltinSourceIds.knownOnlineIds(registry, index)
        assertTrue("legacy hijala", "hijala" in known)
        assertTrue("registry manonga", "manonga" in known)
        assertTrue("index-only heldone", "heldone" in known)
        assertTrue("legacy azora (no runner needed)", "azora" in known)
        assertFalse("rockmanga must stay unknown", "rockmanga" in known)
    }

    @Test
    fun knownOnlineIdsFlowEmitsInitialSnapshot() = runTest {
        val registry = SourceUiTestFixtures.registry("manonga")
        val index = FakeIndex(mutableListOf(record("heldone")))
        val first = BuiltinSourceIds.knownOnlineIdsFlow(registry, index).first()
        assertTrue("manonga" in first)
        assertTrue("heldone" in first)
        assertTrue("azora" in first)
        assertFalse("rockmanga" in first)
    }

    @Test
    fun legacyAllIsFrozenAndAliased() {
        // The frozen literal set: cutover waves must not rename/reorder these.
        assertEquals(BuiltinSourceIds.ALL, BuiltinSourceIds.LEGACY_ALL)
        assertEquals(
            setOf(
                "olympus", "azora", "starz", "mangasid", "meshmanga",
                "asq3", "lekmanga", "lekmangaonline", "likemanga", "linkmanga",
                "mangaleko", "mangalionz", "areascans", "hijala", "lavascans",
                "stellarsaber", "procomic"
            ),
            BuiltinSourceIds.LEGACY_ALL
        )
    }

    @Test
    fun isLocalUnchangedByKnownOnlineSemantics() {
        assertTrue(BuiltinSourceIds.isLocal("imported"))
        assertTrue(BuiltinSourceIds.isLocal("local"))
        assertFalse(BuiltinSourceIds.isLocal("azora"))
        // Local ids are never "known online" via extras confusion.
        assertFalse(BuiltinSourceIds.isKnownOnline("imported", emptySet()))
    }
}
