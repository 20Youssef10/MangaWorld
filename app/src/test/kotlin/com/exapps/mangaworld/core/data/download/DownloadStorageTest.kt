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

            // NET-05: fallback stem + hash of the FULL normalised URL.
            assertEquals("chapter_432d38af93cf3d63", chapterDir.name)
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
        // Reserved chars collapse into the stem, queries strip, blanks fall
        // back — and (NET-05) the M-4 suffix now pins the FULL normalised
        // URL (scheme+host+path, query/fragment/trailing slash stripped),
        // so "12" under different parents no longer shares a directory.
        // The segment remains only the readable stem.
        assertEquals("12_3d6a5f657490420a", DownloadStorage.chapterKey("https://source.example/manga/slug/12/"))
        assertEquals("12_3d6a5f657490420a", DownloadStorage.chapterKey("https://source.example/manga/slug/12?utm=x"))
        assertEquals("a_b_e407689fae907435", DownloadStorage.chapterKey("https://source.example/a:b"))
        assertEquals("a_b_78d369e4d1ee1d9d", DownloadStorage.chapterKey("https://source.example/a_b"))
        assertEquals("chapter_432d38af93cf3d63", DownloadStorage.chapterKey("https://source.example/chapters/.."))
        assertEquals("chapter_e3b0c44298fc1c14", DownloadStorage.chapterKey(""))
        // NET-05 collision pair: same final segment, different parent paths.
        assertTrue(
            DownloadStorage.chapterKey("https://source.example/a/1/") !=
                DownloadStorage.chapterKey("https://source.example/b/1/")
        )
        // The previous segment-hashed key is unchanged (permanent legacy tier).
        assertEquals("12_6b51d431df5d7f14", DownloadStorage.segmentHashedChapterKey("https://source.example/manga/slug/12/"))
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
    fun segmentHashedChapterDirIsResolvedAndAdopted() {
        val root = temporaryDirectory()
        try {
            // NET-05 previous tier: segment-hashed dir under the canonical
            // manga root, as minted by pre-normalisation builds.
            val url = "https://source.example/solo/12"
            val segmentChapter = File(
                DownloadStorage.canonicalMangaDir(root, "azora_solo"),
                DownloadStorage.segmentHashedChapterKey(url)
            )
            segmentChapter.mkdirs()
            File(segmentChapter, "1.jpg").writeText("x")
            File(segmentChapter, ".completed").writeText("ok")

            // Dual-read resolves it until adoption renames it canonical.
            val resolved = DownloadStorage.resolveExistingChapterDir(root, "azora_solo", url, null)
            assertEquals(segmentChapter.canonicalPath, resolved.canonicalPath)

            DownloadStorage.migrateLegacyChapterDirectoryIfNeeded(root, "azora_solo", url, null)
            val canonical = DownloadStorage.canonicalChapterDir(root, "azora_solo", url)
            assertTrue(canonical.exists())
            assertTrue(File(canonical, "1.jpg").exists())
            assertTrue(!segmentChapter.exists())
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
            // NET-05: the previous segment-hashed tier (under the canonical
            // manga root) is enumerated permanently, so chapter deletion
            // removes it too and dual-read cannot resurrect the chapter.
            val segmentUnderCanonical = File(
                DownloadStorage.canonicalMangaDir(root, "azora_solo"),
                DownloadStorage.segmentHashedChapterKey(url)
            ).apply { mkdirs() }
            val plainUnderCanonical = File(
                DownloadStorage.canonicalMangaDir(root, "azora_solo"), "12"
            ).apply { mkdirs() }
            val plainUnderPlain = File(root, "azora_solo/12").apply { mkdirs() }
            val plainUnderTitle = File(root, "Solo/12").apply { mkdirs() }

            val found = DownloadStorage.existingChapterDirectories(root, "azora_solo", url, "Solo")
            assertEquals(
                setOf(
                    canonical.canonicalPath,
                    segmentUnderCanonical.canonicalPath,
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

    // DB-07: additive ownerUid sidecar stamp — enriches an existing
    // sidecar preserving other fields; unknown/missing reads as null and
    // is never a "mismatch" (positive identification only).
    @Test
    fun ownerUidStampPreservesSidecarFieldsAndMismatchIsPositiveOnly() {
        val root = temporaryDirectory()
        try {
            val mangaDir = File(root, "manga_a").apply { mkdirs() }
            // No sidecar: no stamp lands, nothing is created.
            assertEquals(null, DownloadStorage.readOwnerUid(mangaDir))
            assertTrue(!DownloadStorage.stampOwnerUid(mangaDir, "uA"))
            assertTrue(!File(mangaDir, "metadata.json").exists())

            File(mangaDir, "metadata.json").writeText(
                """{"mangaId":"azora_solo","source":"azora","title":"Solo"}"""
            )
            assertTrue(DownloadStorage.stampOwnerUid(mangaDir, "uA"))
            assertEquals("uA", DownloadStorage.readOwnerUid(mangaDir))
            val stamped = org.json.JSONObject(File(mangaDir, "metadata.json").readText())
            assertEquals("azora_solo", stamped.getString("mangaId"))
            assertEquals("Solo", stamped.getString("title"))

            assertTrue(DownloadStorage.ownerUidMismatch(mangaDir, "uB"))
            assertTrue(!DownloadStorage.ownerUidMismatch(mangaDir, "uA"))
            assertTrue(!DownloadStorage.ownerUidMismatch(mangaDir, null))
            assertTrue(!DownloadStorage.ownerUidMismatch(mangaDir, ""))
        } finally {
            root.deleteRecursively()
        }
    }

    // DB-07: the pending-delete store round-trips the additive third
    // (ownerUid) column, and legacy two-column lines still read (null).
    @Test
    fun pendingDeleteOwnerColumnRoundTripsAndLegacyLinesRead() {
        val root = temporaryDirectory()
        try {
            val store = File(root, "pending.txt")
            // DB-07 (Slice A2): a durable record reports true.
            assertTrue(
                DownloadStorage.recordPendingDeletes(
                    store, root,
                    listOf(DownloadStorage.PendingDeleteEntry(100L, "manga_a", "uA"))
                )
            )
            val read = DownloadStorage.readPendingDeletes(store, root)
            assertEquals(1, read.size)
            assertEquals("uA", read.single().ownerUid)

            // Legacy two-column line hand-written into the store.
            store.writeText("50\tmanga_b\n")
            val legacy = DownloadStorage.readPendingDeletes(store, root)
            assertEquals(listOf("manga_b"), legacy.map { it.directoryName })
            assertEquals(null, legacy.single().ownerUid)
        } finally {
            root.deleteRecursively()
        }
    }

    // DB-07 (Slice A2): recordPendingDeletes reports durable persistence —
    // true only when the temp+rename write landed (or nothing was owed);
    // false when the store cannot be written, with no direct-write fallback
    // resurrecting a truncated store (the coordinator aborts its wipe on
    // false — Slice A1 contract).
    @Test
    fun pendingDeleteRecordReportsDurabilityHonestly() {
        val root = temporaryDirectory()
        try {
            val store = File(root, "pending.txt")
            // Nothing valid to record: vacuously durable.
            assertTrue(DownloadStorage.recordPendingDeletes(store, root, emptyList()))
            assertTrue(
                DownloadStorage.recordPendingDeletes(
                    store, root,
                    listOf(DownloadStorage.PendingDeleteEntry(100L, "manga_a", "uA"))
                )
            )
            assertTrue(store.isFile)

            // Store parent is a regular file: mkdirs/write/rename all fail.
            val blocker = File(root, "blocker").apply { writeText("x") }
            val badStore = File(blocker, "pending.txt")
            assertTrue(
                !DownloadStorage.recordPendingDeletes(
                    badStore, root,
                    listOf(DownloadStorage.PendingDeleteEntry(200L, "manga_b", "uA"))
                )
            )
            // No truncated fallback file was created under the blocker.
            assertTrue(!badStore.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    // IMG-09: ftyp is narrowed to HEIF/AVIF major brands at offset 8 — a
    // bare ftyp check also accepted MP4/MOV video containers as images.
    @Test
    fun imageMagicAcceptsHeifAvifBrandsAndRejectsVideoFtyp() {
        val root = temporaryDirectory()
        try {
            fun ftypFile(brand: String): File =
                File(root, "sample-$brand.bin").apply {
                    writeBytes(
                        byteArrayOf(0, 0, 0, 24) +
                            "ftyp".toByteArray(Charsets.US_ASCII) +
                            brand.toByteArray(Charsets.US_ASCII) +
                            byteArrayOf(0, 0, 0, 0)
                    )
                }

            assertTrue(ftypFile("heic").hasImageMagic())
            assertTrue(ftypFile("mif1").hasImageMagic())
            assertTrue(ftypFile("avif").hasImageMagic())
            assertTrue(!ftypFile("isom").hasImageMagic())
            assertTrue(!ftypFile("avc1").hasImageMagic())
            assertTrue(!ftypFile("mp41").hasImageMagic())
        } finally {
            root.deleteRecursively()
        }
    }

    // IMG-09: the length floor aligns with the 12-byte header read, so a
    // minimal 12-byte JPEG-magic file sniffs true while a 4-byte stub fails.
    @Test
    fun imageMagicLengthFloorMatchesTheHeaderRead() {
        val root = temporaryDirectory()
        try {
            val twelve = File(root, "twelve.jpg").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(10))
            }
            val four = File(root, "four.jpg").apply {
                writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 0))
            }
            assertTrue(twelve.hasImageMagic())
            assertTrue(!four.hasImageMagic())
        } finally {
            root.deleteRecursively()
        }
    }

    // NET-06 (Slice A2): structural completeness per format — header-valid
    // but trailer-less (truncated) bodies fail; complete minimal bodies pass.
    // Fixtures are minimal byte strings built in-test (no decoders involved).
    @Test
    fun imageStructureChecksTrailersPerFormat() {
        val root = temporaryDirectory()
        try {
            fun file(name: String, bytes: ByteArray) = File(root, name).apply { writeBytes(bytes) }
            fun le32(v: Int) = byteArrayOf(
                (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
                ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
            )
            fun be32(v: Int) = byteArrayOf(
                ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
                ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte()
            )

            // JPEG: EOI FF D9 tail required.
            val jpegHead = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
            val jpegComplete = jpegHead + ByteArray(100) { 0x11 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
            val jpegTruncated = jpegHead + ByteArray(100) { 0x11 }
            assertTrue(file("ok.jpg", jpegComplete).hasCompleteImageStructure())
            assertTrue(!file("cut.jpg", jpegTruncated).hasCompleteImageStructure())

            // PNG: 12-byte IEND chunk tail required.
            val pngSig = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
            val pngIend = byteArrayOf(0, 0, 0, 0, 'I'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'D'.code.toByte(), 0xAE.toByte(), 0x42.toByte(), 0x60.toByte(), 0x82.toByte())
            assertTrue(file("ok.png", pngSig + ByteArray(50) { 0x22 } + pngIend).hasCompleteImageStructure())
            assertTrue(!file("cut.png", pngSig + ByteArray(50) { 0x22 }).hasCompleteImageStructure())

            // GIF: 0x3B trailer byte required.
            val gifHead = "GIF89a".toByteArray(Charsets.US_ASCII)
            assertTrue(file("ok.gif", gifHead + ByteArray(50) { 0x33 } + byteArrayOf(0x3B)).hasCompleteImageStructure())
            assertTrue(!file("cut.gif", gifHead + ByteArray(50) { 0x33 }).hasCompleteImageStructure())

            // WebP: RIFF size (LE32 @4) must equal fileSize - 8.
            val webpPayload = ByteArray(40) { 0x44 }
            val webpTotal = 12 + webpPayload.size
            val webpOk = "RIFF".toByteArray(Charsets.US_ASCII) + le32(webpTotal - 8) +
                "WEBP".toByteArray(Charsets.US_ASCII) + webpPayload
            val webpBad = "RIFF".toByteArray(Charsets.US_ASCII) + le32(webpTotal - 8 + 16) +
                "WEBP".toByteArray(Charsets.US_ASCII) + webpPayload
            assertTrue(file("ok.webp", webpOk).hasCompleteImageStructure())
            assertTrue(!file("bad.webp", webpBad).hasCompleteImageStructure())

            // HEIF/AVIF: exact top-level box walk with an mdat/meta box.
            fun box(type: String, payload: ByteArray): ByteArray =
                be32(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload
            val ftyp = box("ftyp", "heic".toByteArray(Charsets.US_ASCII) + ByteArray(8))
            val heifOk = ftyp + box("mdat", ByteArray(24) { 0x55 })
            val heifCut = ftyp + be32(500) + "mdat".toByteArray(Charsets.US_ASCII) + ByteArray(10) { 0x55 }
            val heifNoMdat = ftyp + box("free", ByteArray(8))
            assertTrue(file("ok.heic", heifOk).hasCompleteImageStructure())
            assertTrue(!file("cut.heic", heifCut).hasCompleteImageStructure())
            assertTrue(!file("nomdat.heic", heifNoMdat).hasCompleteImageStructure())

            // BMP: magic-only by design (documented in the validator).
            assertTrue(file("x.bmp", "BM".toByteArray(Charsets.US_ASCII) + ByteArray(50)).hasCompleteImageStructure())
            // Unknown magic and short files never pass.
            assertTrue(!file("x.bin", ByteArray(50) { 0x00 }).hasCompleteImageStructure())
            assertTrue(!file("tiny.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())).hasCompleteImageStructure())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun temporaryDirectory(): File = File(
        System.getProperty("java.io.tmpdir"),
        "mangaworld-download-test-${System.nanoTime()}"
    ).apply { mkdirs() }
}
