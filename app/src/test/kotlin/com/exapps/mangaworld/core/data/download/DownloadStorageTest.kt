package com.exapps.mangaworld.core.data.download

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadStorageTest {

    @Test
    fun chapterDirectoryDoesNotEscapeMangaDirectoryForTraversalSegment() {
        val root = temporaryDirectory()
        try {
            val mangaDir = DownloadStorage.canonicalMangaDir(root, "manga")
            val chapterDir = DownloadStorage.canonicalChapterDir(root, "manga", "https://source.example/chapters/..")

            // M-4: fallback stem + hash of the original segment ("..").
            assertEquals("chapter_5ec1f7e700f37c3d", chapterDir.name)
            assertTrue(chapterDir.toPath().startsWith(mangaDir.toPath()))
            assertTrue(DownloadStorage.isChapterDirectory(root, "manga", chapterDir))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mangaIdTraversalSegmentFallsBackToSafeDirectoryName() {
        val root = temporaryDirectory()
        try {
            val mangaDir = DownloadStorage.canonicalMangaDir(root, "..")

            assertEquals("manga_5ec1f7e700f37c3d", mangaDir.name)
            assertTrue(mangaDir.toPath().startsWith(root.canonicalFile.toPath()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun chapterKeySanitizationTable() {
        // Reserved chars collapse, queries strip, blanks fall back — and the
        // M-4 suffix pins the FULL original segment (SHA-256 prefix), so
        // "12" is stable while "a:b" no longer collides with "a_b".
        assertEquals("12_6b51d431df5d7f14", DownloadStorage.chapterKey("https://source.example/manga/slug/12/"))
        assertEquals("12_6b51d431df5d7f14", DownloadStorage.chapterKey("https://source.example/manga/slug/12?utm=x"))
        assertEquals("a_b_6783a31eabf68ccc", DownloadStorage.chapterKey("https://source.example/a:b"))
        assertEquals("a_b_648fa9b31bc7ff7e", DownloadStorage.chapterKey("https://source.example/a_b"))
        assertEquals("chapter_5ec1f7e700f37c3d", DownloadStorage.chapterKey("https://source.example/chapters/.."))
        assertEquals("chapter_e3b0c44298fc1c14", DownloadStorage.chapterKey(""))
    }

    @Test
    fun canonicalNamesAreInjectiveForSanitisationAndTruncationCollisions() {
        // a:b vs a_b sanitise to the same stem but must not share a directory
        // (deleteDownloadedChapterDir would otherwise cross-delete).
        val colon = DownloadStorage.chapterKey("https://source.example/a:b")
        val underscore = DownloadStorage.chapterKey("https://source.example/a_b")
        assertTrue(colon != underscore)
        // Names differing only past the old 80-char truncation stay distinct.
        val prefix = "x".repeat(90)
        val a = DownloadStorage.chapterKey("https://source.example/$prefix-a")
        val b = DownloadStorage.chapterKey("https://source.example/$prefix-b")
        assertTrue(a != b)
        assertTrue(a.length <= 80)
        // Identical inputs still map identically (resume stability).
        assertEquals(a, DownloadStorage.chapterKey("https://source.example/$prefix-a"))
    }

    @Test
    fun legacyPlainMangaDirIsAdoptedOnResolveAndMigrated() {
        val root = temporaryDirectory()
        try {
            // Pre-M-4 on-disk layout: plain sanitised mangaId directory.
            val legacy = File(root, "azora_solo")
            legacy.mkdirs()
            File(legacy, "page.jpg").writeText("x")

            // Dual-read: resolution finds the legacy dir until migration runs.
            val resolved = DownloadStorage.resolveExistingMangaDir(root, "azora_solo", null)
            assertEquals(legacy.canonicalPath, resolved.canonicalPath)

            DownloadStorage.migrateLegacyDirectoryIfNeeded(root, "azora_solo", null)
            val canonical = DownloadStorage.canonicalMangaDir(root, "azora_solo")
            assertTrue(canonical.exists())
            assertTrue(File(canonical, "page.jpg").exists())
            assertTrue(!legacy.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun legacyPlainChapterDirIsResolvedAndAdopted() {
        val root = temporaryDirectory()
        try {
            val legacyChapter = File(File(root, "azora_solo"), "12")
            legacyChapter.mkdirs()
            File(legacyChapter, "1.jpg").writeText("x")
            File(legacyChapter, ".completed").writeText("ok")
            val url = "https://source.example/solo/12"

            val resolved = DownloadStorage.resolveExistingChapterDir(root, "azora_solo", url, null)
            assertEquals(legacyChapter.canonicalPath, resolved.canonicalPath)

            DownloadStorage.migrateLegacyChapterDirectoryIfNeeded(root, "azora_solo", url, null)
            val canonical = DownloadStorage.canonicalChapterDir(root, "azora_solo", url)
            assertTrue(canonical.exists())
            assertTrue(File(canonical, "1.jpg").exists())
            assertTrue(!legacyChapter.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingMangaDirPrefersCanonicalOverLegacy() {
        val root = temporaryDirectory()
        try {
            val canonical = DownloadStorage.canonicalMangaDir(root, "olympus_solo")
            canonical.mkdirs()
            // Legacy dir exists too (pre-migration leftover) — canonical wins.
            File(root, "Solo Leveling").mkdirs()
            val resolved = DownloadStorage.resolveExistingMangaDir(root, "olympus_solo", "Solo Leveling")
            assertEquals(canonical.canonicalPath, resolved.canonicalPath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun existingMangaDirFallsBackToLegacy() {
        val root = temporaryDirectory()
        try {
            val legacy = File(root, "Solo Leveling")
            legacy.mkdirs()
            val resolved = DownloadStorage.resolveExistingMangaDir(root, "olympus_solo", "Solo Leveling")
            assertEquals(legacy.canonicalPath, resolved.canonicalPath)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun migrateLegacyMovesDirectoryOnce() {
        val root = temporaryDirectory()
        try {
            val legacy = File(root, "Solo Leveling")
            legacy.mkdirs()
            File(legacy, "page.jpg").writeText("x")
            DownloadStorage.migrateLegacyDirectoryIfNeeded(root, "olympus_solo", "Solo Leveling")
            val canonical = DownloadStorage.canonicalMangaDir(root, "olympus_solo")
            assertTrue(canonical.exists())
            assertTrue(!legacy.exists())
            // Second run is a no-op, not an error.
            DownloadStorage.migrateLegacyDirectoryIfNeeded(root, "olympus_solo", "Solo Leveling")
            assertTrue(canonical.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun isMangaDirectoryRejectsOutsidePaths() {
        val root = temporaryDirectory()
        try {
            assertTrue(DownloadStorage.isMangaDirectory(root, File(root, "olympus_solo")))
            assertTrue(!DownloadStorage.isMangaDirectory(root, File("/tmp")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mangaDirectoriesEnumeratesOnlyRootChildrenAndDeleteStaysInsideRoot() {
        val root = temporaryDirectory()
        val outside = temporaryDirectory()
        try {
            val mangaA = File(root, "manga_a").apply {
                mkdirs()
                File(this, "1.jpg").writeText("x")
            }
            val mangaB = File(root, "Solo Leveling").apply { mkdirs() }
            File(root, "stray-file").writeText("x")
            val outsideDir = File(outside, "keep").apply { mkdirs() }

            // Enumeration: directories only, canonical, missing root = empty.
            val captured = DownloadStorage.mangaDirectories(root)
            assertTrue(captured != null)
            assertEquals(
                setOf(mangaA.canonicalPath, mangaB.canonicalPath),
                captured!!.map { it.canonicalPath }.toSet()
            )
            assertTrue(DownloadStorage.mangaDirectories(File(root, "missing")).isNullOrEmpty())

            // Deletion re-validates descent: the outside dir survives even
            // when handed to the delete helper.
            DownloadStorage.deleteMangaDirectories(root, captured + outsideDir)
            assertTrue(!mangaA.exists())
            assertTrue(!mangaB.exists())
            assertTrue(outsideDir.exists())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    // Round-3 B-F3: an existing but unreadable root (listFiles() == null)
    // must be distinguishable from an empty readable root — null, so the
    // coordinator aborts before its DB transaction. Permission removal
    // is a no-op for root users, so skip (never fail) when it does not bite.
    @Test
    fun mangaDirectoriesReturnsNullForUnreadableRoot() {
        val root = temporaryDirectory()
        try {
            File(root, "manga_a").mkdirs()
            root.setReadable(false, false)
            try {
                org.junit.Assume.assumeTrue(root.listFiles() == null)
                assertTrue(DownloadStorage.mangaDirectories(root) == null)
            } finally {
                root.setReadable(true, false)
            }
        } finally {
            root.setReadable(true, false)
            root.deleteRecursively()
        }
    }

    // Round-3 F-M4-1: every existing copy of a chapter across all naming
    // roots is enumerated (canonical, plain-under-canonical,
    // plain-under-legacy-plain, plain-under-title), so deletion can
    // remove all of them and dual-read cannot resurrect one.
    @Test
    fun existingChapterDirectoriesEnumeratesAllNamingRoots() {
        val root = temporaryDirectory()
        try {
            val url = "https://source.example/solo/12"
            assertTrue(DownloadStorage.existingChapterDirectories(root, "azora_solo", url, "Solo").isEmpty())

            val canonical = DownloadStorage.canonicalChapterDir(root, "azora_solo", url)
                .apply { mkdirs(); File(this, "1.jpg").writeText("x") }
            val plainUnderCanonical = File(
                DownloadStorage.canonicalMangaDir(root, "azora_solo"), "12"
            ).apply { mkdirs() }
            val plainUnderPlain = File(root, "azora_solo/12").apply { mkdirs() }
            val plainUnderTitle = File(root, "Solo/12").apply { mkdirs() }

            val found = DownloadStorage.existingChapterDirectories(root, "azora_solo", url, "Solo")
            assertEquals(
                setOf(
                    canonical.canonicalPath,
                    plainUnderCanonical.canonicalPath,
                    plainUnderPlain.canonicalPath,
                    plainUnderTitle.canonicalPath
                ),
                found.map { it.canonicalPath }.toSet()
            )
            // Without a title the title-root copy is not enumerated.
            assertTrue(
                DownloadStorage.existingChapterDirectories(root, "azora_solo", url, null)
                    .none { it.canonicalPath == plainUnderTitle.canonicalPath }
            )
        } finally {
            root.deleteRecursively()
        }
    }

    private fun temporaryDirectory(): File = File(
        System.getProperty("java.io.tmpdir"),
        "mangaworld-download-test-${System.nanoTime()}"
    ).apply { mkdirs() }
}
