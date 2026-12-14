package com.exapps.mangaworld.device

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exapps.mangaworld.core.data.local.MangaDatabase
import com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingProgressEntity
import com.exapps.mangaworld.domain.model.ChapterNumberMilli
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * F7 (Room v18) on-device DAO equality: chapters arriving via different
 * parse paths (label parse vs Double narrowing) must hit the same milli
 * row — the missed-isRead / duplicate-progress failure this migration
 * exists to kill. Runs against a real Room database (Firebase Test Lab).
 */
@RunWith(AndroidJUnit4::class)
class ChapterMilliDaoDeviceTest {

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
    fun markReadViaOneParsePath_isReadViaTheOther() = runTest {
        val dao = db.readChapterDao()
        val viaLabel = ChapterNumberMilli.fromFloat("10.50".toFloat())!!
        dao.markRead(ReadChapterEntity("m", viaLabel))
        val viaDouble = ChapterNumberMilli.fromFloat(10.5.toFloat())!!
        assertTrue(dao.isRead("m", viaDouble))
        assertEquals(listOf(10500L), dao.getReadChapters("m").first())
    }

    @Test
    fun markUnreadAllWithMixedPathListRemovesTheRow() = runTest {
        val dao = db.readChapterDao()
        dao.markRead(ReadChapterEntity("m", ChapterNumberMilli.fromFloat(10.5f)!!))
        val mixedList = listOf(
            ChapterNumberMilli.fromFloat("10.5".toFloat())!!,
            ChapterNumberMilli.fromFloat(0.5.toFloat())!!
        )
        dao.markUnreadAll("m", mixedList)
        assertFalse(dao.isRead("m", 10500L))
    }

    @Test
    fun markAllReadWithBothSpellingsOfOneChapterCollapsesToOneRow() = runTest {
        val dao = db.readChapterDao()
        val base = ChapterNumberMilli.fromFloat(10.5f)!!
        val nextFloatUp = ChapterNumberMilli.fromFloat(java.lang.Math.nextUp(10.5f))!!
        assertEquals(base, nextFloatUp)
        dao.markAllRead(
            listOf(
                ReadChapterEntity("m", base, 100L),
                ReadChapterEntity("m", nextFloatUp, 200L)
            )
        )
        assertEquals(1, dao.getAll().count { it.mangaId == "m" })
    }

    @Test
    fun progressSaveViaOnePath_getViaTheOtherPath() = runTest {
        val dao = db.readingProgressDao()
        val viaLabel = ChapterNumberMilli.fromFloat("10.50".toFloat())!!
        dao.save(ReadingProgressEntity("m", viaLabel, 3, 20))
        val viaDouble = ChapterNumberMilli.fromFloat(10.5.toFloat())!!
        val row = dao.get("m", viaDouble)!!
        assertEquals(3, row.currentPage)
        assertEquals(20, row.totalPages)
    }

    @Test
    fun historyMilliRoundTripsThroughDomainFloat() = runTest {
        val dao = db.readingHistoryDao()
        dao.insertOrUpdate(
            ReadingHistoryEntity(
                mangaId = "m", slug = "s", title = "T", coverUrl = "",
                sourceId = "azora", lastChapterNumberMilli = 2500L,
                lastChapterUrl = "ch2", lastReadAt = 11L
            )
        )
        val loaded = dao.getByMangaId("m")!!
        assertEquals(2500L, loaded.lastChapterNumberMilli)
        assertEquals(2.5f, loaded.toDomain().lastChapterNumber, 0f)
    }
}
