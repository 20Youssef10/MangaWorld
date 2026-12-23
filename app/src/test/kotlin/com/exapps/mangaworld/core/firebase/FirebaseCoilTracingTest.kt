package com.exapps.mangaworld.core.firebase

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * IMG-04: the surface mapper is a pure function over the ACTUAL caller
 * names. The old allow-list (`detail`, `reader`, `home`, …) matched none
 * of them, so every sampled trace bucketed to `surface_other`, and the
 * `take(16)` pre-truncation mangled `detail_related_cover` on top.
 * No Firebase/Android types are touched here (JVM-init trap) — the
 * mapper is the testable seam.
 */
class FirebaseCoilTracingTest {

    @Test
    fun `actual reader callers map to reader`() {
        assertEquals("reader", coilTraceSurface("reader_page"))
        assertEquals("reader", coilTraceSurface("prefetch_page"))
    }

    @Test
    fun `actual cover callers map to their buckets`() {
        assertEquals("home", coilTraceSurface("manga_cover"))
        assertEquals("home", coilTraceSurface("featured_cover"))
        assertEquals("detail", coilTraceSurface("detail_cover"))
        // 21 chars: the old take(16) truncation broke exactly this one.
        assertEquals("detail", coilTraceSurface("detail_related_cover"))
        assertEquals("lists", coilTraceSurface("collection_cover"))
        assertEquals("downloads", coilTraceSurface("local_cover"))
    }

    @Test
    fun `unknown and legacy surfaces fall back to other`() {
        assertEquals("other", coilTraceSurface("search"))
        assertEquals("other", coilTraceSurface(""))
        assertEquals("other", coilTraceSurface("reader_page_extra"))
        assertEquals("other", coilTraceSurface("READER_PAGE"))
    }

    @Test
    fun `mapped buckets stay short and bounded`() {
        val buckets = listOf(
            "reader_page", "prefetch_page", "manga_cover", "featured_cover",
            "detail_cover", "detail_related_cover", "collection_cover",
            "local_cover", "anything_else"
        ).map { coilTraceSurface(it) }.toSet()
        assertEquals(setOf("reader", "home", "detail", "lists", "downloads", "other"), buckets)
    }
}
