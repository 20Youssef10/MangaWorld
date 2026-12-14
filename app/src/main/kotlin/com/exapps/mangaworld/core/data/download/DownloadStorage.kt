package com.exapps.mangaworld.core.data.download

import java.io.File

internal object DownloadStorage {
    // Control chars and Unicode bidi overrides are filesystem-legal but
    // produce spoofed/confusing display names — strip them at the chokepoint.
    private val UNSAFE_CHARS = Regex("""[\p{C}\u200E\u200F\u202A-\u202E\u2066-\u2069]""")

    private fun sanitised(name: String): String =
        name.replace(Regex("""[/\\:*?"<>|]"""), "_")
            .replace(UNSAFE_CHARS, "")
            .trim()

    /** Pre-M-4 naming, kept byte-identical for legacy on-disk directories. */
    private fun legacySafeName(name: String, fallback: String): String =
        sanitised(name)
            .take(80)
            .takeUnless { it == "." || it == ".." }
            .orEmpty()
            .ifBlank { fallback }

    /**
     * M-4: canonical naming within the old 80-char budget — sanitised
     * stem truncated to 60 chars plus a 16-hex-digit (64-bit) SHA-256
     * suffix of the FULL ORIGINAL input (Round-3 F-M4-2: 8 hex digits /
     * 32 bits was collision-resistant, not injective; 60 + 1 + 16 = 77
     * chars still fits the budget, worst-case UTF-8 well under 255
     * bytes). Hashing the original (not the sanitised stem) keeps
     * `a:b` and `a_b` apart; the 60-char stem keeps names differing
     * only past char 80 apart via the hash. Identical inputs still map
     * identically, so resume/adoption are stable. Safe to widen now:
     * the 8-digit form shipped in no release (Round-1 train uncommitted).
     */
    private fun canonicalSafeName(name: String, fallback: String): String {
        val base = sanitised(name)
            .take(60)
            .takeUnless { it == "." || it == ".." }
            .orEmpty()
            .ifBlank { fallback }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray(Charsets.UTF_8))
        val suffix = digest.joinToString("") { "%02x".format(it) }.take(16)
        return "${base}_$suffix"
    }

    private fun chapterSegment(chapterUrl: String): String =
        chapterUrl.substringBefore("?").substringBefore("#").trimEnd('/').substringAfterLast("/")

    /** Canonical (injective) chapter directory key. */
    fun chapterKey(chapterUrl: String): String =
        canonicalSafeName(chapterSegment(chapterUrl), "chapter")

    /** Pre-M-4 chapter key — legacy directories and display fallbacks only. */
    fun legacyChapterKey(chapterUrl: String): String =
        legacySafeName(chapterSegment(chapterUrl), "chapter")

    fun canonicalMangaDir(downloadsRoot: File, mangaId: String): File {
        val root = downloadsRoot.canonicalFile
        return File(root, canonicalSafeName(mangaId, "manga")).canonicalFile.also {
            require(isDescendant(root, it)) { "Invalid manga directory" }
        }
    }

    /** Pre-M-4 canonical manga dir (plain sanitised mangaId) — adoption reads only. */
    private fun legacyCanonicalMangaDir(downloadsRoot: File, mangaId: String): File {
        val root = downloadsRoot.canonicalFile
        return File(root, legacySafeName(mangaId, "manga")).canonicalFile.also {
            require(isDescendant(root, it)) { "Invalid legacy manga directory" }
        }
    }

    fun legacyMangaDir(downloadsRoot: File, mangaTitle: String?): File? =
        mangaTitle?.takeIf { it.isNotBlank() }?.let { title ->
            val root = downloadsRoot.canonicalFile
            File(root, legacySafeName(title, "manga")).canonicalFile.also {
                require(isDescendant(root, it)) { "Invalid legacy manga directory" }
            }
        }

    fun resolveExistingMangaDir(downloadsRoot: File, mangaId: String, mangaTitle: String? = null): File {
        val canonical = canonicalMangaDir(downloadsRoot, mangaId)
        val legacyCanonical = legacyCanonicalMangaDir(downloadsRoot, mangaId)
        val legacy = legacyMangaDir(downloadsRoot, mangaTitle)
        return when {
            canonical.exists() -> canonical
            legacyCanonical.exists() -> legacyCanonical
            legacy?.exists() == true -> legacy
            else -> canonical
        }
    }

    fun canonicalChapterDir(downloadsRoot: File, mangaId: String, chapterUrl: String): File {
        val mangaDir = canonicalMangaDir(downloadsRoot, mangaId)
        return File(mangaDir, chapterKey(chapterUrl)).canonicalFile.also {
            require(isDescendant(mangaDir, it)) { "Invalid chapter directory" }
        }
    }

    fun resolveExistingChapterDir(downloadsRoot: File, mangaId: String, chapterUrl: String, mangaTitle: String? = null): File {
        val canonical = canonicalChapterDir(downloadsRoot, mangaId, chapterUrl)
        if (canonical.exists()) return canonical
        val legacyKey = legacyChapterKey(chapterUrl)
        val candidates = listOfNotNull(
            File(canonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            File(legacyCanonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            legacyMangaDir(downloadsRoot, mangaTitle)
                ?.let { File(it, legacyKey).canonicalFile }
        )
        return candidates.firstOrNull { it.exists() } ?: canonical
    }

    /**
     * Round-3 F-M4-1: every existing on-disk copy of one chapter across
     * ALL naming roots — canonical hashed dir, plain-keyed dir under the
     * canonical manga root, plain-keyed dir under the legacy plain
     * mangaId root, and plain-keyed dir under the title-based legacy
     * root (needs [mangaTitle]). Chapter deletion must remove every
     * candidate: deleting only the resolved one lets dual-read resurrect
     * a surviving legacy copy on the next read. Candidates are built
     * only under known manga roots (each canonicalised + descent-checked
     * by construction), de-duplicated by canonical path.
     */
    fun existingChapterDirectories(
        downloadsRoot: File,
        mangaId: String,
        chapterUrl: String,
        mangaTitle: String? = null
    ): List<File> {
        val legacyKey = legacyChapterKey(chapterUrl)
        val candidates = listOfNotNull(
            canonicalChapterDir(downloadsRoot, mangaId, chapterUrl),
            File(canonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            File(legacyCanonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            legacyMangaDir(downloadsRoot, mangaTitle)
                ?.let { File(it, legacyKey).canonicalFile }
        )
        return candidates
            .filter { it.exists() }
            .distinctBy { it.canonicalPath }
    }

    /**
     * M-4 adoption: rename a pre-hashing manga directory (title-based or
     * plain mangaId-based) to the canonical hashed name, once, only when
     * the canonical dir does not exist yet. Never overwrites an existing
     * canonical directory and never deletes the legacy copy on failure —
     * dual-read resolution keeps serving it either way.
     */
    fun migrateLegacyDirectoryIfNeeded(downloadsRoot: File, mangaId: String, mangaTitle: String?) {
        val canonical = canonicalMangaDir(downloadsRoot, mangaId)
        if (canonical.exists()) return
        val legacyTitle = legacyMangaDir(downloadsRoot, mangaTitle)
        val legacyPlain = legacyCanonicalMangaDir(downloadsRoot, mangaId)
        val source = when {
            legacyTitle?.exists() == true -> legacyTitle
            legacyPlain.exists() -> legacyPlain
            else -> return
        }
        canonical.parentFile?.mkdirs()
        if (!source.renameTo(canonical)) {
            // C L-4: count/outcome only — slug-derived paths stay out of logcat.
            android.util.Log.w("DownloadStorage", "Legacy dir migration failed (source name hash ${source.name.hashCode()})")
        }
    }

    /**
     * M-4 chapter-level adoption, called on enqueue/worker start (IO
     * threads): after the manga-level adoption above, rename a legacy
     * plain-keyed chapter dir under whichever manga root holds it to the
     * canonical hashed chapter dir, so resume keeps the user's pages
     * instead of restarting beside them.
     */
    fun migrateLegacyChapterDirectoryIfNeeded(
        downloadsRoot: File,
        mangaId: String,
        chapterUrl: String,
        mangaTitle: String? = null
    ) {
        migrateLegacyDirectoryIfNeeded(downloadsRoot, mangaId, mangaTitle)
        val canonical = canonicalChapterDir(downloadsRoot, mangaId, chapterUrl)
        if (canonical.exists()) return
        val legacyKey = legacyChapterKey(chapterUrl)
        val candidates = listOfNotNull(
            File(canonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            File(legacyCanonicalMangaDir(downloadsRoot, mangaId), legacyKey).canonicalFile,
            legacyMangaDir(downloadsRoot, mangaTitle)
                ?.let { File(it, legacyKey).canonicalFile }
        )
        val source = candidates.firstOrNull { it.exists() } ?: return
        canonical.parentFile?.mkdirs()
        if (!source.renameTo(canonical)) {
            android.util.Log.w("DownloadStorage", "Legacy chapter dir migration failed (source name hash ${source.name.hashCode()})")
        }
    }

    fun isChapterDirectory(downloadsRoot: File, mangaId: String, directory: File): Boolean =
        runCatching {
            val dir = directory.canonicalFile
            isDescendant(canonicalMangaDir(downloadsRoot, mangaId), dir) ||
                isDescendant(legacyCanonicalMangaDir(downloadsRoot, mangaId), dir)
        }.getOrDefault(false)

    fun isMangaDirectory(downloadsRoot: File, directory: File): Boolean =
        runCatching { isDescendant(downloadsRoot.canonicalFile, directory.canonicalFile) }.getOrDefault(false)

    /**
     * M-1 account-switch enumeration: every manga directory directly under
     * [downloadsRoot] (canonical hashed names and legacy plain/title names
     * alike — the root's children ARE the per-manga directories; nothing
     * else is stored there). Privacy rationale: downloaded pages are the
     * previous account's library content, keyed by mangaId-derived names.
     * Wiping the Room rows alone would leave the files discoverable by
     * [resolveExistingMangaDir] dual-read, so the next account downloading
     * the same manga would inherit the previous account's pages. Callers
     * capture this list BEFORE their DB wipe and delete only after it
     * commits (see FirebaseStartupCoordinator). A missing root enumerates
     * as empty (nothing was ever downloaded there). An existing but
     * unreadable root (`listFiles()` returns null — Round-3 B-F3) returns
     * null, distinguishable from empty: the coordinator must abort the
     * wipe BEFORE its DB transaction rather than wipe rows and strand
     * the previous account's directories.
     */
    fun mangaDirectories(downloadsRoot: File): List<File>? {
        if (!downloadsRoot.isDirectory) return emptyList()
        val root = downloadsRoot.canonicalFile
        val children = root.listFiles() ?: return null
        return children
            .filter { it.isDirectory }
            .map { it.canonicalFile }
            .filter { isDescendant(root, it) }
    }

    /**
     * M-1 account-switch deletion companion to [mangaDirectories]: deletes
     * only captured directories that are still strict descendants of
     * [downloadsRoot] (re-validated here, so a stale or tampered list can
     * never delete outside the downloads root). Best-effort per directory:
     * failures are logged and swallowed — a file-delete failure must never
     * roll back an already-committed DB wipe. Accepted residual
     * (Round-3 B-F3): a leftover directory is NOT unreachable —
     * `DownloadQueueManager.syncFileSystemWithDatabase()` rebuilds
     * `downloaded_manga` rows from any orphan carrying `metadata.json`
     * when the user opens Local Storage, so a stranded previous-account
     * directory can resurface under the new account. Capture-before
     * (above) prevents the common unreadable-root case. The boot-time
     * `DownloadOrphanSweeper` (`DownloadOrphanSweep.kt`) closes the
     * failed-delete remainder on the NEXT process start: a directory
     * whose metadata positively identifies a manga (mangaId + real
     * sourceId) with no `downloaded_manga` row and no non-cancelled
     * task is deleted there before any filesystem sync can run. It
     * deliberately sweeps nothing while `downloaded_manga` is empty
     * (an empty table cannot tell wipe leftovers from crash/import
     * recovery dirs), so a same-session resurrection before the first
     * post-switch boot can still occur.
     */
    fun deleteMangaDirectories(downloadsRoot: File, directories: List<File>) {
        val root = runCatching { downloadsRoot.canonicalFile }.getOrNull() ?: return
        directories.forEach { dir ->
            val target = runCatching { dir.canonicalFile }.getOrNull() ?: return@forEach
            if (!isDescendant(root, target)) return@forEach
            val deleted = runCatching { target.deleteRecursively() }.getOrDefault(false)
            if (!deleted && target.exists()) {
                android.util.Log.w("DownloadStorage", "Account-switch directory delete failed (name hash ${target.name.hashCode()})")
            }
        }
    }

    private fun isDescendant(parent: File, child: File): Boolean =
        child.toPath().startsWith(parent.toPath()) && child != parent
}

/**
 * Sniffs JPEG/PNG/GIF/BMP/WEBP/HEIF magic bytes. An HTML error page saved
 * as .jpg must never count as a downloaded page or a permanent cover.
 */
internal fun File.hasImageMagic(): Boolean = runCatching {
    if (!isFile || length() < 16L) return false
    inputStream().use { inp ->
        val header = ByteArray(12)
        var read = 0
        while (read < header.size) {
            val n = inp.read(header, read, header.size - read)
            if (n < 0) break
            read += n
        }
        if (read < 4) return false
        val b = header
        fun asciiAt(i: Int, s: String): Boolean =
            read >= i + s.length && s.indices.all { k -> b[i + k] == s[k].code.toByte() }
        // JPEG FF D8 | PNG 89 50 | GIF 47 49 | BMP 42 4D
        (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) ||
            (b[0] == 0x89.toByte() && asciiAt(1, "PNG")) ||
            asciiAt(0, "GIF8") || asciiAt(0, "BM") ||
            // WEBP RIFF....WEBP | HEIF ftyp
            (asciiAt(0, "RIFF") && asciiAt(8, "WEBP")) || asciiAt(4, "ftyp")
    }
}.getOrDefault(false)
