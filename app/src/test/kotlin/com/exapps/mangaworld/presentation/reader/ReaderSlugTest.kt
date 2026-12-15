package com.exapps.mangaworld.presentation.reader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * FE-01: the reader slug derivation strips the KNOWN `<sourceId>_` prefix —
 * never the first underscore, which truncates slugs when the source id
 * itself contains `_` (legal per the manifest id grammar).
 */
class ReaderSlugTest {

    @Test
    fun stripsKnownSourcePrefixOnly() {
        assertEquals("a_b", slugOf("my_source_a_b", "my_source"))
        assertEquals("naruto", slugOf("hijala_naruto", "hijala"))
        assertEquals("a_b_c", slugOf("src_a_b_c", "src"))
    }

    @Test
    fun fallsBackToFullIdWithoutPrefix() {
        assertEquals("imported_xyz", slugOf("imported_xyz", "hijala"))
        assertEquals("noslug", slugOf("noslug", "hijala"))
    }
}
