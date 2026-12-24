package com.exapps.mangaworld.core.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.exapps.mangaworld.core.data.local.catchCorruptionToEmpty
import com.exapps.mangaworld.domain.model.MangaCollection
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.collectionsDataStore by preferencesDataStore(name = "manga_collections")

@Singleton
class CollectionManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.collectionsDataStore
    private val collectionsKey = stringPreferencesKey("collections")

    // M-11: uniform corruption policy — same operator as AppPreferences.
    private val safeData = dataStore.data.catchCorruptionToEmpty("CollectionManager")

    val collections: Flow<List<MangaCollection>> = safeData.map { prefs ->
        val json = prefs[collectionsKey] ?: "[]"
        parseCollections(json)
    }

    /**
     * DB-14 (Slice A2): bounded at [MAX_COLLECTIONS] — returns null (writing
     * nothing) at the cap instead of growing the stored JSON unboundedly.
     * Callers that discard the result (CollectionsViewModel) keep compiling;
     * surfacing R.string.collections_limit_reached needs a message slot in
     * that ViewModel (frontend slice), so at-cap creation is a silent no-op
     * until then — the cap itself is the audit's bounded-growth fix.
     */
    suspend fun createCollection(name: String, description: String = ""): MangaCollection? {
        val collection = MangaCollection(
            id = generateId(),
            name = name,
            description = description
        )
        var added = false
        dataStore.edit { prefs ->
            val collections = parseCollections(prefs[collectionsKey] ?: "[]").toMutableList()
            if (collections.size < MAX_COLLECTIONS) {
                collections.add(collection)
                prefs[collectionsKey] = collectionsToJson(collections)
                added = true
            }
        }
        return collection.takeIf { added }
    }

    suspend fun updateCollection(id: String, name: String? = null, description: String? = null, isPublic: Boolean? = null) {
        dataStore.edit { prefs ->
            val collections = parseCollections(prefs[collectionsKey] ?: "[]").toMutableList()
            val index = collections.indexOfFirst { it.id == id }
            if (index >= 0) {
                val existing = collections[index]
                collections[index] = existing.copy(
                    name = name ?: existing.name,
                    description = description ?: existing.description,
                    isPublic = isPublic ?: existing.isPublic,
                    updatedAt = System.currentTimeMillis()
                )
                prefs[collectionsKey] = collectionsToJson(collections)
            }
        }
    }

    suspend fun deleteCollection(id: String) {
        dataStore.edit { prefs ->
            val collections = parseCollections(prefs[collectionsKey] ?: "[]").toMutableList()
            collections.removeAll { it.id == id }
            prefs[collectionsKey] = collectionsToJson(collections)
        }
    }

    suspend fun addMangaToCollection(collectionId: String, mangaId: String) {
        dataStore.edit { prefs ->
            val collections = parseCollections(prefs[collectionsKey] ?: "[]").toMutableList()
            val index = collections.indexOfFirst { it.id == collectionId }
            if (index >= 0) {
                val existing = collections[index]
                if (mangaId !in existing.mangaIds) {
                    collections[index] = existing.copy(
                        mangaIds = existing.mangaIds + mangaId,
                        updatedAt = System.currentTimeMillis()
                    )
                    prefs[collectionsKey] = collectionsToJson(collections)
                }
            }
        }
    }

    suspend fun removeMangaFromCollection(collectionId: String, mangaId: String) {
        dataStore.edit { prefs ->
            val collections = parseCollections(prefs[collectionsKey] ?: "[]").toMutableList()
            val index = collections.indexOfFirst { it.id == collectionId }
            if (index >= 0) {
                val existing = collections[index]
                collections[index] = existing.copy(
                    mangaIds = existing.mangaIds.filter { it != mangaId },
                    updatedAt = System.currentTimeMillis()
                )
                prefs[collectionsKey] = collectionsToJson(collections)
            }
        }
    }

    suspend fun getCollectionsForManga(mangaId: String): List<MangaCollection> {
        return collections.first().filter { mangaId in it.mangaIds }
    }

    /** BK-1: full snapshot for local backup export. */
    suspend fun snapshot(): List<MangaCollection> = collections.first()

    /**
     * BK-1: restore a backup snapshot. Newest-wins per collection id so an
     * old backup cannot clobber newer on-device edits.
     */
    suspend fun restoreCollections(incoming: List<MangaCollection>) {
        if (incoming.isEmpty()) return
        dataStore.edit { prefs ->
            prefs[collectionsKey] = collectionsToJson(
                mergeCollections(parseCollections(prefs[collectionsKey] ?: "[]"), incoming)
            )
        }
    }

    /**
     * Pure newest-wins union (existing order kept, new ids appended).
     * Internal for unit tests — the DataStore wrapper above is untestable on JVM.
     */
    internal fun mergeCollections(
        existing: List<MangaCollection>,
        incoming: List<MangaCollection>
    ): List<MangaCollection> {
        val byId = existing.associateBy { it.id }.toMutableMap()
        incoming.forEach { inc ->
            val cur = byId[inc.id]
            if (cur == null || inc.updatedAt >= cur.updatedAt) byId[inc.id] = inc
        }
        val existingIds = existing.map { it.id }.toSet()
        // DB-14 (Slice A2): restore merges honour the same cap as creation
        // (existing order kept first, so truncation drops the newest tail).
        return (existing.mapNotNull { byId[it.id] } +
            incoming.filter { it.id !in existingIds }.mapNotNull { byId[it.id] })
            .take(MAX_COLLECTIONS)
    }

    companion object {
        /** DB-14: hard cap on stored collections (bounded DataStore JSON). */
        const val MAX_COLLECTIONS = 500
    }

    private fun generateId(): String {
        return "col_${UUID.randomUUID().toString().take(8)}"
    }

    private fun parseCollections(json: String): List<MangaCollection> {
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.getJSONObject(i)
                val mangaIdsArr = obj.optJSONArray("mangaIds")
                val mangaIds = if (mangaIdsArr != null) {
                    (0 until mangaIdsArr.length()).map { j -> mangaIdsArr.getString(j) }
                } else {
                    emptyList()
                }
                MangaCollection(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    description = obj.optString("description", ""),
                    mangaIds = mangaIds,
                    isPublic = obj.optBoolean("isPublic", false),
                    createdAt = obj.optLong("createdAt", 0L),
                    updatedAt = obj.optLong("updatedAt", 0L)
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun collectionsToJson(collections: List<MangaCollection>): String {
        val arr = JSONArray()
        collections.forEach { col ->
            val obj = JSONObject().apply {
                put("id", col.id)
                put("name", col.name)
                put("description", col.description)
                put("mangaIds", JSONArray(col.mangaIds))
                put("isPublic", col.isPublic)
                put("createdAt", col.createdAt)
                put("updatedAt", col.updatedAt)
            }
            arr.put(obj)
        }
        return arr.toString()
    }
}
