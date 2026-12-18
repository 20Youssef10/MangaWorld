package com.exapps.mangaworld.data

import com.exapps.mangaworld.core.data.local.SyncTombstone
import com.exapps.mangaworld.core.data.local.entity.FavoriteEntity
import com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity
import com.exapps.mangaworld.core.data.local.entity.ReaderAnnotationEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity
import com.exapps.mangaworld.core.firebase.computeLocalPushFingerprint
import com.exapps.mangaworld.domain.model.AppSettings
import com.exapps.mangaworld.domain.model.AppTheme
import com.exapps.mangaworld.domain.model.ReaderImageFilter
import com.exapps.mangaworld.domain.model.ReaderSettings
import com.exapps.mangaworld.domain.model.ThemeDensityPreference
import com.exapps.mangaworld.domain.model.ThemeShapePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * U-27(c) cached-diff watermark: identical push inputs must collide, any
 * pushed-field change must differ — otherwise the skip could drop a real
 * sync. Pure function (no Firestore), so this runs as a JVM unit test.
 */
class LocalPushFingerprintTest {

    private fun fingerprint(
        uid: String = "uid-1",
        favorites: List<FavoriteEntity> = listOf(
            FavoriteEntity(mangaId = "m1", slug = "s1", title = "t", coverUrl = "", sourceId = "azora", addedAt = 100L),
        ),
        history: List<ReadingHistoryEntity> = listOf(
            ReadingHistoryEntity(mangaId = "m1", slug = "s1", title = "t", coverUrl = "", sourceId = "azora", lastChapterNumberMilli = 3000L, lastReadAt = 200L),
        ),
        annotations: List<ReaderAnnotationEntity> = emptyList(),
        readMarks: List<ReadChapterEntity> = emptyList(),
        tombstones: List<SyncTombstone> = emptyList(),
        settings: AppSettings = AppSettings(),
        reader: ReaderSettings = ReaderSettings(),
        storedEnabledSources: Set<String> = AppSettings().enabledSources,
        totalReadingTimeMs: Long = 5_000L,
        totalMangaRead: Int = 2,
    ) = computeLocalPushFingerprint(
        uid, favorites, history, annotations, readMarks, tombstones,
        settings, reader, storedEnabledSources, totalReadingTimeMs, totalMangaRead,
    )

    @Test
    fun identicalInputs_collide() {
        assertEquals(fingerprint(), fingerprint())
        // Row ORDER must not matter (Room ORDER BY <ts> ties can shuffle).
        val a = FavoriteEntity(mangaId = "m1", slug = "s", title = "t", coverUrl = "", sourceId = "azora", addedAt = 1L)
        val b = FavoriteEntity(mangaId = "m2", slug = "s", title = "t", coverUrl = "", sourceId = "azora", addedAt = 2L)
        assertEquals(fingerprint(favorites = listOf(a, b)), fingerprint(favorites = listOf(b, a)))
    }

    @Test
    fun changedEntityTimestamp_differs() {
        val changed = listOf(
            FavoriteEntity(mangaId = "m1", slug = "s1", title = "t", coverUrl = "", sourceId = "azora", addedAt = 101L),
        )
        assertNotEquals(fingerprint(), fingerprint(favorites = changed))
    }

    @Test
    fun changedSettingsField_differs() {
        assertNotEquals(
            fingerprint(),
            fingerprint(settings = AppSettings(theme = AppTheme.LIGHT)),
        )
    }

