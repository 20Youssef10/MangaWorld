package com.exapps.mangaworld.core.util

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * IMG-08: the active-chapter registry contract `ChapterCleanupWorker`
 * relies on — exact (mangaId, chapterUrl) pair identity, register /
 * unregister symmetry. The registry is a process-wide singleton, so
 * every test unregisters what it registered.
 */
class ActiveChapterRegistryTest {

    @After
    fun cleanUp() {
        ActiveChapterRegistry.unregister(MANGA_ID, CHAPTER_URL)
        ActiveChapterRegistry.unregister(MANGA_ID, OTHER_URL)
        ActiveChapterRegistry.unregister(OTHER_ID, CHAPTER_URL)
    }

    @Test
    fun registeredPairIsActiveUntilUnregistered() {
        assertFalse(ActiveChapterRegistry.isActive(MANGA_ID, CHAPTER_URL))

        ActiveChapterRegistry.register(MANGA_ID, CHAPTER_URL)
        assertTrue(ActiveChapterRegistry.isActive(MANGA_ID, CHAPTER_URL))

        ActiveChapterRegistry.unregister(MANGA_ID, CHAPTER_URL)
        assertFalse(ActiveChapterRegistry.isActive(MANGA_ID, CHAPTER_URL))
    }

    @Test
    fun identityIsTheExactPair() {
        ActiveChapterRegistry.register(MANGA_ID, CHAPTER_URL)

        assertFalse(ActiveChapterRegistry.isActive(OTHER_ID, CHAPTER_URL))
        assertFalse(ActiveChapterRegistry.isActive(MANGA_ID, OTHER_URL))
        assertTrue(ActiveChapterRegistry.isActive(MANGA_ID, CHAPTER_URL))
    }

    private companion object {
        const val MANGA_ID = "azora_solo"
        const val OTHER_ID = "olympus_solo"
        const val CHAPTER_URL = "https://x.com/solo/12"
        const val OTHER_URL = "https://x.com/solo/13"
    }
}
