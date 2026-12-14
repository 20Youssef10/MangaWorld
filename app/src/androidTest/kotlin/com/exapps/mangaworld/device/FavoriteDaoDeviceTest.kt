package com.exapps.mangaworld.device

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.entity.FavoriteEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device Room invariant checks (Firebase Test Lab): the favourites
 * soft-delete contract — `removeFavorite` flips `isFavorite`, never deletes
 * the row — must hold against real SQLite, not just the JVM.
 */
@RunWith(AndroidJUnit4::class)
class FavoriteDaoDeviceTest {

    private lateinit var db: MangaDatabase

    @Before
    fun openDb() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MangaDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun closeDb() {
        db.close()
    }

    @Test
    fun insert_isVisibleInFavorites() = runTest {
        val dao = db.favoriteDao()
        dao.insert(
            FavoriteEntity(
                mangaId = "azora_solo",
                slug = "solo-leveling",
                title = "Solo Leveling",
                coverUrl = "",
                sourceId = "azora"
            )
        )
        val all = dao.getFavoritesList()
        assertEquals(1, all.size)
        assertEquals("azora_solo", all.first().mangaId)
    }

    // C-F5: the notification-action writer must never REPLACE an existing
    // library row with defaults. insertIfAbsent preserves every existing
    // field; setFavoriteIfExisting re-favourites a soft-deleted row while
    // preserving progress counters and reading status.
    @Test
    fun insertIfAbsent_preservesExistingRowAndSetFavoriteKeepsCounters() = runTest {
        val dao = db.favoriteDao()
        dao.insert(
            FavoriteEntity(
                mangaId = "azora_existing",
                slug = "existing",
                title = "Existing Title",
                coverUrl = "https://example.com/cover.jpg",
                sourceId = "azora",
                addedAt = 111L,
                readChapters = 7,
                totalChapters = 99,
                readingStatus = "reading",
                isFavorite = false
            )
        )
        // Notification-style defaults for the same mangaId: ignored.
        dao.insertIfAbsent(
            FavoriteEntity(
                mangaId = "azora_existing",
                slug = "azora_existing",
                title = "azora_existing",
                coverUrl = "",
                sourceId = "azora",
                addedAt = 222L
            )
        )
        val row = dao.getById("azora_existing")!!
        assertEquals("Existing Title", row.title)
        assertEquals(111L, row.addedAt)
        assertEquals(7, row.readChapters)
        assertEquals(99, row.totalChapters)
        assertEquals("reading", row.readingStatus)
        assertEquals(false, row.isFavorite)

        // Re-favourite touches only isFavorite/addedAt.
        assertEquals(1, dao.setFavoriteIfExisting("azora_existing", 333L))
        val refavoured = dao.getById("azora_existing")!!
        assertEquals(true, refavoured.isFavorite)
        assertEquals(333L, refavoured.addedAt)
        assertEquals(7, refavoured.readChapters)
        assertEquals(99, refavoured.totalChapters)
        assertEquals("reading", refavoured.readingStatus)
    }

    @Test
    fun softRemove_hidesButKeepsRow() = runTest {
        val dao = db.favoriteDao()
        dao.insert(
            FavoriteEntity(
                mangaId = "olympus_solo",
                slug = "solo",
                title = "Solo",
                coverUrl = "",
                sourceId = "olympus"
            )
        )
        dao.setFavorite("olympus_solo", false, System.currentTimeMillis())
        // Hidden from the favourites list...
        assertTrue(dao.getFavoritesList().none { it.mangaId == "olympus_solo" })
        // ...but the row (and its reading progress) survives.
        assertTrue(dao.getAllLibraryEntries().any { it.mangaId == "olympus_solo" })
    }
}