    // Roaming theme customisation + shelf toggles: a change to ANY of the
    // seven newly pushed user-doc fields must dirty the fingerprint,
    // otherwise the identical-snapshot skip would silently drop the push
    // and the field would never roam (preset-only change included).
    @Test
    fun changedRoamingThemeOrShelfField_differs() {
        val base = fingerprint()
        assertNotEquals(base, fingerprint(settings = AppSettings(themePresetId = "emerald")))
        assertNotEquals(base, fingerprint(settings = AppSettings(customAccentArgb = 0xFF00FF00L)))
        assertNotEquals(
            fingerprint(settings = AppSettings(customAccentArgb = 0xFF00FF00L)),
            fingerprint(settings = AppSettings(customAccentArgb = 0xFFFF0000L)),
        )
        assertNotEquals(
            fingerprint(settings = AppSettings(customAccentArgb = 0xFF00FF00L)),
            base,
        )
        assertNotEquals(base, fingerprint(settings = AppSettings(themeShape = ThemeShapePreference.SHARP)))
        assertNotEquals(base, fingerprint(settings = AppSettings(themeDensity = ThemeDensityPreference.COMPACT)))
        assertNotEquals(base, fingerprint(settings = AppSettings(showFeaturedShelf = false)))
        assertNotEquals(base, fingerprint(settings = AppSettings(showSuggestedShelf = false)))
        assertNotEquals(base, fingerprint(settings = AppSettings(showTrendingShelf = false)))
    }

    @Test
    fun changedReaderFilter_differs() {
        assertNotEquals(
            fingerprint(),
            fingerprint(reader = ReaderSettings(imageFilter = ReaderImageFilter.SMART_CROP)),
        )
    }

    @Test
    fun changedUid_orTombstone_differ() {
        assertNotEquals(fingerprint(), fingerprint(uid = "uid-2"))
        assertNotEquals(
            fingerprint(),
            fingerprint(tombstones = listOf(SyncTombstone("favorites", "m1", 99L))),
        )
    }

    // SYNC-06: collection rows combine commutatively — order must not
    // matter for ANY collection (the sorted-copy fold is gone), while a
    // changed row in any collection must still differ.
    @Test
    fun shuffledCollections_collide() {
        val h1 = ReadingHistoryEntity(mangaId = "mh1", slug = "s", title = "t", coverUrl = "", sourceId = "azora", lastChapterNumberMilli = 1000L, lastReadAt = 10L)
        val h2 = ReadingHistoryEntity(mangaId = "mh2", slug = "s", title = "t", coverUrl = "", sourceId = "azora", lastChapterNumberMilli = 2000L, lastReadAt = 20L)
        assertEquals(
            fingerprint(history = listOf(h1, h2)),
            fingerprint(history = listOf(h2, h1)),
        )

        val a1 = ReaderAnnotationEntity("ma", "ch1", 0, "n1", true, 100L)
        val a2 = ReaderAnnotationEntity("ma", "ch2", 1, "n2", false, 200L)
        assertEquals(
            fingerprint(annotations = listOf(a1, a2)),
            fingerprint(annotations = listOf(a2, a1)),
        )

        val r1 = ReadChapterEntity("mr", 1000L, 10L)
        val r2 = ReadChapterEntity("mr", 2000L, 20L)
        assertEquals(
            fingerprint(readMarks = listOf(r1, r2)),
            fingerprint(readMarks = listOf(r2, r1)),
        )

        val t1 = SyncTombstone("favorites", "mt1", 10L)
        val t2 = SyncTombstone("favorites", "mt2", 20L)
        assertEquals(
            fingerprint(tombstones = listOf(t1, t2)),
            fingerprint(tombstones = listOf(t2, t1)),
        )

        // Stored enabled sources are a set: iteration order must not matter.
        assertEquals(
            fingerprint(storedEnabledSources = linkedSetOf("azora", "hijala")),
            fingerprint(storedEnabledSources = linkedSetOf("hijala", "azora")),
        )
    }

    @Test
    fun changedRowInAnyCollection_differs() {
        val base = fingerprint(
            annotations = listOf(ReaderAnnotationEntity("ma", "ch1", 0, "n1", true, 100L)),
            readMarks = listOf(ReadChapterEntity("mr", 1000L, 10L)),
        )
        assertNotEquals(
            base,
            fingerprint(
                annotations = listOf(ReaderAnnotationEntity("ma", "ch1", 0, "n1", true, 101L)),
                readMarks = listOf(ReadChapterEntity("mr", 1000L, 10L)),
            ),
        )
        assertNotEquals(
            base,
            fingerprint(
                annotations = listOf(ReaderAnnotationEntity("ma", "ch1", 0, "n1", true, 100L)),
                readMarks = listOf(ReadChapterEntity("mr", 1000L, 11L)),
            ),
        )
    }
}
