package com.exapps.mangaworld.core.firebase

import com.exapps.mangaworld.core.data.local.SyncTombstone
import com.exapps.mangaworld.core.data.local.entity.ReaderAnnotationEntity
import com.exapps.mangaworld.core.data.local.entity.ReadingHistoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FirebaseSyncMergeTest {

    @Test
    fun historyKeepsNewerLocalRecordForDuplicateManga() {
        val local = history(lastReadAt = 200L, title = "Local")
        val remote = history(lastReadAt = 100L, title = "Remote")

        val merged = FirebaseSyncMerge.history(listOf(local), listOf(remote))

        assertEquals(listOf(local), merged)
    }

    @Test
    fun historyKeepsNewerRemoteRecordForDuplicateManga() {
        val local = history(lastReadAt = 100L, title = "Local")
        val remote = history(lastReadAt = 200L, title = "Remote")

        val merged = FirebaseSyncMerge.history(listOf(local), listOf(remote))

        assertEquals(listOf(remote), merged)
    }

    @Test
    fun annotationKeepsLocalRecordWhenTimestampsMatch() {
        val local = ReaderAnnotationEntity("manga", "chapter", 1, "Local", true, 100L)
        val remote = ReaderAnnotationEntity("manga", "chapter", 1, "Remote", false, 100L)

        val merged = FirebaseSyncMerge.annotations(listOf(local), listOf(remote))

        assertEquals(listOf(local), merged)
    }

    @Test
    fun favoritesKeepsNewerRemoteRecordForDuplicateManga() {
        val local = favorite("m2", addedAt = 50L)
        val remote = favorite("m2", addedAt = 200L)

        assertEquals(listOf(remote), FirebaseSyncMerge.favorites(listOf(local), listOf(remote)))
    }

    @Test
    fun favoritesKeepsNewerLocalRecordForDuplicateManga() {
        val local = favorite("m2", addedAt = 200L)
        val remote = favorite("m2", addedAt = 50L)

        assertEquals(listOf(local), FirebaseSyncMerge.favorites(listOf(local), listOf(remote)))
    }

    @Test
    fun favoritesUnionDisjointKeys() {
        val local = favorite("m1", addedAt = 100L)
        val remote = favorite("m3", addedAt = 10L)

        val merged = FirebaseSyncMerge.favorites(listOf(local), listOf(remote))

        assertEquals(setOf("m1", "m3"), merged.map { it.mangaId }.toSet())
    }

    @Test
    fun favoritesTieKeepsLocalRecord() {
        // Tie-break is order-dependent (local concatenated first): pin it so a
        // refactor of the concat order fails loudly instead of silently flipping.
        val local = favorite("m2", addedAt = 100L, title = "Local")
        val remote = favorite("m2", addedAt = 100L, title = "Remote")

        assertEquals(listOf(local), FirebaseSyncMerge.favorites(listOf(local), listOf(remote)))
    }

    @Test
    fun annotationsKeepsNewerRemoteRecord() {
        val local = ReaderAnnotationEntity("manga", "chapter", 1, "Local", true, 100L)
        val remote = ReaderAnnotationEntity("manga", "chapter", 1, "Remote", false, 200L)

        assertEquals(listOf(remote), FirebaseSyncMerge.annotations(listOf(local), listOf(remote)))
    }

    @Test
    fun emptyInputsMergeToEmpty() {
        assertTrue(FirebaseSyncMerge.favorites(emptyList(), emptyList()).isEmpty())
        assertTrue(FirebaseSyncMerge.history(emptyList(), emptyList()).isEmpty())
        assertTrue(FirebaseSyncMerge.annotations(emptyList(), emptyList()).isEmpty())
    }

    private fun favorite(mangaId: String, addedAt: Long, title: String = "Title") =
        com.exapps.mangaworld.core.data.local.entity.FavoriteEntity(
            mangaId = mangaId,
            slug = "slug-$mangaId",
            title = title,
            coverUrl = "",
            sourceId = "azora",
            addedAt = addedAt
        )

    private fun history(lastReadAt: Long, title: String) = ReadingHistoryEntity(
        mangaId = "manga",
        slug = "slug",
        title = title,
        coverUrl = "",
        sourceId = "source",
        lastChapterNumberMilli = 1000L,
        lastChapterUrl = "chapter",
        lastReadAt = lastReadAt,
        readChapters = 1,
        totalChapters = 1
    )

    // ─── Item 6: pull-deserialization parsers ────────────────────────────────

    private fun historyDoc(
        id: String = "azora_x",
        fields: Map<String, Any?> = mapOf(
            "mangaId" to "azora_x",
            "slug" to "x",
            "title" to "Imported T",
            "coverUrl" to "file:///c.jpg",
            "sourceId" to "imported",
            "lastChapterNumber" to 2.0,
            "lastChapterUrl" to "ch-2",
            "lastReadAt" to 9_000L,
            "readChapters" to 2L,
            "totalChapters" to 10L,
            "durationMs" to 60_000L
        )
    ): com.google.firebase.firestore.DocumentSnapshot {
        val doc = io.mockk.mockk<com.google.firebase.firestore.DocumentSnapshot>(relaxed = true)
        io.mockk.every { doc.id } returns id
        fields.forEach { (k, v) ->
            when (v) {
                is String -> io.mockk.every { doc.getString(k) } returns v
                is Long -> io.mockk.every { doc.getLong(k) } returns v
                is Double -> io.mockk.every { doc.getDouble(k) } returns v
                is Boolean -> io.mockk.every { doc.getBoolean(k) } returns v
            }
        }
        return doc
    }

    @org.junit.Test
    fun pullHistoryParser_readsImportedEntry() {
        val entity = FirebaseSyncMerge.history(historyDoc())!!
        org.junit.Assert.assertEquals("azora_x", entity.mangaId)
        org.junit.Assert.assertEquals("imported", entity.sourceId)
        org.junit.Assert.assertEquals(2000L, entity.lastChapterNumberMilli)
        org.junit.Assert.assertEquals(9_000L, entity.lastReadAt)
        org.junit.Assert.assertEquals("file:///c.jpg", entity.coverUrl)
    }

    @org.junit.Test
    fun pullHistoryParser_fallsBackToDocIdAndRejectsBlank() {
        val blank = historyDoc(id = "azora_y", fields = mapOf("title" to "T"))
        org.junit.Assert.assertEquals("azora_y", FirebaseSyncMerge.history(blank)!!.mangaId)
        val noId = historyDoc(id = "", fields = emptyMap())
        org.junit.Assert.assertNull(FirebaseSyncMerge.history(noId))
    }

    @org.junit.Test
    fun pullFavoriteParser_readsEntryWithDefaults() {
        val doc = io.mockk.mockk<com.google.firebase.firestore.DocumentSnapshot>(relaxed = true)
        io.mockk.every { doc.id } returns "lekmanga_m"
        io.mockk.every { doc.getString("sourceId") } returns "lekmanga"
        io.mockk.every { doc.getLong("addedAt") } returns 5_000L
        io.mockk.every { doc.getBoolean("isFavorite") } returns true
        val entity = FirebaseSyncMerge.favorite(doc)!!
        org.junit.Assert.assertEquals("lekmanga_m", entity.mangaId)
        org.junit.Assert.assertEquals("lekmanga", entity.sourceId)
        org.junit.Assert.assertEquals(5_000L, entity.addedAt)
        org.junit.Assert.assertTrue(entity.isFavorite)
    }

    @org.junit.Test
    fun pullAnnotationParser_requiresIdentity() {
        val doc = io.mockk.mockk<com.google.firebase.firestore.DocumentSnapshot>(relaxed = true)
        io.mockk.every { doc.getString("mangaId") } returns "m1"
        io.mockk.every { doc.getString("chapterUrl") } returns "ch"
        io.mockk.every { doc.getLong("pageIndex") } returns 3L
        val entity = FirebaseSyncMerge.annotation(doc)!!
        org.junit.Assert.assertEquals(3, entity.pageIndex)
        val missing = io.mockk.mockk<com.google.firebase.firestore.DocumentSnapshot>(relaxed = true)
        io.mockk.every { missing.getString(any()) } returns null
        org.junit.Assert.assertNull(FirebaseSyncMerge.annotation(missing))
    }

    // ─── FS-7 read-mark keys ──────────────────────────────────────────────

    @org.junit.Test
    fun readMarkDocId_roundTrips() {
        val id = FirebaseSyncMerge.readMarkDocId("lekmanga_solo", 12.5f)
        val parsed = FirebaseSyncMerge.parseReadMarkDocId(id)!!
        org.junit.Assert.assertEquals("lekmanga_solo", parsed.first)
        org.junit.Assert.assertEquals(12.5f, parsed.second)
    }

    // F7 (Room v18): the milli-keyed doc id must render byte-identically to
    // the frozen Float rendering for realistic chapters, or existing cloud
    // docs and tombstones would orphan on upgrade.
    @org.junit.Test
    fun readMarkDocIdMilli_matchesFrozenFloatRendering() {
        val cases = listOf(
            0L to 0f,
            500L to 0.5f,
            10000L to 10f,
            10100L to 10.1f,
            10125L to 10.125f,
            1234500L to 1234.5f,
            // CODE-F7 F-1/F-4 boundary band above 2^24 milli (chapter
            // 16777.216): 16777219L rendered 16777.220703125f under the old
            // Long->Float-then-divide form and diverged from the frozen id.
            16777219L to 16777.21875f,
            16777500L to 16777.5f,
            // Date-shaped (reader-fallback misparse class): all three
            // diverged under the old form (20240000f -> "2.0239998E7").
            20240000000L to 20240000f,
            20240086000L to 20240086f,
            20240170000L to 20240170f
        )
        cases.forEach { (milli, chapter) ->
            org.junit.Assert.assertEquals(
                FirebaseSyncMerge.readMarkDocId("m", chapter),
                FirebaseSyncMerge.readMarkDocIdMilli("m", milli)
            )
        }
    }

    // CODE-F7 F-4: the doc-id boundary invariant for the date-shaped
    // chapter. Expected is built via the legacy Float rendering expression
    // (the pre-F7 code path, pinned above), not a hand-typed string.
    // 20240101f is not representable in binary32 and snaps to 20240100f, so
    // the milli that actually arrives is 20240100000 and the legacy id is
    // the rendering of the snapped Float — both spellings must agree.
    @org.junit.Test
    fun readMarkDocIdMilli_dateShapedChapterMatchesLegacyRendering() {
        val legacyChapter = 20240101f
        val milli = com.exapps.mangaworld.domain.model.ChapterNumberMilli.fromFloat(legacyChapter)!!
        org.junit.Assert.assertEquals(20240100000L, milli)
        org.junit.Assert.assertEquals(
            FirebaseSyncMerge.readMarkDocId("m", legacyChapter),
            FirebaseSyncMerge.readMarkDocIdMilli("m", milli)
        )
        // The three representable date-shaped neighbours that diverged
        // under the pre-F-1-fix rendering, same legacy-expression check.
        for (chapter in listOf(20240000f, 20240086f, 20240170f)) {
            val m = com.exapps.mangaworld.domain.model.ChapterNumberMilli.fromFloat(chapter)!!
            org.junit.Assert.assertEquals(
                FirebaseSyncMerge.readMarkDocId("m", chapter),
                FirebaseSyncMerge.readMarkDocIdMilli("m", m)
            )
        }
    }

    @org.junit.Test
    fun parseReadMarkDocId_legacyWidenedStringConvergesToMilli() {
        val parsed = FirebaseSyncMerge.parseReadMarkDocId("m|10.100000381469727")!!
        org.junit.Assert.assertEquals(
            10100L,
            com.exapps.mangaworld.domain.model.ChapterNumberMilli.fromFloat(parsed.second)
        )
    }

    // ─── CODE-F7 F-2: divergent-id sweep + equivalence tombstones ──────────
    //
    // Post-F-1 the only divergent class is >3dp labels: a pre-v18 doc for
    // chapter 10.1234 was written under "m|10.1234" with field 10.1234,
    // which parses to milli 10123 and renders canonically as "m|10.123".

    @org.junit.Test
    fun readMarkSweep_localDivergentDocDeletesListedIdOnly() {
        val computed = FirebaseSyncMerge.readMarkDocIdMilli("m", 10123L)
        org.junit.Assert.assertEquals("m|10.123", computed)
        val decision = readMarkSweepDecision(
            listedDocId = "m|10.1234",
            computedDocId = computed,
            localMarkIds = setOf(computed)
        )
        org.junit.Assert.assertEquals(listOf("m|10.1234"), decision.deletionIds)
        org.junit.Assert.assertNull(decision.tombstoneKey)
    }

    @org.junit.Test
    fun readMarkSweep_nonLocalDivergentDocDeletesBothIdsAndTombstonesCanonical() {
        val computed = FirebaseSyncMerge.readMarkDocIdMilli("m", 10123L)
        val decision = readMarkSweepDecision(
            listedDocId = "m|10.1234",
            computedDocId = computed,
            localMarkIds = emptySet()
        )
        org.junit.Assert.assertEquals(listOf(computed, "m|10.1234"), decision.deletionIds)
        org.junit.Assert.assertEquals(computed, decision.tombstoneKey)
    }

    @org.junit.Test
    fun readMarkSweep_canonicalDocKeepsPriorBehaviour() {
        val computed = FirebaseSyncMerge.readMarkDocIdMilli("m", 10123L)
        val kept = readMarkSweepDecision(computed, computed, setOf(computed))
        org.junit.Assert.assertTrue(kept.deletionIds.isEmpty())
        org.junit.Assert.assertNull(kept.tombstoneKey)
        val swept = readMarkSweepDecision(computed, computed, emptySet())
        org.junit.Assert.assertEquals(listOf(computed), swept.deletionIds)
        org.junit.Assert.assertEquals(computed, swept.tombstoneKey)
    }

    @org.junit.Test
    fun readMarkTombstone_legacyRenderingSuppressesByMilliEquivalence() {
        val computed = FirebaseSyncMerge.readMarkDocIdMilli("m", 10123L)
        val tombstones = FirebaseSyncMerge.newestTombstones(
            listOf(SyncTombstone("readMarks", "m|10.1234", deletedAt = 200L))
        )
        org.junit.Assert.assertTrue(isReadMarkTombstoned(computed, updatedAt = 100L, tombstones))
        // Same-pull shape: the production filters drop the parsed remote
        // mark before applyTombstones + reinsert, so nothing resurrects.
        val remoteMarks = listOf(computed to 100L)
        val survivors = remoteMarks.filterNot { (id, readAt) -> isReadMarkTombstoned(id, readAt, tombstones) }
        org.junit.Assert.assertTrue(survivors.isEmpty())
    }

    @org.junit.Test
    fun readMarkTombstone_equivalenceRespectsTimeMangaAndMilli() {
        val computed = FirebaseSyncMerge.readMarkDocIdMilli("m", 10123L)
        // Exact-string tombstone still suppresses (prior behaviour).
        val exact = FirebaseSyncMerge.newestTombstones(
            listOf(SyncTombstone("readMarks", computed, deletedAt = 200L))
        )
        org.junit.Assert.assertTrue(isReadMarkTombstoned(computed, 100L, exact))
        // Older legacy tombstone does not suppress a newer mark.
        val older = FirebaseSyncMerge.newestTombstones(
            listOf(SyncTombstone("readMarks", "m|10.1234", deletedAt = 50L))
        )
        org.junit.Assert.assertFalse(isReadMarkTombstoned(computed, 100L, older))
        // Different milli or different manga does not suppress.
        val otherMilli = FirebaseSyncMerge.newestTombstones(
            listOf(SyncTombstone("readMarks", "m|10.124", deletedAt = 200L))
        )
        org.junit.Assert.assertFalse(isReadMarkTombstoned(computed, 100L, otherMilli))
        val otherManga = FirebaseSyncMerge.newestTombstones(
            listOf(SyncTombstone("readMarks", "x|10.1234", deletedAt = 200L))
        )
        org.junit.Assert.assertFalse(isReadMarkTombstoned(computed, 100L, otherManga))
        // Malformed computed id never matches by equivalence.
        org.junit.Assert.assertFalse(isReadMarkTombstoned("garbage", 100L, exact))
    }

    // SYNC-08: the prebuilt index must answer identically to the scanning
    // isReadMarkTombstoned across exact/legacy/older/foreign/malformed
    // cases (the production filters use the index; the scan stays pinned
    // by the tests above and now delegates to the same implementation).
    @org.junit.Test
    fun readMarkTombstoneIndex_matchesScanningSemantics() {
        val computed = FirebaseSyncMerge.readMarkDocIdMilli("m", 10123L)
        val tombstones = FirebaseSyncMerge.newestTombstones(
            listOf(
                SyncTombstone("readMarks", "m|10.1234", deletedAt = 200L),
                SyncTombstone("readMarks", "m|10.1234", deletedAt = 150L),
                SyncTombstone("readMarks", "x|10.124", deletedAt = 500L),
                SyncTombstone("favorites", "m", deletedAt = 500L)
            )
        )
        val index = ReadMarkTombstoneIndex(tombstones)
        // Legacy-rendering equivalence suppresses at/before deletion time.
        org.junit.Assert.assertTrue(index.isTombstoned(computed, 100L))
        org.junit.Assert.assertTrue(index.isTombstoned(computed, 200L))
        // A mark newer than the (max) equivalence tombstone survives.
        org.junit.Assert.assertFalse(index.isTombstoned(computed, 201L))
        // Foreign milli / manga and malformed ids never match.
        org.junit.Assert.assertFalse(index.isTombstoned("m|10.124", 100L))
        org.junit.Assert.assertFalse(index.isTombstoned("garbage", 100L))
        // Cross-check against the delegating scan entry point.
        org.junit.Assert.assertEquals(
            isReadMarkTombstoned(computed, 100L, tombstones),
            index.isTombstoned(computed, 100L)
        )
        org.junit.Assert.assertEquals(
            isReadMarkTombstoned(computed, 201L, tombstones),
            index.isTombstoned(computed, 201L)
        )
    }

    @org.junit.Test
    fun parseReadMarkDocId_rejectsMalformed() {
        // Underscore-heavy mangaIds stay intact (only "|" splits)…
        org.junit.Assert.assertNotNull(FirebaseSyncMerge.parseReadMarkDocId("a_b_c|1.0"))
        // …while missing/extra separators and blanks fail closed.
        org.junit.Assert.assertNull(FirebaseSyncMerge.parseReadMarkDocId("no-separator"))
        org.junit.Assert.assertNull(FirebaseSyncMerge.parseReadMarkDocId("a|b|c"))
        org.junit.Assert.assertNull(FirebaseSyncMerge.parseReadMarkDocId("m|abc"))
        org.junit.Assert.assertNull(FirebaseSyncMerge.parseReadMarkDocId("|1.0"))
    }

    // ─── v8.7.1: R8-obfuscated release docs + explicit-map pushes ────────────

    /** Stubs every typed getter from a field map, mirroring real Firestore ints-as-Long. */
    private fun mapDoc(
        id: String,
        fields: Map<String, Any?>
    ): com.google.firebase.firestore.DocumentSnapshot {
        val doc = io.mockk.mockk<com.google.firebase.firestore.DocumentSnapshot>(relaxed = true)
        io.mockk.every { doc.id } returns id
        io.mockk.every { doc.data } returns fields
        fields.forEach { (k, v) ->
            when (v) {
                is String -> io.mockk.every { doc.getString(k) } returns v
                is Long -> io.mockk.every { doc.getLong(k) } returns v
                is Int -> io.mockk.every { doc.getLong(k) } returns v.toLong()
                is Double -> io.mockk.every { doc.getDouble(k) } returns v
                is Float -> io.mockk.every { doc.getDouble(k) } returns v.toDouble()
                is Boolean -> io.mockk.every { doc.getBoolean(k) } returns v
            }
        }
        return doc
    }

    @org.junit.Test
    fun obfuscatedReleaseDocsAreSkipped() {
        // Pre-v8.7.1 release builds stored entities under single-letter keys.
        val junk = mapOf("a" to 1L, "b" to "x", "c" to "y", "d" to "z", "e" to 5L, "f" to 1L, "g" to true)
        org.junit.Assert.assertNull(FirebaseSyncMerge.favorite(mapDoc("m1", junk)))
        org.junit.Assert.assertNull(FirebaseSyncMerge.history(mapDoc("m1", junk)))
        org.junit.Assert.assertNull(FirebaseSyncMerge.annotation(mapDoc("m1", junk)))
    }

    @org.junit.Test
    fun favoriteSyncMapRoundTripsIncludingStatus() {
        val entity = com.exapps.mangaworld.core.data.local.entity.FavoriteEntity(
            mangaId = "azora_solo",
            slug = "solo",
            title = "Solo Leveling",
            coverUrl = "https://example.com/c.jpg",
            sourceId = "azora",
            addedAt = 7_000L,
            readChapters = 3,
            totalChapters = 10,
            readingStatus = "reading",
            isFavorite = true
        )
        val parsed = FirebaseSyncMerge.favorite(mapDoc("azora_solo", FirebaseSyncMerge.favoriteToMap(entity)))!!
        org.junit.Assert.assertEquals("azora_solo", parsed.mangaId)
        org.junit.Assert.assertEquals("reading", parsed.readingStatus)
        org.junit.Assert.assertEquals(3, parsed.readChapters)
        org.junit.Assert.assertTrue(parsed.isFavorite)
    }

    @org.junit.Test
    fun historySyncMapRoundTripsChapterNumber() {
        val entity = ReadingHistoryEntity(
            mangaId = "azora_h",
            slug = "h",
            title = "T",
            coverUrl = "",
            sourceId = "azora",
            lastChapterNumberMilli = 12500L,
            lastChapterUrl = "ch",
            lastReadAt = 9_000L,
            readChapters = 12,
            totalChapters = 20
        )
        val parsed = FirebaseSyncMerge.history(mapDoc("azora_h", FirebaseSyncMerge.historyToMap(entity)))!!
        org.junit.Assert.assertEquals(12500L, parsed.lastChapterNumberMilli)
        org.junit.Assert.assertEquals(9_000L, parsed.lastReadAt)
    }

    @org.junit.Test
    fun annotationSyncMapRoundTrips() {
        val entity = ReaderAnnotationEntity(
            mangaId = "m1",
            chapterUrl = "ch",
            pageIndex = 3,
            note = "n",
            isBookmarked = true,
            updatedAt = 1_000L
        )
        val parsed = FirebaseSyncMerge.annotation(mapDoc("m1", FirebaseSyncMerge.annotationToMap(entity)))!!
        org.junit.Assert.assertEquals(3, parsed.pageIndex)
        org.junit.Assert.assertTrue(parsed.isBookmarked)
        org.junit.Assert.assertEquals("n", parsed.note)
    }

    // ─── SYNC-13: reversible tombstone doc-id encoding ───────────────────

    @org.junit.Test
    fun tombstoneDocumentId_slashUnderscoreAndEscapedSlashAreDistinct() {
        val slash = FirebaseSyncMerge.tombstoneDocumentId("favorites", "a/b")
        val underscore = FirebaseSyncMerge.tombstoneDocumentId("favorites", "a_b")
        val escaped = FirebaseSyncMerge.tombstoneDocumentId("favorites", "a%2Fb")
        org.junit.Assert.assertEquals("favorites_a%2Fb", slash)
        org.junit.Assert.assertEquals("favorites_a_b", underscore)
        org.junit.Assert.assertEquals("favorites_a%252Fb", escaped)
        org.junit.Assert.assertEquals(3, setOf(slash, underscore, escaped).size)
    }

    @org.junit.Test
    fun tombstoneDocumentId_roundTrips() {
        for (documentId in listOf("a/b", "a_b", "a%2Fb", "100%/x", "plain_id")) {
            val encoded = FirebaseSyncMerge.tombstoneDocumentId("readMarks", documentId)
            org.junit.Assert.assertEquals(
                "readMarks_$documentId",
                FirebaseSyncMerge.decodeTombstoneDocumentId(encoded)
            )
        }
        // Percent-slash in the collection part encodes/decodes the same way.
        org.junit.Assert.assertEquals(
            "col/x_id",
            FirebaseSyncMerge.decodeTombstoneDocumentId(
                FirebaseSyncMerge.tombstoneDocumentId("col/x", "id")
            )
        )
    }

    // ─── SYNC-05: unknown enabledSources survive apply+push ──────────────

    @org.junit.Test
    fun enabledSourcesToStore_preservesUnknownIds() {
        val cloud = setOf("azora", "future_remote_source")
        val known = setOf("azora")
        org.junit.Assert.assertEquals(
            cloud,
            FirebaseSyncMerge.enabledSourcesToStore(cloud, known)
        )
        // Blank ids are still dropped (corrupt-doc hygiene).
        org.junit.Assert.assertEquals(
            setOf("azora"),
            FirebaseSyncMerge.enabledSourcesToStore(setOf("azora", " ", ""), known)
        )
    }

    // ─── SYNC-01/07: truncation predicates ───────────────────────────────

    @org.junit.Test
    fun truncationPredicates_anyTruncatedRefuses() {
        org.junit.Assert.assertFalse(FirebaseSyncMerge.anyTruncated(listOf(false, false)))
        org.junit.Assert.assertTrue(FirebaseSyncMerge.anyTruncated(listOf(false, true, false)))
        org.junit.Assert.assertFalse(FirebaseSyncMerge.shouldRefuseDestructiveRestore(emptyList()))
        org.junit.Assert.assertTrue(FirebaseSyncMerge.shouldRefuseDestructiveRestore(listOf(false, false, true)))
    }

    // ─── SYNC-08: hoisted tombstone indexes ──────────────────────────────

    @org.junit.Test
    fun annotationIndex_coversBothIdSchemes() {
        val entity = ReaderAnnotationEntity("m1", "http://x/ch1", 2, "n", true, 100L)
        val index = FirebaseSyncMerge.annotationIndexByDocId(listOf(entity))
        org.junit.Assert.assertEquals(entity, index[FirebaseSyncMerge.annotationDocId(entity)])
        org.junit.Assert.assertEquals(entity, index[FirebaseSyncMerge.legacyAnnotationDocId(entity)])
        org.junit.Assert.assertEquals(2, index.size)
    }

    // ─── ACC-01: pending-gate push/merge suppression ─────────────────────

    @org.junit.Test
    fun gateBlocks_otherUidWhilePending_neverSameOrUngated() {
        org.junit.Assert.assertTrue(FirebaseSyncMerge.gateBlocks("uidA", "uidB"))
        org.junit.Assert.assertFalse(FirebaseSyncMerge.gateBlocks("uidA", "uidA"))
        org.junit.Assert.assertFalse(FirebaseSyncMerge.gateBlocks(null, "uidB"))
        org.junit.Assert.assertFalse(FirebaseSyncMerge.gateBlocks("", "uidB"))
        org.junit.Assert.assertFalse(FirebaseSyncMerge.gateBlocks("  ", "uidB"))
    }

    @org.junit.Test
    fun readMarkIndex_keysByMangaAndMilli() {
        val mark = com.exapps.mangaworld.core.data.local.entity.ReadChapterEntity("m1", 12500L, 900L)
        val index = FirebaseSyncMerge.readMarkIndex(listOf(mark))
        org.junit.Assert.assertEquals(mark, index["m1" to 12500L])
        org.junit.Assert.assertNull(index["m1" to 12501L])
        org.junit.Assert.assertNull(index["m2" to 12500L])
    }
}